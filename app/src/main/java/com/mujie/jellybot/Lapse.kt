package com.mujie.jellybot

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * v2.32 timelapse (user 12/07: "移除原本錄影功能，改為縮時攝影"). The pure part (settings, input checks, timeline, HUD model,
 * layout constants), JVM-tested in LapseTest; the encoder lives in LapseRecorder.
 *
 * Three DIFFERENT numbers, never mixed up:
 *  - capture interval [LapseSettings.intervalMs]: REAL time between two screenshots of the game (how often we sample it);
 *  - output FPS [LapseSettings.fps]: frames per second of the MP4 file (smoothness / player compatibility, not a speed);
 *  - playback speed [LapseSettings.speed]: how many times faster than real time the video runs (30 = 30 s of play per
 *    second of video).
 * The timeline maps every screenshot to 0, 1 or more output frames, so the speed is exact whatever the other two are.
 * Event cards (attempt start / win / loss) are held for a fixed amount of VIDEO time on top ([LapseSettings.holdMs]).
 */
data class LapseSettings(
    val enabled: Boolean = true,
    val intervalMs: Long = (INTERVAL_DEF_S * 1000).toLong(),
    val fps: Int = FPS_DEF,
    val speed: Double = SPEED_DEF,
    val holdMs: Long = 1500L,
    val keepLost: Boolean = false,
    val width: Int = 720,
) {
    /** output frames one screenshot fills on average (1.0 = every screenshot is exactly one video frame) */
    val framesPerShot: Double get() = intervalMs / 1000.0 * fps / speed
    /** seconds of video per minute of play */
    val videoSecPerMinute: Double get() = 60.0 / speed
    /** the capture interval (s) that gives exactly one screenshot per output frame */
    val idealIntervalS: Double get() = speed / fps

    companion object {
        const val INTERVAL_MIN_S = 0.5; const val INTERVAL_MAX_S = 30.0; const val INTERVAL_DEF_S = 1.0
        const val FPS_MIN = 10; const val FPS_MAX = 60; const val FPS_DEF = 30
        const val SPEED_MIN = 2.0; const val SPEED_MAX = 600.0; const val SPEED_DEF = 30.0
        const val HOLD_MIN_MS = 500L; const val HOLD_MAX_MS = 5000L

        /** clamps everything into range (stored values from older versions or hand-edited prefs) */
        fun sane(s: LapseSettings) = s.copy(
            intervalMs = s.intervalMs.coerceIn((INTERVAL_MIN_S * 1000).toLong(), (INTERVAL_MAX_S * 1000).toLong()),
            fps = s.fps.coerceIn(FPS_MIN, FPS_MAX),
            speed = if (s.speed.isFinite()) s.speed.coerceIn(SPEED_MIN, SPEED_MAX) else SPEED_DEF,
            holdMs = s.holdMs.coerceIn(HOLD_MIN_MS, HOLD_MAX_MS),
            width = s.width.coerceIn(320, 1440),
        )
    }
}

/** result of checking one number typed by the user: [value] to store (null = keep the old one), [message] to show */
data class NumCheck(val value: Double?, val message: String, val clamped: Boolean)

object LapseInput {
    /**
     * A number typed into a settings field. Accepts "30", "30x", "30×", "30倍", "1.5", "1,5", full-width digits.
     * Out of range -> clamped (and said so); not a number -> null (the old value stays).
     */
    fun check(text: String, min: Double, max: Double, what: String, unit: String): NumCheck {
        val t = text.trim().map { c -> if (c in '０'..'９') ('0' + (c - '０')) else c }.joinToString("")
            .replace('，', '.').replace(',', '.').replace('．', '.')
            .removeSuffix("倍").removeSuffix("x").removeSuffix("X").removeSuffix("×").removeSuffix("秒").removeSuffix("s")
            .removeSuffix("fps").removeSuffix("FPS").trim()
        if (t.isEmpty()) return NumCheck(null, "$what：請輸入數字（$min–$max$unit）", false)
        val v = t.toDoubleOrNull() ?: return NumCheck(null, "$what：「$text」不是數字，沿用原本的設定", false)
        if (!v.isFinite()) return NumCheck(null, "$what：數字無效，沿用原本的設定", false)
        if (v < min) return NumCheck(min, "$what：最小 ${fmt(min)}$unit，已改成 ${fmt(min)}$unit", true)
        if (v > max) return NumCheck(max, "$what：最大 ${fmt(max)}$unit，已改成 ${fmt(max)}$unit", true)
        return NumCheck(v, "", false)
    }

    fun fmt(v: Double): String = if (v == floor(v) && v < 1e9) v.toLong().toString() else "%.2f".format(java.util.Locale.US, v).trimEnd('0').trimEnd('.')

    /** plain-language summary of what the three settings do together, plus a hint when they don't fit well */
    fun describe(s: LapseSettings): String {
        val sb = StringBuilder()
        sb.append("截圖：每 ${fmt(s.intervalMs / 1000.0)} 秒一張（實際時間）\n")
        sb.append("影片：${s.fps} FPS（播放流暢度，不影響速度）\n")
        sb.append("速度：${fmt(s.speed)} 倍（實際 1 分鐘 → 影片 ${fmt(((s.videoSecPerMinute * 10).roundToInt()) / 10.0)} 秒）\n")
        val f = s.framesPerShot
        sb.append("每張截圖在影片中約佔 ${fmt(((f * 100).roundToInt()) / 100.0)} 格")
        when {
            f < 0.5 -> sb.append("\n⚠ 截圖比影片需要的多：約 ${((1 - f) * 100).roundToInt()}% 的截圖用不到；可把間隔調大到 ${fmt(((s.idealIntervalS * 10).roundToInt()) / 10.0)} 秒（= 速度 ÷ FPS）")
            f > 3.0 -> sb.append("\n⚠ 截圖太少：每張要重複約 ${f.roundToInt()} 格，畫面會一頓一頓；可把間隔調小到 ${fmt(((s.idealIntervalS * 10).roundToInt()) / 10.0)} 秒（= 速度 ÷ FPS）")
        }
        return sb.toString()
    }
}

/**
 * Real time -> video frames. Only in-level time counts: [gap] after menus / ads / our own pauses, and any single step is
 * capped at two capture intervals, so a long interruption never turns into seconds of frozen video.
 */
class LapseTimeline(val s: LapseSettings) {
    private var activeMs = 0.0
    private var lastShotAt = -1L
    var framesOut = 0L; private set
    var shots = 0L; private set
    var unusedShots = 0L; private set
    /** real (in-level) seconds covered so far */
    val activeSec: Double get() = activeMs / 1000.0
    /** video length so far, ms (holds included) */
    val videoMs: Long get() = framesOut * 1000L / s.fps
    private val maxRepeat = 2 * s.fps

    /** a screenshot taken at [now]: how many output frames it fills (0 = skip it, the timeline is ahead) */
    fun onShot(now: Long): Int {
        val dt = if (lastShotAt < 0) s.intervalMs.toDouble() else (now - lastShotAt).coerceIn(0L, 2 * s.intervalMs).toDouble()
        lastShotAt = now; shots++
        activeMs += dt
        val target = floor(activeMs / 1000.0 / s.speed * s.fps).toLong()
        var n = (target - framesOut).coerceAtLeast(0L)
        if (framesOut == 0L && n == 0L) n = 1          // the very first screenshot is always shown
        n = n.coerceAtMost(maxRepeat.toLong())
        if (n == 0L) unusedShots++
        framesOut += n
        return n.toInt()
    }

    /** an event card: video frames it is held for (they add video time, not play time) */
    fun holdFrames(): Int = ((s.holdMs / 1000.0) * s.fps).roundToInt().coerceAtLeast(1)

    fun onHold(frames: Int) { framesOut += frames }

    /** the next screenshot follows a pause / menu / ad: don't count the time in between */
    fun gap() { lastShotAt = -1L }
}

enum class LapseEvent { START, WIN, LOSS, DEADEND, STUCK, STOP, REVIVE }

/** what the burned-in text shows; numbers are steadied so they don't flicker at high speed */
class LapseHud(private val fps: Int) {
    var level = ""; var attempt = 0
    var totalAtStart = -1
    private var shown = -1; private var shownAt = -1_000_000L
    /**
     * the remaining-cubes number changes at most every 0.5 s of VIDEO time (≤ 2 updates per video second). v2.32 check on
     * real frames of log 20261207 (tools/lapse_preview.py): with 0.25 s it changed 3.6× per second at 60× — each value
     * stood barely long enough to read a 3-digit number; the progress bar above carries the trend in between.
     */
    private val minHoldFrames = maxOf(1, (fps * 0.5).roundToInt())

    fun start(level: String, attempt: Int, total: Int) { this.level = level; this.attempt = attempt; totalAtStart = total; shown = -1; shownAt = -1_000_000L }

    fun remainingAt(frame: Long, actual: Int): Int {
        if (actual < 0) return shown
        if (shown < 0 || frame - shownAt >= minHoldFrames || actual == 0) { shown = actual; shownAt = frame }
        return shown
    }

    /** 0..1 cleared share for the progress bar (moves smoothly, no digits to read) */
    fun progress(actual: Int): Float = if (totalAtStart <= 0 || actual < 0) 0f else (1f - actual.toFloat() / totalAtStart).coerceIn(0f, 1f)

    fun label(): String = if (level.isEmpty()) "" else if (attempt > 0) "$level · 第${attempt}次" else level

    fun bannerText(e: LapseEvent, extra: String = ""): String = when (e) {
        LapseEvent.START -> "$level 第${attempt}次 開始"
        LapseEvent.WIN -> "過關！"
        LapseEvent.LOSS -> "失敗 · 沒有空位"
        LapseEvent.DEADEND -> "卡死 · 重開"
        LapseEvent.STUCK -> "沒有好的一步 · 重開"
        LapseEvent.STOP -> "停止"
        LapseEvent.REVIVE -> "看廣告復活"
    } + (if (extra.isNotEmpty()) " $extra" else "")
}

/**
 * Burned-in text design for FAST viewing (sizes are fractions of the video width; checked on real frames of log 20261207
 * rendered into a 30x / 60x timelapse, see tools/lapse_preview.py): bold sans, white with a dark outline on a dark
 * translucent box, few words, numbers with tabular digits, one fixed place per item, event cards held ≥ 1.5 s.
 */
object LapseLayout {
    const val MARGIN = 0.022f          // × width
    const val LABEL_SIZE = 0.052f      // level / attempt, top-left
    const val REMAIN_SIZE = 0.074f     // remaining cubes number, top-right (same corner as the live counter)
    const val REMAIN_LABEL_SIZE = 0.042f
    const val BANNER_SIZE = 0.088f     // event card text, centre
    const val BAR_H = 0.012f           // progress bar along the top edge
    const val STROKE = 0.16f           // outline width × text size
    const val BOX_ALPHA = 165          // 0..255, dark box behind every text
    const val BOX_PAD = 0.30f          // × text size
    const val BANNER_Y = 0.30f         // × height, centre of the event card
}
