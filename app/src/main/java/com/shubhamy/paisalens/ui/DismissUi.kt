package com.shubhamy.paisalens.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** One entry of an item's ⋮ menu. */
class MenuAction(val label: String, val icon: ImageVector? = null, val onClick: () -> Unit)

/** A ⋮ button that opens a small menu: deliberate, so nothing is hidden by a stray swipe. */
@Composable
fun OverflowMenu(actions: List<MenuAction>, contentDescription: String = "More options") {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            actions.forEach { a ->
                DropdownMenuItem(text = { Text(a.label) }, leadingIcon = a.icon?.let { { Icon(it, null) } }, onClick = { open = false; a.onClick() })
            }
        }
    }
}

/** "Delete this transaction?" confirmation, shared by the detail screen and multi-select. */
@Composable
fun DeleteTxnDialog(count: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (count == 1) "Delete this transaction?" else "Delete $count transactions?") },
        text = {
            Text(if (count == 1) "It won't come back if the same SMS or statement is read again."
                else "They won't come back if the same SMS or statements are read again.")
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A hidden thing that can be shown again. */
data class HiddenRow(val key: String, val title: String, val detail: String? = null)

/** Small "Hidden … (N)" row at the end of a list; opens a sheet to restore items. */
@Composable
fun HiddenItemsRow(label: String, rows: List<HiddenRow>, onShowAgain: (String) -> Unit) {
    if (rows.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).clickable { open = true }.padding(vertical = 12.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.VisibilityOff, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Text("$label (${rows.size})", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) HiddenSheet(label, rows, onShowAgain) { open = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HiddenSheet(title: String, rows: List<HiddenRow>, onShowAgain: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Hidden here only; nothing is deleted.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp))
            if (rows.isEmpty()) {
                Text("Nothing hidden.", Modifier.padding(vertical = 16.dp))
            }
            LazyColumn {
                items(rows, key = { it.key }) { r ->
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                        headlineContent = { Text(r.title, fontWeight = FontWeight.Medium) },
                        supportingContent = r.detail?.let { { Text(it) } },
                        trailingContent = { TextButton(onClick = { onShowAgain(r.key); if (rows.size == 1) onDismiss() }) { Text("Show again") } },
                    )
                }
            }
        }
    }
}
