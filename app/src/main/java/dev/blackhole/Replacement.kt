package dev.blackhole

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32

data class Saved(val uri: Uri, val note: String)

private fun InputStream.digest(): ByteArray = use { stream ->
    val sha = MessageDigest.getInstance("SHA-256")
    val block = ByteArray(256 * 1024)
    while (true) {
        val count = stream.read(block)
        if (count < 0) break
        sha.update(block, 0, count)
    }
    sha.digest()
}

// Keep a visible, verified backup until the replacement can be read back.
// If Android kills the process mid-write, the backup survives an uninstall.
fun Context.replaceVideo(clip: Clip, file: File, crc: CRC32?, active: () -> Unit): Saved? {
    val resolver = contentResolver
    val source = requireNotNull(clip.source)
    if (!clip.name.endsWith(".mp4", true) || source.bytes <= 0) return null
    val descriptor = try { resolver.openFileDescriptor(clip.uri, "rw") } catch (_: Exception) { null }
        ?: return null
    ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { destination ->
        if (descriptor.statSize != source.bytes) return null
        if (runCatching { destination.channel.position(0L) }.isFailure) return null
        val label = "Original_${System.currentTimeMillis()}_${clip.name.takeLast(60)}"
        val backup = checkNotNull(resolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.DISPLAY_NAME, label)
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Blackhole/Backups")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }))
        fun remove() = runCatching { resolver.delete(backup, null, null) == 1 }.getOrDefault(false)
        fun read(uri: Uri) = checkNotNull(resolver.openInputStream(uri))
        fun write(input: InputStream) {
            input.use {
                destination.channel.position(0L)
                val length = it.copyTo(destination, 256 * 1024)
                destination.channel.truncate(length)
                destination.fd.sync()
            }
        }
        val original = try {
            val sha = MessageDigest.getInstance("SHA-256")
            checkNotNull(resolver.openOutputStream(backup)).use { out ->
                java.security.DigestInputStream(read(clip.uri), sha).use { stream ->
                    check(stream.copyTo(out, 256 * 1024) == source.bytes)
                }
            }
            check(resolver.update(backup, ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }, null, null) == 1)
            val digest = sha.digest()
            check(read(backup).digest().contentEquals(digest)) { "The backup failed verification." }
            active()
            digest
        } catch (e: Exception) {
            remove()
            throw e
        }
        try {
            // Finish this short critical section even if cancellation arrives.
            val input = file.inputStream()
            write(if (crc == null) input else java.util.zip.CheckedInputStream(input, crc))
            check(read(clip.uri).digest().contentEquals(file.inputStream().digest()))
        } catch (e: Exception) {
            val restored = runCatching {
                write(read(backup))
                read(clip.uri).digest().contentEquals(original)
            }.getOrDefault(false)
            if (restored) {
                remove()
                error("Replacement failed. Blackhole restored the original.")
            }
            error("Restore your original from Movies/Blackhole/Backups/$label.")
        }
        val note = if (remove()) "Blackhole replaced the original."
            else "Blackhole replaced the original and kept a backup in Movies/Blackhole/Backups."
        return Saved(clip.uri, "\n$note")
    }
}
