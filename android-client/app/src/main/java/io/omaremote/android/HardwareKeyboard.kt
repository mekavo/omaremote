package io.omaremote.android

internal sealed interface RemoteKeyAction {
    data class Text(val value: String) : RemoteKeyAction
    data class Chord(val value: String) : RemoteKeyAction
}

/** Android names/meta are supplied at the view boundary; mapping stays JVM-testable. */
internal fun remoteKeyAction(name: String, unicode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean, meta: Boolean, altGr: Boolean = false): RemoteKeyAction? {
    val key = when {
        name.length == 1 && (name[0] in 'A'..'Z' || name[0] in '0'..'9') -> name.lowercase()
        name.matches(Regex("F([1-9]|1[0-2])")) -> name.lowercase()
        else -> mapOf("ENTER" to "enter", "NUMPAD_ENTER" to "enter", "ESCAPE" to "escape", "TAB" to "tab",
            "DEL" to "backspace", "FORWARD_DEL" to "delete", "DPAD_LEFT" to "left", "DPAD_RIGHT" to "right",
            "DPAD_UP" to "up", "DPAD_DOWN" to "down", "MOVE_HOME" to "home", "MOVE_END" to "end",
            "PAGE_UP" to "pageup", "PAGE_DOWN" to "pagedown", "INSERT" to "insert", "SPACE" to "space",
            "MINUS" to "minus", "EQUALS" to "equal", "LEFT_BRACKET" to "leftbrace", "RIGHT_BRACKET" to "rightbrace",
            "SEMICOLON" to "semicolon", "APOSTROPHE" to "apostrophe", "GRAVE" to "grave", "BACKSLASH" to "backslash",
            "COMMA" to "comma", "PERIOD" to "dot", "SLASH" to "slash")[name]
    }
    if ((!ctrl && !alt && !meta || altGr && !meta) && Character.isValidCodePoint(unicode) && !Character.isISOControl(unicode)
        && unicode !in 0xD800..0xDFFF) return RemoteKeyAction.Text(String(Character.toChars(unicode)))
    if (key == null) return null
    val modifiers = listOfNotNull(if (ctrl) "ctrl" else null, if (alt) "alt" else null,
        if (shift) "shift" else null, if (meta) "meta" else null)
    return RemoteKeyAction.Chord((modifiers + key).joinToString("+"))
}
