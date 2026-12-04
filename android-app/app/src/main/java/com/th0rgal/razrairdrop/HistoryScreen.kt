package com.th0rgal.razrairdrop

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Size
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.th0rgal.razrairdrop.ui.theme.LocalOrbPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Helpers to open received files / the download folder without storage permissions. */
object FileActions {
    private fun storagePath(p: String) = p
        .replaceFirst(Regex("^/sdcard/"), "/storage/emulated/0/")
        .replaceFirst(Regex("^/data/media/0/"), "/storage/emulated/0/")

    fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"

    /** MediaStore uri for a file the app owns (airdropd hands received files to the app). */
    fun mediaUri(ctx: Context, path: String): Uri? = runCatching {
        val coll = MediaStore.Files.getContentUri("external")
        ctx.contentResolver.query(
            coll, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DATA}=?", arrayOf(storagePath(path)), null,
        )?.use { c -> if (c.moveToFirst()) Uri.withAppendedPath(coll, c.getLong(0).toString()) else null }
    }.getOrNull()

    suspend fun thumbnail(ctx: Context, path: String): Bitmap? = withContext(Dispatchers.IO) {
        val mime = mimeOf(path)
        if (!mime.startsWith("image/") && !mime.startsWith("video/")) return@withContext null
        val uri = mediaUri(ctx, path) ?: return@withContext null
        runCatching { ctx.contentResolver.loadThumbnail(uri, Size(160, 160), null) }.getOrNull()
    }

    fun open(ctx: Context, path: String) {
        val uri = mediaUri(ctx, path)
        if (uri == null) {
            Toast.makeText(ctx, "File not available (moved, deleted or not indexed yet)", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeOf(path))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show()
        }
    }

    fun openFolder(ctx: Context, dir: String) {
        val rel = storagePath(dir).removePrefix("/storage/emulated/0/").trim('/')
        val docUri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$rel")
        val attempts = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR),
            Intent().setClassName("com.android.fileexplorer", "com.android.fileexplorer.activity.FileActivity")
                .putExtra("explorer_path", storagePath(dir)),
            Intent(Intent.ACTION_VIEW, docUri),
        )
        for (i in attempts) {
            try {
                ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
                return
            } catch (_: Exception) {
            }
        }
        Toast.makeText(ctx, "Files are in ${storagePath(dir)}", Toast.LENGTH_LONG).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(downloadDir: String, onBack: () -> Unit) {
    val palette = LocalOrbPalette.current
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { HistoryStore.load(ctx) }
    val entries by HistoryStore.entries.collectAsState()
    var confirmClear by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<HistoryEntry?>(null) }
    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = palette.fgStrong)
            }
            Text("History", style = MaterialTheme.typography.titleLarge, color = palette.fgStrong)
        }
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FilledTonalButton(onClick = { FileActions.openFolder(ctx, downloadDir) }) {
                Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Open folder")
            }
            FilledTonalButton(onClick = { confirmClear = true }, enabled = entries.isNotEmpty()) {
                Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Delete history")
            }
        }
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No transfers yet", color = palette.fgMuted)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(entries, key = { it.id }) { e ->
                    HistoryRow(e, downloadDir, onInfo = { info = e })
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Delete history?") },
            text = { Text("This only clears the list. Received files stay in your Download folder.") },
            confirmButton = {
                TextButton(onClick = { HistoryStore.clear(ctx); confirmClear = false }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
    info?.let { e ->
        AlertDialog(
            onDismissRequest = { info = null },
            title = { Text(if (e.incoming) "Received" else "Sent") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${if (e.incoming) "From" else "To"}: ${e.peer}")
                    Text("Time: ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(e.time))}")
                    Text("Status: ${e.status.name.lowercase().replaceFirstChar { it.uppercase() }}${if (e.detail.isNotBlank()) " – ${e.detail}" else ""}")
                    if (e.totalSize > 0) Text("Size: ${Formatter.formatShortFileSize(ctx, e.totalSize)}")
                    e.files.forEach { f -> Text("• ${f.path ?: f.name}", style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(onClick = { info = null }) { Text("OK") } },
        )
    }
}

@Composable
private fun HistoryRow(e: HistoryEntry, downloadDir: String, onInfo: () -> Unit) {
    val palette = LocalOrbPalette.current
    val ctx = LocalContext.current
    val firstPath = e.files.firstOrNull { it.path != null }?.path
    var menu by remember { mutableStateOf(false) }
    val thumb by produceState<Bitmap?>(initialValue = null, firstPath, e.status) {
        value = if (firstPath != null && e.status == HistoryEntry.Status.DONE) FileActions.thumbnail(ctx, firstPath) else null
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = firstPath != null) { firstPath?.let { FileActions.open(ctx, it) } }
            .padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).background(palette.surfaceHover),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = thumb
            if (bmp != null) {
                Image(bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Icon(iconFor(e), contentDescription = null, tint = palette.fgMuted)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            val more = if (e.files.size > 1) "  (+${e.files.size - 1})" else ""
            Text(e.title + more, color = palette.fgStrong, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            val when_ = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(e.time))
            val size = if (e.totalSize > 0) " · ${Formatter.formatShortFileSize(ctx, e.totalSize)}" else ""
            val arrow = if (e.incoming) "↓" else "↑"
            Text("$arrow $when_$size · ${e.peer}", color = palette.fgMuted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            when (e.status) {
                HistoryEntry.Status.ACTIVE -> {
                    Spacer(Modifier.height(4.dp))
                    if (e.progress in 0..100) {
                        LinearProgressIndicator(progress = { e.progress / 100f }, modifier = Modifier.fillMaxWidth().height(4.dp), color = palette.blue)
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp), color = palette.blue)
                    }
                    val d = listOfNotNull(e.progress.takeIf { it in 0..100 }?.let { "$it%" }, e.detail.takeIf { it.isNotBlank() }).joinToString(" · ")
                    if (d.isNotBlank()) Text(d, color = palette.fgMuted, style = MaterialTheme.typography.labelSmall)
                }
                HistoryEntry.Status.FAILED -> Text("Failed${if (e.detail.isNotBlank()) ": ${e.detail}" else ""}", color = palette.red, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                HistoryEntry.Status.CANCELLED -> Text("Cancelled", color = palette.amber, style = MaterialTheme.typography.labelSmall)
                HistoryEntry.Status.DONE -> Unit
            }
        }
        if (e.status == HistoryEntry.Status.ACTIVE) {
            Spacer(Modifier.width(4.dp))
            FilledTonalIconButton(
                onClick = {
                    if (e.incoming) {
                        AirDropBroadcastReceiver.cancelReceiveNow(ctx, e.id)
                    } else {
                        AirDropTransferService.requestCancel(ctx, e.id)
                    }
                },
                modifier = Modifier.size(36.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = palette.red.copy(alpha = 0.16f),
                    contentColor = palette.red,
                ),
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Cancel transfer", modifier = Modifier.size(18.dp))
            }
        }
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Rounded.MoreVert, contentDescription = "More", tint = palette.fgMuted)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (e.status == HistoryEntry.Status.ACTIVE) {
                    DropdownMenuItem(
                        text = { Text("Cancel transfer", color = palette.red) },
                        onClick = {
                            menu = false
                            if (e.incoming) {
                                AirDropBroadcastReceiver.cancelReceiveNow(ctx, e.id)
                            } else {
                                AirDropTransferService.requestCancel(ctx, e.id)
                            }
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Open file") }, enabled = firstPath != null,
                    onClick = { menu = false; firstPath?.let { FileActions.open(ctx, it) } },
                )
                DropdownMenuItem(
                    text = { Text("Show in folder") },
                    onClick = { menu = false; FileActions.openFolder(ctx, firstPath?.let { File(it).parent } ?: downloadDir) },
                )
                DropdownMenuItem(text = { Text("Information") }, onClick = { menu = false; onInfo() })
                DropdownMenuItem(text = { Text("Delete from history") }, onClick = { menu = false; HistoryStore.remove(ctx, e.id) })
            }
        }
    }
}

private fun iconFor(e: HistoryEntry): ImageVector {
    val name = e.files.firstOrNull()?.name ?: e.title
    val mime = FileActions.mimeOf(name)
    return when {
        name.startsWith("http", true) -> Icons.Rounded.Link
        mime.startsWith("image/") -> Icons.Rounded.Image
        mime.startsWith("video/") -> Icons.Rounded.Movie
        mime.startsWith("audio/") -> Icons.Rounded.MusicNote
        e.incoming -> Icons.Rounded.Download
        else -> Icons.Rounded.Upload
    }
}
