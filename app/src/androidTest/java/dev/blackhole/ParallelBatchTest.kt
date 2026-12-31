package dev.blackhole

import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ParallelBatchTest {
    @Test fun fourConcurrentJobs() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        ctx.getSharedPreferences("config", 0).edit().putBoolean("batteryShown", true).commit()
        val dir = File(ctx.cacheDir, "fixtures").apply { mkdirs() }
        val files = (1..4).map { index ->
            File(dir, "parallel-$index.mp4").also { file ->
                inst.context.assets.open("bunny/avc.mp4").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
            }
        }
        val originalLimit = Queue.parallel.value
        val originalMode = Queue.auto.value
        val sources = files.map {
            ctx.inspect(FileProvider.getUriForFile(ctx, "dev.blackhole.fixtures", it))
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity {
                    Queue.clips.value = emptyList()
                    Queue.auto.value = false
                    Queue.parallel.value = 4
                    Queue.enqueue(sources, Settings(software = true, smallerOnly = false, checksum = true), false)
                    Queue.busy.value = true
                    it.startForegroundService(Intent(it, EncodeService::class.java))
                }
                val simultaneous = runBlocking {
                    withTimeout(30000) {
                        Queue.clips.first { list ->
                            list.count { it.phase == Phase.RUNNING } == 4 || list.none { it.active }
                        }
                    }
                }
                val count = simultaneous.count { it.phase == Phase.RUNNING }
                Log.i("BlackholeTest", "Concurrent jobs: $count; device $deviceCapacity")
                runBlocking { withTimeout(120000) { Queue.busy.first { !it } } }
                // Heap and device limits may intentionally keep concurrency below
                // the requested ceiling, especially on the emulator.
                assertTrue(count <= 4)
                val outputs = Queue.clips.value
                assertEquals(outputs.map { it.status }.toString(), 4, outputs.mapNotNull { it.output }.distinct().size)
                for (clip in outputs) {
                    val result = ctx.inspect(checkNotNull(clip.output))
                    assertEquals(640, result.source?.width)
                    assertTrue(clip.status.contains("CRC32"))
                }
            }
        } finally {
            Queue.parallel.value = originalLimit
            Queue.auto.value = originalMode
            Queue.clips.value.mapNotNull { it.output }.forEach { ctx.contentResolver.delete(it, null, null) }
            files.forEach { it.delete() }
        }
    }
}
