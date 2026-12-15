package dev.blackhole

import android.content.ContentValues
import android.content.Intent
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class BatchTest {
    @Test fun encodeBatch() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        ctx.getSharedPreferences("config", 0).edit().putBoolean("batteryShown", true).commit()
        val resolver = ctx.contentResolver
        val sample = File(ctx.cacheDir, "source.mp4")
        val session = FFmpegKit.executeWithArguments(arrayOf("-y", "-f", "lavfi", "-i",
            "testsrc2=size=320x240:rate=24", "-f", "lavfi", "-i", "sine=frequency=440",
            "-t", "4", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", sample.path))
        assertTrue(session.output, ReturnCode.isSuccess(session.returnCode))
        val inputs = (1..4).map { index ->
            val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/BlackholeTest")
                    put(MediaStore.Video.Media.DISPLAY_NAME, "Sample_${System.nanoTime()}_$index.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                }))
            resolver.openOutputStream(uri)!!.use { out -> sample.inputStream().use { it.copyTo(out) } }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }, null, null) == 1)
            ctx.inspect(uri)
        }
        try {
            assertTrue(inputs.toString(), inputs.all { it.source?.audio == true })
            Queue.clips.value = emptyList()
            Queue.parallel.value = 2
            Queue.settings.value = presets.getValue("Discord").copy(limit = "0.20", checksum = true)
            Queue.enqueue(inputs.take(2), Queue.settings.value, false)
            val skip = inputs[2]
            Queue.enqueue(listOf(skip), Settings(bitrate = "100000"), true)
            val skipped = Queue.clips.value.single { it.uri == skip.uri }
            assertEquals(Phase.SKIPPED, skipped.phase)
            assertFalse(skipped.active)
            assertNull(skipped.output)
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity {
                    Queue.busy.value = true
                    it.startForegroundService(Intent(it, EncodeService::class.java))
                }
                runBlocking {
                    withTimeout(30000) {
                        Queue.clips.first { jobs -> jobs.any { it.phase == Phase.RUNNING } }
                    }
                }
                activity.onActivity {
                    val custom = Settings(preset = "Custom", software = true, bitrate = "230", audio = 64, checksum = true)
                    Queue.enqueue(inputs.takeLast(1), custom, true)
                    it.startForegroundService(Intent(it, EncodeService::class.java))
                }
                activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                val manager = ctx.getSystemService(android.app.NotificationManager::class.java)
                assertTrue(manager.areNotificationsEnabled())
                runBlocking {
                    withTimeout(10000) {
                        while (manager.activeNotifications.none { it.id == 1 }) kotlinx.coroutines.delay(50)
                    }
                }
                val notice = manager.activeNotifications.first { it.id == 1 }.notification
                assertTrue(notice.flags and android.app.Notification.FLAG_FOREGROUND_SERVICE != 0)
                assertEquals(100, notice.extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX))
                assertNotNull(notice.contentIntent)
                assertEquals("Cancel queue", notice.actions.first().title.toString())
                runBlocking { withTimeout(120000) { Queue.busy.first { !it } } }
                assertEquals(4, Queue.clips.value.size)
                assertEquals(skipped, Queue.clips.value.single { it.uri == skip.uri })
                assertArrayEquals(sample.readBytes(), resolver.openInputStream(skip.uri)!!.use { it.readBytes() })
                val completed = Queue.clips.value.filterNot { it.phase == Phase.SKIPPED }
                assertEquals(3, completed.size)
                assertEquals(listOf("Discord", "Discord", "Custom"), completed.map { it.config.preset })
                completed.forEach {
                    assertTrue(it.status, it.status.contains("CRC32"))
                    val output = checkNotNull(it.output)
                    val data = checkNotNull(resolver.openInputStream(output)).use { stream -> stream.readBytes() }
                    assertEquals(it.resultBytes, data.size.toLong())
                    val crc = java.util.zip.CRC32().apply { update(data) }
                    assertTrue(it.status, it.status.contains("CRC32 %08X".format(crc.value)))
                    val result = ctx.inspect(output)
                    val src = checkNotNull(result.source) { result.toString() + " " + it.status }
                    if (it.overwrite) {
                        assertEquals(it.status, it.uri, it.output)
                        assertEquals(it.resultBytes, src.bytes)
                        assertNotEquals(it.source!!.bytes, src.bytes)
                    } else {
                        assertNotEquals(it.uri, it.output)
                        assertTrue(src.bytes in 1L..200000L)
                    }
                    assertTrue(src.seconds in 3.8..4.3 && src.audio)
                    assertEquals(320, src.width)
                }
            }
        } finally {
            Queue.clips.value.mapNotNull { it.output }.plus(inputs.map { it.uri }).distinct()
                .forEach { uri ->
                    try {
                        resolver.delete(uri, null, null)
                    } catch (e: SecurityException) {
                        android.util.Log.w("BatchTest", "Media row unavailable during cleanup", e)
                    }
                }
            sample.delete()
        }
    }
}
