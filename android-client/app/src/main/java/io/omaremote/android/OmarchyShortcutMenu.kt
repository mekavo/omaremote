package io.omaremote.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** Small native controls with progressive disclosure, inside the session scroll. */
@Composable
internal fun OmarchyShortcutMenu(enabled: Boolean, groups: List<ShortcutGroup> = ShortcutCatalog.groups, onShortcut: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (groups == ShortcutCatalog.groups) "Omarchy shortcuts" else "More shortcuts", style = MaterialTheme.typography.titleMedium)
        Text("Uses Omarchy defaults. Custom bindings may differ.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        groups.forEach { group ->
            var expanded by rememberSaveable(group.title) { mutableStateOf(group.title == "Essentials") }
            TextButton(shape = OmaremoteButtonShape, onClick = { expanded = !expanded },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                    contentDescription = "${group.title} shortcuts"
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(group.title, style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f))
                    Text(if (expanded) "−" else "+", modifier = Modifier.padding(start = 12.dp))
                }
            }
            if (expanded) group.shortcuts.forEach { shortcut ->
                FilledTonalButton(shape = OmaremoteButtonShape, onClick = { onShortcut(shortcut.chord) }, enabled = enabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                        contentDescription = "Send ${shortcut.label} (${shortcut.keys})"
                    }) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(shortcut.label, style = MaterialTheme.typography.labelLarge)
                        Text(shortcut.keys, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}
