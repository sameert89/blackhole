package dev.blackhole

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import com.arthenica.ffmpegkit.*
import kotlinx.coroutines.*
import java.io.File
import java.util.zip.CRC32

class EncodeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    @Volatile private var cancelled = false
    @Volatile private var generation = 0
    private var running = false

    override fun onBind(intent: Intent?) = null

    private fun notification(label: String, percent: Int): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), flags)
        val cancel = PendingIntent.getService(this, 2,
            Intent(this, EncodeService::class.java).setAction("stop"), flags)
        return Notification.Builder(this, "encoding")
            .setSmallIcon(R.drawable.orbit).setContentTitle("Blackhole • $percent%")
            .setContentText(label).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100, percent, false).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Cancel batch", cancel).build()).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            cancelBatch()
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        running = true
        cancelled = false
        val config = Queue.settings.value
        val jobs = Queue.clips.value.filter { it.source != null && it.output == null }
        manager.createNotificationChannel(NotificationChannel("encoding", "Compression",
            NotificationManager.IMPORTANCE_LOW))
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(1, notification("Preparing videos", 0), type)
        scope.launch {
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Blackhole:encode")
            try {
                lock.acquire(6 * 3600_000L)
                jobs.forEachIndexed { i, clip ->
                    if (cancelled) return@launch
                    val label = "${i + 1}/${jobs.size}  •  ${clip.name}"
                    try {
                        encode(clip, config, label)
                    } catch (e: Exception) {
                        Queue.replace(clip.copy(progress = 0, status = if (cancelled) "Cancelled"
                            else e.message?.take(180) ?: "Encoding failed"))
                    }
                }
            } finally {
                if (lock.isHeld) lock.release()
                withContext(NonCancellable + Dispatchers.Main) {
                    running = false
                    Queue.busy.value = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun checkActive() = check(!cancelled) { "Cancelled" }

    private fun verify(file: File, src: Source, plan: Plan): String? {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.absolutePath)
            fun meta(key: Int) = reader.extractMetadata(key)
            val width = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val height = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val duration = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            when {
                width != plan.width || height != plan.height -> "Unexpected video dimensions $width × $height"
                duration <= 0 || kotlin.math.abs(duration - src.seconds * 1000) > maxOf(250.0, src.seconds * 5) ->
                    "Incomplete video ($duration ms)"
                plan.audio != 0 && meta(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != "yes" ->
                    "Missing audio"
                else -> null
            }
        } catch (e: Exception) {
            "Unreadable MP4: ${e.message}"
        } finally {
            reader.release()
        }
    }

    private fun encode(clip: Clip, config: Settings, label: String) {
        val src = requireNotNull(clip.source)
        val plan = config.plan(src)
        val temp = File(cacheDir, "encode.mp4")
        var cpu = config.software
        var rate = plan.rate
        var retries = 0
        try {
            while (true) {
                checkActive()
                temp.delete()
                val engine = if (cpu) "Software" else "MediaCodec"
                val stage = if (retries == 0) engine else "Size retry $retries • $engine"
                Queue.replace(clip.copy(status = stage, progress = 0))
                manager.notify(1, notification(label, 0))
                val id = ++generation
                var previous = 0
                FFmpegKitConfig.enableStatisticsCallback { stats ->
                    val percent = (stats.time / (10.0 * src.seconds)).toInt().coerceIn(0, 99)
                    if (generation == id && percent > previous && !cancelled) {
                        previous = percent
                        Queue.replace(clip.copy(status = "$stage • $percent%", progress = percent))
                        manager.notify(1, notification(label, percent))
                    }
                }
                val input = FFmpegKitConfig.getSafParameterForRead(this, clip.uri)
                val session = FFmpegKit.executeWithArguments(
                    config.arguments(input, temp.path, src, plan, cpu, rate))
                generation++
                checkActive()
                if (!ReturnCode.isSuccess(session.returnCode) || temp.length() == 0L) {
                    if (!cpu) {
                        cpu = true
                        continue
                    }
                    error(session.failStackTrace?.take(150)
                        ?: session.output?.takeLast(160)?.ifBlank { null } ?: "Cannot encode this format")
                }
                val problem = verify(temp, src, plan)
                if (problem != null) {
                    if (cpu) error(problem)
                    cpu = true
                    continue
                }
                val cap = plan.target
                if (cap == null || temp.length() <= cap) break
                check(++retries <= 3) { "Could not meet the size limit. Raise it or shorten the clip." }
                rate = (rate * (cap.toDouble() / temp.length()) * .91).toInt().coerceAtLeast(64)
                if (retries >= 2) cpu = true
            }
            Queue.replace(clip.copy(status = "Saving…", progress = 99))
            val crc = if (config.checksum) CRC32() else null
            val result = publish(clip.name, temp, crc)
            val saving = if (src.bytes > 0) {
                val delta = ((1 - temp.length().toDouble() / src.bytes) * 100).toInt()
                if (delta >= 0) " • $delta% smaller" else " • ${-delta}% larger"
            } else ""
            val hash = if (crc == null) "" else "\nCRC32 %08X".format(crc.value)
            Queue.replace(clip.copy(status = "${bytes(temp.length())}$saving$hash", progress = 100, output = result))
        } finally {
            generation++
            FFmpegKitConfig.enableStatisticsCallback(null)
            temp.delete()
        }
    }

    private fun publish(name: String, file: File, crc: CRC32?): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name.substringBeforeLast('.').take(60) + "_BH_" +
                System.currentTimeMillis() + ".mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Blackhole")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = checkNotNull(contentResolver.insert(collection, values))
        try {
            checkNotNull(contentResolver.openOutputStream(uri)).use { out ->
                file.inputStream().use { stream ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        checkActive()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        crc?.update(buffer, 0, count)
                    }
                }
            }
            checkActive()
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            check(contentResolver.update(uri, values, null, null) == 1)
            checkNotNull(contentResolver.openFileDescriptor(uri, "r")).use {
                check(it.statSize == file.length()) { "Saved copy is incomplete" }
            }
            return uri
        } catch (e: Exception) {
            runCatching { contentResolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun cancelBatch() {
        cancelled = true
        FFmpegKit.cancel()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelBatch()
        stopSelf()
    }

    override fun onDestroy() {
        if (running) cancelBatch()
        scope.cancel()
        super.onDestroy()
    }
}
