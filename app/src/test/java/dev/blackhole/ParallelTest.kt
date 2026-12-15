package dev.blackhole

import org.junit.Assert.*
import org.junit.Test

class ParallelTest {
    private val engine = ParallelController()
    private fun tick(cpu: Int? = 30, active: Int = 3, waiting: Boolean = true,
                     manual: Boolean = false, limit: Int = 12, target: Int = 80,
                     saver: Boolean = false, hot: Boolean = false, low: Boolean = false,
                     memory: Int = 20) = engine.allocate(!manual, target, limit, cpu, active,
        waiting, saver, hot, low, memory).slots

    @Test fun threeJobsAtThirtyPercentCanScalePastThree() {
        assertEquals(3, tick())
        assertEquals(3, tick(cpu = null))
        assertEquals(4, tick())
        for (n in 4..7) {
            assertEquals(n, tick(active = n))
            assertEquals(n + 1, tick(active = n))
        }
        assertEquals(8, tick(80, 8))
        assertEquals(7, tick(91, 8))
    }

    @Test fun targetCeilingAndIdleQueueAreRespected() {
        repeat(10) { assertEquals(3, tick(waiting = false)) }
        repeat(10) { assertEquals(3, tick(limit = 3)) }
        assertEquals(2, tick(cpu = 60, target = 50))
        assertEquals(1, tick(cpu = 96, active = 2))
        assertEquals(1, tick(cpu = 96, active = 1))
    }

    @Test fun systemPressureOverridesBothModes() {
        for (manual in listOf(false, true)) {
            assertEquals(1, tick(manual = manual, saver = true))
            assertEquals(1, tick(manual = manual, hot = true))
            assertEquals(1, tick(manual = manual, low = true))
        }
        assertEquals(5, tick(manual = true, memory = 5))
        assertEquals(12, tick(manual = true, cpu = 99))
    }

    @Test fun limitsAndCpuUseDeviceCapacity() {
        assertEquals(8, Capacity(8, 0, 0).maximum)
        assertEquals(16, Capacity(8, 16, 4).maximum)
        assertEquals(30, cpuPercent(3600, 1500, 8))
        assertEquals(80, cpuPercent(9600, 1500, 8))
    }
}
