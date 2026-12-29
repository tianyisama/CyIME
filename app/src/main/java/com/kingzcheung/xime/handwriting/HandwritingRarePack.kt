package com.kingzcheung.xime.handwriting

import android.content.Context
import com.kingzcheung.xime.model.BuiltinModelCatalog
import com.kingzcheung.xime.model.DefaultModelInstaller
import com.kingzcheung.xime.model.ModelInfo
import com.kingzcheung.xime.model.ModelManager
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 轻量版的手写生僻字模板（1.16，约 3.5 MB 下载）跟着汉字手写模型走：手写模型下好时一起下。
 * 轻量版本来就要先下手写模型才能手写，不用手写的人不下。完整版、离线包安装包里就有（[HandwritingAssets]）。
 * 下好以后下次打开手写（手写进程重新加载模型）才出生僻字。
 */
object HandwritingRarePack {
    private const val KEY_MIGRATED = "handwriting_rare_migrated"
    /** 已经为哪一版手写模型（ochwpro.onnx 的哈希）换过一次模板。网上暂时没有配得上的模板时，不再每次启动重下。 */
    private const val KEY_TRIED_FOR = "handwriting_rare_tried_for"
    private const val HANDWRITING_MODEL = "ochwpro"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal const val META = "hanzi_rare_och.json"
    internal const val BIN = "hanzi_rare_och.bin"

    /** 能读的几份模板：下载的在前，安装包里的在后（[HandwritingAssets.copies]）。 */
    internal fun copies(context: Context): List<(String) -> ByteArray> =
        HandwritingAssets.copies(context, BuiltinModelCatalog.HANDWRITING_RARE, listOf(META, BIN))

    internal fun isTemplateMismatch(copies: List<(String) -> ByteArray>, modelSha: String?): Boolean {
        if (copies.isEmpty()) return true
        if (modelSha.isNullOrEmpty()) return false
        return copies.none { read ->
            runCatching {
                HanziRareTemplates.modelMatches(org.json.JSONObject(String(read(META), Charsets.UTF_8)), modelSha)
            }.getOrDefault(false)
        }
    }

    /**
     * 要下载模板：轻量版还没下；或者已下的旧版/完整版内置模板配不上已经从网上目录换成新版的手写模型
     * （模板记着建它时的模型哈希，如 ochwpro v1.2 升到 v1.3 后必须跟着换新模板，见 [HanziRareTemplates.modelMatches]）。
     */
    fun missing(context: Context): Boolean {
        val app = context.applicationContext ?: context
        ModelManager.loadCachedRemote(app)
        ModelManager.getModel(BuiltinModelCatalog.HANDWRITING_RARE) ?: return false
        val copies = copies(app)
        if (copies.isEmpty()) return true
        ModelManager.getModel(HANDWRITING_MODEL) ?: return false
        return isTemplateMismatch(copies, modelSha(app))
    }

    private fun modelSha(app: Context): String? {
        val model = ModelManager.getModel(HANDWRITING_MODEL) ?: return null
        return ModelManager.installedVersionOf(app, model)?.files
            ?.firstOrNull { it.name == "ochwpro.onnx" }?.sha256?.takeIf { it.isNotEmpty() }
    }

    /**
     * 判断是否应当自动排队下载/升级生僻字模板：
     * - 未缺失/未失配时不下；
     * - 用户在模型管理中已手动删除（未安装且已标记 handled）时，后续 ochwpro 升级也不静默补回；
     * - 已安装旧模板且对同一版 ochwpro 哈希已经尝试换过一次时，不再反复重下。
     */
    internal fun shouldAutoRequest(
        isMissing: Boolean,
        packDownloaded: Boolean,
        isHandled: Boolean,
        modelSha: String?,
        triedForSha: String?,
    ): Boolean {
        if (!isMissing) return false
        if (!packDownloaded && isHandled) return false
        if (packDownloaded && modelSha != null && triedForSha == modelSha) return false
        return true
    }

    /** 排进默认模型队列（没网、失败时以后自动再试；在模型管理里删掉就不再自动补），并马上开始下。 */
    fun request(context: Context) {
        val app = context.applicationContext ?: context
        // 下载器、队列和它记的「删掉了、处理过」都只在主进程里算数；别的进程（:inference）叫进来会和主进程抢同一批文件。
        if (!DefaultModelInstaller.isMainProcess(app)) return
        val pack = ModelManager.getModel(BuiltinModelCatalog.HANDWRITING_RARE) ?: return
        val sha = modelSha(app)
        val prefs = SettingsPreferences.getPrefsPublic(app)
        val packDownloaded = ModelManager.isModelDownloaded(app, pack)
        val handled = DefaultModelInstaller.isHandled(app, pack.id)
        if (!shouldAutoRequest(missing(app), packDownloaded, handled, sha, prefs.getString(KEY_TRIED_FOR, null))) {
            return
        }
        // 已经下着一份模板、只是配不上现在的手写模型：同一版手写模型只换一次。
        if (sha != null && packDownloaded) {
            prefs.edit().putString(KEY_TRIED_FOR, sha).apply()
        }
        DefaultModelInstaller.requestGuided(app, setOf(pack.id), allowMetered = false)
        // 用移动数据时只排队，等 Wi-Fi 由队列来下（和别的默认模型一样，不悄悄用流量）。
        if (!DefaultModelInstaller.meteredAllowed(app)) return
        scope.launch {
            ModelManager.loadFromRemote(app)
            if (!missing(app)) return@launch
            val fresh = ModelManager.getModel(BuiltinModelCatalog.HANDWRITING_RARE) ?: return@launch
            ModelManager.downloadModelInBackground(app, fresh, version = fresh.resolvedVersion(), onlyIfDefaultPending = true)
        }
    }

    /** 模型下载装好以后（ModelManager / ModelAutoUpdater 调用）：汉字手写模型或生僻字模板变动时刷新缓存并按需补齐。 */
    internal fun afterInstall(context: Context, model: ModelInfo) {
        if (model.id == BuiltinModelCatalog.HANDWRITING_RARE) {
            CyInkZhRecognizer.invalidateRareTemplates()
        } else if (model.id == HANDWRITING_MODEL) {
            CyInkZhRecognizer.invalidateRareTemplates()
            request(context)
        }
    }

    /** 升级到不带模板的轻量版时补下一次；若手写模型后续自动升了新版导致已下模板哈希失配，也自动升级模板（手动删掉模板的不补）。 */
    fun migrateOnce(context: Context) {
        val app = context.applicationContext ?: context
        // 安装包里自带时不记「做过」：以后换成轻量版还要补。
        if (HandwritingAssets.bundled(app, "hanzi_rare_och.bin")) return
        val prefs = SettingsPreferences.getPrefsPublic(app)
        val model = ModelManager.getModel(HANDWRITING_MODEL) ?: return
        if (!prefs.getBoolean(KEY_MIGRATED, false)) {
            prefs.edit().putBoolean(KEY_MIGRATED, true).apply()
            if (ModelManager.isModelDownloaded(app, model)) request(app)
            return
        }
        val pack = ModelManager.getModel(BuiltinModelCatalog.HANDWRITING_RARE) ?: return
        if (ModelManager.isModelDownloaded(app, model) && ModelManager.isModelDownloaded(app, pack) && missing(app)) {
            request(app)
        }
    }
}
