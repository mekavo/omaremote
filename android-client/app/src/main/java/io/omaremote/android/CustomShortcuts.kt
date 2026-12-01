package io.omaremote.android

import java.util.Locale

internal data class CustomShortcut(val id: String, val name: String, val chord: String)
internal const val MAX_CUSTOM_SHORTCUTS = 12
internal val DEFAULT_CUSTOM_SHORTCUTS = listOf(CustomShortcut("default-keybindings-v1", "Keybindings", "meta+k"))

/** Null means never initialized; an explicitly saved empty list stays empty. */
internal fun initialCustomShortcuts(saved: List<CustomShortcut>?): List<CustomShortcut> = saved ?: DEFAULT_CUSTOM_SHORTCUTS

/** Same bounded key vocabulary as the host; never accepts commands or keycodes. */
internal fun canonicalShortcutChord(raw: String): String? {
    if (raw.length > 120) return null
    val parts = raw.lowercase(Locale.ROOT).split('+').map { it.trim() }.map {
        when (it) { "super", "win" -> "meta"; "control" -> "ctrl"; "return" -> "enter"; "esc" -> "escape"; else -> it }
    }
    if (parts.size !in 1..5) return null
    val modifiers = parts.dropLast(1)
    val order = listOf("meta", "ctrl", "alt", "shift")
    if (modifiers.any { it !in order } || modifiers.distinct().size != modifiers.size) return null
    val key = parts.last()
    val named = setOf("enter", "escape", "tab", "backspace", "delete", "left", "right", "up", "down", "home", "end",
        "pageup", "pagedown", "insert", "space", "minus", "equal", "leftbrace", "rightbrace", "semicolon", "apostrophe",
        "grave", "backslash", "comma", "dot", "slash")
    if (!(key.length == 1 && key[0] in ('a'..'z') + ('0'..'9')) && key !in named && key !in (1..12).map { "f$it" }) return null
    return (order.filter { it in modifiers } + key).joinToString("+")
}

internal fun customShortcutError(name: String, rawChord: String, existing: List<CustomShortcut>, editingId: String?): String? {
    val cleanName = name.trim()
    val chord = canonicalShortcutChord(rawChord)
    return when {
        cleanName.isEmpty() || cleanName.length > 40 || cleanName.any { it.isISOControl() } -> "Use a name of 1–40 characters."
        chord == null -> "Use one key with optional Super, Ctrl, Alt, or Shift. Example: Super + Ctrl + T"
        editingId == null && existing.size >= MAX_CUSTOM_SHORTCUTS -> "You can save up to 12 custom shortcuts."
        existing.any { it.id != editingId && it.name.equals(cleanName, ignoreCase = true) } -> "That shortcut name is already used."
        existing.any { it.id != editingId && it.chord == chord } -> "That key combination is already saved."
        else -> null
    }
}

internal fun shortcutChordLabel(chord: String): String = chord.split('+').joinToString(" + ") {
    when(it) { "meta" -> "Super"; "ctrl" -> "Ctrl"; "alt" -> "Alt"; "shift" -> "Shift"; else -> it.replaceFirstChar { c -> c.uppercaseChar() } }
}
