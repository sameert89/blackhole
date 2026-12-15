package dev.blackhole

import androidx.compose.foundation.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.graphics.Color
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
fun toggle(label: String, state: Boolean, set: (Boolean) -> Unit) {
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
    val fixed = c.limit.isNotBlank() || c.bitrate.isNotBlank()
    val custom = c.preset == "Custom"
    var last by rememberSaveable { mutableStateOf("Balanced") }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth().background(panel, androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).padding(4.dp)) {
            listOf("Presets", "Custom").forEachIndexed { index, name ->
                val active = custom == (index == 1)
                Surface(onClick = {
                    if (!active) {
                        if (custom) update(presets.getValue(last))
                        else {
                            last = c.preset
                            update(c.copy(preset = "Custom"))
                        }
                    }
                }, modifier = Modifier.weight(1f), shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
                    color = if (active) accent else Color.Transparent) {
                    Box(Modifier.height(44.dp), contentAlignment = Alignment.Center) {
                        Text(name, fontWeight = FontWeight.SemiBold, color = if (active) ink else muted)
                    }
                }
            }
        }
        if (!custom) {
            val symbols = listOf(Icons.Rounded.Tune, Icons.Rounded.SmartDisplay, Icons.Rounded.Inventory2,
                Icons.Rounded.Chat, Icons.Rounded.SportsEsports)
            val notes = listOf("1080p · H.264", "4K · High quality", "Original · HEVC",
                "720p · 16 MB", "720p · 10 MB")
            val colors = listOf(accent, Color(0xFFFF908E), Color(0xFFFFCD7D), Color(0xFF74E4AD), Color(0xFFB3ADFF))
            presets.keys.toList().chunked(2).forEachIndexed { row, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    pair.forEachIndexed { column, name ->
                        val index = row * 2 + column
                        val selected = c.preset == name
                        Surface(onClick = { update(presets.getValue(name)) },
                            modifier = Modifier.weight(1f), shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
                            color = if (selected) Color(0xFF193B36) else panel,
                            border = if (selected) BorderStroke(1.5.dp, accent) else null) {
                            Column(Modifier.padding(16.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Icon(symbols[index], null, Modifier.size(30.dp), tint = colors[index])
                                    if (selected) Icon(Icons.Rounded.CheckCircle, "Selected", tint = accent)
                                }
                                Spacer(Modifier.height(10.dp))
                                Text(name, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                                Hint(notes[index])
                            }
                        }
                    }
                }
            }
            Hint(when (c.preset) {
                "Archival" -> "This preset trades speed for detail. Compression is still lossy."
                "WhatsApp", "Discord" -> "Blackhole checks the size of each file before saving it."
                else -> "Blackhole keeps smaller videos at their original resolution."
            })
            return@Column
        }
        Panel {
            Title("Quality and size")
            choices("Quality", listOf("Low", "Medium", "High"), c.quality) {
                update(c.copy(quality = it, bitrate = "", crf = when (it) {
                    "Low" -> 29
                    "Medium" -> 23
                    else -> 18
                }))
            }
            number("Size limit per video (MB)", c.limit) {
                update(c.copy(limit = it.replace(',', '.'), bitrate = ""))
            }
            Hint(if (c.limit.isBlank()) "Leave this field blank to use the quality setting."
                else "The size limit takes priority. Long videos may use a lower resolution.")
        }
        Panel {
            Title("Video")
                choices("Video codec", listOf("H.264", "H.265"), if (c.hevc) "H.265" else "H.264") {
                    update(c.copy(hevc = it == "H.265"))
                }
                toggle("Software encoding", c.software) { update(c.copy(software = it)) }
                Hint(if (c.software) "Use x264 or x265 for precise quality control."
                    else "Use MediaCodec when available. Retry in software on failure.")
                fun edgeLabel(n: Int) = if (n == 0) "Original" else "${n}p"
                choices("Resolution ceiling", listOf(0, 2160, 1440, 1080, 720, 480, 360).map(::edgeLabel),
                    edgeLabel(c.shortEdge)) { update(c.copy(shortEdge = it.dropLast(1).toIntOrNull() ?: 0)) }
                choices("Frame rate cap", listOf("Source", "60", "30", "25", "24", "15"),
                    if (c.fps == 0) "Source" else c.fps.toString()) { update(c.copy(fps = it.toIntOrNull() ?: 0)) }
                if (c.limit.isBlank()) number("Video bitrate (kb/s)", c.bitrate) {
                    update(c.copy(bitrate = it))
                }
                if (c.software) {
                    if (!fixed) {
                        Text("CRF ${c.crf}  ·  Lower values retain more detail.")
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
        }
        Panel {
                Title("Audio and output")
                choices("AAC audio (kb/s)", listOf("Mute", "64", "96", "128", "192", "256"),
                    if (c.audio == 0) "Mute" else c.audio.toString()) { update(c.copy(audio = it.toIntOrNull() ?: 0)) }
                if (c.audio > 0) toggle("Mono audio", c.mono) { update(c.copy(mono = it)) }
                toggle("Deinterlace (YADIF)", c.deinterlace) { update(c.copy(deinterlace = it)) }
                toggle("MP4 fast start", c.fastStart) { update(c.copy(fastStart = it)) }
                toggle("Calculate CRC32", c.checksum) { update(c.copy(checksum = it)) }
                TextButton(onClick = { update(Settings(preset = "Custom")) }) { Text("Reset custom settings") }
        }
    }
}
