package com.kingzcheung.xime.keyboard

/** The neighbor map and tap must describe the same layout when queued or speculated. */
internal data class LetterKeyContext(val neighbors: String, val touch: LetterTouch? = null)

/** Only a key and a direction cross the input queue. No screen position is retained. */
internal data class LetterTouch(val key: Char, val hint: Char) {
    companion object {
        const val CENTER = '+'
        const val NEUTRAL = '.'

        // Key handlers are synchronous on the UI thread. Nested/rollover taps must restore
        // the outer hint, and a cancelled press must leave nothing for the next tap.
        private val active = ThreadLocal<LetterTouch?>()

        fun forKey(key: String): LetterTouch? = active.get()?.takeIf { key.singleOrNull() == it.key }

        fun dispatch(touch: LetterTouch?, action: () -> Unit) {
            if (touch == null && active.get() == null) return action()
            val previous = active.get()
            active.set(touch)
            try { action() } finally { active.set(previous) }
        }

        fun resolve(keys: Map<Char, LetterKeyRect>, letter: Char, x: Float, y: Float): LetterTouch? {
            val key = keys[letter] ?: return null
            if (keys.size != 26 || x !in 0f..1f || y !in 0f..1f || key.width <= 0 || key.height <= 0) return null
            val u = x - .5f
            val v = y - .5f
            if (u * u + v * v < .0625f) return LetterTouch(letter, CENTER)
            var best = Float.POSITIVE_INFINITY
            var runnerUp = Float.POSITIVE_INFINITY
            var other = NEUTRAL
            for ((c, b) in keys) {
                if (c == letter) continue
                val dx = (b.x + b.width * .5f - key.x - key.width * .5f) / ((b.width + key.width) * .5f)
                val dy = (b.y + b.height * .5f - key.y - key.height * .5f) / ((b.height + key.height) * .5f)
                val distance = dx * dx + dy * dy
                if (distance !in .0001f..1.69f) continue
                // Difference in squared distances to the two centres, in key pitches.
                val gap = distance - 2f * (u * dx + v * dy)
                if (gap < best) {
                    runnerUp = best
                    best = gap
                    other = c
                } else if (gap < runnerUp) runnerUp = gap
            }
            return LetterTouch(letter, if (best <= .30f && runnerUp - best >= .12f) other else NEUTRAL)
        }
    }
}

/** Used under the Rime lock. Backspace and speculative rollback can only reuse a matching prefix. */
internal class LetterTouchTrace {
    private var code = ""
    private var hints = ""

    fun clear() {
        code = ""
        hints = ""
    }

    fun append(before: String, touch: LetterTouch): String {
        if (before.length >= 80 || before.any { it !in 'a'..'z' }) {
            clear()
            return ""
        }
        val prefix = if (code.startsWith(before)) hints.take(before.length) else ".".repeat(before.length)
        code = before + touch.key
        hints = prefix + touch.hint
        return hints
    }
}
