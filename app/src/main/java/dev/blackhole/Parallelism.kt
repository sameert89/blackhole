package dev.blackhole

import kotlin.math.roundToInt

data class Capacity(val cores: Int, val avc: Int, val hevc: Int) {
    val maximum = maxOf(1, cores, avc, hevc)
}

data class Allocation(val slots: Int, val reason: String, val cpu: Int? = null)

fun cpuPercent(processMs: Long, elapsedMs: Long, cores: Int): Int =
    (100.0 * processMs / elapsedMs.coerceAtLeast(1) / cores.coerceAtLeast(1))
        .roundToInt().coerceIn(0, 100)

// Only periodic samples can increase concurrency. Completion callbacks still
// recheck the user's ceiling and system pressure before refilling a slot.
class ParallelController {
    private var desired = 3
    private var lowSamples = 0
    private var wasAuto = true

    fun allocate(auto: Boolean, target: Int, limit: Int, cpu: Int?, running: Int,
                 waiting: Boolean, saver: Boolean, hot: Boolean, lowMemory: Boolean,
                 memorySlots: Int): Allocation {
        val max = limit.coerceAtLeast(1)
        val available = memorySlots.coerceIn(1, max)
        val pressure = when {
            saver -> "Battery Saver"
            hot -> "Thermal throttling"
            lowMemory -> "Low memory"
            else -> null
        }
        if (auto != wasAuto) {
            desired = running.coerceAtLeast(1)
            lowSamples = 0
            wasAuto = auto
        }
        if (pressure != null) {
            desired = 1
            lowSamples = 0
            return Allocation(1, pressure, cpu)
        }
        if (!auto) return Allocation(available, if (available < max) "Memory limit" else "Manual", cpu)
        desired = desired.coerceIn(1, available)
        if (cpu != null) {
            when {
                cpu > target + 4 -> {
                    desired = (minOf(desired, running) - 1).coerceAtLeast(1)
                    lowSamples = 0
                }
                cpu < target - 4 && waiting && running >= desired && desired < available -> {
                    lowSamples++
                    if (lowSamples >= 2) {
                        desired++
                        lowSamples = 0
                    }
                }
                else -> lowSamples = 0
            }
        }
        val reason = when {
            desired == available && available < max -> "Memory limit"
            desired == max -> "Job limit"
            else -> "Auto · $target% CPU target"
        }
        return Allocation(desired, reason, cpu)
    }
}
