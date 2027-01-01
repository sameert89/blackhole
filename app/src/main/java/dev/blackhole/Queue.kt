package dev.blackhole

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class Phase { DRAFT, WAITING, RUNNING, DONE, SKIPPED, FAILED }

data class Clip(val uri: Uri, val name: String, val source: Source? = null,
                val status: String = "Reading video…", val progress: Int = 0,
                val output: Uri? = null, val phase: Phase = Phase.DRAFT,
                val config: Settings = Settings(), val overwrite: Boolean = false,
                val started: Long = 0, val resultBytes: Long = 0,
                val indeterminate: Boolean = false)

// Unknown sizes sort after known files; Kotlin's stable sort keeps ties in order.
fun List<Clip>.sortedByOriginalSize(): List<Clip> = sortedByDescending { it.source?.bytes ?: 0L }
fun List<Clip>.visibleSelection(expanded: Boolean): List<Clip> =
    if (expanded) this else take(2)

object Queue {
    val draft = MutableStateFlow<List<Clip>>(emptyList())
    val parallel = MutableStateFlow(deviceCapacity.maximum)
    val auto = MutableStateFlow(true)
    val targetCpu = MutableStateFlow(80)
    val allocation = MutableStateFlow(Allocation(1, "Idle"))
    val stopping = MutableStateFlow(false)
    val clips = MutableStateFlow<List<Clip>>(emptyList())
    val busy = MutableStateFlow(false)
    val settings = MutableStateFlow(Settings())

    fun enqueue(items: List<Clip>, config: Settings, overwrite: Boolean) {
        val jobs = items.map { clip ->
            val src = requireNotNull(clip.source)
            if (config.skipInput(src)) clip.copy(config = config, overwrite = false,
                phase = Phase.SKIPPED, status = "Skipped. The estimated output (${bytes(config.estimate(src))}) would save no space.")
            else clip.copy(config = config, overwrite = overwrite,
                phase = Phase.WAITING, status = "Waiting", progress = 0)
        }
        clips.update { list ->
            val active = list.filter { it.phase == Phase.WAITING || it.phase == Phase.RUNNING }
            val unique = jobs.filter { job -> active.none { it.uri == job.uri } }
            list.filter { old -> unique.none { it.uri == old.uri } } + unique
        }
    }

    // Only cancel work that has not started. A running replacement may be in
    // its commit section and must not be interrupted by a stale UI action.
    fun cancelWaiting(uri: Uri) = clips.update { list ->
        list.map { if (it.uri == uri && it.phase == Phase.WAITING)
            it.copy(phase = Phase.FAILED, status = "Cancelled", progress = 0) else it }
    }

    fun replace(item: Clip) = clips.update { list ->
        list.map { if (it.uri == item.uri) item else it }
    }
}

fun Context.inspect(uri: Uri): Clip {
    var name = uri.lastPathSegment ?: "Video"
    var size = 0L
    return try {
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
            if (!audio || name.substringAfterLast('.').lowercase() in setOf("ts", "avi", "mov", "mkv", "webm")) {
                probe(uri, name, size)?.let { return it }
            }
            Clip(uri, name, Source(if (rotate) h else w, if (rotate) w else h, seconds, fps, audio, size), "Ready")
        } finally {
            reader.release()
        }
    } catch (_: Exception) { probe(uri, name, size) ?: Clip(uri, name, status = "Blackhole cannot read this video. Try a local, unprotected file.") }
}

fun bytes(n: Long) = if (n <= 0) "Unknown size" else "%.2f MB".format(n / 1e6)

// Some Android extractors reject a container or omit an unsupported audio track.
private fun Context.probe(uri: Uri, name: String, size: Long): Clip? = runCatching {
    val path = com.arthenica.ffmpegkit.FFmpegKitConfig.getSafParameterForRead(this, uri)
    val info = com.arthenica.ffmpegkit.FFprobeKit.getMediaInformation(path).mediaInformation.allProperties
    val array = info.getJSONArray("streams")
    val streams = (0 until array.length()).map { array.getJSONObject(it) }
    val video = streams.first { it.optString("codec_type") == "video" &&
        it.optJSONObject("disposition")?.optInt("attached_pic") != 1 }
    val w = video.getInt("width")
    val h = video.getInt("height")
    val time = info.getJSONObject("format").optDouble("duration", video.optDouble("duration"))
    require(w > 0 && h > 0 && time.isFinite() && time > 0)
    val flip = (video.optJSONArray("side_data_list")?.optJSONObject(0)?.optInt("rotation")
        ?: video.optJSONObject("tags")?.optInt("rotate") ?: 0) % 180 != 0
    val ratio = video.optString("avg_frame_rate").split("/")
    val fps = (ratio.first().toDoubleOrNull() ?: 0.0) / (ratio.last().toDoubleOrNull() ?: 1.0)
    Clip(uri, name, Source(if (flip) h else w, if (flip) w else h, time,
        if (fps in 1.0..240.0) Math.round(fps).toInt() else 30,
        streams.any { it.optString("codec_type") == "audio" }, size), "Ready")
}.getOrNull()
