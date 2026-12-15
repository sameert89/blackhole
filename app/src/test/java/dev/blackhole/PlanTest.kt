package dev.blackhole

import org.junit.Assert.*
import org.junit.Test

class PlanTest {
    private val src = Source(1080, 1920, 90.0, 60, true, 90000000)

    @Test fun discordBudgetIncludesAudio() {
        val p = presets.getValue("Discord").plan(src)
        assertEquals(10000000L, p.target!!)
        assertTrue((p.rate + p.audio) * 1000L * 90 / 8 < p.target!!)
        assertTrue(p.width < p.height && p.width <= 720)
    }

    @Test fun noUpscaleOrFakeAudio() {
        val p = Settings().plan(src.copy(width = 480, height = 270, audio = false))
        assertEquals(480, p.width)
        assertEquals(270, p.height)
        assertEquals(0, p.audio)
    }

    @Test fun impossibleLimitFails() {
        assertTrue(runCatching { Settings(limit = "1").plan(src.copy(seconds = 3600.0)) }.isFailure)
    }

    @Test fun fixedBudgetOverridesCrf() {
        for (limit in listOf("", "10")) {
            val config = Settings(software = true, limit = limit)
            val args = config.arguments("saf:2.mp4", "test.mp4", src, config.plan(src), true, 500)
            assertEquals(limit.isEmpty(), "-crf" in args)
            assertEquals(limit.isNotEmpty(), "-b:v" in args)
        }
    }

    @Test fun hardwareAndFallbackUseMatchingCodecs() {
        val config = Settings(hevc = true)
        val p = config.plan(src)
        assertTrue("hevc_mediacodec" in config.arguments("input", "out", src, p, false, p.rate))
        assertTrue("libx265" in config.arguments("input", "out", src, p, true, p.rate))
    }
}
