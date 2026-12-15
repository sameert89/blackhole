package dev.blackhole

import android.content.ContentValues
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class HevcTest {
    private fun decodedFrames(input: File): ByteArray {
        val raw = File(input.parentFile, "portrait.rgb")
        try {
            val session = FFmpegKit.executeWithArguments(arrayOf("-y", "-loglevel", "error", "-i", input.path,
                "-vf", "scale=54:96:flags=area,format=rgb24", "-threads", "1", "-f", "rawvideo", raw.path))
            check(ReturnCode.isSuccess(session.returnCode)) { session.output }
            return raw.readBytes()
        } finally { raw.delete() }
    }

    @Test fun portraitHevcAtBothReportedResolutions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        ctx.getSharedPreferences("config", 0).edit().putBoolean("batteryShown", true).commit()
        val resolver = ctx.contentResolver
        val sample = File(ctx.cacheDir, "portrait.mp4")
        val session = FFmpegKit.executeWithArguments(arrayOf("-y", "-f", "lavfi", "-i",
            "testsrc2=size=1080x1920:rate=30", "-t", "1.4", "-c:v", "libx264",
            "-preset", "ultrafast", "-threads", "2", sample.path))
        assertTrue(session.output, ReturnCode.isSuccess(session.returnCode))
        val reference = decodedFrames(sample)
        val frameSize = 54 * 96 * 3
        assertEquals(42 * frameSize, reference.size)
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 1)
                put(MediaStore.Video.Media.DISPLAY_NAME, "Portrait_${System.nanoTime()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            }))
        try {
            resolver.openOutputStream(uri)!!.use { out -> sample.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            val source = ctx.inspect(uri)
            assertNotNull(source.source)
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                for (edge in listOf(720, 1080)) {
                    val config = Settings("Custom", hevc = true, shortEdge = edge, fps = 30,
                        software = false, speed = "ultrafast", pattern = "{name}_{codec}_$edge")
                    activity.onActivity {
                        Queue.clips.value = emptyList()
                        Queue.enqueue(listOf(source), config, false)
                        Queue.busy.value = true
                        it.startForegroundService(Intent(it, EncodeService::class.java))
                    }
                    runBlocking { withTimeout(150000) { Queue.busy.first { !it } } }
                    val job = Queue.clips.value.single()
                    val output = checkNotNull(job.output) { job.status }
                    val copy = File(ctx.cacheDir, "check.mp4")
                    try {
                        val actual = ctx.inspect(output)
                        val info = checkNotNull(actual.source) { actual.status }
                        assertEquals(edge, info.width)
                        assertEquals(edge * 16 / 9, info.height)
                        assertTrue(info.fps in 29..31)
                        assertTrue(actual.name.contains("HEVC_$edge"))
                        val reader = MediaExtractor()
                        try {
                            reader.setDataSource(ctx, output, null)
                            assertEquals("video/hevc", reader.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
                        } finally { reader.release() }
                        resolver.openInputStream(output)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
                        val frames = decodedFrames(copy)
                        assertEquals(reference.size, frames.size)
                        for (index in 0 until 42) {
                            var total = 0L
                            for (i in index * frameSize until (index + 1) * frameSize) {
                                total += kotlin.math.abs((reference[i].toInt() and 255) - (frames[i].toInt() and 255))
                            }
                            assertTrue("HEVC $edge frame $index: mean error ${total.toDouble()/frameSize}",
                                total < 20L * frameSize)
                        }
                        assertTrue(job.status, ctx.picturesMatch(source, copy))
                        android.util.Log.i("BlackholeTest", "HEVC $edge · ${job.status}")
                    } finally {
                        copy.delete()
                        resolver.delete(output, null, null)
                    }
                }
            }
        } finally {
            sample.delete()
            resolver.delete(uri, null, null)
        }
    }
}
