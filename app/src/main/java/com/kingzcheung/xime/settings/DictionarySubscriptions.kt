package com.kingzcheung.xime.settings

import android.content.Context
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.util.FileLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object DictionarySubscriptions {
    private val sync = Mutex()
    private val autoRunning = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var keyboardVisible = false
    val mayApply: Boolean get() = !keyboardVisible

    fun keyboardShown() { keyboardVisible = true }

    suspend fun refresh(context: Context, sourceId: String, key: String? = null, selectNew: Boolean = false,
        progress: (DictionarySubscriptionProgress) -> Unit = {}): DictionarySubscriptionResult = withContext(Dispatchers.IO) {
        check(CellDictionaryManager.canDownload(context)) { CellDictionaryManager.NETWORK_UNAVAILABLE }
        sync.withLock {
            DictionarySubscriptionManager(CellDictionaryManager.store(context), DictionarySourceDownloader(),
                { PinyinAnnotation.fromRimeDir(SchemaManager.getRimeDir(context)) })
                .sync(sourceId, key, selectNew, progress)
        }
    }

    fun onKeyboardHidden(context: Context) {
        keyboardVisible = false
        val app = context.applicationContext
        if (!CellWordAutoUpdate.isEnabled(app) || !autoRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                val store = CellDictionaryManager.store(app)
                val due = store.read().subscriptions.filter { it.autoUpdate && it.due(System.currentTimeMillis()) }
                for (source in due) {
                    if (!CellWordAutoUpdate.isEnabled(app)) break
                    try { refresh(app, source.id) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { FileLogger.w("DictionarySources", "词库来源更新失败，保留原有词库") }
                }
                if (store.read().subscriptionUpdatesPending && CellWordAutoUpdate.shouldApply(store.read()) && mayApply &&
                    CellWordAutoUpdate.isEnabled(app))
                    RimeConfigHelper.applyCellDictionaries(app, automatic = true,
                        mayApply = { mayApply && CellWordAutoUpdate.isEnabled(app) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                FileLogger.w("DictionarySources", "词库来源尚未应用，等待下次空闲重试")
            } finally { autoRunning.set(false) }
        }
    }
}
