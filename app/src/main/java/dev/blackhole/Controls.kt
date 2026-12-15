package dev.blackhole

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
private fun choices(label: String, options: List<String>, current: String, select: (String) -> Unit) {
    Text(label, fontWeight = FontWeight.Medium, fontSize = 15.sp)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { name ->
            FilterChip(selected = name == current, onClick = { select(name) }, label = { Text(name) })
        }
    }
}

@Composable
private fun toggle(label: String, state: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(state, set)
    }
}

@Composable
private fun number(label: String, value: String, set: (String) -> Unit) {
    OutlinedTextField(value, set, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth())
}

@Composable
fun Controls(c: Settings, update: (Settings) -> Unit) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    val fixed = c.limit.isNotBlank() || c.bitrate.isNotBlank()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        choices("Preset", presets.keys.toList(), c.preset) { update(presets.getValue(it)) }
        Panel {
            val codec = if (c.hevc) "H.265" else "H.264"
            val edge = if (c.shortEdge == 0) "Original" else "≤ ${c.shortEdge}p"
            val engine = if (c.software) "Software" else "Hardware first"
            Hint("$codec   •   $edge   •   $engine")
            if (c.preset == "Archival") Hint("High fidelity, lossy HEVC. Slower and more CPU intensive.")
            choices("Quality", listOf("Low", "Medium", "High"), c.quality) {
                update(c.copy(quality = it, bitrate = "", crf = when (it) {
                    "Low" -> 29
                    "Medium" -> 23
                    else -> 18
                }))
            }
            number("Maximum MB per video (optional)", c.limit) {
                update(c.copy(limit = it.replace(',', '.'), bitrate = ""))
            }
            Hint(if (c.limit.isBlank()) "Leave blank for quality-based compression."
                else "The size limit takes priority. Long videos may use a lower resolution.")
        }
        Panel {
            TextButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth()) {
                Text(if (advanced) "Hide advanced settings" else "Advanced settings", fontSize = 16.sp)
            }
            if (advanced) {
                choices("Video codec", listOf("H.264", "H.265"), if (c.hevc) "H.265" else "H.264") {
                    update(c.copy(hevc = it == "H.265"))
                }
                toggle("Software encoding", c.software) { update(c.copy(software = it)) }
                Hint(if (c.software) "x264 / x265 • precise quality control"
                    else "Use MediaCodec when available. Retry in software on failure.")
                fun edgeLabel(n: Int) = if (n == 0) "Original" else "${n}p"
                choices("Resolution ceiling", listOf(0, 2160, 1440, 1080, 720, 480, 360).map(::edgeLabel),
                    edgeLabel(c.shortEdge)) { update(c.copy(shortEdge = it.dropLast(1).toIntOrNull() ?: 0)) }
                choices("Frame rate cap", listOf("Source", "60", "30", "25", "24", "15"),
                    if (c.fps == 0) "Source" else c.fps.toString()) { update(c.copy(fps = it.toIntOrNull() ?: 0)) }
                if (c.limit.isBlank()) number("Video kb/s (blank for auto)", c.bitrate) {
                    update(c.copy(bitrate = it))
                }
                if (c.software) {
                    if (!fixed) {
                        Text("CRF ${c.crf}  •  lower is higher quality")
                        Slider(c.crf.toFloat(), { update(c.copy(crf = it.roundToInt(), quality = "Custom")) },
                            valueRange = 10f..35f, steps = 24)
                    } else Hint("Clear the size and bitrate fields to use CRF.")
                    choices("Encoding speed", listOf("ultrafast", "veryfast", "fast", "medium", "slow"),
                        c.speed) { update(c.copy(speed = it)) }
                    choices("Tune", listOf("auto", "animation", "grain", "zerolatency"), c.tune) {
                        update(c.copy(tune = it))
                    }
                }
                choices("Keyframe interval (frames)", listOf("Auto", "30", "60", "120", "240"),
                    if (c.gop == 0) "Auto" else c.gop.toString()) { update(c.copy(gop = it.toIntOrNull() ?: 0)) }
                choices("AAC audio (kb/s)", listOf("Mute", "64", "96", "128", "192", "256"),
                    if (c.audio == 0) "Mute" else c.audio.toString()) { update(c.copy(audio = it.toIntOrNull() ?: 0)) }
                if (c.audio > 0) toggle("Mono audio", c.mono) { update(c.copy(mono = it)) }
                toggle("Deinterlace (YADIF)", c.deinterlace) { update(c.copy(deinterlace = it)) }
                toggle("MP4 fast start", c.fastStart) { update(c.copy(fastStart = it)) }
                toggle("Calculate CRC32", c.checksum) { update(c.copy(checksum = it)) }
                TextButton(onClick = { update(presets.getValue(c.preset)) }) { Text("Reset to ${c.preset}") }
            }
        }
    }
}
