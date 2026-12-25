package dev.blackhole

import kotlin.math.*

data class Source(val width: Int, val height: Int, val seconds: Double,
                  val fps: Int, val audio: Boolean, val bytes: Long)

data class Settings(
    val preset: String = "Balanced",
    val hevc: Boolean = false,
    val shortEdge: Int = 1080,
    val fps: Int = 0,
    val quality: String = "Medium",
    val limit: String = "",
    val software: Boolean = false,
    val crf: Int = 23,
    val speed: String = "veryfast",
    val audio: Int = 128,
    val mono: Boolean = false,
    val gop: Int = 0,
    val tune: String = "auto",
    val bitrate: String = "",
    val checksum: Boolean = false,
    val fastStart: Boolean = true,
    val deinterlace: Boolean = false,
    val folder: String = "",
    val pattern: String = "{name}_BH",
    val smallerOnly: Boolean = true,
    val besideSource: Boolean = true
) {
    fun cap(): Long? = if (limit.isBlank()) null else {
        val mb = limit.toDoubleOrNull()
        require(mb != null && mb in 0.1..100000.0) { "Enter a limit from 0.1 to 100000 MB." }
        (mb * 1_000_000).toLong()
    }
}

val presets = linkedMapOf(
    "Balanced" to Settings(),
    "YouTube" to Settings("YouTube", shortEdge = 2160, quality = "High", crf = 18, audio = 192),
    "Archival" to Settings("Archival", hevc = true, shortEdge = 0, quality = "High",
        software = true, crf = 16, speed = "medium", audio = 256),
    "WhatsApp" to Settings("WhatsApp", shortEdge = 720, fps = 30, limit = "16", audio = 96),
    "Discord" to Settings("Discord", shortEdge = 720, fps = 30, limit = "10", audio = 96)
)

data class Plan(val width: Int, val height: Int, val rate: Int, val audio: Int,
                val target: Long?, val fixed: Boolean)

fun Settings.plan(src: Source): Plan {
    require(src.seconds > 0 && min(src.width, src.height) >= 2) { "The video duration or dimensions are missing." }
    val cap = cap()
    val rate = if (fps == 0) src.fps else min(fps, src.fps)
    val budget = cap?.let { floor((it - 16384) * 0.94 * 8 / src.seconds / 1000).toInt() }
    val sound = when {
        !src.audio || audio == 0 -> 0
        budget == null -> audio
        else -> min(audio, max(32, budget / 5))
    }
    val ceiling = when {
        budget == null -> Int.MAX_VALUE
        budget - sound < 220 -> 240
        budget - sound < 500 -> 360
        budget - sound < 1000 -> 480
        budget - sound < 2200 -> 720
        else -> Int.MAX_VALUE
    }
    val edge = min(ceiling, if (shortEdge == 0) Int.MAX_VALUE else shortEdge)
    val ratio = min(1.0, edge.toDouble() / min(src.width, src.height))
    fun even(n: Int) = ((n * ratio / 2).roundToInt() * 2).coerceIn(2, n - n % 2)
    val w = even(src.width)
    val h = even(src.height)
    val density = when (quality) { "Low" -> .044; "High" -> .13; else -> .078 }
    val suggested = (w.toDouble() * h * rate * density * (if (hevc) .7 else 1.0) / 1000)
        .roundToInt().coerceIn(100, 150000)
    val kbps = when {
        budget != null -> {
            require(budget - sound >= 80) { "The limit is too low for this duration. Raise it or mute the audio." }
            min(budget - sound, suggested)
        }
        bitrate.isNotBlank() -> bitrate.toIntOrNull()?.takeIf { it in 80..150000 }
            ?: error("Enter a video bitrate from 80 to 150000 kb/s.")
        else -> suggested
    }
    return Plan(w, h, kbps, sound, cap, cap != null || bitrate.isNotBlank())
}

fun Settings.arguments(input: String, output: String, src: Source, p: Plan,
                       cpu: Boolean, kbps: Int, original: String = input): Array<String> = buildList {
    addAll(listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-y",
        "-protocol_whitelist", "file,saf,fd,pipe", "-i", input))
    if (!cpu && p.audio > 0) addAll(listOf("-i", original))
    addAll(listOf("-map", "0:V:0",
        "-map_metadata", "-1", "-map_chapters", "-1"))
    if (cpu) {
        val filters = buildList {
            if (deinterlace) add("yadif")
            if (fps > 0 && fps < src.fps) add("fps=$fps")
            if (src.width != p.width || src.height != p.height)
                add("scale=${p.width}:${p.height}:flags=fast_bilinear")
            add("format=yuv420p")
        }
        addAll(listOf("-vf", filters.joinToString(","), "-c:v", if (hevc) "libx265" else "libx264"))
        addAll(listOf("-preset", speed, "-threads", "4"))
        if (tune != "auto") addAll(listOf("-tune", tune))
        if (hevc) addAll(listOf("-x265-params", "pools=4:log-level=error"))
        if (!p.fixed) addAll(listOf("-crf", crf.toString()))
        else addAll(listOf("-b:v", "${kbps}k"))
        if (gop > 0) addAll(listOf("-g", gop.toString()))
    } else {
        // The surface encoder has already produced the video track.
        addAll(listOf("-c:v", "copy"))
    }
    if (hevc) addAll(listOf("-tag:v", "hvc1"))
    if (p.audio == 0) add("-an")
    else addAll(listOf("-map", if (cpu) "0:a:0?" else "1:a:0?", "-c:a", "aac", "-b:a", "${p.audio}k",
        "-ac", if (mono || p.audio < 64) "1" else "2"))
    if (fastStart) addAll(listOf("-movflags", "+faststart"))
    add(output)
}.toTypedArray()

// Compare the estimate for this source, including audio and MP4 overhead.
// Invalid plans still go through normal input validation.
fun Settings.skipInput(src: Source): Boolean = smallerOnly && src.bytes > 0 &&
    runCatching { estimate(src) >= src.bytes }.getOrDefault(false)

fun Settings.skipResult(original: Long, encoded: Long): Boolean =
    smallerOnly && (original <= 0L || encoded >= original)

fun Settings.estimate(src: Source): Long {
    val p = plan(src)
    val factor = if (software && !p.fixed) 2.0.pow((23 - crf) / 6.0) else 1.0
    val video = if (software && !p.fixed) p.width.toDouble() * p.height *
        (if (fps > 0) min(fps, src.fps) else src.fps) * .078 / 1000 * factor *
        (if (hevc) .7 else 1.0) else p.rate.toDouble()
    val total = ((video + p.audio) * 125 * src.seconds * 1.015 + 4096).toLong()
    return min(total, p.target ?: Long.MAX_VALUE)
}

// Schedule the remaining work into the first available encoder slot.
fun finishSeconds(active: List<Double>, waiting: List<Double>, slots: Int): Double {
    val lanes = MutableList(max(slots, active.size)) { active.getOrElse(it) { 0.0 } }
    repeat(lanes.size - slots) { lanes.removeAt(lanes.indices.minBy { lanes[it] }) }
    for (time in waiting) {
        val index = lanes.indices.minBy { lanes[it] }
        lanes[index] += time
    }
    return lanes.maxOrNull() ?: 0.0
}

fun similarFrame(first: IntArray, second: IntArray): Boolean {
    if (first.isEmpty() || first.size != second.size) return false
    var error = 0L
    var row = 0
    val width = if (first.size == 576) 24 else first.size
    for (i in first.indices) {
        for (shift in 0..16 step 8) {
            row += abs(((first[i] shr shift) and 255) - ((second[i] shr shift) and 255))
        }
        if ((i + 1) % width == 0) {
            if (row > 3 * width * 85) return false
            error += row
            row = 0
        }
    }
    return error < 3L * first.size * 38
}

fun Settings.filename(original: String): String {
    val base = pattern.trim().removeSuffix(".mp4").ifBlank { "{name}_BH" }
        .replace("{preset}", preset).replace("{codec}", if (hevc) "HEVC" else "AVC")
        .replace("{name}", original.substringBeforeLast('.'))
        .map { if (it.code < 32 || it in "/\\:*?\"<>|") '_' else it }.joinToString("")
        .trim(' ', '.').take(60).ifBlank { "Video" }
    return "$base.mp4"
}
