package dev.blackhole

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecList
import android.os.PowerManager
import android.os.SystemClock

val deviceCapacity by lazy {
    val encoders = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && it.isHardwareAccelerated && !it.isAlias
        }
    }.getOrDefault(emptyList())
    fun instances(mime: String) = encoders.maxOfOrNull { encoder ->
        runCatching { encoder.getCapabilitiesForType(mime).maxSupportedInstances }.getOrDefault(0)
    } ?: 0
    Capacity(Runtime.getRuntime().availableProcessors(), instances("video/avc"), instances("video/hevc"))
}

class DeviceScheduler(ctx: Context) {
    private val controller = ParallelController()
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val activity = ctx.getSystemService(ActivityManager::class.java)
    private var last = SystemClock.elapsedRealtime()
    private var previous = android.os.Process.getElapsedCpuTime()
    private var reading: Int? = null

    fun next(workers: Int): Allocation {
        val now = SystemClock.elapsedRealtime()
        val sample = if (now - last >= 1400) {
            val current = android.os.Process.getElapsedCpuTime()
            val percent = cpuPercent(current - previous, now - last, deviceCapacity.cores)
            previous = current
            last = now
            reading = percent
            percent
        } else null
        val memory = ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }
        val jobs = Queue.clips.value.filter { it.active }
        // Estimate room for decoded frames, encoder surfaces and native buffers.
        // Use the largest source in this queue so a 4K job costs more than a reel.
        val pixels = jobs.maxOfOrNull { (it.source?.width ?: 0).toLong() * (it.source?.height ?: 0) } ?: 0L
        val perJob = 96L * 1024 * 1024 + pixels * 48
        val headroom = (memory.availMem - memory.threshold).coerceAtLeast(0)
        val runtime = Runtime.getRuntime()
        val heapUsed = runtime.totalMemory() - runtime.freeMemory()
        val heapHeadroom = (runtime.maxMemory() - heapUsed).coerceAtLeast(0)
        // Physical RAM and the app's managed heap have separate limits. Leave a
        // reserve for the UI and account for each additional codec pipeline.
        val heapReserve = 48L * 1024 * 1024
        val heapPerJob = 48L * 1024 * 1024
        val heapSlots = workers + ((heapHeadroom - heapReserve).coerceAtLeast(0) / heapPerJob)
        val capacity = minOf(memory.totalMem / 2 / perJob, workers + headroom / 2 / perJob, heapSlots)
            .coerceAtLeast(1L).toInt()
        return controller.allocate(
            Queue.auto.value, Queue.targetCpu.value, Queue.parallel.value.coerceIn(1, deviceCapacity.maximum),
            sample, workers, jobs.any { it.phase == Phase.WAITING }, power.isPowerSaveMode,
            power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE, memory.lowMemory, capacity
        ).copy(cpu = reading)
    }
}
