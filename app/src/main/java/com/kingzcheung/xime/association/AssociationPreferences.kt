package com.kingzcheung.xime.association

data class AssociationPreference(val context: String, val text: String, val weight: Float)

/** Explicit selections use their whole context, separately from incidental character observations. */
internal class AssociationPreferences {
    private val groups = LinkedHashMap<String, MutableMap<String, Float>>()

    private data class LastChoice(val key: String, val text: String, val previous: MutableMap<String, Float>?)
    private var last: LastChoice? = null

    fun endUndo() { last = null }

    fun undo(text: String): Boolean {
        val pick = last ?: return false
        last = null
        if (pick.text != text) return false
        if (pick.previous == null) groups.remove(pick.key) else groups[pick.key] = pick.previous
        return true
    }

    fun record(context: String, text: String): Boolean {
        endUndo()
        val key = contextKey(context)
        if (!valid(key, text)) return false
        val old = groups.remove(key)
        last = LastChoice(key, text, old?.toMutableMap())
        val group = old ?: linkedMapOf()
        group.replaceAll { _, weight -> weight * .75f }
        group.entries.removeAll { it.value < .01f }
        group[text] = (group[text] ?: 0f) + 1f
        if (group.size > MAX_PER_CONTEXT) group.remove(group.minBy { it.value }.key)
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
                return group.map { AssociationPreference(key.substring(start), it.key, it.value) }
            }
            start += Character.charCount(key.codePointAt(start))
        }
        return emptyList()
    }

    /** Two consecutive picks weigh 1 + .75. A single suffix like 好 must not spread
     * the same preference to unrelated longer contexts. */
    fun forComposition(context: String, repeatedOnly: Boolean): List<AssociationPreference> =
        lookup(contextKey(context), composing = true).filter {
            (!repeatedOnly || it.weight >= 1.75f) && it.text.codePoints().allMatch { cp ->
                Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
            }
        }.sortedByDescending { it.weight }

    fun forget(word: String, context: String? = null): Boolean {
        endUndo()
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

    fun entries(): List<AssociationPreference> = groups.flatMap { (context, group) ->
        group.map { AssociationPreference(context, it.key, it.value) }
    }

    fun replaceWith(rows: List<AssociationPreference>) {
        endUndo()
        groups.clear()
        bounded(rows).forEach { groups.getOrPut(it.context) { linkedMapOf() }[it.text] = it.weight }
    }

    companion object {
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
