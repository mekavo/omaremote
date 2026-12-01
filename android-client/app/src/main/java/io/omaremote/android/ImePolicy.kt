package io.omaremote.android

/** Context is local typing only; no remote field contents are requested or saved. */
internal class ImeHistory {
    private var tail = ""
    fun reset() { tail = "" }
    fun committed(text: String) {
        tail = (tail + text).takeLast(256).let { if (it.firstOrNull()?.isLowSurrogate() == true) it.drop(1) else it }
    }
    fun deletion(before: Int, after: Int, codePoints: Boolean): List<String>? {
        if (before !in 0..64 || after !in 0..64 || before + after > 64) return null
        val backspaces = if (codePoints || before > tail.length) before else {
            val start = (tail.length - before).let { if (it > 0 && it < tail.length && tail[it].isLowSurrogate() && tail[it - 1].isHighSurrogate()) it - 1 else it }
            tail.codePointCount(start, tail.length)
        }
        // Selection/navigation and forward deletion invalidate any known tail.
        if (after > 0 || before > tail.length) reset()
        else {
            val count = backspaces.coerceAtMost(tail.codePointCount(0, tail.length))
            tail = tail.substring(0, tail.offsetByCodePoints(tail.length, -count))
        }
        return List(backspaces) { "backspace" } + List(after) { "delete" }
    }
}
