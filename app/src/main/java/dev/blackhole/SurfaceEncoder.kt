package dev.blackhole

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.*
import java.io.File
import kotlinx.coroutines.*

/** MediaCodec owns the surface layout, including row stride and chroma padding. */
@androidx.media3.common.util.UnstableApi
suspend fun Context.surfaceEncode(clip: Clip, plan: Plan, rate: Int, target: File,
                                 active: () -> Unit, progress: (Int) -> Unit) = withContext(Dispatchers.Main) {
    val config = clip.config
    val src = requireNotNull(clip.source)
    val effects = mutableListOf<Effect>()
    if (config.fps in 1 until src.fps) {
        effects += FrameDropEffect.createDefaultFrameDropEffect(config.fps.toFloat())
    }
    effects += Presentation.createForWidthAndHeight(plan.width, plan.height, Presentation.LAYOUT_SCALE_TO_FIT)
    val item = EditedMediaItem.Builder(MediaItem.fromUri(clip.uri))
        .setRemoveAudio(true).setEffects(Effects(emptyList(), effects)).build()
    val settings = VideoEncoderSettings.Builder().setBitrate(rate * 1000).build()
    val encoders = DefaultEncoderFactory.Builder(this@surfaceEncode)
        .setRequestedVideoEncoderSettings(settings).setEnableFallback(false).build()
    val done = CompletableDeferred<Boolean>()
    val transformer = Transformer.Builder(this@surfaceEncode)
        // Let Media3 use landscape hardware dimensions with a display rotation
        // when a portrait frame exceeds the encoder's height limit.
        .setPortraitEncodingEnabled(false)
        .setEncoderFactory(encoders)
        .setVideoMimeType(if (config.hevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
        .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                done.complete(true)
            }
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                android.util.Log.w("BlackholeCodec", "Surface export failed: ${exportException.errorCodeName} ${exportException.cause?.javaClass?.simpleName}")
                done.complete(false)
            }
        }).build()
    try {
        active()
        transformer.start(item, target.absolutePath)
        val holder = ProgressHolder()
        while (!done.isCompleted) {
            delay(250)
            active()
            if (!done.isCompleted && transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE)
                progress(holder.progress.coerceIn(0, 98))
        }
        done.await()
    } finally {
        if (!done.isCompleted) transformer.cancel()
    }
}

// Container metadata alone cannot detect torn rows, shifted planes or green frames.
private fun Context.platformMatch(clip: Clip, target: File): Boolean {
    val src = requireNotNull(clip.source)
    return runCatching {
        fun frames(original: Boolean): List<IntArray> {
            val reader = MediaMetadataRetriever()
            try {
                if (original) reader.setDataSource(this, clip.uri) else reader.setDataSource(target.path)
                return listOf(.12, .48, .83).map { fraction ->
                    val time = (src.seconds * fraction * 1_000_000).toLong()
                    val frame = checkNotNull(reader.getScaledFrameAtTime(time,
                        MediaMetadataRetriever.OPTION_CLOSEST, 128, 128))
                    try {
                        IntArray(24 * 24) { i ->
                            frame.getPixel((i % 24 * 2 + 1) * frame.width / 48,
                                (i / 24 * 2 + 1) * frame.height / 48)
                        }
                    } finally { frame.recycle() }
                }
            } finally { reader.release() }
        }
        frames(true).zip(frames(false)).all { (a, b) -> similarFrame(a, b) }
    }.getOrDefault(false)
}

// Use an independent decoder if the platform cannot produce comparable thumbnails.
// Area averaging avoids single-pixel aliasing after downscaling.
fun Context.picturesMatch(clip: Clip, target: File): Boolean {
    if (platformMatch(clip, target)) return true
    val raw = File.createTempFile("sample-", ".rgb", cacheDir)
    val src = requireNotNull(clip.source)
    try {
        fun sample(input: String, time: Double): IntArray {
            // A TS demuxer can seek to a keyframe past the requested frame, even EOF.
            // Start decoding a short preroll, then select by presentation time.
            val preroll = minOf(time, 5.0)
            val seek = if (time > preroll) arrayOf("-ss", (time - preroll).toString()) else emptyArray()
            val result = com.arthenica.ffmpegkit.FFmpegKit.executeWithArguments(arrayOf(
                "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-protocol_whitelist", "file,saf,fd,pipe", *seek,
                "-threads", "2", "-i", input, "-ss", preroll.toString(), "-map", "0:V:0", "-frames:v", "1",
                "-vf", "scale=24:24:flags=area,format=rgb24", "-threads", "1",
                "-f", "rawvideo", raw.path))
            check(com.arthenica.ffmpegkit.ReturnCode.isSuccess(result.returnCode))
            val data = raw.readBytes()
            check(data.size == 24 * 24 * 3)
            fun byte(i: Int) = data[i].toInt() and 255
            return IntArray(24 * 24) {
                val i = it * 3
                (byte(i) shl 16) or (byte(i + 1) shl 8) or byte(i + 2)
            }
        }
        return listOf(.12, .48, .83).all {
            val time = src.seconds * it
            val path = com.arthenica.ffmpegkit.FFmpegKitConfig.getSafParameterForRead(this, clip.uri)
            similarFrame(sample(path, time), sample(target.path, time))
        }
    } catch (_: Exception) {
        return false
    } finally {
        raw.delete()
    }
}
