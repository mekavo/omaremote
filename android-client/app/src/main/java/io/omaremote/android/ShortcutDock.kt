package io.omaremote.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal fun dockUsesSingleRow(widthDp: Float, heightDp: Float): Boolean =
    widthDp >= 1000f || heightDp < 200f || widthDp > heightDp * 1.3f

internal fun dockButtonWidth(availableDp: Float, count: Int, minimumDp: Float): Float =
    if (count <= 0) minimumDp else ((availableDp - 4f * (count - 1)) / count).coerceAtLeast(minimumDp)

/** Reserve an actual action viewport when utility controls exceed a narrow
 * window. Only the first row scrolls as a whole at those widths. */
internal fun dockActionRowWidth(availableDp:Float,singleRow:Boolean):Float =
    availableDp.coerceAtLeast((if(singleRow)6 else 4)*52f+96f)

/** Bottom-snapped overlay: never changes the host display or video geometry. */
@Composable
internal fun ShortcutDock(visible: Boolean, expanded: Boolean, onCustomShortcuts: () -> Unit, onControls: () -> Unit, onExpand: () -> Unit, inputReady: Boolean, onHide: () -> Unit,
    inputMode: String, onInputMode: () -> Unit, onShortcut: (String) -> Unit, keyboardVisible: Boolean, onKeyboard: () -> Unit, modifier: Modifier = Modifier) {
    var arrowKeys by rememberSaveable { mutableStateOf(false) }
    if (!visible) return
    if (!expanded) {
        Row(modifier.navigationBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
            MouseModeButton(inputMode, inputReady, onInputMode)
            Box(Modifier.width(72.dp).height(48.dp)
                .clickable(role = Role.Button, onClickLabel = "Show shortcut dock", onClick = onExpand)
                .semantics { contentDescription = "Show shortcut dock" }) {
                Box(Modifier.align(Alignment.Center).width(40.dp).height(5.dp)
                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(3.dp)))
            }
        }
        return
    }
    Surface(modifier.fillMaxWidth().navigationBarsPadding()
        .semantics {contentDescription = "Omarchy shortcut dock"},
        shape = RectangleShape, color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 4.dp) {
        BoxWithConstraints {
            // The parent already excludes IME space. Use one row when room is
            // wide, or height is scarce, to keep the remote view usable.
            val availableWidth = maxWidth.value
            val singleRow = dockUsesSingleRow(availableWidth, maxHeight.value)
            val navigation = if(arrowKeys) ShortcutCatalog.navigationKeys else ShortcutCatalog.workspaceActions
            val count = if(singleRow) ShortcutCatalog.essentials.size + navigation.size + 5 else ShortcutCatalog.essentials.size + 4
            val controlWidth = dockButtonWidth(maxWidth.value - 12f, count, 48f).dp
            Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val firstRow = if(availableWidth<280f) Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .width(dockActionRowWidth(availableWidth-12f,singleRow).dp)
                    .semantics {contentDescription="Omarchy dock controls"}
                else Modifier.fillMaxWidth()
                Row(firstRow, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (singleRow) MouseModeButton(inputMode, inputReady, onInputMode)
                    DockRow(if (singleRow) {
                        if(arrowKeys) navigation + ShortcutCatalog.essentials else ShortcutCatalog.essentials + navigation
                    } else ShortcutCatalog.essentials,
                        inputReady, onShortcut, Modifier.weight(1f), "Omarchy actions")
                    if(singleRow) NavigationToggle(arrowKeys, { arrowKeys = !arrowKeys }, Modifier.width(controlWidth))
                    FilledTonalButton(shape = OmaremoteButtonShape, onClick = onCustomShortcuts,
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.width(controlWidth).heightIn(min = 48.dp)
                            .semantics { contentDescription = "Custom shortcuts" }) {
                        Icon(AppSymbol.Star.vector, contentDescription = null)
                    }
                    FilledTonalButton(shape = OmaremoteButtonShape, onClick = onControls,
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.width(controlWidth).heightIn(min = 48.dp).semantics { contentDescription = "Session controls" }) {
                        Icon(AppSymbol.Settings.vector, contentDescription = null)
                    }
                    FilledTonalButton(shape = OmaremoteButtonShape, onClick = onKeyboard,
                        enabled = inputReady, contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.width(controlWidth).heightIn(min = 48.dp).semantics {
                            contentDescription = if (keyboardVisible) "Hide keyboard" else "Show keyboard"
                        }) { Icon(AppSymbol.Keyboard.vector, contentDescription = null) }
                    FilledTonalButton(shape = OmaremoteButtonShape, onClick = onHide,
                        contentPadding = PaddingValues(0.dp), modifier = Modifier.width(controlWidth).heightIn(min = 48.dp)
                            .semantics {contentDescription = "Hide shortcut dock"}) {
                        Icon(AppSymbol.ChevronDown.vector, contentDescription = null)
                    }
                }
                if (!singleRow) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    MouseModeButton(inputMode, inputReady, onInputMode)
                    NavigationToggle(arrowKeys, { arrowKeys = !arrowKeys }, Modifier.width(48.dp))
                    DockRow(navigation, inputReady, onShortcut, Modifier.weight(1f),
                        if(arrowKeys) "Arrow keys" else "Desktop shortcuts")
                }
            }
        }
    }
}

/** Current mode stays accessible when the dock is hidden, in a compact icon button. */
@Composable
private fun MouseModeButton(mode: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, shape = OmaremoteButtonShape,
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier.width(48.dp).height(48.dp).semantics {
            contentDescription = "Mouse mode: $mode. Tap to switch."
            stateDescription = mode
        }) { Icon(if (mode == "Direct touch") AppSymbol.Touch.vector else AppSymbol.Cursor.vector, contentDescription = null) }
}

@Composable
private fun NavigationToggle(arrowKeys:Boolean, onClick:()->Unit, modifier:Modifier) {
    FilledTonalButton(shape=OmaremoteButtonShape, onClick=onClick,
        contentPadding=PaddingValues(0.dp), modifier=modifier.heightIn(min=48.dp).semantics {
            contentDescription=if(arrowKeys) "Show desktop shortcuts" else "Show arrow keys"
            stateDescription=if(arrowKeys) "Arrow keys" else "Desktop shortcuts"
        }) {
        Icon(if(arrowKeys)AppSymbol.Desktop.vector else AppSymbol.ArrowKeys.vector,contentDescription=null)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DockRow(shortcuts: List<OmarchyShortcut>, inputReady: Boolean, onShortcut: (String) -> Unit,
    modifier: Modifier, description: String) {
    BoxWithConstraints(modifier) {
        val textMeasurer = rememberTextMeasurer()
        val style = MaterialTheme.typography.labelLarge
        val labelPixels = shortcuts.filter {it.icon == null}.maxOfOrNull {
            textMeasurer.measure(it.dockLabel, style = style, maxLines = 1).size.width
        } ?: 0
        val labelWidth = with(LocalDensity.current) {labelPixels.toDp().value} + 16f
        val minimum = maxOf(48f, labelWidth)
        val width = dockButtonWidth(maxWidth.value, shortcuts.size, minimum).dp
        // A long desktop strip must not leave the much shorter arrow strip
        // scrolled off-screen when its contents change (including rotation).
        val scrollState = key(shortcuts.map { it.key }) { rememberScrollState() }
        Row(Modifier.fillMaxWidth().horizontalScroll(scrollState)
            .semantics {contentDescription = description}, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            shortcuts.forEach { shortcut ->
                TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                    tooltip = { PlainTooltip { Text(shortcut.description) } },
                    state = rememberTooltipState(), modifier = Modifier.width(width)) {
                    FilledTonalButton(shape = OmaremoteButtonShape, onClick = {onShortcut(shortcut.key)},
                        enabled = inputReady, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .semantics {contentDescription = shortcut.description}) {
                            val icon = shortcut.icon
                            if (icon != null) Icon(icon.vector, contentDescription = null)
                            else Text(shortcut.dockLabel, maxLines = 1)
                        }
                }
            }
        }
    }
}
