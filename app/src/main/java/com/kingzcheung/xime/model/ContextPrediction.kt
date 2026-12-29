package com.kingzcheung.xime.model

import android.content.Context
import android.content.SharedPreferences
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** One inference lane, independent of the serial Rime key queue. Only the latest menu can be published. */
object ContextPrediction {
    const val NATIVE = "native"
    const val SMART = "smart"

    internal fun resources(mode: String, standardReady: Boolean): List<String> = when (mode) {
        SMART -> if (standardReady) listOf(ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD)
            else listOf(ContextModelCatalog.LIGHT)
        ContextModelCatalog.STANDARD -> listOf(ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD)
        ContextModelCatalog.LIGHT -> listOf(ContextModelCatalog.LIGHT)
        else -> emptyList()
    }
    private const val KEY = "context_prediction_model"
    private val scope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor { task ->
        Thread(task, "context-model").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }.asCoroutineDispatcher())
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val revision = AtomicLong()
    private val completions = MutableStateFlow(0L)
    internal val completionVersion: Long get() = completions.value
    internal suspend fun awaitCompletionAfter(observed: Long) { completions.first { it != observed } }
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status
    @Volatile private var loaded = false
    internal val isActive: Boolean get() = loaded
    @Volatile private var dirty = true
    @Volatile private var listener: ((Long) -> Unit)? = null
    private var application: Context? = null
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var fingerprint = ""
    private var nativeAvailable = false
    @Volatile private var keyboardVisible = false
    @Volatile private var suspendedForMemory = false
    private var releaseJob: Job? = null

    fun selected(context: Context): String = SettingsPreferences.getPrefsPublic(context).getString(KEY, NATIVE)
        ?.takeIf { it == NATIVE || it == SMART || ContextModelCatalog.contains(it) } ?: NATIVE

    fun select(context: Context, id: String) {
        require(id == NATIVE || id == SMART || ContextModelCatalog.contains(id))
        SettingsPreferences.getPrefsPublic(context).edit().putString(KEY, id).apply()
    }

    @Synchronized
    fun attach(context: Context, onReady: (Long) -> Unit) {
        listener = onReady
        if (application != null) { dirty = true; signals.trySend(Unit); return }
        application = context.applicationContext
        nativeAvailable = runCatching { System.loadLibrary("rime_jni"); true }.getOrDefault(false)
        val app = requireNotNull(application)
        (app as android.app.Application).registerComponentCallbacks(object : android.content.ComponentCallbacks2 {
            override fun onConfigurationChanged(config: android.content.res.Configuration) = Unit
            override fun onLowMemory() = releaseForMemory()
            override fun onTrimMemory(level: Int) {
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE) releaseForMemory()
            }
        })
        prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY) { dirty = true; signals.trySend(Unit) }
        }.also { SettingsPreferences.getPrefsPublic(app).registerOnSharedPreferenceChangeListener(it) }
        scope.launch {
            ModelManager.installedRevision.collect { dirty = true; signals.trySend(Unit) }
        }
        scope.launch {
            for (ignored in signals) {
                if (!nativeAvailable) continue
                try {
                    if (dirty) {
                        dirty = false
                        configure(app)
                    }
                    if (loaded && nativeRunPending()) listener?.invoke(revision.get())
                } finally {
                    // Also finish waiting publishers when scoring fails, is inapplicable or is disabled.
                    completions.value++
                }
            }
        }
        signals.trySend(Unit)
    }

    fun detach() {
        listener = null
        releaseJob?.cancel()
        invalidate()
        dirty = true
        signals.trySend(Unit)
    }

    fun keyboardShown() {
        keyboardVisible = true
        suspendedForMemory = false
        releaseJob?.cancel()
        dirty = true
        signals.trySend(Unit)
    }

    fun keyboardHidden() {
        keyboardVisible = false
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(30_000)
            if (!keyboardVisible) { suspendedForMemory = true; dirty = true; signals.trySend(Unit) }
        }
    }

    private fun releaseForMemory() {
        suspendedForMemory = true
        dirty = true
        signals.trySend(Unit)
    }

    /** No file I/O, inference or waiting on the keyboard thread. */
    fun request(revision: Long, captured: Boolean) {
        if (listener == null) return
        this.revision.set(revision)
        if (loaded && captured) signals.trySend(Unit)
    }

    fun invalidate() {
        revision.set(0)
        if (nativeAvailable) nativeInvalidate()
    }

    private fun configure(context: Context) {
        val id = if (listener == null || suspendedForMemory || !keyboardVisible) NATIVE else selected(context)
        val wanted = resources(id, id == SMART && ModelManager.isModelReady(context, ContextModelCatalog.STANDARD))
        val ready = wanted.all { ModelManager.isModelReady(context, it) }
        val next = if (ready && wanted.isNotEmpty()) wanted.joinToString("|", prefix = "$id:") {
            "$it:${ModelManager.installedVersionOf(context, requireNotNull(ModelManager.getModel(it)))?.version}"
        } else ""
        if (next == fingerprint && (loaded || next.isEmpty())) {
            _status.value = if (!ready) "所选模型尚未下载，当前使用原生排序" else ""
            return
        }
        loaded = false
        val light = if (next.isNotEmpty()) ModelStorage.getModelDir(context, ContextModelCatalog.LIGHT).absolutePath else ""
        val standard = if (next.isNotEmpty() && ContextModelCatalog.STANDARD in wanted)
            ModelStorage.getModelDir(context, ContextModelCatalog.STANDARD).absolutePath else ""
        val ok = nativeConfigure(light, standard, id == SMART)
        ContextModelCatalog.models.forEach { ModelRuntime.markUnloaded(it.id) }
        loaded = ok && next.isNotEmpty()
        fingerprint = if (ok) next else ""
        if (loaded) wanted.forEach(ModelRuntime::markLoaded)
        _status.value = when {
            !ready -> "所选模型尚未下载，当前使用原生排序"
            !ok -> "模型加载失败，当前使用原生排序"
            else -> ""
        }
        if (!ok) FileLogger.w("ContextPrediction", "Local context model failed to load")
        if (loaded) revision.get().takeIf { it > 0 }?.let { listener?.invoke(it) }
    }

    private external fun nativeConfigure(light: String, standard: String, smart: Boolean): Boolean
    private external fun nativeRunPending(): Boolean
    private external fun nativeInvalidate()
}
