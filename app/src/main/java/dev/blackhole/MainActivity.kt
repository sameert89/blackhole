package dev.blackhole

import android.content.*
import android.net.Uri
import android.os.*
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update

val accent = Color(0xFF79EDD0)
val ink = Color(0xFF0F1415)
val muted = Color(0xFFB1C1BF)
val panel = Color(0xFF1B2324)
val warning = Color(0xFFFFBE88)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Recovery.restore(this)
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        Queue.settings.update { it.copy(besideSource = prefs.getBoolean("besideSource", true), smallerOnly = prefs.getBoolean("smallerOnly", true),
            folder = prefs.getString("folder", "").orEmpty(),
            pattern = prefs.getString("pattern", "{name}_BH").orEmpty()) }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                background = ink, surface = ink, primary = accent, onPrimary = ink,
                secondary = accent, secondaryContainer = Color(0xFF224941),
                onSecondaryContainer = accent, surfaceVariant = panel, onSurfaceVariant = muted
            )) { Home() }
        }
    }
}

private val importer = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Home() {
    val ctx = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(if (Queue.busy.value || Queue.clips.value.any { it.active }) 1 else 0) }
    val draft by Queue.draft.collectAsState()
    val clips by Queue.clips.collectAsState()
    val busy by Queue.busy.collectAsState()
    val stopping by Queue.stopping.collectAsState()
    val config by Queue.settings.collectAsState()
    var overwrite by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var cancel by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Uri?>(null) }
    var networkOpen by remember { mutableStateOf(false) }
    fun selectVideos(files: List<Uri>) {
        val app = ctx.applicationContext
        val fresh = files.distinct().filter { uri ->
            Queue.draft.value.none { it.uri == uri } && Queue.clips.value.none { it.uri == uri && it.active }
        }
        if (files.isNotEmpty() && fresh.isEmpty()) Toast.makeText(ctx,
            "These videos are already selected or in the queue.", Toast.LENGTH_LONG).show()
        val placeholders = fresh.map { Clip(it, "Reading video…") }
        Queue.draft.update { it + placeholders }
        importer.launch {
            for (item in placeholders) {
                val result = app.inspect(item.uri)
                Queue.draft.update { list -> list.map { if (it === item) result else it } }
            }
        }
    }
    val pick = rememberLauncherForActivityResult(OpenMultipleDocuments()) { selectVideos(it) }
    val add: () -> Unit = { pick.launch(arrayOf("video/*")) }
    val sortedDraft = remember(draft) { draft.sortedByOriginalSize() }
    val sortedClips = remember(clips) { clips.sortedByOriginalSize() }
    val count = clips.count { it.active }
    val excluded = draft.count { it.source?.let(config::skipInput) == true }
    val planned = remember(draft, config) {
        runCatching {
            draft.sumOf {
                val src = requireNotNull(it.source)
                if (config.skipInput(src)) 0L else config.estimate(src)
            }
        }
    }
    fun launch(items: List<Clip>, settings: Settings, replace: Boolean): Boolean {
        if (Queue.stopping.value) return false
        val wasBusy = Queue.busy.value
        items.forEach { clip ->
            if (clip.uri.network || clip.source?.let(settings::skipInput) == true) return@forEach
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(clip.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (replace) ctx.contentResolver.takePersistableUriPermission(clip.uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        }
        Queue.enqueue(items, settings, replace)
        Recovery.save(ctx)
        Queue.busy.value = true
        return try {
            ctx.startForegroundService(Intent(ctx, EncodeService::class.java))
            tab = 1
            true
        } catch (e: Exception) {
            Queue.busy.value = wasBusy
            Queue.clips.update { list -> list.filterNot { job -> job.phase == Phase.WAITING && items.any { it.uri == job.uri } } }
            Recovery.save(ctx)
            Toast.makeText(ctx, "Android could not start compression. Check background permissions.", Toast.LENGTH_LONG).show()
            false
        }
    }
    fun submit() {
        if (launch(draft, config, overwrite)) {
            Queue.draft.value = emptyList()
            overwrite = false
            expanded = false
        }
        confirm = false
    }
    val composeScroll = rememberLazyListState()
    val queueScroll = rememberLazyListState()
    val labels = listOf("Compress", "Queue", "Settings")
    val icons = listOf(Icons.Rounded.VideoFile, Icons.Rounded.QueuePlayNext, Icons.Rounded.Settings)
    BackHandler(tab != 0) { tab = 0 }
    Scaffold(bottomBar = {
        Column(Modifier.imePadding().background(ink)) {
            if (tab == 0 && draft.isNotEmpty()) {
                if (excluded > 0) Text("Skipping $excluded of ${draft.size} · No estimated savings", Modifier.padding(horizontal = 20.dp), color = warning)
                if (overwrite) Text("Blackhole will replace writable MP4 files.", Modifier.padding(horizontal = 20.dp), color = warning)
                Button(onClick = { if (overwrite) confirm = true else submit() },
                    enabled = !stopping && planned.isSuccess && excluded < draft.size,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp).fillMaxWidth().heightIn(min = 54.dp)) {
                    val action = if (busy) "Add to queue" else "Start compression"
                    Text(if (draft.size == excluded) "No videos are expected to shrink"
                        else "$action (${draft.size - excluded}) · ${config.preset}", fontSize = 16.sp)
                }
            }
            NavigationBar(containerColor = panel) {
                labels.forEachIndexed { i, name ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icons[i], null) },
                        label = { Text(if (i == 1 && count > 0) "Queue ($count)" else name) })
                }
            }
        }
    }) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            when (tab) {
                0 -> LazyColumn(state = composeScroll, contentPadding = PaddingValues(18.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Image(painterResource(R.drawable.orbit), null, Modifier.size(34.dp))
                            Text("Blackhole", Modifier.padding(start = 10.dp).weight(1f),
                                fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            if (draft.isNotEmpty()) FilledTonalButton(onClick = add) { Text("Add videos") }
                        }
                    }
                    item {
                        OutlinedButton(onClick = { networkOpen = true }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.Dns, null)
                            Spacer(Modifier.width(10.dp))
                            Text("Browse SMB shares")
                        }
                    }
                    if (draft.isEmpty()) item {
                        Surface(onClick = add, color = Color(0xFF152B28), shape = RoundedCornerShape(24.dp),
                            border = BorderStroke(1.dp, Color(0xFF31564C))) {
                            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Rounded.VideoCall, null, Modifier.size(42.dp), tint = accent)
                                Title("Choose videos")
                                Hint("Select one or more videos from your device.")
                            }
                        }
                    } else {
                        if (draft.size > 2) stickyHeader {
                            Surface(color = ink) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Title("${draft.size} selected")
                                    Spacer(Modifier.weight(1f))
                                    TextButton(onClick = { expanded = !expanded }) {
                                        Text(if (expanded) "Show fewer" else "Show all")
                                    }
                                }
                            }
                        }
                        items(sortedDraft.visibleSelection(expanded), key = { it.uri.toString() }) { clip ->
                            VideoCard(clip, config, { preview = it }, {
                                Queue.draft.update { list -> list.filterNot { it.uri == clip.uri } }
                            })
                        }
                        item {
                            if (!expanded && draft.any { it.source == null }) {
                                Hint("Some videos are still loading or could not be read. Show all to see their status.")
                            }
                            if (planned.isSuccess) {
                                if (excluded > 0) Hint("Blackhole will skip $excluded of ${draft.size} videos because the estimates show no savings.")
                                if (excluded < draft.size) Title("Estimated output  ·  ${bytes(planned.getOrThrow())}")
                                Hint("Actual sizes depend on the video content and encoder.")
                            } else if (draft.none { it.source == null }) {
                                Text(planned.exceptionOrNull()?.message.orEmpty(), color = warning)
                            }
                        }
                    }
                    item { Controls(config) {
                        Queue.settings.value = it.copy(folder = config.folder, pattern = config.pattern,
                            smallerOnly = config.smallerOnly, besideSource = config.besideSource)
                    } }
                    item { Output(config, draft.firstOrNull()?.name ?: "Holiday.mp4", overwrite, draft.any { it.uri.network }, draft.any { !it.uri.network }) { overwrite = it } }
                }
                1 -> LazyColumn(state = queueScroll, contentPadding = PaddingValues(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Queue", Modifier.weight(1f), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            FilledTonalButton(onClick = { tab = 0 }) { Text("Add videos") }
                        }
                    }
                    item { Dashboard(clips) }
                    if (!busy && count > 0) item {
                        Button(onClick = { launch(emptyList(), config, false) }) { Text("Resume queue") }
                    }
                    if (clips.isEmpty()) item { Hint("Your queue is empty. Choose videos on the Compress tab.") }
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            if (busy) TextButton(onClick = { cancel = true }, enabled = !stopping) {
                                Text(if (stopping) "Cancelling…" else "Cancel queue", color = warning)
                            }
                            if (clips.any { !it.active }) TextButton(onClick = {
                                Queue.clips.update { list -> list.filter { it.active } }
                            }) { Text("Clear history") }
                        }
                    }
                    items(sortedClips, key = { it.uri.toString() }) { job ->
                        VideoCard(job, job.config, { preview = it }, {
                            Queue.clips.update { list -> list.filterNot { it.uri == job.uri && it.phase != Phase.RUNNING } }
                            Recovery.save(ctx)
                        }, retry = {
                            if (!job.overwrite) launch(listOf(job), job.config, false)
                            else {
                                Toast.makeText(ctx, "Choose the original again to confirm replacement.", Toast.LENGTH_LONG).show()
                                tab = 0
                            }
                        }, cancelWaiting = {
                            Queue.cancelWaiting(job.uri)
                            Recovery.save(ctx)
                        })
                    }
                }
                else -> Preferences()
            }
        }
    }
    if (networkOpen) NetworkBrowser({ networkOpen = false }) {
        networkOpen = false
        selectVideos(it)
    }
    StartupPermissions()
    preview?.let { uri -> Player(uri) { preview = null } }
    if (confirm) Confirmation("Replace original videos?",
        "Blackhole will overwrite writable MP4 files in this selection. This cannot be undone. SMB replacements use a verified upload and server rename without keeping a backup. Local backups require extra space. Other formats are saved as copies.",
        "Replace originals", { confirm = false }, ::submit)
    if (cancel) Confirmation("Cancel the queue?", "Blackhole will stop active and waiting jobs. Files already saved will remain on your device.",
        "Cancel queue", { cancel = false }) {
        cancel = false
        ctx.startService(Intent(ctx, EncodeService::class.java).setAction("stop"))
    }
}

@Composable
fun Confirmation(title: String, message: String, action: String, dismiss: () -> Unit, accept: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = accept) { Text(action, color = warning) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Go back") } })
}

@Composable
fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(22.dp), color = panel) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
    }
}

@Composable
fun Title(text: String) = Text(text, fontSize = 19.sp, fontWeight = FontWeight.Bold)

@Composable
fun Hint(text: String) = Text(text, color = muted, fontSize = 14.sp, lineHeight = 20.sp)

val Clip.active get() = phase == Phase.WAITING || phase == Phase.RUNNING
