package dev.blackhole

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.DocumentsContract
import com.arthenica.ffmpegkit.*
import kotlinx.coroutines.*
import java.io.File
import java.util.zip.CRC32

class EncodeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    @Volatile private var cancelled = false
    private var workers = 0
    private val hardwareGate = HardwareGate()
    private lateinit var scheduler: DeviceScheduler
    private var lock: PowerManager.WakeLock? = null
    @Volatile private var running = false

    override fun onCreate() {
        super.onCreate()
        Recovery.restore(this)
    }

    override fun onBind(intent: Intent?) = null

    private fun notification(label: String, percent: Int): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), flags)
        val cancel = PendingIntent.getService(this, 2,
            Intent(this, EncodeService::class.java).setAction("stop"), flags)
        return Notification.Builder(this, "encoding")
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setSmallIcon(R.drawable.orbit).setContentTitle("Blackhole")
            .setContentText(label).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(0, 0, true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Cancel queue", cancel).build()).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            cancelBatch()
            if (!running) { Queue.stopping.value = false; stopSelf() }
            return START_NOT_STICKY
        }
        if (!running) {
            scheduler = DeviceScheduler(this)
            running = true
            cancelled = false
            Queue.busy.value = true
            manager.createNotificationChannel(NotificationChannel("encoding", "Compression",
                NotificationManager.IMPORTANCE_LOW))
            val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            startForeground(1, notification("Preparing videos", 0), type)
            lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Blackhole:encode")
                .apply { acquire(6 * 3600_000L) }
            scope.launch(Dispatchers.Main) {
                while (running) {
                    delay(1500)
                    if (running) pump()
                }
            }
        }
        pump()
        return START_STICKY
    }

    // All claims and releases run on the main thread, including late additions.
    private fun pump() {
        val allocation = scheduler.next(workers)
        Queue.allocation.value = allocation
        // Stage large manual starts to allow Android to report memory changes.
        val launchLimit = minOf(allocation.slots, workers + 1)
        while (!cancelled && workers < launchLimit) {
            val next = Queue.clips.value.firstOrNull { it.phase == Phase.WAITING } ?: break
            val clip = next.copy(phase = Phase.RUNNING, status = "Preparing", started = SystemClock.elapsedRealtime())
            Queue.replace(clip)
            Recovery.save(this)
            workers++
            scope.launch {
                try {
                    encode(clip, clip.config)
                } catch (e: Exception) {
                    if (running) Queue.replace(clip.copy(phase = Phase.FAILED, progress = 0,
                        status = if (cancelled) "Cancelled" else e.message?.take(220) ?: "Encoding failed."))
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!cancelled) Recovery.save(this@EncodeService)
                        workers--
                        if (running) pump()
                    }
                }
            }
        }
        if (workers > 0) {
            val active = Queue.clips.value.filter { it.phase == Phase.RUNNING }
            val waiting = Queue.clips.value.count { it.phase == Phase.WAITING }
            val progress = active.map { it.progress }.average().takeIf { it.isFinite() }?.toInt() ?: 0
            val message = if (active.size == 1 && waiting == 0) active.first().name
                else "${active.size} running · $waiting waiting"
            manager.notify(1, notification(message, progress))
        }
        if (workers == 0) {
            running = false
            lock?.let { if (it.isHeld) it.release() }
            Queue.allocation.value = Allocation(1, "Idle")
            Queue.busy.value = false
            Queue.stopping.value = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun checkActive() = check(!cancelled) { "Cancelled" }

    private fun verify(file: File, src: Source, plan: Plan): String? {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.absolutePath)
            fun meta(key: Int) = reader.extractMetadata(key)
            val w = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val rotated = (meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0) % 180 != 0
            val width = if (rotated) h else w
            val height = if (rotated) w else h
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

    private suspend fun encode(clip: Clip, config: Settings) {
        val src = requireNotNull(clip.source)
        fun skip(reason: String) {
            Queue.replace(clip.copy(phase = Phase.SKIPPED, status = "Skipped. $reason", progress = 0))
        }
        if (config.skipInput(src)) {
            skip("The estimated output would save no space.")
            return
        }
        val plan = config.plan(src)
        val temp = File.createTempFile("encode-", ".mp4", cacheDir)
        val surface = File.createTempFile("surface-", ".mp4", cacheDir)
        var cpu = config.software || config.deinterlace || config.gop > 0
        var rate = plan.rate
        var retries = 0
        try {
            while (true) {
                checkActive()
                temp.delete()
                val engine = if (cpu) "Software" else "MediaCodec"
                val stage = if (retries == 0) "Encoding video · $engine" else "Encoding video · $engine · size retry $retries"
                Queue.replace(clip.copy(status = stage, progress = 0))

                val start = SystemClock.elapsedRealtime()
                if (!cpu) {
                    suspend fun attempt(): Boolean {
                        surface.delete()
                        return try {
                            surfaceEncode(clip, plan, rate, surface, ::checkActive) { percent ->
                                Queue.replace(clip.copy(status = if (percent >= 99) "Finalizing video" else stage,
                                    progress = percent, started = if (percent >= 99) 0 else start,
                                    indeterminate = percent >= 99))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            checkActive()
                            android.util.Log.w("BlackholeCodec", "Surface unavailable", e)
                            false
                        }
                    }
                    var success = hardwareGate.shared(::checkActive) { attempt() }
                    if (!success) {
                        checkActive()
                        Queue.replace(clip.copy(status = "Waiting to retry hardware encoder", progress = 0, indeterminate = true))
                        success = hardwareGate.alone(::checkActive) {
                            Queue.replace(clip.copy(status = "Retrying MediaCodec", progress = 0, indeterminate = true))
                            attempt()
                        }
                    }
                    if (!success) {
                        android.util.Log.w("BlackholeCodec", "Hardware retry failed; using software")
                        cpu = true
                        continue
                    }
                }
                checkActive()
                val original = if (cpu || plan.audio > 0) FFmpegKitConfig.getSafParameterForRead(this, clip.uri) else ""
                val arguments = config.arguments(if (cpu) original else surface.path, temp.path, src, plan, cpu, rate, original)
                val ffmpegStage = if (cpu) stage else if (plan.audio > 0) "Processing audio and packaging" else "Packaging video"
                Queue.replace(clip.copy(status = ffmpegStage, progress = 0,
                    started = if (cpu) start else 0, indeterminate = !cpu))
                val gate = Any()
                var open = true
                var previous = 0
                val session = FFmpegSession.create(arguments, null, null, StatisticsCallback { stats ->
                    val percent = (stats.time / (10.0 * src.seconds)).toInt().coerceIn(0, 99)
                    synchronized(gate) {
                        if (open && percent > previous && !cancelled) {
                            previous = percent
                            Queue.replace(clip.copy(status = ffmpegStage, progress = percent,
                                started = if (cpu) start else 0))

                        }
                    }
                })
                try {
                    checkActive()
                    FFmpegKitConfig.ffmpegExecute(session)
                } finally {
                    synchronized(gate) { open = false }
                }
                checkActive()
                if (!ReturnCode.isSuccess(session.returnCode) || temp.length() == 0L) {
                    if (!cpu) {
                        android.util.Log.w("BlackholeCodec", "Surface video remux failed.")
                        cpu = true
                        continue
                    }
                    error(session.failStackTrace?.take(150)
                        ?: session.output?.takeLast(160)?.ifBlank { null } ?: "Blackhole could not encode this format.")
                }
                Queue.replace(clip.copy(status = "Checking video details", indeterminate = true))
                val problem = verify(temp, src, plan)
                if (problem != null) {
                    if (cpu) error(problem)
                    android.util.Log.w("BlackholeCodec", problem)
                    cpu = true
                    continue
                }
                Queue.replace(clip.copy(status = "Checking picture quality", indeterminate = true))
                if (!picturesMatch(clip, temp)) {
                    android.util.Log.w("BlackholeCodec", "Picture validation failed. Software=$cpu")
                    if (cpu) error("The picture check failed. Blackhole kept the original.")
                    cpu = true
                    continue
                }
                val cap = plan.target
                if (cap == null || temp.length() <= cap) break
                check(++retries <= 3) { "Blackhole could not meet the size limit. Raise it or shorten the clip." }
                rate = (rate * (cap.toDouble() / temp.length()) * .91).toInt().coerceAtLeast(64)
                if (retries >= 2) cpu = true
            }
            checkActive()
            if (config.smallerOnly) {
                // The provider's indexed size may be stale. Prefer the current descriptor.
                val current = runCatching {
                    contentResolver.openFileDescriptor(clip.uri, "r")?.use { it.statSize }
                }.getOrNull()?.takeIf { it > 0 } ?: src.bytes
                if (config.skipResult(current, temp.length())) {
                    skip(if (current <= 0) "Blackhole could not verify the original size."
                        else "The output (${bytes(temp.length())}) was no smaller than the original (${bytes(current)}).")
                    return
                }
            }
            Queue.replace(clip.copy(status = "Saving…", indeterminate = true))
            val crc = if (config.checksum) CRC32() else null
            val saved = if (clip.uri.network && (config.besideSource || clip.overwrite)) {
                try {
                    NetworkDisk(Shares.get(this, clip.uri.remote().id)).use { disk ->
                        var previous = -1
                        disk.save(clip, temp, crc, ::checkActive) { percent ->
                            if (percent != previous) {
                                previous = percent
                                Queue.replace(clip.copy(status = if (percent < 50) "Uploading to SMB" else "Verifying SMB copy",
                                    progress = if (percent < 50) percent * 2 else (percent - 50) * 2, started = 0))
                            }
                        }
                    }
                } catch (e: Exception) {
                    checkActive()
                    android.util.Log.w("BlackholeSMB", "Write failed: ${e.javaClass.simpleName}")
                    error("Blackhole could not confirm the SMB save. Check the share, connection and write access before trying again.")
                }
            } else if (clip.overwrite) replaceOrCopy(clip, temp, crc)
                else Saved(publish(clip, temp, crc), "")
            val result = saved.uri
            val saving = if (src.bytes > 0) {
                val delta = ((1 - temp.length().toDouble() / src.bytes) * 100).toInt()
                if (delta >= 0) " • $delta% smaller" else " • ${-delta}% larger"
            } else ""
            val encoder = if (cpu) "Software" else "Surface encoder"
            val hash = if (crc == null) "" else "\nCRC32 %08X".format(crc.value)
            Queue.replace(clip.copy(status = "${bytes(temp.length())}$saving · $encoder$hash${saved.note}", progress = 100, output = result, phase = Phase.DONE, resultBytes = temp.length()))
        } finally {
            surface.delete()
            temp.delete()
        }
    }

    private fun replaceOrCopy(clip: Clip, file: File, crc: CRC32?) =
        replaceVideo(clip, file, crc, ::checkActive) ?: Saved(publish(clip, file, crc),
            "\nBlackhole saved a copy because this file could not be replaced.")

    private fun publish(clip: Clip, file: File, crc: CRC32?): Uri {
        val name = clip.config.filename(clip.name)
        val tree = clip.config.folder.takeIf { it.isNotBlank() }?.let(Uri::parse)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Blackhole")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = if (tree == null) checkNotNull(contentResolver.insert(collection, values))
        else {
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            checkNotNull(DocumentsContract.createDocument(contentResolver, root, "video/mp4", name)) {
                "Blackhole cannot write to this folder. Choose another folder."
            }
        }
        check(uri != clip.uri) { "The output would overwrite the input." }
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
            if (tree == null) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                check(contentResolver.update(uri, values, null, null) == 1)
            }
            checkNotNull(contentResolver.openFileDescriptor(uri, "r")).use {
                check(it.statSize == file.length() || it.statSize == -1L) { "Saved copy is incomplete" }
            }
            return uri
        } catch (e: Exception) {
            runCatching { if (tree == null) contentResolver.delete(uri, null, null) else DocumentsContract.deleteDocument(contentResolver, uri) }
            throw e
        }
    }

    private fun cancelBatch() {
        cancelled = true
        Queue.stopping.value = true
        Queue.clips.value = Queue.clips.value.map {
            if (it.phase == Phase.WAITING) it.copy(phase = Phase.FAILED, status = "Cancelled") else it
        }
        getSharedPreferences("jobs", Context.MODE_PRIVATE).edit().remove("unfinished").commit()
        FFmpegKit.cancel()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelled = true
        FFmpegKit.cancel()
        running = false
        Queue.busy.value = false
        Queue.clips.value = Queue.clips.value.map {
            if (it.phase != Phase.RUNNING) it
            else if (it.overwrite) it.copy(phase = Phase.FAILED, status = "Check the original and backup before trying again.")
            else it.copy(phase = Phase.WAITING, status = "Android paused this job.")
        }
        stopSelf()
    }

    override fun onDestroy() {
        if (running) {
            cancelled = true
            FFmpegKit.cancel()
            running = false
            lock?.let { if (it.isHeld) it.release() }
            Queue.allocation.value = Allocation(1, "Idle")
            Queue.busy.value = false
            Queue.stopping.value = false
        }
        lock?.let { if (it.isHeld) it.release() }
        scope.cancel()
        super.onDestroy()
    }
}
