package io.omaremote.android

import android.content.Context
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private fun readCustomShortcuts(raw: String?): List<CustomShortcut> {
    if (raw == null) return initialCustomShortcuts(null)
    require(raw.length <= 16_384)
    val root = JSONObject(raw)
    require(root.getInt("version") == 1)
    val items = root.getJSONArray("items")
    require(items.length() <= MAX_CUSTOM_SHORTCUTS)
    val result = mutableListOf<CustomShortcut>()
    for (index in 0 until items.length()) {
        val item = items.getJSONObject(index)
        val shortcut = CustomShortcut(item.getString("id"), item.getString("name"), item.getString("chord"))
        require(shortcut.id.length in 1..64 && result.none { it.id == shortcut.id })
        require(customShortcutError(shortcut.name, shortcut.chord, result, null) == null)
        result.add(shortcut.copy(name = shortcut.name.trim(), chord = checkNotNull(canonicalShortcutChord(shortcut.chord))))
    }
    return result
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun CustomShortcutMenu(context: Context, enabled: Boolean, onShortcut: (String) -> Unit) {
    val preferences = remember(context) { context.getSharedPreferences("omaremote", Context.MODE_PRIVATE) }
    val loaded = remember(preferences) { runCatching { readCustomShortcuts(preferences.getString("custom_shortcuts_v1", null)) } }
    var shortcuts by remember { mutableStateOf(loaded.getOrDefault(emptyList())) }
    var editor by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var chord by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    fun save(items: List<CustomShortcut>) {
        val array = JSONArray()
        items.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("chord", it.chord)) }
        preferences.edit().putString("custom_shortcuts_v1", JSONObject().put("version", 1).put("items", array).toString()).apply()
        shortcuts = items
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Custom shortcuts", style = MaterialTheme.typography.titleMedium)
        Text("Named key combinations saved on this phone. They use your host’s current bindings.", style = MaterialTheme.typography.bodySmall)
        if (loaded.isFailure) Text("Saved shortcuts could not be read. Existing data has been kept.", color = MaterialTheme.colorScheme.error)
        shortcuts.forEach { shortcut ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                FilledTonalButton(shape = OmaremoteButtonShape, enabled = enabled, onClick = { onShortcut(shortcut.chord) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "Send custom shortcut ${shortcut.name}" }) {
                    Column { Text(shortcut.name); Text(shortcutChordLabel(shortcut.chord), style = MaterialTheme.typography.labelSmall) }
                }
                TextButton(shape = OmaremoteButtonShape, onClick = {
                    editingId = shortcut.id; name = shortcut.name; chord = shortcutChordLabel(shortcut.chord); error = null; editor = true
                }, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Edit custom shortcut ${shortcut.name}" }) { Text("Edit") }
            }
        }
        TextButton(shape = OmaremoteButtonShape, enabled = loaded.isSuccess && shortcuts.size < MAX_CUSTOM_SHORTCUTS, onClick = {
            editingId = null; name = ""; chord = ""; error = null; editor = true
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Add custom shortcut") }
    }
    if (editor) AlertDialog(onDismissRequest = { editor = false },
        // Give the dialog a stable full-window inset boundary. A wrap-content
        // window can otherwise measure the action row underneath the IME.
        modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()
            .padding(horizontal = 24.dp, vertical = 8.dp)
            .wrapContentSize(Alignment.Center),
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        title = { Text(if (editingId == null) "New shortcut" else "Edit shortcut") },
        text = {
            Column(Modifier.semantics { testTagsAsResourceId = true }.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it.take(40); error = null }, label = { Text("Shortcut name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("custom-shortcut-name"))
                OutlinedTextField(value = chord, onValueChange = { chord = it.take(120); error = null }, label = { Text("Key combination") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("custom-shortcut-keys"))
                Text("Example: Super + Ctrl + T. Also supports letters, numbers, F1–F12, arrows, Enter, Escape, and navigation keys.", style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (editingId != null) TextButton(shape = OmaremoteButtonShape, onClick = {
                    save(shortcuts.filterNot { it.id == editingId }); editor = false
                }) { Text("Delete shortcut") }
            }
        },
        confirmButton = { TextButton(shape = OmaremoteButtonShape, onClick = {
            error = customShortcutError(name, chord, shortcuts, editingId)
            if (error == null) {
                val item = CustomShortcut(editingId ?: UUID.randomUUID().toString(), name.trim(), checkNotNull(canonicalShortcutChord(chord)))
                save(if (editingId == null) shortcuts + item else shortcuts.map { if (it.id == editingId) item else it })
                editor = false
            }
        }) { Text("Save shortcut") } },
        dismissButton = { TextButton(shape = OmaremoteButtonShape, onClick = { editor = false }) { Text("Cancel") } })
}
