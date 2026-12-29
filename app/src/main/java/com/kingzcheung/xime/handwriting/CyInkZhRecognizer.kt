package com.kingzcheung.xime.handwriting

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.kingzcheung.xime.model.ModelStorage
import com.kingzcheung.xime.util.FileLogger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 中文手写边界引导双流神经识别引擎（CyInk-Zh）：
 * - 2D 笔顺与笔画方向完全无关主干（cyink_zh_2d.onnx，64×64×5 无向方向张量 SE-ResNet + 余弦头，INT8 约 9.9 MB）：
 *   100% 免疫倒笔顺、逆笔画与拆笔，原生覆盖 8,555 类（含通用规范汉字表 8,105 字 + Big5 繁体 + 标点数字）；
 * - 轻量神经切分与叠写边界检测网络（cyink_zh_boundary.onnx，32×32×2 前后墨量 CNN + 22 维几何 MLP，约 380 KB，<0.5 ms）：
 *   同时覆盖并排连写、紧挤窄写、上下连写与原位叠写，简单单字快速短路跳过切分推理；
 * - 巴氏系数（Bhattacharyya）平滑门控融合：正常笔顺与 `ochwpro` 1D 时序分支并行互补增强（OOV 8105 新字不扣分），
 *   倒笔顺两分支分歧时自动平滑回落至 2D 锚点；
 * - 统一单/多字联合词频排序：单字 Top-8 与边界切分 Top-8×Top-8 组合结合 12.7 万两字词频表联合裁决，
 *   并在检测到 ≥2 个高置信边界时无缝切换为 3～6 字连写多段输出。
 *
 * 模型包放置于 `ModelStorage.getModelDir(context, MODEL_ID)` 或外部私有目录 `handwriting_models/chinese_neural/`；
 * 未安装时自动回退至既有 `ochwpro` + [OverlappedHandwritingRecognizer] 管线。
 */
object CyInkZhRecognizer {
    private const val TAG = "CyInkZhRecognizer"
    const val MODEL_ID = "handwriting-chinese-neural"
    private const val EXTERNAL_DIR = "handwriting_models/chinese_neural"
    const val FILE_2D = "cyink_zh_2d.onnx"
    const val FILE_BOUNDARY = "cyink_zh_boundary.onnx"
    const val FILE_META = "cyink_zh_meta.bin"

    internal const val MAGIC = 0x4E5A5943 // "CYZN" little-endian
    internal const val META_VERSION = 2
    internal const val IMG_SIZE = 64
    internal const val IMG_CHANNELS = 5
    internal const val B_IMG_SIZE = 32
    internal const val GEO_DIM = 22
    private const val V13_TOP_K = 16
    private const val MULTI_STRONG_PROB = 0.60f
    private const val MULTI_WIDE_ASPECT = 1.90f
    private const val MULTI_MAX_EDGE_STROKES = 18
    private const val MULTI_MAX_INTERIOR_CUTS = 22
    private const val MULTI_K_BEAM = 4
    private const val MULTI_STATE_BEAM = 6
    private const val MULTI_CUT_W = 0.45f
    private const val MULTI_SKIP_PEN_W = 0.65f
    private const val MULTI_SEG_BASE_PEN = 1.25f
    private const val MULTI_BIGRAM_W = 1.25f
    private const val SEG_CACHE_MAX_ENTRIES = 96
    private const val OCHWPRO_V1_3_SHA = "e0250abf61e7efdf9ae0e4abd64ef7d52d86fc412d9f11a7c2615cdd4fca6d2b"

    private data class SegCacheKey(val hash: Long, val strokeCount: Int, val withRare: Boolean)
    private data class SegCacheValue(val lp: FloatArray, val v13Raw: List<HandwritingRawCandidate>)

    internal data class StrokeLayout(
        val charH: Float,
        val minX: FloatArray,
        val maxX: FloatArray,
        val minY: FloatArray,
        val maxY: FloatArray,
        val prefixMaxX: FloatArray,
        val suffixMinX: FloatArray,
        val aspect: Float,
    )

    internal data class Meta(
        val numClasses: Int,
        val ochCount: Int,
        val topMSplits: Int,
        val skipTau: Float,
        val wBase: Float,
        val wUncert: Float,
        val bcLo: Float,
        val bcHi: Float,
        val v13Temp: Float,
        val priorWeight: Float,
        val rankerWeights: FloatArray,
        val priors: FloatArray,
        val vocab: Array<String>,
        val w2Keys: IntArray,
        val w2Vals: ByteArray,
    )

    internal class BoundaryInput(val imgs: FloatArray, val geos: FloatArray, val count: Int)
    internal data class SplitPick(val j: Int, val splitLogit: Float, val multiLogit: Float, val prob: Float)

    private var env: OrtEnvironment? = null
    private var session2d: OrtSession? = null
    private var sessionBoundary: OrtSession? = null
    private var meta: Meta? = null
    @Volatile private var rareTemplates: HanziRareTemplates? = null
    @Volatile private var frequency: Map<String, Int> = emptyMap()
    private val segCache = object : LinkedHashMap<SegCacheKey, SegCacheValue>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SegCacheKey, SegCacheValue>?): Boolean =
            size > SEG_CACHE_MAX_ENTRIES
    }

    private val parallelV13Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cyink-zh-v13").apply { isDaemon = true }
    }

    private fun hasMinimumFiles(d: File): Boolean =
        File(d, FILE_2D).isFile && File(d, FILE_META).isFile

    /** 优先使用统一模型目录；未找到时回退至外部私有目录 `handwriting_models/chinese_neural/`。 */
    fun dir(context: Context): File =
        ModelStorage.getModelDir(context, MODEL_ID).takeIf(::hasMinimumFiles)
            ?: File(context.getExternalFilesDir(null) ?: context.filesDir, EXTERNAL_DIR)

    fun isAvailable(context: Context): Boolean = hasMinimumFiles(dir(context))

    @Synchronized
    fun ensureLoaded(context: Context): Boolean {
        if (session2d != null && meta != null) return true
        if (!isAvailable(context)) return false
        return try {
            val d = dir(context)
            val parsed = parseMeta(File(d, FILE_META).readBytes()) ?: return false
            val e = OrtEnvironment.getEnvironment()
            val (s2, sb) = OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(2)
                opts.setInterOpNumThreads(1)
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                opts.addConfigEntry("session.inter_op.allow_spinning", "0")
                val m2 = e.createSession(File(d, FILE_2D).path, opts)
                val fb = File(d, FILE_BOUNDARY)
                val mb = if (fb.isFile) {
                    runCatching { e.createSession(fb.path, opts) }.onFailure { err ->
                        Log.w(TAG, "cyink_zh_boundary.onnx failed to load; using geometric+pause fallback", err)
                        FileLogger.w(TAG, "cyink_zh_boundary.onnx load failed: ${err.message}; using geometric+pause fallback")
                    }.getOrNull()
                } else {
                    Log.w(TAG, "cyink_zh_boundary.onnx missing in ${d.path}; using geometric+pause fallback")
                    FileLogger.w(TAG, "cyink_zh_boundary.onnx missing; using geometric+pause fallback")
                    null
                }
                m2 to mb
            }
            env = e
            session2d = s2
            sessionBoundary = sb
            meta = parsed
            segCache.clear()
            FileLogger.i(TAG, "CyInk-Zh loaded: classes=${parsed.numClasses} boundary=${sb != null}")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "load CyInk-Zh failed", t)
            FileLogger.e(TAG, "load CyInk-Zh failed", t)
            release()
            false
        }
    }

    @Synchronized
    fun invalidateRareTemplates() {
        rareTemplates = null
        segCache.clear()
    }

    @Synchronized
    fun release() {
        runCatching { session2d?.close() }
        runCatching { sessionBoundary?.close() }
        session2d = null
        sessionBoundary = null
        meta = null
        rareTemplates = null
        frequency = emptyMap()
        segCache.clear()
    }

    private fun sha256File(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun ensureAuxLoaded(context: Context) {
        runCatching { HandwritingEngine.initialize(context, com.kingzcheung.xime.settings.InputLanguage.CHINESE) }
        if (frequency.isEmpty()) {
            runCatching {
                val map = HashMap<String, Int>(16384)
                context.assets.open("handwriting/hanzi_frequency.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val tab = line.indexOf('\t')
                        if (tab <= 0) continue
                        line.substring(tab + 1).trim().toIntOrNull()?.let { map[line.substring(0, tab)] = it }
                    }
                }
                if (map.isNotEmpty()) frequency = map
            }
        }
        if (rareTemplates == null) {
            runCatching {
                val packCopies = HandwritingRarePack.copies(context)
                if (packCopies.isEmpty()) return@runCatching
                val personal = HandwritingEngine.personalModelFile(context).isFile
                val ochFile = File(ModelStorage.getModelDir(context, "ochwpro"), "ochwpro.onnx")
                val modelSha = if (personal || !ochFile.isFile) null else runCatching { sha256File(ochFile) }.getOrNull()
                val exact = packCopies.firstNotNullOfOrNull { read ->
                    runCatching {
                        HanziRareTemplates.decode(
                            String(read(HandwritingRarePack.META), Charsets.UTF_8),
                            read(HandwritingRarePack.BIN),
                            modelSha,
                        )
                    }.getOrNull()
                }
                rareTemplates = exact ?: if (modelSha != null && modelSha.equals(OCHWPRO_V1_3_SHA, ignoreCase = true)) {
                    // 只用已有的模板：每次加载都去补下，删掉了的也会被下回来（主进程启动、手写模型换新时会按规矩补）。
                    packCopies.firstNotNullOfOrNull { read ->
                        runCatching {
                            HanziRareTemplates.decode(
                                String(read(HandwritingRarePack.META), Charsets.UTF_8),
                                read(HandwritingRarePack.BIN),
                                null,
                            )
                        }.getOrNull()
                    }
                } else null
            }
        }
    }

    /**
     * 将 8,555 类主干词表外的生僻字/日文汉字等模板匹配结果（[HanziRareTemplates]）并入候选列表，
     * 常用字前 [HandwritingCandidatePolicy.RARE_AFTER] 位保持不让位，高置信度模板字正常浮出；
     * 具体类别开关（日文汉字、韩文汉字、粤语字）随后由调用方传入的 `filter`（`CharacterSwitchLists`）严格裁决。
     */
    internal fun mergeOovRareCandidates(
        ranked: List<HandwritingCandidate>,
        singleBase: List<HandwritingCandidate>,
        v13Raw: List<HandwritingRawCandidate>,
        rare: HanziRareTemplates?,
        freq: Map<String, Int>,
        topK: Int,
    ): List<HandwritingCandidate> {
        if (rare == null || v13Raw.isEmpty() || singleBase.isEmpty() || topK <= 0) {
            return ranked.take(topK)
        }
        val rawPairs = v13Raw.map { it.index to it.score }
        val rareMatches = rare.match(
            rawPairs,
            HandwritingCandidatePolicy.RARE_MAX * 2,
            HandwritingCandidatePolicy.RARE_MIN_SIMILARITY,
        )
        if (rareMatches.isEmpty()) return ranked.take(topK)
        val mass = max(1e-6f, min(1f, v13Raw.sumOf { it.score.toDouble() }.toFloat()))
        val mergedSingles = HandwritingCandidatePolicy.mergeRare(
            singleBase, rareMatches, freq, mass, guardLowConfidence = true,
        )
        val baseChars = singleBase.mapTo(HashSet()) { it.char }
        val existingChars = ranked.mapTo(HashSet()) { it.char }
        // 若统一排序首选是多字词（如两字词），单字生僻模板绝不允许顶掉多字首选，仅允许排在前 3 之后作备选。
        val multiCharWon = (ranked.firstOrNull()?.char?.length ?: 0) >= 2
        val promotedLead = if (multiCharWon) {
            emptyList()
        } else {
            mergedSingles.takeWhile { it.char !in baseChars }
                .filter { it.char !in existingChars }
        }
        val tailAdded = mergedSingles.drop(if (multiCharWon) 0 else promotedLead.size)
            .filter { it.char !in baseChars && it.char !in existingChars }
        if (promotedLead.isEmpty() && tailAdded.isEmpty()) return ranked.take(topK)
        val anchor = min(HandwritingCandidatePolicy.RARE_AFTER, ranked.size)
        val combinedChars = (promotedLead.map { it.char } +
            ranked.take(anchor).map { it.char } +
            tailAdded.map { it.char } +
            ranked.drop(anchor).map { it.char }).distinct().take(topK)
        val fallbackScore = ranked.lastOrNull()?.score ?: singleBase.lastOrNull()?.score ?: 1e-6f
        return combinedChars.mapIndexed { i, ch ->
            HandwritingCandidate(ch, ranked.getOrNull(i)?.score ?: fallbackScore)
        }
    }

    /** 单字双流识别（供 [HandwritingJoin] 停顿合字等单字场景复用），分数为校准后概率 `(0, 1]`。 */
    @Synchronized
    fun recognizeSingle(
        context: Context,
        strokes: List<List<Pair<Float, Float>>>,
        topK: Int = 8,
    ): List<HandwritingCandidate> {
        val clean = strokes.filter { it.isNotEmpty() }
        if (clean.isEmpty() || topK <= 0) return emptyList()
        if (!ensureLoaded(context)) return emptyList()
        ensureAuxLoaded(context)
        val e = env ?: return emptyList()
        val s2 = session2d ?: return emptyList()
        val m = meta ?: return emptyList()
        return try {
            val rare = rareTemplates
            val (lp, v13Raw) = runDualSingle(e, s2, clean, m, rare != null)
            val base = topSingleCandidates(lp, m.vocab, topK + HandwritingCandidatePolicy.RARE_MAX)
            mergeOovRareCandidates(base, base, v13Raw, rare, frequency, topK)
        } catch (t: Throwable) {
            Log.e(TAG, "CyInk-Zh recognizeSingle failed", t)
            FileLogger.e(TAG, "CyInk-Zh recognizeSingle failed", t)
            emptyList()
        }
    }

    /**
     * 中文手写统一入口（单字 / 两字并排・紧挤・上下・叠写 / 3~12+ 字连写）。
     * - 路线 A（1~2 字）：校准 1-vs-2 神经边界 + 词频联合排序，支持无边界模型时的几何+停顿兜底；
     * - 路线 B（3+ 字宽行或 ≥2 次明确停顿）：尺度不变几何+停顿主边界 + 局部双字窗口神经边界微调 + 12.7 万词频 Viterbi DP；
     * - 前缀指纹段缓存跨笔画复用，大幅降低边写边识别与多字追加尾延迟。
     *
     * [gaps] 为归一化笔间停顿（毫秒，长度可空）；[checkActive] 在重型切分推理前调用，用于响应协程取消。
     */
    @Synchronized
    fun recognizeUnified(
        context: Context,
        strokes: List<List<Pair<Float, Float>>>,
        topK: Int = 10,
        filter: (List<HandwritingCandidate>) -> List<HandwritingCandidate> = { it },
        checkActive: () -> Unit = {},
        gaps: List<Long> = emptyList(),
    ): List<OverlappedHandwritingRecognizer.Segment> {
        val clean = strokes.filter { it.isNotEmpty() }
        if (clean.isEmpty() || topK <= 0) return emptyList()
        if (!ensureLoaded(context)) return emptyList()
        ensureAuxLoaded(context)
        val e = env ?: return emptyList()
        val s2 = session2d ?: return emptyList()
        val m = meta ?: return emptyList()
        val rare = rareTemplates
        val freq = frequency
        val poolK = topK + HandwritingCandidatePolicy.RARE_MAX
        val startedNs = System.nanoTime()
        var boundMs = 0L
        var dualMs = 0L
        var dpMs = 0L
        var cacheHits = 0
        var onnxItems = 0

        fun singleWithOov(lp: FloatArray, v13Raw: List<HandwritingRawCandidate>, limit: Int): List<HandwritingCandidate> {
            val base = topSingleCandidates(lp, m.vocab, limit + HandwritingCandidatePolicy.RARE_MAX)
            return filter(mergeOovRareCandidates(base, base, v13Raw, rare, freq, limit + HandwritingCandidatePolicy.RARE_MAX)).take(limit)
        }

        fun runBatchCached(
            slices: List<List<List<Pair<Float, Float>>>>,
            needRare: Boolean,
        ): Pair<Array<FloatArray>, Array<List<HandwritingRawCandidate>>> {
            val resLp = arrayOfNulls<FloatArray>(slices.size)
            val resV13 = arrayOfNulls<List<HandwritingRawCandidate>>(slices.size)
            val missIdx = ArrayList<Int>()
            val missSlices = ArrayList<List<List<Pair<Float, Float>>>>()
            val missKeys = ArrayList<SegCacheKey>()
            val wantRare = needRare && rare != null
            for (idx in slices.indices) {
                val sl = slices[idx]
                val key = SegCacheKey(sliceFingerprint(sl), sl.size, wantRare)
                val hit = segCache[key] ?: if (!wantRare) segCache[SegCacheKey(key.hash, key.strokeCount, true)] else null
                if (hit != null) {
                    resLp[idx] = hit.lp
                    resV13[idx] = hit.v13Raw
                    cacheHits++
                } else {
                    missIdx.add(idx)
                    missSlices.add(sl)
                    missKeys.add(key)
                }
            }
            if (missSlices.isNotEmpty()) {
                val t0 = System.nanoTime()
                val (lps, v13s) = runDualBatch(e, s2, missSlices, m, wantRare, checkActive)
                dualMs += (System.nanoTime() - t0) / 1_000_000L
                onnxItems += missSlices.size
                for (mi in missIdx.indices) {
                    val orig = missIdx[mi]
                    val lp = lps[mi]
                    val v13 = v13s[mi]
                    resLp[orig] = lp
                    resV13[orig] = v13
                    segCache[missKeys[mi]] = SegCacheValue(lp, v13)
                    if (wantRare) {
                        segCache[SegCacheKey(missKeys[mi].hash, missKeys[mi].strokeCount, false)] =
                            SegCacheValue(lp, v13.take(V13_TOP_K))
                    }
                }
            }
            return Array(slices.size) { resLp[it] ?: FloatArray(m.numClasses) } to Array(slices.size) { resV13[it].orEmpty() }
        }

        return try {
            checkActive()
            val n = clean.size
            if (n < 2) {
                val (lps, v13s) = runBatchCached(listOf(clean), needRare = true)
                val cands = singleWithOov(lps[0], v13s[0], topK)
                logPerf("route=single n=$n segs=1 dualMs=$dualMs cacheHits=$cacheHits totalMs=${(System.nanoTime() - startedNs) / 1_000_000}")
                return if (cands.isEmpty()) emptyList()
                else listOf(OverlappedHandwritingRecognizer.Segment(0, n, cands))
            }

            val layout = computeStrokeLayout(clean)
            val pauseCuts = detectPauseCuts(n, gaps)
            val isWideMulti = layout.aspect >= MULTI_WIDE_ASPECT
            val isPausedMulti = pauseCuts.size >= 2
            var routeMultiDp = isWideMulti || isPausedMulti
            val sb = sessionBoundary

            // ---------- 路线 A：1-vs-2 精确校准解码（含紧挤两字与原位叠写两字） ----------
            if (!routeMultiDp) {
                val (wholeLps, wholeV13s) = runBatchCached(listOf(clean), needRare = true)
                val wholeLp = wholeLps[0]
                val wholeV13Raw = wholeV13s[0]
                var s1Best = Float.NEGATIVE_INFINITY
                for (v in wholeLp) if (v > s1Best) s1Best = v

                val nSplits = n - 1
                val sLogits = FloatArray(nSplits)
                val mLogits = FloatArray(nSplits)
                val probs = FloatArray(nSplits)

                if (sb != null) {
                    checkActive()
                    val tb = System.nanoTime()
                    val bOut = runBoundary(e, sb, clean)
                    boundMs += (System.nanoTime() - tb) / 1_000_000L
                    for (i in 0 until nSplits) {
                        sLogits[i] = bOut[i][0]
                        mLogits[i] = bOut[i][1]
                        probs[i] = sigmoid(sLogits[i])
                    }
                } else {
                    // 无边界模型时的优雅降级：用空间空隙 + 停顿估计 1-vs-2 切分概率，绝不退化为硬单字
                    for (j in 1 until n) {
                        val gapR = (layout.suffixMinX[j] - layout.prefixMaxX[j]) / layout.charH
                        val paused = j in pauseCuts
                        var p = 0.02f
                        if (gapR >= 0.01f) p = max(p, min(0.95f, 0.35f + 2.4f * gapR))
                        if (paused) p = max(p, 0.85f)
                        probs[j - 1] = p
                        sLogits[j - 1] = ln(max(p, 1e-4f) / max(1f - p, 1e-4f))
                        mLogits[j - 1] = if (layout.aspect >= 1.25f || paused) 2.0f else -2.0f
                    }
                }

                // 叠写两字停顿信号增强
                for (j in pauseCuts) {
                    val idx = j - 1
                    if (probs[idx] < 0.72f) {
                        probs[idx] = 0.72f
                        sLogits[idx] = max(sLogits[idx], 0.95f)
                        mLogits[idx] = max(mLogits[idx], 1.0f)
                    }
                }

                var maxProb = 0f
                for (p in probs) if (p > maxProb) maxProb = p
                if (maxProb < m.skipTau && s1Best > -1.2f && pauseCuts.isEmpty()) {
                    val cands = singleWithOov(wholeLp, wholeV13Raw, topK)
                    logPerf("route=A_fast1 n=$n segs=1 boundMs=$boundMs dualMs=$dualMs cacheHits=$cacheHits totalMs=${(System.nanoTime() - startedNs) / 1_000_000}")
                    return if (cands.isEmpty()) emptyList()
                    else listOf(OverlappedHandwritingRecognizer.Segment(0, n, cands))
                }

                // 若神经边界检出 ≥2 个高置信切分且整段不像单字（紧挤 3 字），升格走路线 B 多字 DP
                var strongNeuralCount = 0
                for (i in 0 until nSplits) {
                    if (probs[i] >= MULTI_STRONG_PROB && mLogits[i] > 0.5f) strongNeuralCount++
                }
                if (strongNeuralCount >= 2 && s1Best < -1.8f && n >= 6) {
                    routeMultiDp = true
                } else {
                    val order = (0 until nSplits).sortedByDescending { sLogits[it] }
                    val picked = ArrayList<SplitPick>(m.topMSplits)
                    for (idx in order) {
                        if (picked.size >= m.topMSplits) break
                        if (picked.isEmpty() || probs[idx] >= 0.03f) {
                            picked.add(SplitPick(idx + 1, sLogits[idx], mLogits[idx], probs[idx]))
                        }
                    }
                    if (picked.isEmpty()) {
                        val cands = singleWithOov(wholeLp, wholeV13Raw, topK)
                        return if (cands.isEmpty()) emptyList()
                        else listOf(OverlappedHandwritingRecognizer.Segment(0, n, cands))
                    }

                    checkActive()
                    val crops = ArrayList<List<List<Pair<Float, Float>>>>(picked.size * 2)
                    for (sp in picked) {
                        crops.add(clean.subList(0, sp.j))
                        crops.add(clean.subList(sp.j, n))
                    }
                    val (cropLps, _) = runBatchCached(crops, needRare = false)
                    val tRank = System.nanoTime()
                    val splitPairs = ArrayList<Triple<SplitPick, FloatArray, FloatArray>>(picked.size)
                    for (i in picked.indices) {
                        splitPairs.add(Triple(picked[i], cropLps[2 * i], cropLps[2 * i + 1]))
                    }
                    val ranked = rankUnifiedCandidates(
                        wholeLp = wholeLp,
                        splitLps = splitPairs,
                        aspect = layout.aspect,
                        meta = m,
                        topK = poolK,
                    )
                    val singleBase = topSingleCandidates(wholeLp, m.vocab, poolK)
                    val withOov = mergeOovRareCandidates(ranked, singleBase, wholeV13Raw, rare, freq, poolK)
                    val filtered = filter(withOov).take(topK)
                    dpMs += (System.nanoTime() - tRank) / 1_000_000L
                    logPerf("route=A_1v2 n=$n segs=1 hasBound=${sb != null} boundMs=$boundMs dualMs=$dualMs dpMs=$dpMs onnx=$onnxItems cacheHits=$cacheHits totalMs=${(System.nanoTime() - startedNs) / 1_000_000}")
                    return if (filtered.isEmpty()) emptyList()
                    else listOf(OverlappedHandwritingRecognizer.Segment(0, n, filtered))
                }
            }

            // ---------- 路线 B：3~12+ 字多字连写（几何+停顿主边界 + 局部双字窗口神经微调 + 12.7 万词频 Viterbi DP） ----------
            checkActive()
            val (geoProbs, tightCands) = estimateMultiGeoBoundaries(layout, pauseCuts)
            val effProbs = geoProbs.copyOf()
            if (sb != null && tightCands.isNotEmpty()) {
                val tb = System.nanoTime()
                val localIn = extractLocalBoundaries(clean, tightCands, layout)
                if (localIn.count > 0) {
                    val bOut = runBoundaryTensor(e, sb, localIn)
                    for (ti in tightCands.indices) {
                        val j = tightCands[ti]
                        val nbP = sigmoid(bOut[ti][0])
                        // 局部窗口神经概率柔化封顶 0.72，只在紧挤处提议切点而不硬剪完整汉字
                        effProbs[j - 1] = max(effProbs[j - 1], min(0.72f, 0.45f * effProbs[j - 1] + 0.55f * nbP))
                    }
                }
                boundMs += (System.nanoTime() - tb) / 1_000_000L
            }

            val (cutsNodes, edges) = buildMultiCharLattice(n, layout, geoProbs, effProbs, isWideMulti)
            val slices = edges.map { (a, b) -> clean.subList(a, b) }
            val (edgeLps, _) = runBatchCached(slices, needRare = false)

            val tDp = System.nanoTime()
            val edgeLpMap = HashMap<Long, FloatArray>(edges.size * 2)
            for (ei in edges.indices) {
                val (a, b) = edges[ei]
                edgeLpMap[edgeKey(a, b)] = edgeLps[ei]
            }
            val decoded = decodeMultiCharViterbi(
                n = n,
                layout = layout,
                cutsNodes = cutsNodes,
                edges = edges,
                effProbs = effProbs,
                isWideMulti = isWideMulti,
                edgeLpMap = edgeLpMap,
                meta = m,
            )
            dpMs += (System.nanoTime() - tDp) / 1_000_000L

            if (decoded.isEmpty()) {
                val (lps, v13s) = runBatchCached(listOf(clean), needRare = true)
                val cands = singleWithOov(lps[0], v13s[0], topK)
                return if (cands.isEmpty()) emptyList()
                else listOf(OverlappedHandwritingRecognizer.Segment(0, n, cands))
            }

            val out = ArrayList<OverlappedHandwritingRecognizer.Segment>(decoded.size)
            val segPoolK = 8 + HandwritingCandidatePolicy.RARE_MAX
            for (di in decoded.indices) {
                val (a, b, winCid) = decoded[di]
                val lp = edgeLpMap[edgeKey(a, b)] ?: continue
                var cands = topSingleCandidates(lp, m.vocab, segPoolK)
                val winCh = m.vocab[winCid]
                if (cands.isNotEmpty() && cands[0].char != winCh) {
                    val winP = max(1e-6f, min(1f, exp(lp[winCid])))
                    cands = listOf(HandwritingCandidate(winCh, winP)) + cands.filter { it.char != winCh }
                }
                // 仅在低置信最终段上按需补充生僻字（避免高置信常用字白扫 4.8 万模板）
                val topP = cands.firstOrNull()?.score ?: 0f
                val enriched = if (rare != null && topP < 0.45f) {
                    val (_, v13s) = runBatchCached(listOf(clean.subList(a, b)), needRare = true)
                    mergeOovRareCandidates(cands, cands, v13s[0], rare, freq, segPoolK)
                } else {
                    cands
                }
                val filtered = filter(enriched).take(8)
                if (filtered.isEmpty()) continue
                out.add(
                    OverlappedHandwritingRecognizer.Segment(
                        startStroke = a,
                        strokeCount = b - a,
                        candidates = filtered,
                    ),
                )
            }
            logPerf("route=B_multi n=$n segs=${out.size} hasBound=${sb != null} boundMs=$boundMs dualMs=$dualMs dpMs=$dpMs onnx=$onnxItems cacheHits=$cacheHits totalMs=${(System.nanoTime() - startedNs) / 1_000_000}")
            out
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.e(TAG, "CyInk-Zh recognizeUnified failed", t)
            FileLogger.e(TAG, "CyInk-Zh recognizeUnified failed", t)
            emptyList()
        }
    }

    private fun logPerf(msg: String) {
        runCatching { Log.i("HandwritingPerf", msg) }
        runCatching { FileLogger.i("HandwritingPerf") { msg } }
    }

    private fun edgeKey(a: Int, b: Int): Long = (a.toLong() shl 20) or b.toLong()

    private fun sliceFingerprint(strokes: List<List<Pair<Float, Float>>>): Long {
        var h = strokes.size.toLong()
        for (st in strokes) {
            if (st.isEmpty()) continue
            val p0 = st[0]
            val pm = st[st.size / 2]
            val p1 = st[st.size - 1]
            h = h * 1315423911L + st.size.toLong() * 31L +
                (p0.first * 4f).toLong() * 17L + (p0.second * 4f).toLong() * 7L +
                (pm.first * 4f).toLong() * 11L + (pm.second * 4f).toLong() * 5L +
                (p1.first * 4f).toLong() * 3L + (p1.second * 4f).toLong()
        }
        return h
    }

    internal fun computeStrokeLayout(strokes: List<List<Pair<Float, Float>>>): StrokeLayout {
        val n = strokes.size
        val minX = FloatArray(n) { s -> strokes[s].minOfOrNull { it.first } ?: 0f }
        val maxX = FloatArray(n) { s -> strokes[s].maxOfOrNull { it.first } ?: 0f }
        val minY = FloatArray(n) { s -> strokes[s].minOfOrNull { it.second } ?: 0f }
        val maxY = FloatArray(n) { s -> strokes[s].maxOfOrNull { it.second } ?: 0f }
        val rawH = max((maxY.maxOrNull() ?: 0f) - (minY.minOrNull() ?: 0f), 1f)
        val charH = if (n >= 2) {
            val order = (0 until n).sortedBy { minX[it] }
            val clusters = ArrayList<Float>()
            var curR = maxX[order[0]]
            var curY0 = minY[order[0]]
            var curY1 = maxY[order[0]]
            for (k in 1 until n) {
                val idx = order[k]
                if (minX[idx] > curR + 0.08f * rawH) {
                    val ch = curY1 - curY0
                    if (ch > 0.25f * rawH) clusters.add(ch)
                    curR = maxX[idx]
                    curY0 = minY[idx]
                    curY1 = maxY[idx]
                } else {
                    curR = max(curR, maxX[idx])
                    curY0 = min(curY0, minY[idx])
                    curY1 = max(curY1, maxY[idx])
                }
            }
            val lastCh = curY1 - curY0
            if (lastCh > 0.25f * rawH) clusters.add(lastCh)
            if (clusters.size >= 2) {
                clusters.sort()
                max(clusters[clusters.size / 2], 0.55f * rawH)
            } else rawH
        } else rawH

        val prefixMaxX = FloatArray(n + 1)
        prefixMaxX[0] = Float.NEGATIVE_INFINITY
        for (s in 0 until n) prefixMaxX[s + 1] = max(prefixMaxX[s], maxX[s])
        val suffixMinX = FloatArray(n + 1)
        suffixMinX[n] = Float.POSITIVE_INFINITY
        for (s in n - 1 downTo 0) suffixMinX[s] = min(suffixMinX[s + 1], minX[s])
        val totalW = (maxX.maxOrNull() ?: 0f) - (minX.minOrNull() ?: 0f)
        return StrokeLayout(charH, minX, maxX, minY, maxY, prefixMaxX, suffixMinX, totalW / charH)
    }

    private fun detectPauseCuts(n: Int, gaps: List<Long>): Set<Int> {
        if (gaps.size <= 1) return emptySet()
        val inner = gaps.drop(1)
        val pauseThr = if (inner.size < 3) {
            OverlappedHandwritingRecognizer.GAP_SPLIT_MS
        } else {
            val median = inner.sorted()[inner.size / 2]
            max(median * 2L, 320L)
        }
        val out = HashSet<Int>()
        for (j in 1 until min(n, gaps.size)) {
            if (gaps[j] >= pauseThr) out.add(j)
        }
        return out
    }

    internal fun estimateMultiGeoBoundaries(
        layout: StrokeLayout,
        pauseCuts: Set<Int>,
    ): Pair<FloatArray, List<Int>> {
        val n = layout.minX.size
        val geoProbs = FloatArray(n - 1) { 0.02f }
        val tight = ArrayList<Int>()
        for (j in 1 until n) {
            val globGap = (layout.suffixMinX[j] - layout.prefixMaxX[j]) / layout.charH
            val lFrom = max(0, j - 5)
            val rTo = min(n, j + 5)
            var locLMin = Float.POSITIVE_INFINITY
            var locLMax = Float.NEGATIVE_INFINITY
            for (s in lFrom until j) {
                if (layout.minX[s] < locLMin) locLMin = layout.minX[s]
                if (layout.maxX[s] > locLMax) locLMax = layout.maxX[s]
            }
            var locRMin = Float.POSITIVE_INFINITY
            var locRMax = Float.NEGATIVE_INFINITY
            for (s in j until rTo) {
                if (layout.minX[s] < locRMin) locRMin = layout.minX[s]
                if (layout.maxX[s] > locRMax) locRMax = layout.maxX[s]
            }
            val locGap = (locRMin - locLMax) / layout.charH
            val lCx = 0.5f * (locLMin + locLMax)
            val rCx = 0.5f * (locRMin + locRMax)
            val adv = (rCx - lCx) / layout.charH
            var p = 0.02f
            if (globGap >= 0f) {
                p = max(p, min(0.96f, 0.25f + 2.7f * globGap))
            } else if (globGap >= -0.06f && locGap >= -0.02f && adv >= 0.55f) {
                p = max(p, 0.22f + 1.8f * (globGap + 0.06f))
                tight.add(j)
            }
            if (j in pauseCuts) p = max(p, 0.88f)
            geoProbs[j - 1] = p
        }
        return geoProbs to tight
    }

    internal fun extractLocalBoundaries(
        strokes: List<List<Pair<Float, Float>>>,
        splitIndices: List<Int>,
        layout: StrokeLayout,
        winMaxStrokes: Int = 10,
    ): BoundaryInput {
        val n = strokes.size
        val count = splitIndices.size
        if (count == 0 || n < 2) return BoundaryInput(FloatArray(0), FloatArray(0), 0)
        val bPlane = B_IMG_SIZE * B_IMG_SIZE
        val imgs = FloatArray(count * 2 * bPlane)
        val geos = FloatArray(count * GEO_DIM)
        for (idx in splitIndices.indices) {
            val j = splitIndices[idx]
            var lStart = j - 1
            var lMin = layout.minX[lStart]
            var lMax = layout.maxX[lStart]
            for (s in j - 2 downTo max(0, j - winMaxStrokes)) {
                if (lMin - layout.maxX[s] >= 0.22f * layout.charH) break
                val nm = min(lMin, layout.minX[s])
                val nx = max(lMax, layout.maxX[s])
                if ((nx - nm) > 1.45f * layout.charH && (j - s) > 2) break
                lStart = s
                lMin = nm
                lMax = nx
            }
            var rEnd = j + 1
            var rMin = layout.minX[j]
            var rMax = layout.maxX[j]
            for (s in j + 1 until min(n, j + winMaxStrokes)) {
                if (layout.minX[s] - rMax >= 0.22f * layout.charH) break
                val nm = min(rMin, layout.minX[s])
                val nx = max(rMax, layout.maxX[s])
                if ((nx - nm) > 1.45f * layout.charH && (s + 1 - j) > 2) break
                rEnd = s + 1
                rMin = nm
                rMax = nx
            }
            val sub = strokes.subList(lStart, rEnd)
            val localSplit = j - lStart
            fillSingleBoundaryFeature(sub, localSplit, imgs, idx * 2 * bPlane, geos, idx * GEO_DIM)
        }
        return BoundaryInput(imgs, geos, count)
    }

    private fun hasWideInternalGap(layout: StrokeLayout, a: Int, b: Int, cutoffPx: Float): Boolean {
        if (b - a < 2) return false
        val len = b - a
        val sufMin = FloatArray(len)
        sufMin[len - 1] = layout.minX[b - 1]
        for (k in len - 2 downTo 0) sufMin[k] = min(layout.minX[a + k], sufMin[k + 1])
        var runMax = layout.maxX[a]
        for (s in a + 1 until b) {
            if (sufMin[s - a] - runMax >= cutoffPx) return true
            if (layout.maxX[s] > runMax) runMax = layout.maxX[s]
        }
        return false
    }

    internal fun buildMultiCharLattice(
        n: Int,
        layout: StrokeLayout,
        geoProbs: FloatArray,
        effProbs: FloatArray,
        isWideMulti: Boolean,
    ): Pair<IntArray, List<Pair<Int, Int>>> {
        val rawInterior = ArrayList<Int>()
        for (j in 1 until n) {
            if (effProbs[j - 1] >= 0.22f) rawInterior.add(j)
        }
        val interior = if (rawInterior.size > MULTI_MAX_INTERIOR_CUTS) {
            rawInterior.sortedByDescending { effProbs[it - 1] }.take(MULTI_MAX_INTERIOR_CUTS).sorted()
        } else {
            rawInterior
        }
        val cutsNodes = IntArray(interior.size + 2)
        cutsNodes[0] = 0
        for (i in interior.indices) cutsNodes[i + 1] = interior[i]
        cutsNodes[cutsNodes.size - 1] = n

        val edges = ArrayList<Pair<Int, Int>>()
        for (ai in 0 until cutsNodes.size - 1) {
            val a = cutsNodes[ai]
            for (bi in ai + 1 until cutsNodes.size) {
                val b = cutsNodes[bi]
                if (b - a > MULTI_MAX_EDGE_STROKES) break
                if (bi > ai + 1) {
                    var maxGeo = 0f
                    for (mi in ai + 1 until bi) {
                        val gp = geoProbs[cutsNodes[mi] - 1]
                        if (gp > maxGeo) maxGeo = gp
                    }
                    if (maxGeo >= 0.85f) break
                }
                if (isWideMulti && b - a > 1) {
                    var l = Float.POSITIVE_INFINITY
                    var r = Float.NEGATIVE_INFINITY
                    for (s in a until b) {
                        if (layout.minX[s] < l) l = layout.minX[s]
                        if (layout.maxX[s] > r) r = layout.maxX[s]
                    }
                    if ((r - l) / layout.charH > 1.70f) break
                    if (hasWideInternalGap(layout, a, b, 0.28f * layout.charH)) break
                }
                edges.add(a to b)
            }
        }
        if (edges.isEmpty()) {
            for (i in 0 until cutsNodes.size - 1) {
                edges.add(cutsNodes[i] to cutsNodes[i + 1])
            }
        }
        return cutsNodes to edges
    }

    internal data class DecodedSeg(val start: Int, val end: Int, val classId: Int)
    private data class ViterbiState(val score: Float, val prevNodeIdx: Int, val prevCid: Int)

    internal fun decodeMultiCharViterbi(
        n: Int,
        layout: StrokeLayout,
        cutsNodes: IntArray,
        edges: List<Pair<Int, Int>>,
        effProbs: FloatArray,
        isWideMulti: Boolean,
        edgeLpMap: Map<Long, FloatArray>,
        meta: Meta,
    ): List<DecodedSeg> {
        val numNodes = cutsNodes.size
        val nodeToIdx = HashMap<Int, Int>(numNodes * 2)
        for (i in cutsNodes.indices) nodeToIdx[cutsNodes[i]] = i

        val outEdges = Array(numNodes) { ArrayList<Int>() }
        val edgeTop = HashMap<Long, List<Pair<Int, Float>>>(edges.size * 2)
        for ((a, b) in edges) {
            val ai = nodeToIdx[a] ?: continue
            val bi = nodeToIdx[b] ?: continue
            outEdges[ai].add(bi)
            val key = edgeKey(a, b)
            val lp = edgeLpMap[key] ?: continue
            val topIds = topIndices(lp, MULTI_K_BEAM)
            edgeTop[key] = topIds.map { it to lp[it] }
        }

        val dp = Array(numNodes) { HashMap<Int, ViterbiState>() }
        dp[0][-1] = ViterbiState(0f, -1, -1)

        fun cutLogOdds(j: Int): Float {
            val p = max(1e-3f, min(1f - 1e-3f, effProbs[j - 1]))
            return ln(p / (1f - p))
        }

        for (ai in 0 until numNodes - 1) {
            if (dp[ai].isEmpty()) continue
            val a = cutsNodes[ai]
            val statesA = dp[ai].entries.sortedByDescending { it.value.score }.take(MULTI_STATE_BEAM)
            for (bi in outEdges[ai]) {
                val b = cutsNodes[bi]
                val topCands = edgeTop[edgeKey(a, b)] ?: continue
                var skipPen = 0f
                for (mi in ai + 1 until bi) {
                    val pSkip = effProbs[cutsNodes[mi] - 1]
                    if (pSkip > 0.25f) {
                        skipPen += MULTI_SKIP_PEN_W * (-ln(max(1f - pSkip, 1e-3f)))
                    }
                }
                val bBonus = if (b < n) MULTI_CUT_W * cutLogOdds(b) else 0f
                var geoPen = 0f
                if (isWideMulti) {
                    var l = Float.POSITIVE_INFINITY
                    var r = Float.NEGATIVE_INFINITY
                    for (s in a until b) {
                        if (layout.minX[s] < l) l = layout.minX[s]
                        if (layout.maxX[s] > r) r = layout.maxX[s]
                    }
                    val segW = (r - l) / layout.charH
                    if (segW > 1.32f) geoPen += 1.4f * (segW - 1.32f)
                    else if (segW < 0.22f && (b - a) == 1) geoPen += 0.6f
                }
                for ((cid, clp) in topCands) {
                    var bestSc = Float.NEGATIVE_INFINITY
                    var bestPrevC = -1
                    for ((prevC, st) in statesA) {
                        val lmB = if (prevC >= 0) MULTI_BIGRAM_W * lookupWord2Bonus(meta, prevC, cid) else 0f
                        val sc = st.score + clp + bBonus - skipPen - geoPen - MULTI_SEG_BASE_PEN + lmB
                        if (sc > bestSc) {
                            bestSc = sc
                            bestPrevC = prevC
                        }
                    }
                    val cur = dp[bi][cid]
                    if (cur == null || bestSc > cur.score) {
                        dp[bi][cid] = ViterbiState(bestSc, ai, bestPrevC)
                    }
                }
            }
        }

        val endStates = dp[numNodes - 1]
        if (endStates.isEmpty()) return emptyList()
        var bestEndCid = -1
        var bestEndScore = Float.NEGATIVE_INFINITY
        for ((cid, st) in endStates) {
            if (st.score > bestEndScore) {
                bestEndScore = st.score
                bestEndCid = cid
            }
        }
        val out = ArrayList<DecodedSeg>()
        var curNi = numNodes - 1
        var curCid = bestEndCid
        while (curNi > 0) {
            val st = dp[curNi][curCid] ?: break
            out.add(DecodedSeg(cutsNodes[st.prevNodeIdx], cutsNodes[curNi], curCid))
            curNi = st.prevNodeIdx
            curCid = st.prevCid
        }
        out.reverse()
        return out
    }

    private fun runDualSingle(
        e: OrtEnvironment,
        s2: OrtSession,
        strokes: List<List<Pair<Float, Float>>>,
        meta: Meta,
        needRareQuery: Boolean = false,
    ): Pair<FloatArray, List<HandwritingRawCandidate>> {
        val queryN = if (needRareQuery) HanziRareTemplates.QUERY_TOP else V13_TOP_K
        val futureV13 = if (HandwritingEngine.isInitialized() && (meta.wBase > 0f || needRareQuery)) {
            parallelV13Executor.submit<List<HandwritingRawCandidate>> {
                runCatching { HandwritingEngine.predictRaw(strokes, queryN) }.getOrDefault(emptyList())
            }
        } else {
            null
        }
        val logits2d = try {
            run2dBatch(e, s2, listOf(strokes))[0]
        } catch (t: Throwable) {
            futureV13?.cancel(false)
            runCatching { futureV13?.get() }
            throw t
        }
        val v13Raw = futureV13?.let { runCatching { it.get() }.getOrDefault(emptyList()) }.orEmpty()
        return fuseDualLogProbs(logits2d, v13Raw.take(V13_TOP_K), meta) to v13Raw
    }

    private fun runDualBatch(
        e: OrtEnvironment,
        s2: OrtSession,
        strokeList: List<List<List<Pair<Float, Float>>>>,
        meta: Meta,
        needRareQuery: Boolean = false,
        checkActive: () -> Unit,
    ): Pair<Array<FloatArray>, Array<List<HandwritingRawCandidate>>> {
        if (strokeList.isEmpty()) return emptyArray<FloatArray>() to emptyArray()
        val queryN = if (needRareQuery) HanziRareTemplates.QUERY_TOP else V13_TOP_K
        val useV13 = HandwritingEngine.isInitialized() && (meta.wBase > 0f || needRareQuery)
        val futureV13 = if (useV13) {
            parallelV13Executor.submit<Array<List<HandwritingRawCandidate>>> {
                Array(strokeList.size) { i ->
                    runCatching { HandwritingEngine.predictRaw(strokeList[i], queryN) }.getOrDefault(emptyList())
                }
            }
        } else {
            null
        }
        val logits2d = try {
            checkActive()
            run2dBatch(e, s2, strokeList)
        } catch (t: Throwable) {
            futureV13?.cancel(false)
            runCatching { futureV13?.get() }
            throw t
        }
        val v13All = futureV13?.let { runCatching { it.get() }.getOrNull() }
            ?: Array(strokeList.size) { emptyList() }
        val fused = Array(strokeList.size) { i ->
            fuseDualLogProbs(logits2d[i], v13All.getOrNull(i).orEmpty().take(V13_TOP_K), meta)
        }
        return fused to v13All
    }

    private fun run2dBatch(
        e: OrtEnvironment,
        s2: OrtSession,
        strokeList: List<List<List<Pair<Float, Float>>>>,
    ): Array<FloatArray> {
        val batch = strokeList.size
        val singleLen = IMG_CHANNELS * IMG_SIZE * IMG_SIZE
        val buf = FloatArray(batch * singleLen)
        for (b in 0 until batch) {
            val img = render5ch(strokeList[b], blurPasses = 1)
            System.arraycopy(img, 0, buf, b * singleLen, singleLen)
        }
        return OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(buf),
            longArrayOf(batch.toLong(), IMG_CHANNELS.toLong(), IMG_SIZE.toLong(), IMG_SIZE.toLong()),
        ).use { tImg ->
            s2.run(mapOf("img" to tImg)).use { out ->
                @Suppress("UNCHECKED_CAST")
                out[0].value as Array<FloatArray>
            }
        }
    }

    private fun runBoundary(
        e: OrtEnvironment,
        sb: OrtSession,
        strokes: List<List<Pair<Float, Float>>>,
    ): Array<FloatArray> = runBoundaryTensor(e, sb, extractAllBoundaries(strokes))

    private fun runBoundaryTensor(
        e: OrtEnvironment,
        sb: OrtSession,
        input: BoundaryInput,
    ): Array<FloatArray> {
        if (input.count <= 0) return emptyArray()
        return OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(input.imgs),
            longArrayOf(input.count.toLong(), 2L, B_IMG_SIZE.toLong(), B_IMG_SIZE.toLong()),
        ).use { tImg ->
            OnnxTensor.createTensor(
                e,
                FloatBuffer.wrap(input.geos),
                longArrayOf(input.count.toLong(), GEO_DIM.toLong()),
            ).use { tGeo ->
                sb.run(mapOf("img" to tImg, "geo" to tGeo)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    out[0].value as Array<FloatArray>
                }
            }
        }
    }

    internal fun parseMeta(bytes: ByteArray): Meta? {
        if (bytes.size < 56) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC) return null
        val version = buf.short.toInt() and 0xFFFF
        if (version != META_VERSION) return null
        buf.short // reserved flags
        val numClasses = buf.int
        val ochCount = buf.int
        val topMSplits = buf.int
        val skipTau = buf.float
        if (numClasses <= 0 || ochCount < 0 || ochCount > numClasses || topMSplits <= 0) return null
        val wBase = buf.float
        val wUncert = buf.float
        val bcLo = buf.float
        val bcHi = buf.float
        val v13Temp = buf.float
        val priorWeight = buf.float
        if (buf.remaining() < 4) return null
        val rwLen = buf.int
        if (rwLen < 8 || buf.remaining() < rwLen * 4 + numClasses * 4 + 4) return null
        val rankerWeights = FloatArray(rwLen) { buf.float }
        val priors = FloatArray(numClasses) { buf.float }
        val vocabLen = buf.int
        if (vocabLen <= 0 || buf.remaining() < vocabLen + 4) return null
        val vocabBytes = ByteArray(vocabLen)
        buf.get(vocabBytes)
        val vocab = String(vocabBytes, Charsets.UTF_8).split('\n').toTypedArray()
        if (vocab.size != numClasses) return null
        val w2Count = buf.int
        if (w2Count < 0 || buf.remaining() < w2Count * 5) return null
        val w2Keys = IntArray(w2Count) { buf.int }
        val w2Vals = ByteArray(w2Count)
        buf.get(w2Vals)
        return Meta(
            numClasses = numClasses,
            ochCount = ochCount,
            topMSplits = topMSplits,
            skipTau = skipTau,
            wBase = wBase,
            wUncert = wUncert,
            bcLo = bcLo,
            bcHi = bcHi,
            v13Temp = v13Temp,
            priorWeight = priorWeight,
            rankerWeights = rankerWeights,
            priors = priors,
            vocab = vocab,
            w2Keys = w2Keys,
            w2Vals = w2Vals,
        )
    }

    /** 在排序紧凑两字词表里 O(log N) 查找 `c0+c1` 的归一化词频加分（`0.55..1.0`，未命中返回 `0`）。 */
    internal fun lookupWord2Bonus(meta: Meta, c0: Int, c1: Int): Float {
        if (c0 < 0 || c1 < 0 || c0 > 0x7FFF || c1 > 0xFFFF || meta.w2Keys.isEmpty()) return 0f
        val key = (c0 shl 16) or c1
        val pos = meta.w2Keys.binarySearch(key)
        if (pos < 0) return 0f
        val q = meta.w2Vals[pos].toInt() and 0xFF
        return if (q <= 0) 0f else 0.55f + 0.45f * ((q - 1) / 254f)
    }

    /**
     * 与 `zh_features.render_single_5ch` 逐项一致的 64×64×5 严格无向特征渲染：
     * - 对笔画顺序置换 100% 不变；
     * - 对任意单笔/全部笔画点序反转 100% 不变（规范化方向角到 `[0, π)` 且中点对称采样）。
     */
    internal fun render5ch(
        strokes: List<List<Pair<Float, Float>>>,
        blurPasses: Int = 1,
    ): FloatArray {
        val plane = IMG_SIZE * IMG_SIZE
        val out = FloatArray(IMG_CHANNELS * plane)
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var hasPoint = false
        for (st in strokes) {
            for ((x, y) in st) {
                hasPoint = true
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (!hasPoint) return out

        val side = max(max(maxX - minX, maxY - minY), 1e-3f)
        val scale = (IMG_SIZE - 1f) / (side * 1.20f)
        val ox = (IMG_SIZE - 1f) * 0.5f - 0.5f * (minX + maxX) * scale
        val oy = (IMG_SIZE - 1f) * 0.5f - 0.5f * (minY + maxY) * scale
        val maxC = IMG_SIZE - 1.001f

        val mass = FloatArray(IMG_CHANNELS * plane)

        for (st in strokes) {
            val n = st.size
            if (n == 0) continue
            if (n == 1) {
                splatDot5ch(mass, plane, st[0].first * scale + ox, st[0].second * scale + oy, maxC)
                continue
            }
            val xs = FloatArray(n) { st[it].first * scale + ox }
            val ys = FloatArray(n) { st[it].second * scale + oy }
            var totalLen = 0f
            for (i in 0 until n - 1) {
                totalLen += hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i])
            }
            if (totalLen < 0.70f) {
                var sx = 0f
                var sy = 0f
                for (i in 0 until n) {
                    sx += xs[i]
                    sy += ys[i]
                }
                splatDot5ch(mass, plane, sx / n, sy / n, maxC)
                continue
            }
            for (i in 0 until n - 1) {
                val x0 = xs[i]
                val y0 = ys[i]
                val dx = xs[i + 1] - x0
                val dy = ys[i + 1] - y0
                val sl = hypot(dx, dy)
                if (sl <= 1e-5f) continue
                val flip = (dx < 0f) || (dx == 0f && dy < 0f)
                val cdx = if (flip) -dx else dx
                val cdy = if (flip) -dy else dy
                var ang = atan2(cdy.toDouble(), cdx.toDouble())
                if (ang < 0.0) ang += PI
                if (ang >= PI) ang -= PI
                val ob = (ang / PI) * 4.0
                val fl = floor(ob)
                val o0 = fl.toInt() and 3
                val o1 = (o0 + 1) and 3
                val ow1 = (ob - fl).toFloat()
                val ow0 = 1f - ow1

                val steps = max(1, ceil(sl * 2f).toInt())
                val wStep = sl / steps.toFloat()
                val baseO0 = (1 + o0) * plane
                val baseO1 = (1 + o1) * plane

                for (s in 0 until steps) {
                    val t = (s + 0.5f) / steps.toFloat()
                    val px = x0 + dx * t
                    val py = y0 + dy * t
                    if (px < 0f || px > maxC || py < 0f || py > maxC) continue
                    val ix = px.toInt()
                    val iy = py.toInt()
                    val fx = px - ix
                    val fy = py - iy
                    val idx00 = iy * IMG_SIZE + ix
                    val w00 = wStep * (1f - fx) * (1f - fy)
                    val w01 = wStep * fx * (1f - fy)
                    val w10 = wStep * (1f - fx) * fy
                    val w11 = wStep * fx * fy

                    accum4(mass, idx00, IMG_SIZE, w00, w01, w10, w11)
                    accum4(mass, baseO0 + idx00, IMG_SIZE, w00 * ow0, w01 * ow0, w10 * ow0, w11 * ow0)
                    accum4(mass, baseO1 + idx00, IMG_SIZE, w00 * ow1, w01 * ow1, w10 * ow1, w11 * ow1)
                }
            }
        }

        var cur = mass
        if (blurPasses > 0) {
            val tmp = FloatArray(IMG_CHANNELS * plane)
            val dst = FloatArray(IMG_CHANNELS * plane)
            repeat(blurPasses) {
                blur3x3Sep(cur, tmp, dst, IMG_CHANNELS, IMG_SIZE)
                cur = dst.copyOf()
            }
        }

        for (p in 0 until plane) {
            out[p] = 1f - exp(-cur[p] * 2.4f)
            for (c in 1 until IMG_CHANNELS) {
                out[c * plane + p] = 1f - exp(-cur[c * plane + p] * 3.2f)
            }
        }
        return out
    }

    private fun fillSingleBoundaryFeature(
        strokes: List<List<Pair<Float, Float>>>,
        j: Int,
        imgs: FloatArray,
        imgBase: Int,
        geos: FloatArray,
        gBase: Int,
    ) {
        val n = strokes.size
        val bPlane = B_IMG_SIZE * B_IMG_SIZE
        val (wx0, wy0, wx1, wy1) = bboxXy(strokes)
        val bw = max(wx1 - wx0, 1e-3f)
        val bh = max(wy1 - wy0, 1e-3f)
        val side = max(max(bw, bh), 1e-3f)
        val scale = (B_IMG_SIZE - 1f) / (side * 1.18f)
        val ox = (B_IMG_SIZE - 1f) * 0.5f - 0.5f * (wx0 + wx1) * scale
        val oy = (B_IMG_SIZE - 1f) * 0.5f - 0.5f * (wy0 + wy1) * scale

        val sLens = FloatArray(n) { strokeLength(strokes[it]) }
        var totLen = 0f
        for (sl in sLens) totLen += sl
        if (totLen < 1e-3f) totLen = 1e-3f
        var prefixLen = 0f
        for (k in 0 until j) prefixLen += sLens[k]

        val lSts = strokes.subList(0, j)
        val rSts = strokes.subList(j, n)
        val lImg = rasterize1ch(lSts, B_IMG_SIZE, scale, ox, oy)
        val rImg = rasterize1ch(rSts, B_IMG_SIZE, scale, ox, oy)
        System.arraycopy(lImg, 0, imgs, imgBase, bPlane)
        System.arraycopy(rImg, 0, imgs, imgBase + bPlane, bPlane)

        val (lx0, ly0, lx1, ly1) = bboxXy(lSts)
        val (rx0, ry0, rx1, ry1) = bboxXy(rSts)
        val lw = max(lx1 - lx0, 1e-3f)
        val lh = max(ly1 - ly0, 1e-3f)
        val rw = max(rx1 - rx0, 1e-3f)
        val rh = max(ry1 - ry0, 1e-3f)
        val lcx = 0.5f * (lx0 + lx1)
        val lcy = 0.5f * (ly0 + ly1)
        val rcx = 0.5f * (rx0 + rx1)
        val rcy = 0.5f * (ry0 + ry1)

        val ix = max(0f, min(lx1, rx1) - max(lx0, rx0))
        val iy = max(0f, min(ly1, ry1) - max(ly0, ry0))
        val inter = ix * iy
        val union = max(lw * lh + rw * rh - inter, 1e-3f)
        val iou = inter / union
        val xOv = ix / max(min(lw, rw), 1e-3f)
        val yOv = iy / max(min(lh, rh), 1e-3f)

        val pPrev = strokes[j - 1].lastOrNull() ?: (0f to 0f)
        val pNext = strokes[j].firstOrNull() ?: (0f to 0f)
        val jdx = (pNext.first - pPrev.first) / side
        val jdy = (pNext.second - pPrev.second) / side
        val jdist = hypot(jdx, jdy)

        geos[gBase + 0] = ln(1f + n.toFloat()) / 3.5f
        geos[gBase + 1] = min(bw / bh, 4f) / 2f
        geos[gBase + 2] = j.toFloat() / max(n, 1).toFloat()
        geos[gBase + 3] = min(j, n - j).toFloat() / max(n, 1).toFloat()
        geos[gBase + 4] = lw / side
        geos[gBase + 5] = lh / side
        geos[gBase + 6] = min(lw / lh, 3f) / 2f
        geos[gBase + 7] = rw / side
        geos[gBase + 8] = rh / side
        geos[gBase + 9] = min(rw / rh, 3f) / 2f
        geos[gBase + 10] = (rcx - lcx) / side
        geos[gBase + 11] = (rcy - lcy) / side
        geos[gBase + 12] = (rx0 - lx1) / side
        geos[gBase + 13] = (ry0 - ly1) / side
        geos[gBase + 14] = min(xOv, 1f)
        geos[gBase + 15] = min(yOv, 1f)
        geos[gBase + 16] = min(iou, 1f)
        geos[gBase + 17] = jdx.coerceIn(-2f, 2f)
        geos[gBase + 18] = jdy.coerceIn(-2f, 2f)
        geos[gBase + 19] = min(jdist, 2.5f)
        geos[gBase + 20] = prefixLen / totLen
        geos[gBase + 21] = sLens[j - 1] / totLen
    }

    /** 与 `train_cyink_zh_boundary.extract_all_boundaries` 逐项一致的切分特征提取。 */
    internal fun extractAllBoundaries(strokes: List<List<Pair<Float, Float>>>): BoundaryInput {
        val n = strokes.size
        if (n < 2) return BoundaryInput(FloatArray(0), FloatArray(0), 0)
        val count = n - 1
        val bPlane = B_IMG_SIZE * B_IMG_SIZE
        val imgs = FloatArray(count * 2 * bPlane)
        val geos = FloatArray(count * GEO_DIM)

        val (wx0, wy0, wx1, wy1) = bboxXy(strokes)
        val bw = max(wx1 - wx0, 1e-3f)
        val bh = max(wy1 - wy0, 1e-3f)
        val side = max(max(bw, bh), 1e-3f)
        val scale = (B_IMG_SIZE - 1f) / (side * 1.18f)
        val ox = (B_IMG_SIZE - 1f) * 0.5f - 0.5f * (wx0 + wx1) * scale
        val oy = (B_IMG_SIZE - 1f) * 0.5f - 0.5f * (wy0 + wy1) * scale

        val sLens = FloatArray(n) { strokeLength(strokes[it]) }
        var totLen = 0f
        for (sl in sLens) totLen += sl
        if (totLen < 1e-3f) totLen = 1e-3f
        var prefixLen = 0f

        for (j in 1 until n) {
            val idx = j - 1
            prefixLen += sLens[j - 1]
            val lSts = strokes.subList(0, j)
            val rSts = strokes.subList(j, n)
            val lImg = rasterize1ch(lSts, B_IMG_SIZE, scale, ox, oy)
            val rImg = rasterize1ch(rSts, B_IMG_SIZE, scale, ox, oy)
            val imgBase = idx * 2 * bPlane
            System.arraycopy(lImg, 0, imgs, imgBase, bPlane)
            System.arraycopy(rImg, 0, imgs, imgBase + bPlane, bPlane)

            val (lx0, ly0, lx1, ly1) = bboxXy(lSts)
            val (rx0, ry0, rx1, ry1) = bboxXy(rSts)
            val lw = max(lx1 - lx0, 1e-3f)
            val lh = max(ly1 - ly0, 1e-3f)
            val rw = max(rx1 - rx0, 1e-3f)
            val rh = max(ry1 - ry0, 1e-3f)
            val lcx = 0.5f * (lx0 + lx1)
            val lcy = 0.5f * (ly0 + ly1)
            val rcx = 0.5f * (rx0 + rx1)
            val rcy = 0.5f * (ry0 + ry1)

            val ix = max(0f, min(lx1, rx1) - max(lx0, rx0))
            val iy = max(0f, min(ly1, ry1) - max(ly0, ry0))
            val inter = ix * iy
            val union = max(lw * lh + rw * rh - inter, 1e-3f)
            val iou = inter / union
            val xOv = ix / max(min(lw, rw), 1e-3f)
            val yOv = iy / max(min(lh, rh), 1e-3f)

            val pPrev = strokes[j - 1].last()
            val pNext = strokes[j].first()
            val jdx = (pNext.first - pPrev.first) / side
            val jdy = (pNext.second - pPrev.second) / side
            val jdist = hypot(jdx, jdy)

            val gBase = idx * GEO_DIM
            geos[gBase + 0] = ln(1f + n.toFloat()) / 3.5f
            geos[gBase + 1] = min(bw / bh, 4f) / 2f
            geos[gBase + 2] = j.toFloat() / max(n, 1).toFloat()
            geos[gBase + 3] = min(j, n - j).toFloat() / max(n, 1).toFloat()
            geos[gBase + 4] = lw / side
            geos[gBase + 5] = lh / side
            geos[gBase + 6] = min(lw / lh, 3f) / 2f
            geos[gBase + 7] = rw / side
            geos[gBase + 8] = rh / side
            geos[gBase + 9] = min(rw / rh, 3f) / 2f
            geos[gBase + 10] = (rcx - lcx) / side
            geos[gBase + 11] = (rcy - lcy) / side
            geos[gBase + 12] = (rx0 - lx1) / side
            geos[gBase + 13] = (ry0 - ly1) / side
            geos[gBase + 14] = min(xOv, 1f)
            geos[gBase + 15] = min(yOv, 1f)
            geos[gBase + 16] = min(iou, 1f)
            geos[gBase + 17] = jdx.coerceIn(-2f, 2f)
            geos[gBase + 18] = jdy.coerceIn(-2f, 2f)
            geos[gBase + 19] = min(jdist, 2.5f)
            geos[gBase + 20] = prefixLen / totLen
            geos[gBase + 21] = sLens[j - 1] / totLen
        }
        return BoundaryInput(imgs, geos, count)
    }

    private fun rasterize1ch(
        strokes: List<List<Pair<Float, Float>>>,
        size: Int,
        scale: Float,
        ox: Float,
        oy: Float,
    ): FloatArray {
        val plane = size * size
        val mass = FloatArray(plane)
        val maxC = size - 1.001f
        for (st in strokes) {
            val n = st.size
            if (n == 0) continue
            if (n == 1) {
                val gx = (st[0].first * scale + ox).coerceIn(0f, maxC)
                val gy = (st[0].second * scale + oy).coerceIn(0f, maxC)
                mass[gy.toInt() * size + gx.toInt()] += 2f
                continue
            }
            for (i in 0 until n - 1) {
                val x0 = st[i].first * scale + ox
                val y0 = st[i].second * scale + oy
                val dx = (st[i + 1].first * scale + ox) - x0
                val dy = (st[i + 1].second * scale + oy) - y0
                val sl = hypot(dx, dy)
                if (sl <= 1e-4f) continue
                val steps = max(1, ceil(sl * 1.5f).toInt())
                val wStep = sl / steps.toFloat()
                for (s in 0 until steps) {
                    val t = (s + 0.5f) / steps.toFloat()
                    val px = x0 + dx * t
                    val py = y0 + dy * t
                    if (px < 0f || px > maxC || py < 0f || py > maxC) continue
                    val ix = px.toInt()
                    val iy = py.toInt()
                    val fx = px - ix
                    val fy = py - iy
                    val idx00 = iy * size + ix
                    accum4(
                        mass, idx00, size,
                        wStep * (1f - fx) * (1f - fy),
                        wStep * fx * (1f - fy),
                        wStep * (1f - fx) * fy,
                        wStep * fx * fy,
                    )
                }
            }
        }
        val tmp = FloatArray(plane)
        val dst = FloatArray(plane)
        blur3x3Sep(mass, tmp, dst, 1, size)
        for (p in 0 until plane) {
            dst[p] = 1f - exp(-dst[p] * 2.2f)
        }
        return dst
    }

    /**
     * 巴氏系数平滑门控双流融合（返回全词表归一化 log-prob）：
     * - `v13Raw` 来自 `HandwritingEngine.predictRaw`（softmax 后概率），经精确温度重标定 `p^(1/T)/Z`；
     * - 仅对 `0 until ochCount`（7,356 类）执行混合，`ochCount until numClasses`（1,199 个 8105/Big5 新字）
     *   保留完整 2D 分数不扣分；
     * - 倒笔顺时 `bc <= bcLo` 触发 `wb = 0`，100% 保护 2D 笔顺无关锚点。
     */
    internal fun fuseDualLogProbs(
        logits2d: FloatArray,
        v13Raw: List<HandwritingRawCandidate>,
        meta: Meta,
    ): FloatArray {
        val n = min(meta.numClasses, logits2d.size)
        val p2 = softmax(logits2d, n)
        val lp2 = FloatArray(n) { ln(max(p2[it], 1e-7f)) }
        val row = FloatArray(n)
        val validV13 = if (meta.wBase > 0f) {
            v13Raw.filter { it.index in 0 until meta.ochCount && it.score.isFinite() }
        } else {
            emptyList()
        }

        if (validV13.isEmpty()) {
            for (i in 0 until n) row[i] = lp2[i] + meta.priorWeight * meta.priors[i]
            return logSoftmaxInPlace(row)
        }

        val invT = 1.0 / max(meta.v13Temp.toDouble(), 1e-4)
        val q = DoubleArray(validV13.size)
        var sumQ = 0.0
        for (k in validV13.indices) {
            val pk = max(validV13[k].score.toDouble(), 1e-6)
            val v = exp(ln(pk) * invT)
            q[k] = v
            sumQ += v
        }
        val invSumQ = 1.0 / max(sumQ, 1e-12)
        val p1Top = FloatArray(validV13.size) { max((q[it] * invSumQ).toFloat(), 1e-7f) }

        var bc = 0.0
        for (k in validV13.indices) {
            val idx = validV13[k].index
            bc += sqrt((p2[idx] * p1Top[k]).toDouble())
        }
        var max2 = 0f
        for (i in 0 until n) if (p2[i] > max2) max2 = p2[i]

        val span = max(meta.bcHi - meta.bcLo, 1e-4f)
        val gate = ((bc.toFloat() - meta.bcLo) / span).coerceIn(0f, 1f)
        val wb = gate * (meta.wBase + meta.wUncert * (1f - max2)).coerceIn(0f, 0.72f)
        if (wb <= 1e-5f) {
            for (i in 0 until n) row[i] = lp2[i] + meta.priorWeight * meta.priors[i]
            return logSoftmaxInPlace(row)
        }

        val w2 = 1f - wb
        val tailLp1 = ln(1e-5f)
        val ochLim = min(meta.ochCount, n)
        for (i in 0 until ochLim) {
            row[i] = w2 * lp2[i] + wb * tailLp1
        }
        for (k in validV13.indices) {
            val idx = validV13[k].index
            row[idx] = w2 * lp2[idx] + wb * ln(p1Top[k])
        }
        for (i in ochLim until n) {
            row[i] = lp2[i]
        }
        for (i in 0 until n) {
            row[i] += meta.priorWeight * meta.priors[i]
        }
        return logSoftmaxInPlace(row)
    }

    /** 统一单/两字联合打分并输出校准概率候选列表。 */
    internal fun rankUnifiedCandidates(
        wholeLp: FloatArray,
        splitLps: List<Triple<SplitPick, FloatArray, FloatArray>>,
        aspect: Float,
        meta: Meta,
        topK: Int,
    ): List<HandwritingCandidate> {
        val rw = meta.rankerWeights
        val t1Ids = topIndices(wholeLp, 8)
        if (t1Ids.isEmpty()) return emptyList()
        val s1Best = wholeLp[t1Ids[0]]
        val aspC = min(aspect, 3f)

        val scores = LinkedHashMap<String, Float>(64)
        for (cid in t1Ids) {
            val txt = meta.vocab[cid]
            scores[txt] = wholeLp[cid] * rw[0]
        }

        for ((sp, lLp, rLp) in splitLps) {
            val lt = topIndices(lLp, 8)
            val rt = topIndices(rLp, 8)
            val base = rw[2] + sp.splitLogit * rw[3] + sp.multiLogit * rw[4] + aspC * rw[5] + s1Best * rw[6]
            for (c0 in lt) {
                val ch0 = meta.vocab[c0]
                val p0 = lLp[c0]
                for (c1 in rt) {
                    val txt = ch0 + meta.vocab[c1]
                    val pairLp = p0 + rLp[c1]
                    val lmB = lookupWord2Bonus(meta, c0, c1)
                    val sc = pairLp * rw[1] + base + lmB * rw[7]
                    val prev = scores[txt]
                    if (prev == null || sc > prev) {
                        scores[txt] = sc
                    }
                }
            }
        }

        val sorted = scores.entries.sortedByDescending { it.value }
        val limit = min(topK, sorted.size)
        if (limit <= 0) return emptyList()
        val picked = sorted.take(limit).toMutableList()
        // 保留至少 1 个整字备选在候选栏末尾：防偶发误切时无需回删即可一键选回单字，不改变前排排序
        if (limit >= 5 && picked.none { it.key.length == 1 }) {
            val bestSingle = sorted.firstOrNull { it.key.length == 1 }
            if (bestSingle != null) picked[limit - 1] = bestSingle
        }
        val topVals = FloatArray(limit) { picked[it].value }
        val probs = softmax(topVals, limit)
        return List(limit) { i ->
            HandwritingCandidate(picked[i].key, probs[i].coerceIn(1e-6f, 1f))
        }
    }

    private fun topSingleCandidates(lp: FloatArray, vocab: Array<String>, topK: Int): List<HandwritingCandidate> {
        val ids = topIndices(lp, topK)
        return ids.map { id -> HandwritingCandidate(vocab[id], exp(lp[id]).coerceIn(1e-6f, 1f)) }
    }

    private fun topIndices(arr: FloatArray, k: Int): IntArray {
        val n = arr.size
        val lim = min(k, n)
        if (lim <= 0) return IntArray(0)
        val idx = IntArray(lim) { -1 }
        val vals = FloatArray(lim) { Float.NEGATIVE_INFINITY }
        var filled = 0
        var minPos = 0
        var minVal = Float.NEGATIVE_INFINITY
        for (i in 0 until n) {
            val v = arr[i]
            if (filled < lim) {
                idx[filled] = i
                vals[filled] = v
                filled++
                if (filled == lim) {
                    minPos = 0
                    minVal = vals[0]
                    for (t in 1 until lim) if (vals[t] < minVal) { minVal = vals[t]; minPos = t }
                }
            } else if (v > minVal) {
                idx[minPos] = i
                vals[minPos] = v
                minPos = 0
                minVal = vals[0]
                for (t in 1 until lim) if (vals[t] < minVal) { minVal = vals[t]; minPos = t }
            }
        }
        // 简单插入排序按降序排好前 lim 个
        for (i in 1 until filled) {
            val ti = idx[i]
            val tv = vals[i]
            var j = i - 1
            while (j >= 0 && vals[j] < tv) {
                idx[j + 1] = idx[j]
                vals[j + 1] = vals[j]
                j--
            }
            idx[j + 1] = ti
            vals[j + 1] = tv
        }
        return idx
    }

    private fun strokeAspect(strokes: List<List<Pair<Float, Float>>>): Float {
        val (x0, y0, x1, y1) = bboxXy(strokes)
        return (x1 - x0) / max(y1 - y0, 1e-3f)
    }

    private fun strokeLength(st: List<Pair<Float, Float>>): Float {
        if (st.size < 2) return 0f
        var len = 0f
        for (i in 0 until st.size - 1) {
            len += hypot(st[i + 1].first - st[i].first, st[i + 1].second - st[i].second)
        }
        return len
    }

    private fun bboxXy(strokes: List<List<Pair<Float, Float>>>): FloatArray {
        var x0 = Float.POSITIVE_INFINITY
        var y0 = Float.POSITIVE_INFINITY
        var x1 = Float.NEGATIVE_INFINITY
        var y1 = Float.NEGATIVE_INFINITY
        var any = false
        for (s in strokes) for ((x, y) in s) {
            any = true
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
        }
        return if (any) floatArrayOf(x0, y0, x1, y1) else floatArrayOf(0f, 0f, 0f, 0f)
    }

    private fun accum4(buf: FloatArray, idx00: Int, width: Int, w00: Float, w01: Float, w10: Float, w11: Float) {
        buf[idx00] += w00
        buf[idx00 + 1] += w01
        buf[idx00 + width] += w10
        buf[idx00 + width + 1] += w11
    }

    private fun splatDot5ch(mass: FloatArray, plane: Int, mx: Float, my: Float, maxC: Float) {
        val gx = mx.coerceIn(0f, maxC)
        val gy = my.coerceIn(0f, maxC)
        val ix = gx.toInt()
        val iy = gy.toInt()
        val fx = gx - ix
        val fy = gy - iy
        val idx00 = iy * IMG_SIZE + ix
        val w00 = 3f * (1f - fx) * (1f - fy)
        val w01 = 3f * fx * (1f - fy)
        val w10 = 3f * (1f - fx) * fy
        val w11 = 3f * fx * fy
        accum4(mass, idx00, IMG_SIZE, w00, w01, w10, w11)
        val q00 = w00 * 0.25f
        val q01 = w01 * 0.25f
        val q10 = w10 * 0.25f
        val q11 = w11 * 0.25f
        for (c in 1 until IMG_CHANNELS) {
            accum4(mass, c * plane + idx00, IMG_SIZE, q00, q01, q10, q11)
        }
    }

    private fun blur3x3Sep(src: FloatArray, tmp: FloatArray, dst: FloatArray, channels: Int, size: Int) {
        val plane = size * size
        for (c in 0 until channels) {
            val base = c * plane
            for (y in 0 until size) {
                val row = base + y * size
                for (x in 0 until size) {
                    val left = if (x > 0) src[row + x - 1] else 0f
                    val mid = src[row + x]
                    val right = if (x + 1 < size) src[row + x + 1] else 0f
                    tmp[row + x] = 0.25f * left + 0.50f * mid + 0.25f * right
                }
            }
            for (y in 0 until size) {
                val row = base + y * size
                for (x in 0 until size) {
                    val up = if (y > 0) tmp[row - size + x] else 0f
                    val mid = tmp[row + x]
                    val dn = if (y + 1 < size) tmp[row + size + x] else 0f
                    dst[row + x] = 0.25f * up + 0.50f * mid + 0.25f * dn
                }
            }
        }
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp((-x.coerceIn(-20f, 20f)).toDouble()))).toFloat()

    private fun softmax(logits: FloatArray, n: Int): FloatArray {
        var mx = Float.NEGATIVE_INFINITY
        for (i in 0 until n) if (logits[i] > mx) mx = logits[i]
        val out = FloatArray(n)
        var sum = 0.0
        for (i in 0 until n) {
            val e = exp((logits[i] - mx).toDouble())
            out[i] = e.toFloat()
            sum += e
        }
        val inv = (1.0 / max(sum, 1e-12)).toFloat()
        for (i in 0 until n) out[i] *= inv
        return out
    }

    private fun logSoftmaxInPlace(arr: FloatArray): FloatArray {
        var mx = Float.NEGATIVE_INFINITY
        for (v in arr) if (v > mx) mx = v
        var sum = 0.0
        for (v in arr) sum += exp((v - mx).toDouble())
        val lse = mx + ln(max(sum, 1e-12)).toFloat()
        for (i in arr.indices) arr[i] -= lse
        return arr
    }
}
