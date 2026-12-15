package dev.blackhole

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class Phase { DRAFT, WAITING, RUNNING, DONE, FAILED }

data class Clip(val uri: Uri, val name: String, val source: Source? = null,
                val status: String = "Reading video…", val progress: Int = 0,
                val output: Uri? = null, val phase: Phase = Phase.DRAFT,
                val config: Settings = Settings(), val overwrite: Boolean = false,
                val started: Long = 0, val resultBytes: Long = 0)

object Queue {
    val draft = MutableStateFlow<List<Clip>>(emptyList())
    val parallel = MutableStateFlow(1)
    val stopping = MutableStateFlow(false)
    val clips = MutableStateFlow<List<Clip>>(emptyList())
    val busy = MutableStateFlow(false)
    val settings = MutableStateFlow(Settings())

    fun enqueue(items: List<Clip>, config: Settings, overwrite: Boolean) {
        val jobs = items.map { it.copy(config = config, overwrite = overwrite,
            phase = Phase.WAITING, status = "Waiting", progress = 0) }
        clips.update { list ->
            val active = list.filter { it.phase == Phase.WAITING || it.phase == Phase.RUNNING }
            val unique = jobs.filter { job -> active.none { it.uri == job.uri } }
            list.filter { old -> unique.none { it.uri == old.uri } } + unique
        }
    }

    fun replace(item: Clip) = clips.update { list ->
        list.map { if (it.uri == item.uri) item else it }
    }
}

fun Context.inspect(uri: Uri): Clip {
    var name = uri.lastPathSegment ?: "Video"
    return try {
        var size = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null)?.use {
            if (it.moveToFirst()) {
                name = it.getString(0) ?: name
                size = it.getLong(1)
            }
        }
        // MediaStore may still report the old size after an in-place write.
        // Streaming providers may not support stat, so retain their reported size.
        val actual = runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull()
        if (actual != null && actual >= 0) size = actual
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(this, uri)
            fun meta(key: Int) = reader.extractMetadata(key)?.toDoubleOrNull() ?: 0.0
            val w = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            val h = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            val rotate = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt() % 180 != 0
            val seconds = meta(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000
            require(seconds > 0 && w > 0 && h > 0)
            val frames = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            val fps = if (frames > 0) Math.round(frames / seconds).toInt().coerceIn(1, 240) else 30
            val audio = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            Clip(uri, name, Source(if (rotate) h else w, if (rotate) w else h, seconds, fps, audio, size), "Ready")
        } finally {
            reader.release()
        }
    } catch (e: Exception) { Clip(uri, name, status = "Cannot read video. ${e.message.orEmpty().take(130)}") }
}

fun bytes(n: Long) = if (n <= 0) "Unknown size" else "%.2f MB".format(n / 1e6)
