package io.omaremote.android

/** Single source for supported shortcuts, labels, and keyboard behavior. */
internal data class OmarchyShortcut(
    val label: String, val key: String, val keys: String,
    val dockLabel: String = label, val description: String = "Send $label ($keys)",
    val opensKeyboard: Boolean = false, val desktop: Boolean = false,
) {
    val chord: String get() = key
    val icon: AppSymbol? get() = when (key) {
        "meta+space" -> AppSymbol.Menu
        "meta+enter" -> AppSymbol.Terminal
        "open-browser" -> AppSymbol.Browser
        "meta+l" -> AppSymbol.Layout
        "meta+ctrl+shift+space" -> AppSymbol.Palette
        "meta+w" -> AppSymbol.Close
        "clipboard-tools" -> AppSymbol.Clipboard
        "move-window" -> AppSymbol.MoveWindow
        "left" -> AppSymbol.ArrowLeft
        "up" -> AppSymbol.ArrowUp
        "down" -> AppSymbol.ArrowDown
        "right" -> AppSymbol.Arrow
        "enter" -> AppSymbol.Return
        else -> null
    }
}
internal data class ShortcutGroup(val title: String, val shortcuts: List<OmarchyShortcut>)

internal object ShortcutCatalog {
    val essentials = listOf(
        OmarchyShortcut("Omarchy menu", "meta+space", "Super + Space", "Menu", "Open Omarchy menu (Super plus Space)", true),
        OmarchyShortcut("Terminal", "meta+enter", "Super + Enter", description = "Open terminal (Super plus Enter)"),
        OmarchyShortcut("Browser", "open-browser", "Default browser", description = "Open a new browser window"),
        OmarchyShortcut("Cycle workspace layout", "meta+l", "Super + L", "Layout", "Cycle workspace layout (Super plus L)"),
        OmarchyShortcut("Theme", "meta+ctrl+shift+space", "Super + Ctrl + Shift + Space", description = "Open theme menu (Super plus Ctrl plus Shift plus Space)"),
        OmarchyShortcut("Close window", "meta+w", "Super + W", "Close", "Close the focused window (Super plus W)"),
        OmarchyShortcut("Text & clipboard", "clipboard-tools", "Session tools", "Clipboard", "Text & clipboard"),
    )
    val navigationKeys = listOf(
        OmarchyShortcut("Left arrow", "left", "Left", description = "Send Left arrow"),
        OmarchyShortcut("Up arrow", "up", "Up", description = "Send Up arrow"),
        OmarchyShortcut("Down arrow", "down", "Down", description = "Send Down arrow"),
        OmarchyShortcut("Right arrow", "right", "Right", description = "Send Right arrow"),
        OmarchyShortcut("Return", "enter", "Enter", description = "Send Return (Enter)"),
    )
    val moveWindow = OmarchyShortcut("Move window", "move-window", "Choose workspace",
        dockLabel = "Move", description = "Move window", desktop = true)
    val desktops = (1..10).map { number ->
        val key = if (number == 10) 0 else number
        OmarchyShortcut(number.toString(), "meta+$key", "Super + $key",
            description = "Focus desktop $number (Super plus $key)", desktop = true)
    }
    val groups = listOf(
        ShortcutGroup("Essentials", essentials),
        ShortcutGroup("Navigation", listOf(
            OmarchyShortcut("Switch window", "alt+tab", "Alt + Tab"),
            OmarchyShortcut("Focus left", "meta+left", "Super + Left"),
            OmarchyShortcut("Focus right", "meta+right", "Super + Right"),
            OmarchyShortcut("Focus above", "meta+up", "Super + Up"),
            OmarchyShortcut("Focus below", "meta+down", "Super + Down"),
        )),
        ShortcutGroup("Tools", listOf(
            OmarchyShortcut("Apps", "meta+alt+space", "Super + Alt + Space", opensKeyboard = true),
            OmarchyShortcut("Files", "meta+shift+f", "Super + Shift + F"),
            OmarchyShortcut("Editor", "meta+shift+n", "Super + Shift + N"),
            OmarchyShortcut("Clipboard history", "meta+ctrl+v", "Super + Ctrl + V"),
            OmarchyShortcut("Emojis", "meta+ctrl+e", "Super + Ctrl + E"),
            OmarchyShortcut("Capture menu", "meta+ctrl+c", "Super + Ctrl + C"),
            OmarchyShortcut("Keybindings", "meta+k", "Super + K", opensKeyboard = true),
        )),
    )
    val additionalGroups get() = groups.drop(1)
    val editing = listOf("ctrl+c", "ctrl+v", "ctrl+a", "enter", "escape", "tab")
    val workspaceActions get() = listOf(moveWindow) + desktops
    val all = groups.flatMap { it.shortcuts } + desktops + moveWindow + navigationKeys
    fun opensKeyboard(key: String) = all.firstOrNull { it.key == key }?.opensKeyboard == true
}
