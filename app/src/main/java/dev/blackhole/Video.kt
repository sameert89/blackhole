package dev.blackhole

import android.content.Intent
import android.net.Uri
import android.util.Size
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*

@Composable
fun VideoCard(clip: Clip, config: Settings, preview: (Uri) -> Unit, remove: () -> Unit,
              retry: (() -> Unit)? = null, cancelWaiting: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val uri = clip.output ?: clip.uri
    val image by produceState<ImageBitmap?>(null, uri, clip.output) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (uri.network) {
                    val reader = android.media.MediaMetadataRetriever()
                    try {
                        reader.setDataSource(ctx, uri)
                        reader.getScaledFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            288, 216)?.asImageBitmap()
                    } finally { reader.release() }
                } else ctx.contentResolver.loadThumbnail(uri, Size(288, 216), null).asImageBitmap()
            }.getOrNull()
        }
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(88.dp, 72.dp).clip(RoundedCornerShape(12.dp)).background(ink)
                .clickable { preview(uri) }, contentAlignment = Alignment.Center) {
                image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                Icon(Icons.Rounded.PlayCircle, "Preview ${clip.name}", Modifier.size(34.dp)
                    .background(Color.Black.copy(alpha = .45f), RoundedCornerShape(50)), tint = Color.White)
            }
            Column(Modifier.weight(1f).clickable { preview(uri) }) {
                Text(clip.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                clip.source?.let {
                    Hint("${it.width} × ${it.height} · ${duration(it.seconds.toLong())}")
                    Hint("Original · ${bytes(it.bytes)}")
                }
            }
            if (clip.phase != Phase.RUNNING && clip.phase != Phase.WAITING) IconButton(onClick = remove) {
                Icon(Icons.Rounded.Close, "Remove from list")
            }
        }
        if (clip.uri.network) Hint("SMB · " + clip.uri.remote().path.replace('\\', '/'))
        if (clip.phase != Phase.DRAFT && clip.phase != Phase.SKIPPED) Hint("${config.preset} · " +
            (if (clip.overwrite) "Replace where possible" else if (clip.uri.network && config.besideSource) "SMB source folder" else config.folderLabel()))
        if (clip.active || clip.phase == Phase.DRAFT) clip.source?.let { src ->
            if (config.skipInput(src)) {
                Text("Will skip · Estimated size ${bytes(config.estimate(src))}", color = warning)
                return@let
            }
            runCatching { config.estimate(src) }.getOrNull()?.let {
                Text("Estimated size · ${bytes(it)}", color = accent)
            }
        }
        if (clip.phase == Phase.RUNNING) {
            if (clip.indeterminate) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { clip.progress / 100f }, modifier = Modifier.fillMaxWidth())
            Text(if (clip.indeterminate) clip.status else "${clip.status} · ${clip.progress}% of this step")
            Remaining(clip)
        } else if (clip.phase != Phase.DRAFT || clip.source == null) {
            Text(clip.status, color = if (clip.output != null) accent else if (clip.phase == Phase.FAILED) warning else muted)
        }
        if (clip.phase == Phase.WAITING && cancelWaiting != null) {
            TextButton(onClick = cancelWaiting) { Text("Cancel this video") }
        }
        if (clip.phase == Phase.FAILED && retry != null) TextButton(onClick = retry) { Text("Try again") }
        clip.output?.let { result ->
            Row {
                TextButton(onClick = { preview(result) }) { Text("Play output") }
                TextButton(onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "video/mp4"
                        putExtra(Intent.EXTRA_STREAM, result)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(intent, "Share video"))
                }) { Text("Share") }
            }
        }
    }
}

@Composable
fun Player(uri: Uri, close: () -> Unit) {
    var error by remember(uri) { mutableStateOf(false) }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Title("Preview")
                IconButton(onClick = close) { Icon(Icons.Rounded.Close, "Close preview") }
            }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                if (error) Text("Android cannot preview this format.", Modifier.padding(24.dp))
                else AndroidView(factory = { context ->
                    VideoView(context).apply {
                        setMediaController(MediaController(context).also { it.setAnchorView(this) })
                        setOnErrorListener { _, _, _ -> error = true; true }
                        setOnPreparedListener { start() }
                        setVideoURI(uri)
                    }
                }, onRelease = { it.stopPlayback() }, update = {})
            }
        }
    }
}
