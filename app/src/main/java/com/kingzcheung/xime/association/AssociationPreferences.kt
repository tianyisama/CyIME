package com.kingzcheung.xime.association

// Old backups only stored the decaying association score. Infer the minimum
// number of picks needed to reach it, without manufacturing extra history.
data class AssociationPreference(
    val context: String, val text: String, val weight: Float,
    val picks: Int = when {
        weight >= 2.3125f -> 3
        weight >= 1.75f -> 2
        else -> 1
    },
)

/** Explicit selections use their whole context, separately from incidental character observations. */
internal class AssociationPreferences {
    private val groups = LinkedHashMap<String, MutableMap<String, AssociationPreference>>()

    private data class LastChoice(val key: String, val text: String, val previous: MutableMap<String, AssociationPreference>?)
    private var last: LastChoice? = null
    private var frequent: String? = null

    // Reuse the explicit choices that already participate in undo, forgetting,
    // export and restore. Do not count words merely seen in text or sentences.
    fun frequentSingles(): String {
        frequent?.let { return it }
        val counts = mutableMapOf<String, Int>()
        val scores = mutableMapOf<String, Float>()
        for (group in groups.values) for ((word, entry) in group) {
            if (word.codePointCount(0, word.length) != 1 ||
                Character.UnicodeScript.of(word.codePointAt(0)) != Character.UnicodeScript.HAN) continue
            counts[word] = (counts[word] ?: 0) + entry.picks
            scores[word] = (scores[word] ?: 0f) + entry.weight
        }
        return counts.entries.filter { it.value >= MIN_PICKS }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { scores[it.key] })
            .take(256).joinToString("\n") { it.key }
            .also { frequent = it }
    }

    fun endUndo() { last = null }

    fun undo(text: String): Boolean {
        val pick = last ?: return false
        last = null
        if (pick.text != text) return false
        frequent = null
        if (pick.previous == null) groups.remove(pick.key) else groups[pick.key] = pick.previous
        return true
    }

    fun record(context: String, text: String): Boolean {
        endUndo()
        val key = contextKey(context)
        if (!valid(key, text)) return false
        frequent = null
        val old = groups.remove(key)
        last = LastChoice(key, text, old?.toMutableMap())
        val group = old ?: linkedMapOf()
        val picks = (group[text]?.picks ?: 0) + 1
        group.replaceAll { _, entry -> entry.copy(weight = (entry.weight * DECAY).coerceAtLeast(.001f)) }
        group.entries.removeAll { it.value.weight < .01f && it.value.picks < MIN_PICKS }
        group[text] = AssociationPreference(key, text, (group[text]?.weight ?: 0f) + 1f, minOf(MAX_PICKS, picks))
        if (group.size > MAX_PER_CONTEXT) group.remove(group.minBy { it.value.weight }.key)
        groups[key] = group
        while (groups.size > MAX_CONTEXTS) groups.remove(groups.keys.first())
        return true
    }

    fun predict(context: String): List<AssociationPreference> = lookup(contextKey(context))

    private fun lookup(key: String, composing: Boolean = false): List<AssociationPreference> {
        var start = 0
        while (start < key.length) {
            if (composing && start > 0 && key.codePointCount(start, key.length) == 1) break
            groups[key.substring(start)]?.let { group ->
                return group.values.toList()
            }
            start += Character.charCount(key.codePointAt(start))
        }
        return emptyList()
    }

    /** Two consecutive picks weigh 1 + .75. A single suffix like 好 must not spread
     * the same preference to unrelated longer contexts. */
    fun forComposition(context: String, repeatedOnly: Boolean): List<AssociationPreference> =
        lookup(contextKey(context), composing = true).filter {
            (!repeatedOnly || it.weight >= 1.75f || (it.picks >= MIN_PICKS && it.text.codePointCount(0, it.text.length) == 1)) && it.text.codePoints().allMatch { cp ->
                Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
            }
        }.sortedByDescending { it.weight }

    fun forget(word: String, context: String? = null): Boolean {
        endUndo()
        frequent = null
        val key = context?.let(::contextKey)
        var removed = false
        val iterator = groups.entries.iterator()
        while (iterator.hasNext()) {
            val (prefix, group) = iterator.next()
            if (key != null && !key.endsWith(prefix)) continue
            if (group.remove(word) != null) removed = true
            if (group.isEmpty()) iterator.remove()
        }
        return removed
    }

    fun entries(): List<AssociationPreference> = groups.values.flatMap { it.values }

    fun replaceWith(rows: List<AssociationPreference>) {
        endUndo()
        frequent = null
        groups.clear()
        bounded(rows).forEach { groups.getOrPut(it.context) { linkedMapOf() }[it.text] = it }
    }

    companion object {
        private const val DECAY = .75f
        private const val MIN_PICKS = 3
        const val MAX_PICKS = 255
        const val MAX_CONTEXT = 24
        const val MAX_CONTEXTS = 2048
        const val MAX_PER_CONTEXT = 16
        const val MAX_ENTRIES = MAX_CONTEXTS * MAX_PER_CONTEXT

        fun bounded(rows: List<AssociationPreference>): List<AssociationPreference> {
            val groups = rows.groupBy { it.context }
            if (groups.size <= MAX_CONTEXTS && groups.values.all { it.size <= MAX_PER_CONTEXT }) return rows
            return groups.values.toList().takeLast(MAX_CONTEXTS).flatMap { group ->
                group.sortedByDescending { it.weight }.take(MAX_PER_CONTEXT)
            }
        }

        fun contextKey(context: String): String {
            val points = context.codePoints().toArray()
            var start = points.indexOfLast { Character.isWhitespace(it) || Character.getType(it) in punctuation } + 1
            start = maxOf(start, points.size - MAX_CONTEXT)
            return String(points, start, points.size - start)
        }

        fun valid(context: String, text: String): Boolean = context.isNotEmpty() &&
            context == contextKey(context) && context.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN } &&
            text.codePointCount(0, text.length) in 1..16 && text.codePoints().anyMatch {
                Character.isLetterOrDigit(it) || Character.getType(it) == Character.OTHER_SYMBOL.toInt()
            }

        private val punctuation = setOf(Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(), Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
            Character.FINAL_QUOTE_PUNCTUATION.toInt(), Character.OTHER_PUNCTUATION.toInt())
    }
}
