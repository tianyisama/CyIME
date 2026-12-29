package com.kingzcheung.xime.rime

/**
 * 「删掉刚上屏的词不学习」：误触打出的怪词一上屏就被 Rime 记进用户词库，
 * 在输入框里删掉它也还记着。开着时，Rime 刚上屏的一段中文紧接着被整个删掉（一下下退格删到它的第一个字，
 * 或上滑清空），就从用户词库里减去这一次学习，当作没选过。
 *
 * 只记最近一次 Rime 上屏、且这次真的学了（不在无痕里）、含汉字的那段；中间打了别的字、光标挪走（光标前
 * 已经不是这段的剩余部分）、换了输入框就作废，不会减掉以前别的学习。只删掉后半截不算：可能只是改个尾巴。
 */
internal class RejectedCommit(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    // A retry belongs to one input connection. The editor must independently confirm
    // the removed text at this caret before we send anything to the engine.
    private data class Retry(val keys: String, val words: List<String>, val deletedAt: Long)
    private var retry: Retry? = null
    private var retrying: Retry? = null
    private var keys = ""
    private var pendingKeys = ""
    private var committedAt = 0L
    private var accepted = false
    private var anchor = ""
    private var anchoredAtStart = false

    @Synchronized fun composing(input: String) {
        keys = input.takeIf {
            it.length <= 80 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '2'..'9' || c == '\'' }
        }.orEmpty()
    }

    /** Idempotent for first-key speculation and the corresponding key release. */
    @Synchronized fun retryFor(removed: String?, normalize: (String) -> String): String? {
        val current = retry?.takeIf {
            clock() - it.deletedAt in 0..WINDOW_MS && removed == it.words.first()
        }
        retrying = current
        if (current == null) return null
        return current.keys + current.words.joinToString("\n", prefix = "\n", postfix = "\n", transform = normalize)
    }

    /** A different host edit invalidates the pending Rime selection. */
    @Synchronized fun delivered(text: CharSequence) {
        if (accepted || pending == null || !text.contentEquals(pending)) clear()
        else accepted = true
    }

    /** Reuse the read already made for associations. A second copy of the
     * same word elsewhere in the editor must not undo this choice. */
    @Synchronized fun confirmPosition(text: String, before: String?) {
        if (!accepted || pending != text || before == null || !before.endsWith(text)) return
        val lead = before.dropLast(text.length)
        anchor = lead.takeLast(8)
        anchoredAtStart = lead.length < 8 && before.length < 25
    }

    @Synchronized fun editorLength(): Int {
        if (!accepted) return 0
        val length = neededLength()
        return if (length == 0) 0 else length + anchor.length + if (anchoredAtStart) 1 else 0
    }

    private fun matches(before: CharSequence?, left: String): Boolean {
        val suffix = anchor + left
        return before != null && before.endsWith(suffix) && (!anchoredAtStart || before.length == suffix.length)
    }

    private var pending: String? = null
    private var deleted = 0
    private var pairs: EditedPairs? = null

    @Synchronized fun rememberPairs(value: EditedPairs) {
        if (pending == value.sentence) pairs = value
    }

    @Synchronized fun takePairUndo(word: String): String {
        val match = pairs
        pairs = null
        if (match?.sentence != word) return ""
        return match.rows.joinToString("") { "\n" + it.substringBefore('\t') + "\t1" }
    }

    /** Rime 刚交出一段上屏文字；[learned] 为 false（无痕）时这次本来就没学，不跟踪。 */
    @Synchronized fun committed(text: String, learned: Boolean) {
        pairs = null
        pending = text.takeIf { learned && hasHan(it) }
        committedAt = clock()
        accepted = false
        anchor = ""
        anchoredAtStart = false
        pendingKeys = keys
        keys = ""
        retry = retrying?.takeIf { it.keys == pendingKeys && text !in it.words && pending != null }
        retrying = null
        deleted = 0
    }

    @Synchronized fun clear() {
        pairs = null
        retry = null
        retrying = null
        keys = ""
        pendingKeys = ""
        finishTracking()
    }

    private fun finishTracking() {
        pending = null
        accepted = false
        anchor = ""
        anchoredAtStart = false
        deleted = 0
    }

    /**
     * 一下退格删正文之前调用。[textBeforeCursor] 至少读到这段的长度；有选区时退格删的是选区，作废。
     * 这一下删掉这段的第一个字时返回要减去学习的词，否则 null。
     */
    @Synchronized fun beforeBackspace(textBeforeCursor: CharSequence?, hasSelection: Boolean): String? {
        if (neededLength() == 0) return null
        val text = pending ?: return null
        val left = text.substring(0, text.length - deleted)
        if (hasSelection || !matches(textBeforeCursor, left)) {
            clear()
            return null
        }
        deleted += Character.charCount(Character.codePointBefore(left, left.length))
        if (deleted < text.length) return null
        finishTracking()
        val word = learnedWord(text)
        retry = if (word != null && pendingKeys.isNotEmpty() && word == text &&
            text.length <= 16 && text.codePoints().allMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }) {
            Retry(pendingKeys, (listOf(word) + retry?.words.orEmpty()).distinct().take(MAX_REJECTED), clock())
        } else null
        return word
    }

    /** 上滑清空整个输入框之前调用：光标前还以这段（剩下的部分）结尾就算整个删掉。 */
    @Synchronized fun beforeClear(textBeforeCursor: CharSequence?): String? {
        if (neededLength() == 0) return null
        val text = pending ?: return null
        val left = text.substring(0, text.length - deleted)
        if (!matches(textBeforeCursor, left)) {
            clear()
            return null
        }
        retry = null // clearing the document is not an in-place spelling retry
        finishTracking()
        return learnedWord(text)
    }

    /** 要读多少光标前文字才够判断；0 = 没有在跟踪，不必读输入框。 */
    @Synchronized fun neededLength(): Int {
        if (pending != null && clock() - committedAt !in 0..WINDOW_MS) clear()
        return pending?.let { it.length - deleted } ?: 0
    }

    companion object {
        private const val WINDOW_MS = 5_000L
        private const val MAX_REJECTED = 3

        /** 上屏里带的标点（如按逗号选词时的「，」）不在词库里，去掉两头的非文字再减。 */
        /** 按码点判断：扩展 B 以后的字（𠀀）是一对代理字符，单看每一半都不算文字。 */
        internal fun learnedWord(text: String): String? {
            var start = 0
            var end = text.length
            while (start < end && !Character.isLetterOrDigit(text.codePointAt(start)))
                start += Character.charCount(text.codePointAt(start))
            while (end > start && !Character.isLetterOrDigit(text.codePointBefore(end)))
                end -= Character.charCount(text.codePointBefore(end))
            return text.substring(start, end).takeIf { it.isNotEmpty() }
        }

        internal fun hasHan(text: String): Boolean =
            text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
    }
}
