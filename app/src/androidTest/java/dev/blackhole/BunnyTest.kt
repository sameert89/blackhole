package dev.blackhole

import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class BunnyTest {
    @Test fun crossCodec() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        ctx.getSharedPreferences("config", 0).edit().putBoolean("batteryShown", true).commit()
        val assets = inst.context.assets
        val dir = File(ctx.cacheDir, "fixtures").apply { mkdirs() }
        val ref = assets.open("bunny/reference.rgb").use { it.readBytes() }
        val files = assets.list("bunny")!!.filterNot { it.endsWith(".rgb") }
        assertEquals(10, files.size)
        val errors = mutableListOf<String>()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            for (name in files) {
                val local = File(dir, name)
                assets.open("bunny/$name").use { stream -> local.outputStream().use { stream.copyTo(it) } }
                val uri = FileProvider.getUriForFile(ctx, "dev.blackhole.fixtures", local)
                val clip = ctx.inspect(uri)
                for (hevc in listOf(false, true)) {
                    val label = "$name -> " + if (hevc) "HEVC" else "AVC"
                    val file = File(dir, "output.mp4")
                    val raw = File(dir, "actual.rgb")
                    try {
                        check(clip.source?.audio == true) { "Input probe failed: $clip" }
                        val config = Settings("Custom", smallerOnly = false, hevc = hevc, speed = "ultrafast", audio = 96)
                        activity.onActivity {
                            Queue.clips.value = emptyList()
                            Queue.enqueue(listOf(clip), config, false)
                            Queue.busy.value = true
                            it.startForegroundService(Intent(it, EncodeService::class.java))
                        }
                        runBlocking { withTimeout(90000) { Queue.busy.first { !it } } }
                        val job = Queue.clips.value.single()
                        val result = checkNotNull(job.output) { job.status }
                        ctx.contentResolver.openInputStream(result)!!.use { input ->
                            file.outputStream().use { input.copyTo(it) }
                        }
                        val reader = MediaExtractor()
                        try {
                            reader.setDataSource(file.path)
                            val tracks = (0 until reader.trackCount).map {
                                reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                            }
                            check((if (hevc) "video/hevc" else "video/avc") in tracks && "audio/mp4a-latm" in tracks) { "Wrong tracks: $tracks" }
                        } finally { reader.release() }
                        val session = FFmpegKit.executeWithArguments(arrayOf("-loglevel", "error", "-y", "-i", file.path,
                            "-vf", "fps=24,scale=96:54", "-pix_fmt", "rgb24", "-threads", "1", "-f", "rawvideo", raw.path))
                        check(ReturnCode.isSuccess(session.returnCode)) { session.output }
                        val actual = raw.readBytes()
                        val frame = 96 * 54 * 3
                        check(abs(actual.size - ref.size) <= 2 * frame) { "Frame count changed: ${actual.size/frame}" }
                        val worst = (0 until minOf(actual.size, ref.size) / frame).maxOf { index ->
                            var sum = 0L
                            for (i in index * frame until (index + 1) * frame)
                                sum += abs((actual[i].toInt() and 255) - (ref[i].toInt() and 255))
                            sum.toDouble() / frame
                        }
                        check(worst < 30) { "Worst frame mean error $worst" }
                        Log.i("BlackholeTest", "PASS $label · ${job.status} · worst RGB error $worst")
                    } catch (e: Exception) {
                        errors.add("$label: ${e.message}")
                        Log.e("BlackholeTest", errors.last())
                    } finally {
                        Queue.clips.value.firstOrNull()?.output?.let { runCatching { ctx.contentResolver.delete(it, null, null) } }
                        raw.delete()
                        file.delete()
                    }
                }
                local.delete()
            }
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }
}
