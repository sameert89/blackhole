package dev.blackhole

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class NetworkTest {
    @Test fun signedShareRoundTrip() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val password = inst.context.assets.open("test-share-password").bufferedReader().use { it.readText() }
        val server = Server(host = "10.0.2.2", port = 1445, share = "Videos", user = "bhtest",
            password = password, domain = "")
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        ctx.getSharedPreferences("config", 0).edit().putBoolean("batteryShown", true).commit()
        Shares.remember(ctx, server)
        assertEquals(server.id, Shares.get(ctx, server.id).id)
        assertFalse(ctx.getSharedPreferences("shares", 0).all.toString().contains(password))
        val folder = "Trips 2026"
        fun find(name: String): Uri = NetworkDisk(server).use { connection ->
            val row = connection.list(folder).single { it.name == name }
            RemotePath(server.id, childPath(folder, row.name), row.size, row.changed).uri
        }
        fun read(uri: Uri) = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val sample = inst.context.assets.open("bunny/avc.mp4").use { it.readBytes() }
        val scratch = File(ctx.cacheDir, "disconnect.mp4")
        try {
            assertTrue(NetworkDisk(server).use { it.list("").any { row -> row.name == folder && row.folder } })
            val secure = Server(host = server.host, port = server.port, share = server.share,
                user = server.user, password = password, domain = "", encrypted = true)
            assertTrue(NetworkDisk(secure).use { it.list(folder).any { row -> row.name == "Test film.mp4" } })
            Log.i("BlackholeTest", "SMB 3 encrypted listing passed")
            val input = find("Test film.mp4")
            assertArrayEquals(sample, read(input))
            // Exercise a single read that starts inside the cached window and
            // crosses its end, followed by a seek back into the file.
            val boundary = find("Boundary.mp4")
            ctx.contentResolver.openFileDescriptor(boundary, "r")!!.use { descriptor ->
                val first = ByteArray(32)
                assertEquals(first.size, android.system.Os.pread(descriptor.fileDescriptor, first, 0, first.size, 0))
                val crossed = ByteArray(128)
                val offset = 256 * 1024 - 64
                assertEquals(crossed.size, android.system.Os.pread(descriptor.fileDescriptor, crossed, 0, crossed.size, offset.toLong()))
                assertArrayEquals(ByteArray(crossed.size), crossed)
                val back = ByteArray(64)
                assertEquals(back.size, android.system.Os.pread(descriptor.fileDescriptor, back, 0, back.size, 17))
                assertArrayEquals(ByteArray(back.size), back)
            }
            val clip = ctx.inspect(input)
            assertEquals(640, clip.source?.width)
            assertEquals("Test film.mp4", clip.name)
            Log.i("BlackholeTest", "SMB authenticated browse, proxy read and metadata passed")
            // Terminate the SMB transport after one write, before the rename.
            scratch.outputStream().use { stream -> repeat(6) { stream.write(sample) } }
            var interrupted = false
            val attempt = runCatching {
                NetworkDisk(server).use { disk ->
                    disk.save(clip.copy(overwrite = true), scratch, null, {}) {
                        if (!interrupted) {
                            interrupted = true
                            disk.close()
                        }
                    }
                }
            }
            assertTrue(interrupted && attempt.isFailure)
            assertArrayEquals(sample, read(find("Test film.mp4")))
            Log.i("BlackholeTest", "SMB disconnect left original intact")
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                fun compress(inputUri: Uri, replace: Boolean, remote: Boolean, hardware: Boolean = false): Uri {
                    val source = ctx.inspect(inputUri)
                    val config = Settings(software = !hardware, smallerOnly = false, pattern = "{name}",
                        besideSource = remote, shortEdge = 240, checksum = true)
                    activity.onActivity {
                        Queue.clips.value = emptyList()
                        Queue.enqueue(listOf(source), config, replace)
                        Queue.busy.value = true
                        it.startForegroundService(Intent(it, EncodeService::class.java))
                    }
                    runBlocking { withTimeout(120000) { Queue.busy.first { !it } } }
                    val job = Queue.clips.value.single()
                    val uri = checkNotNull(job.output) { job.status }
                    assertEquals(remote, uri.network)
                    val output = read(uri)
                    assertEquals(job.resultBytes, output.size.toLong())
                    val crc = java.util.zip.CRC32().apply { update(output) }
                    assertTrue(job.status, job.status.contains("CRC32 %08X".format(crc.value)))
                    val result = ctx.inspect(uri)
                    assertEquals(result.status, 240, result.source?.height)
                    assertTrue(result.source!!.audio)
                    return uri
                }
                val copy = compress(input, false, true, true)
                assertEquals("Test film (1).mp4", copy.remote().name)
                assertArrayEquals(sample, read(input))
                val local = compress(input, false, false)
                ctx.contentResolver.delete(local, null, null)
                val updated = compress(input, true, true)
                assertEquals(input.remote().path, updated.remote().path)
                assertFalse(sample.contentEquals(read(find("Test film.mp4"))))
                assertArrayEquals(sample, read(find("Second.mp4")))
                assertTrue(runCatching { NetworkDisk(server).use { it.open(input.remote()).close() } }.isFailure)
                Log.i("BlackholeTest", "SMB copy, collision, local output, replacement and stale file checks passed")
            }
        } finally {
            scratch.delete()
            Shares.forget(ctx, server.id)
        }
    }
}
