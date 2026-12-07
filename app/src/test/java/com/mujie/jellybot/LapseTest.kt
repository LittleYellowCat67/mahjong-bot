package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.32: timelapse timing and settings (acceptance items 3, 4, 10 of the 12/07 request) */
class LapseTest {
    /** frames produced for [sec] seconds of play, one screenshot per interval */
    private fun run(s: LapseSettings, sec: Double): LapseTimeline {
        val tl = LapseTimeline(s); var t = 0L
        while (t <= (sec * 1000).toLong()) { tl.onShot(t); t += s.intervalMs }
        return tl
    }

    @Test fun speedIsExactWhateverIntervalAndFps() {
        // 30x: 300 s of play -> 10 s of video, with 30 fps or 60 fps, screenshots every 0.5 s / 1 s / 2 s
        for (fps in listOf(30, 60)) for (iv in listOf(500L, 1000L, 2000L)) {
            val tl = run(LapseSettings(intervalMs = iv, fps = fps, speed = 30.0), 300.0)
            val videoSec = tl.framesOut.toDouble() / fps
            assertTrue("fps=$fps iv=$iv video=$videoSec", kotlin.math.abs(videoSec - 10.0) < 0.15)
        }
        // 120x: 10 min -> 5 s
        val tl = run(LapseSettings(intervalMs = 4000, fps = 30, speed = 120.0), 600.0)
        assertEquals(5.0, tl.framesOut / 30.0, 0.1)
    }

    @Test fun threeNumbersAreIndependent() {
        val a = LapseSettings(intervalMs = 1000, fps = 30, speed = 30.0)
        assertEquals(1.0, a.framesPerShot, 1e-9)
        assertEquals(2.0, a.videoSecPerMinute, 1e-9)
        val b = a.copy(fps = 60)            // smoother file, same speed
        assertEquals(2.0, b.framesPerShot, 1e-9); assertEquals(2.0, b.videoSecPerMinute, 1e-9)
        val c = a.copy(intervalMs = 2000)   // fewer screenshots, same speed
        assertEquals(2.0, c.framesPerShot, 1e-9); assertEquals(2.0, c.videoSecPerMinute, 1e-9)
        val d = a.copy(speed = 60.0)        // faster, half the screenshots are not needed
        assertEquals(0.5, d.framesPerShot, 1e-9); assertEquals(1.0, d.videoSecPerMinute, 1e-9)
        assertEquals(2.0, d.idealIntervalS, 1e-9)
    }

    @Test fun gapsAndLongPausesAreNotTurnedIntoFrozenVideo() {
        val s = LapseSettings(intervalMs = 1000, fps = 30, speed = 30.0)
        val tl = LapseTimeline(s)
        tl.onShot(0); tl.onShot(1000)
        val before = tl.framesOut
        // a 5 minute ad / pause: only one interval counts
        tl.gap(); val n = tl.onShot(301_000)
        assertTrue("n=$n", n <= 1)
        // and without gap() a single step is still capped at two intervals
        val m = tl.onShot(900_000)
        assertTrue("m=$m", m <= 2)
        assertTrue(tl.framesOut - before <= 3)
    }

    @Test fun firstShotAlwaysShownAndHoldsAddVideoTime() {
        val s = LapseSettings(intervalMs = 500, fps = 30, speed = 300.0)
        val tl = LapseTimeline(s)
        assertEquals(1, tl.onShot(0))
        val h = tl.holdFrames(); assertEquals(45, h)          // 1.5 s at 30 fps
        tl.onHold(h); assertEquals(46, tl.framesOut)
        assertEquals(1533, tl.videoMs)
    }

    @Test fun userInputIsCheckedAndClamped() {
        val ok = LapseInput.check("45", 2.0, 600.0, "播放速度", "倍"); assertEquals(45.0, ok.value!!, 0.0); assertEquals("", ok.message)
        assertEquals(45.0, LapseInput.check(" 45x ", 2.0, 600.0, "播放速度", "倍").value!!, 0.0)
        assertEquals(45.0, LapseInput.check("４５倍", 2.0, 600.0, "播放速度", "倍").value!!, 0.0)
        assertEquals(1.5, LapseInput.check("1,5", 0.5, 30.0, "截圖間隔", "秒").value!!, 0.0)
        val low = LapseInput.check("1", 2.0, 600.0, "播放速度", "倍"); assertEquals(2.0, low.value!!, 0.0); assertTrue(low.clamped)
        val high = LapseInput.check("100000", 2.0, 600.0, "播放速度", "倍"); assertEquals(600.0, high.value!!, 0.0); assertTrue(high.message.contains("600"))
        assertNull(LapseInput.check("abc", 2.0, 600.0, "播放速度", "倍").value)
        assertNull(LapseInput.check("", 2.0, 600.0, "播放速度", "倍").value)
        assertNull(LapseInput.check("NaN", 2.0, 600.0, "播放速度", "倍").value)
        val sane = LapseSettings.sane(LapseSettings(intervalMs = 1, fps = 999, speed = Double.NaN))
        assertEquals(500L, sane.intervalMs); assertEquals(60, sane.fps); assertEquals(30.0, sane.speed, 0.0)
    }

    @Test fun describeExplainsAndWarns() {
        val d = LapseInput.describe(LapseSettings(intervalMs = 1000, fps = 30, speed = 30.0))
        assertTrue(d, d.contains("影片 2 秒") && d.contains("1 格"))
        assertTrue(LapseInput.describe(LapseSettings(intervalMs = 500, fps = 30, speed = 120.0)).contains("用不到"))
        assertTrue(LapseInput.describe(LapseSettings(intervalMs = 10000, fps = 30, speed = 10.0)).contains("一頓一頓"))
    }

    @Test fun hudNumberIsSteadyAtHighSpeed() {
        val hud = LapseHud(30); hud.start("L18", 3, 1010)
        // the true count drops every frame; the shown one changes at most every 15 frames (0.5 s of video)
        var changes = 0; var last = -1
        for (f in 0L until 90L) { val v = hud.remainingAt(f, 1000 - f.toInt()); if (v != last) { changes++; last = v } }
        assertTrue("changes=$changes", changes in 5..7)
        assertEquals(0, hud.remainingAt(91, 0))            // the final 0 is shown at once
        assertEquals(0.5f, hud.progress(505), 1e-3f)
        assertEquals("L18 · 第3次", hud.label())
        assertTrue(hud.bannerText(LapseEvent.WIN).contains("過關"))
    }
}
