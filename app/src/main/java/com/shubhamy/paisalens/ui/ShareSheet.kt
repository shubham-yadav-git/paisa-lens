package com.shubhamy.paisalens.ui

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.shubhamy.paisalens.MainActivity
import com.shubhamy.paisalens.R
import com.shubhamy.paisalens.core.ShareContent
import com.shubhamy.paisalens.core.ShareOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Its own class, so it can't clash with a FileProvider a library declares. */
class ShareFileProvider : FileProvider(R.xml.share_paths)

/** Pictures waiting to be read by the app the user picked. */
object ShareFiles {
    private const val KEEP_MS = 60 * 60 * 1000L
    private fun dir(ctx: Context) = File(ctx.cacheDir, "shared")

    /** Removes old pictures. Recent ones stay: the other app may still be reading them. */
    fun clean(ctx: Context, all: Boolean = false) {
        val now = System.currentTimeMillis()
        dir(ctx).listFiles()?.forEach { if (all || now - it.lastModified() > KEEP_MS) it.delete() }
    }

    fun save(ctx: Context, b: Bitmap): Uri {
        clean(ctx)
        val f = File(dir(ctx).apply { mkdirs() }, "PaisaLens-${System.currentTimeMillis()}.png")
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return FileProvider.getUriForFile(ctx, "${ctx.packageName}.share", f)
    }
}

/** Shows exactly what will be sent, lets the user add to it, then hands it to the app they pick. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareSheet(build: (ShareOptions) -> ShareContent, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf(ShareOptions()) }
    var asImage by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val content = build(options)
    val picture = remember(content) { ShareCard.render(ctx, content) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text("Share", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("This is exactly what will be sent.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                SegmentedButton(asImage, { asImage = true }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Image") }
                SegmentedButton(!asImage, { asImage = false }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Text") }
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    if (asImage) Image(picture.asImageBitmap(), content.asText(), Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
                    else Text(content.asText(), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
                // A switch only shows when it would change something.
                @Composable fun toggle(label: String, on: Boolean, set: (Boolean) -> ShareOptions) {
                    if (build(set(true)) == build(set(false))) return
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f)); Switch(on, { options = set(it) })
                    }
                }
                toggle("Show account", options.account) { options.copy(account = it) }
                toggle("Show reference number", options.reference) { options.copy(reference = it) }
                toggle("Show my note", options.note) { options.copy(note = it) }
                toggle("Show full phone numbers and UPI IDs", options.fullIds) { options.copy(fullIds = it) }
            }
            if (failed) Text("Couldn't share this. Try again.", Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error)
            Button(enabled = !busy, modifier = Modifier.fillMaxWidth().padding(top = 16.dp), onClick = {
                busy = true; failed = false
                scope.launch {
                    val sent = runCatching {
                        val send = Intent(Intent.ACTION_SEND)
                        if (asImage) {
                            val uri = withContext(Dispatchers.IO) { ShareFiles.save(ctx, picture) }
                            send.setType("image/png").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            send.clipData = ClipData.newRawUri(null, uri)
                        } else send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, content.asText())
                        // Paisa Lens reads shared text as an order, so it leaves itself out of the list.
                        ctx.startActivity(Intent.createChooser(send, null)
                            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(ctx, MainActivity::class.java))))
                    }.isSuccess
                    busy = false
                    if (sent) onDismiss() else failed = true
                }
            }) { Icon(Icons.Default.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Share") }
        }
    }
}
