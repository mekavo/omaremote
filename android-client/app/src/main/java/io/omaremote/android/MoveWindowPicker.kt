package io.omaremote.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Omarchy resolves these numbered slots on the focused monitor. */
internal fun workspaceMoveChord(workspace: Int, follow: Boolean): String {
    require(workspace in 1..10)
    val number = if (workspace == 10) 0 else workspace
    return if (follow) "meta+shift+$number" else "meta+shift+alt+$number"
}

@Composable
internal fun MoveWindowPicker(enabled: Boolean, onDismiss: () -> Unit, onMove: (Int, Boolean) -> Unit) {
    var follow by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move window") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Choose a workspace for the focused window. Uses your Omarchy bindings.")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("Follow window", style = MaterialTheme.typography.titleSmall)
                        Text("Switch to its destination workspace", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = follow, onCheckedChange = { follow = it }, enabled = enabled,
                        modifier = Modifier.semantics { contentDescription = "Follow window" })
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = when {
                        maxWidth >= 272.dp -> 5
                        maxWidth >= 216.dp -> 4
                        else -> 3
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        (1..10).toList().chunked(columns).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { workspace ->
                                    FilledTonalButton(shape = OmaremoteButtonShape,
                                        enabled = enabled, onClick = { onMove(workspace, follow) },
                                        contentPadding = PaddingValues(0.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                                            contentDescription = "Move window to workspace $workspace"
                                        }) { Text(workspace.toString()) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(shape = OmaremoteButtonShape, onClick = onDismiss,
                modifier = Modifier.semantics { contentDescription = "Cancel move window" }) { Text("Cancel") }
        },
    )
}
