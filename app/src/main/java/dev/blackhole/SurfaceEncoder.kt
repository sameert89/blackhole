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
        .setPortraitEncodingEnabled(true)
        .setEncoderFactory(encoders)
        .setVideoMimeType(if (config.hevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
        .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                done.complete(true)
            }
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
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
fun Context.picturesMatch(clip: Clip, target: File): Boolean {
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
