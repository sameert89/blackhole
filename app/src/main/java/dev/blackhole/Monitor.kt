package dev.blackhole

import android.Manifest
import android.app.ActivityManager
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.Settings as SystemSettings
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.util.Date
import kotlin.math.*

fun duration(seconds: Long): String {
    val n = seconds.coerceAtLeast(0)
    return if (n >= 3600) "%d:%02d:%02d".format(n / 3600, n / 60 % 60, n % 60)
        else "%d:%02d".format(n / 60, n % 60)
}

private data class Reading(val saver: Boolean, val exempt: Boolean, val restricted: Boolean,
    val cpu: Int? = null, val memory: Int? = null)

@Composable
private fun readings(): Reading {
    val ctx = LocalContext.current.applicationContext
    val power = ctx.getSystemService(PowerManager::class.java)
    val activity = ctx.getSystemService(ActivityManager::class.java)
    fun read() = Reading(power.isPowerSaveMode, power.isIgnoringBatteryOptimizations(ctx.packageName),
        activity.isBackgroundRestricted)
    val state by produceState(read()) {
        var last = SystemClock.elapsedRealtime()
        var cpu = android.os.Process.getElapsedCpuTime()
        while (true) {
            delay(1500)
            val now = SystemClock.elapsedRealtime()
            val current = android.os.Process.getElapsedCpuTime()
            val use = cpuPercent(current - cpu, now - last, deviceCapacity.cores)
            val memory = withContext(Dispatchers.IO) { (Debug.getPss() / 1024).toInt() }
            value = read().copy(cpu = use, memory = memory)
            last = now
            cpu = current
        }
    }
    return state
}

private fun Clip.speed(now: Long): Double? {
    val elapsed = (now - started) / 1000.0
    if (phase != Phase.RUNNING || started == 0L || progress < 1 || elapsed < 1.0 || progress >= 99) return null
    return (source?.seconds ?: return null) * progress / 100 / elapsed
}

@Composable
fun Remaining(clip: Clip) {
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) { delay(1000); value = SystemClock.elapsedRealtime() }
    }
    clip.speed(now)?.let { rate ->
        val time = requireNotNull(clip.source).seconds * (100 - clip.progress) / 100 / rate
        Hint("About ${duration(ceil(time).toLong())} left · ${"%.1f".format(rate)}×")
    }
}

@Composable
fun Dashboard(clips: List<Clip>) {
    val state = readings()
    val allocation by Queue.allocation.collectAsState()
    val active = clips.filter { it.phase == Phase.RUNNING }
    val waiting = clips.filter { it.phase == Phase.WAITING }
    val slots = allocation.slots
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) { delay(1000); value = SystemClock.elapsedRealtime() }
    }
    val speed = active.mapNotNull { it.speed(now) }.average()
    val pending = active + waiting
    val size = pending.sumOf { job -> runCatching { job.config.estimate(requireNotNull(job.source)) }.getOrDefault(0L) }
    val ctx = LocalContext.current
    Panel {
        Title("${active.size} running  ·  ${waiting.size} waiting")
        if (pending.isNotEmpty()) {
            Hint("${allocation.reason} · Current limit: $slots")
            val combined = active.mapNotNull { it.speed(now) }
            if (combined.isNotEmpty()) {
                Text("Combined speed · ${"%.1f".format(combined.sum())}× realtime", color = accent)
            }
            Hint("Estimated output · ${bytes(size)}")
            if (speed.isFinite() && speed > 0) {
                val seconds = finishSeconds(active.map {
                    requireNotNull(it.source).seconds * (100 - it.progress) / 100 / (it.speed(now) ?: speed)
                }, waiting.map { requireNotNull(it.source).seconds / speed }, slots)
                val end = DateFormat.getTimeFormat(ctx).format(Date(System.currentTimeMillis() + (seconds * 1000).toLong()))
                Text("Estimated finish · $end", color = accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Hint("About ${duration(ceil(seconds).toLong())} left at the current speed.")
            } else Hint("The finish time will appear once encoding speed is available.")
        }
        HorizontalDivider()
        Usage(state)

    }
}

@Composable
private fun Usage(state: Reading) {
    Hint("Blackhole resource usage")
    Text("CPU  ${state.cpu?.let { "$it%" } ?: "…"}       Memory  ${state.memory?.let { "$it MiB" } ?: "…"}")
}

@Composable
private fun Battery(state: Reading) {
    val ctx = LocalContext.current
    fun open(action: String, app: Boolean = false) {
        val intent = Intent(action)
        if (app) intent.data = Uri.fromParts("package", ctx.packageName, null)
        runCatching { ctx.startActivity(intent) }.onFailure {
            if (!app) open(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, true)
        }
    }
    if (state.saver) {
        Text("Battery Saver is on.", color = warning)
        Hint("Blackhole will start one video at a time until you turn Battery Saver off.")
        TextButton(onClick = { open(SystemSettings.ACTION_BATTERY_SAVER_SETTINGS) }) { Text("Open Battery Saver") }
    }
    if (state.restricted || !state.exempt) {
        Hint("For long batches, open Battery or Battery usage in App info and select Unrestricted or No restrictions.")
        FilledTonalButton(onClick = { open(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, true) }) {
            Text("Open app battery settings")
        }
        TextButton(onClick = { open(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }) {
            Text("View battery optimizations")
        }
    } else Hint("Android has exempted Blackhole from battery optimization.")
}

@Composable
fun Preferences() {
    val ctx = LocalContext.current
    val state = readings()
    val parallel by Queue.parallel.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Settings", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        val config by Queue.settings.collectAsState()
        Panel {
            toggle("Skip videos that won’t shrink", config.smallerOnly) { enabled ->
                Queue.settings.value = config.copy(smallerOnly = enabled)
                ctx.getSharedPreferences("config", Context.MODE_PRIVATE).edit()
                    .putBoolean("smallerOnly", enabled).apply()
            }
            Hint(if (config.smallerOnly)
                "Blackhole skips videos when the estimated size is at least as large as the original. It also checks the final size before saving."
                else "Blackhole processes every video, even if the result is larger.")
        }
        Panel {
            Title("Parallel encoding")
            val auto by Queue.auto.collectAsState()
            val target by Queue.targetCpu.collectAsState()
            val allocation by Queue.allocation.collectAsState()
            val busy by Queue.busy.collectAsState()
            val preferences = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)
            val device = deviceCapacity
            toggle("Adjust jobs automatically", auto) { enabled ->
                Queue.auto.value = enabled
                preferences.edit().putBoolean("auto", enabled).apply()
            }
            if (auto) {
                Text("CPU target · $target%")
                Slider(value = target.toFloat(), onValueChange = {
                    val n = it.roundToInt()
                    Queue.targetCpu.value = n
                    preferences.edit().putInt("targetCpu", n).apply()
                }, valueRange = 40f..95f, steps = 10)
                Hint("Blackhole adds jobs while CPU usage is low. Hardware encoders may reach capacity before the CPU reaches this target.")
            } else {
                Hint("Blackhole starts jobs up to the selected limit as long as videos are waiting.")
            }
            Text("Maximum parallel videos · $parallel")
            fun setLimit(n: Int) {
                val count = n.coerceIn(1, device.maximum)
                Queue.parallel.value = count
                preferences.edit().putInt("jobs", count).apply()
            }
            if (device.maximum > 1) {
                Slider(value = parallel.toFloat(), onValueChange = { setLimit(it.roundToInt()) },
                    valueRange = 1f..device.maximum.toFloat(),
                    steps = if (device.maximum <= 32) device.maximum - 2 else 0)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { setLimit(parallel - 1) }, enabled = parallel > 1) { Text("−1") }
                    OutlinedButton(onClick = { setLimit(parallel + 1) }, enabled = parallel < device.maximum) { Text("+1") }
                    TextButton(onClick = { setLimit(device.maximum) }) { Text("Max") }
                }
            }
            fun reported(n: Int) = if (n == 0) "unknown" else n.toString()
            Hint("Android reports ${device.cores} CPU cores. Hardware encoder limits are theoretical.")
            Hint("H.264 · ${reported(device.avc)}     H.265 · ${reported(device.hevc)}")
            Hint("Battery Saver, high heat or low memory can limit new starts. Active jobs finish normally.")
            if (busy) Text("Current limit · ${allocation.slots}   ${allocation.reason}", color = accent)
            HorizontalDivider()
            Usage(state)
            Hint("CPU shows Blackhole’s share across all cores. Memory includes its share of shared pages.")
        }
        Panel {
            Title("Background processing")
            Battery(state)
            TextButton(onClick = {
                ctx.startActivity(Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(SystemSettings.EXTRA_APP_PACKAGE, ctx.packageName))
            }) { Text("Open notification settings") }
        }
    }
}

@Composable
fun StartupPermissions() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("config", Context.MODE_PRIVATE) }
    var permissionDone by rememberSaveable { mutableStateOf(false) }
    var batteryDone by rememberSaveable { mutableStateOf(prefs.getBoolean("batteryShown", false)) }
    val request = rememberLauncherForActivityResult(RequestPermission()) {
        permissionDone = true
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != 0 &&
            !prefs.getBoolean("notificationAsked", false)) {
            prefs.edit().putBoolean("notificationAsked", true).apply()
            request.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else permissionDone = true
    }
    if (permissionDone && !batteryDone) {
        val power = ctx.getSystemService(PowerManager::class.java)
        fun finish() {
            prefs.edit().putBoolean("batteryShown", true).apply()
            batteryDone = true
        }
        if (!power.isIgnoringBatteryOptimizations(ctx.packageName) ||
            ctx.getSystemService(ActivityManager::class.java).isBackgroundRestricted) {
            AlertDialog(onDismissRequest = { finish() },
                title = { Text("Keep videos processing in the background?") },
                text = { Text("Android may stop long exports. In App info, open Battery and select Unrestricted or No restrictions. You can change this later in Settings.") },
                confirmButton = { TextButton(onClick = {
                    finish()
                    ctx.startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", ctx.packageName, null)))
                }) { Text("Open app settings") } },
                dismissButton = { TextButton(onClick = { finish() }) { Text("Not now") } })
        }
    }
}
