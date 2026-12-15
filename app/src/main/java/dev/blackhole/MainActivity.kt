package dev.blackhole

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update

private val lavender = Color(0xFFC6B5FF)
private val mint = Color(0xFF65E2C8)
private val ink = Color(0xFF101016)
private val muted = Color(0xFFB9B7C9)
private val panel = Color(0xFF1C1C27)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                background = ink, surface = ink, primary = lavender, onPrimary = Color(0xFF2E185F),
                secondary = mint, secondaryContainer = Color(0xFF403563),
                onSecondaryContainer = Color.White, surfaceVariant = panel
            )) { Home() }
        }
    }
}

private val importer = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Composable
private fun Home() {
    val ctx = LocalContext.current
    val clips by Queue.clips.collectAsState()
    val busy by Queue.busy.collectAsState()
    val config by Queue.settings.collectAsState()
    val pick = rememberLauncherForActivityResult(OpenMultipleDocuments()) { files ->
        val app = ctx.applicationContext
        val fresh = files.distinct().filter { uri -> Queue.clips.value.none { it.uri == uri } }
        Queue.clips.update { it + fresh.map { uri -> Clip(uri, "Reading…") } }
        importer.launch { fresh.forEach { uri -> Queue.replace(app.inspect(uri)) } }
    }
    val permission = rememberLauncherForActivityResult(RequestPermission()) {}
    val pending = clips.filter { it.source != null && it.output == null }
    val reading = clips.any { it.status == "Reading video…" }
    val invalid = runCatching { config.plan(Source(1920, 1080, 1.0, 30, true, 0)) }.exceptionOrNull()
    val done = clips.count { it.output != null }
    val add = { pick.launch(arrayOf("video/*")) }
    Scaffold(bottomBar = {
        Surface(color = panel, shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)) {
            Column(Modifier.navigationBarsPadding().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (invalid != null) Text(invalid.message.orEmpty(), color = MaterialTheme.colorScheme.error)
                Button(onClick = {
                    val service = Intent(ctx, EncodeService::class.java)
                    if (busy) ctx.startService(service.setAction("stop"))
                    else if (clips.isEmpty()) add()
                    else if (Queue.busy.compareAndSet(false, true)) {
                        try {
                            ctx.startForegroundService(service)
                        } catch (e: Exception) {
                            Queue.busy.value = false
                            Toast.makeText(ctx, e.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }, enabled = busy || clips.isEmpty() || (!reading && pending.isNotEmpty() && invalid == null),
                    modifier = Modifier.fillMaxWidth().height(54.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (busy) Color(0xFFFFB3B6) else lavender)) {
                    Icon(if (busy) Icons.Default.Close else if (clips.isEmpty()) Icons.Default.Add else Icons.Default.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(when {
                        busy -> "Cancel batch  •  $done of ${clips.size} saved"
                        clips.isEmpty() -> "Choose videos"
                        reading -> "Reading videos…"
                        pending.isEmpty() -> if (done > 0) "$done saved" else "No readable videos"
                        pending.size == 1 -> "Compress video"
                        else -> "Compress ${pending.size} videos"
                    }, fontSize = 16.sp)
                }
                Spacer(Modifier.height(6.dp))
                Hint("MP4  •  Movies/Blackhole  •  Originals kept")
            }
        }
    }) { insets ->
        LazyColumn(Modifier.fillMaxSize().padding(insets).imePadding(),
            contentPadding = PaddingValues(18.dp, 12.dp, 18.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.orbit), null, Modifier.size(42.dp))
                    Text("Blackhole", fontSize = 26.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f).padding(start = 6.dp))
                    if (!busy && clips.isNotEmpty()) FilledTonalButton(onClick = add) { Text("+ Add") }
                }
            }
            if (clips.isEmpty()) item {
                Surface(onClick = add, shape = RoundedCornerShape(26.dp), color = Color(0xFF252039)) {
                    Column(Modifier.fillMaxWidth().padding(22.dp)) {
                        Text("ON DEVICE", color = mint, fontWeight = FontWeight.Bold, letterSpacing = 2.sp, fontSize = 11.sp)
                        Text("Shrink your videos", fontSize = 24.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(vertical = 6.dp))
                        Hint("Choose one clip or a whole batch. Each video gets its own size limit.")
                    }
                }
            }
            if (!busy) item {
                Controls(config) { Queue.settings.value = it }
            }
            if (clips.isNotEmpty()) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Queue  •  ${clips.size}", Modifier.weight(1f), fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    if (!busy) TextButton(onClick = { Queue.clips.value = emptyList() }) { Text("Clear queue") }
                }
            }
            items(clips, key = { it.uri.toString() }) { clip -> ClipRow(clip, busy, config) }
            if (!busy && Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                item { TextButton(onClick = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                    Text("Enable background progress notifications")
                } }
        }
    }
}

@Composable
private fun ClipRow(clip: Clip, busy: Boolean, config: Settings) {
    val ctx = LocalContext.current
    fun open(uri: Uri, share: Boolean) {
        val action = if (share) Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
        } else Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
        action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { ctx.startActivity(if (share) Intent.createChooser(action, "Share video") else action) }
            .onFailure { Toast.makeText(ctx, "No compatible app found", Toast.LENGTH_SHORT).show() }
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(clip.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold)
            if (!busy) IconButton(onClick = { Queue.clips.update { list -> list.filterNot { it.uri == clip.uri } } }) {
                Icon(Icons.Default.Close, "Remove from queue")
            }
        }
        clip.source?.let { src ->
            Hint("${src.width} × ${src.height}  •  ${src.seconds.toInt()} s  •  ${bytes(src.bytes)}")
            if (!busy && clip.output == null) {
                val plan = runCatching { config.plan(src) }
                Hint(plan.fold({ p ->
                    val mode = if (config.software && !p.fixed) "CRF ${config.crf}" else "${p.rate} kb/s"
                    "Output  ${p.width} × ${p.height}  •  $mode"
                }, { it.message.orEmpty() }))
            }
        }
        Text(clip.status, color = if (clip.output != null) mint else lavender, fontSize = 14.sp)
        if (busy && clip.progress in 1..99)
            LinearProgressIndicator(progress = { clip.progress / 100f }, modifier = Modifier.fillMaxWidth())
        clip.output?.let { uri ->
            Row {
                TextButton(onClick = { open(uri, false) }) { Text("Play") }
                TextButton(onClick = { open(uri, true) }) { Text("Share") }
            }
        }
    }
}

@Composable
fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(22.dp), color = panel) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

@Composable
fun Hint(text: String) = Text(text, color = muted, fontSize = 13.sp, lineHeight = 18.sp)
