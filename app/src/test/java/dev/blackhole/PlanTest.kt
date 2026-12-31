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
        assertTrue("copy" in config.arguments("input", "out", src, p, false, p.rate))
        assertTrue("libx265" in config.arguments("input", "out", src, p, true, p.rate))
    }

    @Test fun estimatesRespectTheCap() {
        val cfg = presets.getValue("Discord")
        assertTrue(cfg.estimate(src) in 1L..10000000L)
        assertTrue(Settings(quality = "High").estimate(src) > Settings(quality = "Low").estimate(src))
    }

    @Test fun parallelFinishUsesTheFirstFreeSlot() {
        assertEquals(55.0, finishSeconds(listOf(10.0, 40.0), listOf(30.0, 15.0), 2), .001)
        assertEquals(85.0, finishSeconds(listOf(10.0, 40.0), listOf(30.0, 15.0), 1), .001)
    }

    @Test fun greenBandFailsPictureCheck() {
        val frame = IntArray(576) { 0x888888 }
        val damaged = frame.copyOf()
        damaged.fill(0x00ff00, 480)
        assertFalse(similarFrame(frame, damaged))
        assertTrue(similarFrame(frame, IntArray(576) { 0x858585 }))
    }

    @Test fun customFilenameStaysInsideFolder() {
        assertEquals("Trip_HEVC.mp4", Settings(hevc = true, pattern = "{name}_{codec}").filename("Trip.mov"))
        assertFalse(Settings(pattern = "../{name}").filename("Test").contains('/'))
    }

    @Test fun filenamePatternPreservesLongNamesAndUnicode() {
        val original = "A long video title with a lot of detail and extra words beyond sixty characters 漢字 🚀.mkv"
        assertEquals(original.removeSuffix(".mkv") + ".mp4", Settings(pattern = "{name}").filename(original))
        val longPattern = "x".repeat(100) + "_{name}_{codec}"
        assertEquals("x".repeat(100) + "_Trip_AVC.mp4", Settings(pattern = longPattern).filename("Trip.mov"))
        assertEquals("No extension.mp4", Settings(pattern = "{name}").filename("No extension"))
    }

    @Test fun mixedPortraitBatchSkipsOnlyTheFileThatWouldGrow() {
        val config = Settings(shortEdge = 720, hevc = true, fps = 30, bitrate = "1000", audio = 64)
        val reel = Source(480, 854, 60.0, 30, true, 4500000)
        val ten = List(9) { src.copy(seconds = 60.0) } + reel
        assertEquals(listOf(reel), ten.filter(config::skipInput))
        assertTrue(config.estimate(reel) > reel.bytes * 1.79)
        assertFalse(config.skipInput(reel.copy(bytes = 14000000)))
        assertFalse(config.copy(smallerOnly = false).skipInput(reel))
        assertEquals(480, config.plan(reel).width)
        assertEquals(720, config.plan(src).width)
        assertEquals(478, config.plan(reel.copy(width = 479)).width)
    }

    @Test fun noSavingsIncludesEqualSizeAndFinalOvershoot() {
        val config = Settings()
        val equal = src.copy(bytes = config.estimate(src))
        assertTrue(config.skipInput(equal))
        assertTrue(config.skipResult(100, 100))
        assertTrue(config.skipResult(100, 101))
        assertFalse(config.skipResult(100, 99))
        assertFalse(config.copy(smallerOnly = false).skipResult(100, 101))
        assertFalse(config.skipInput(src.copy(bytes = 0)))
        assertTrue(config.skipResult(0, 100))
    }
}
