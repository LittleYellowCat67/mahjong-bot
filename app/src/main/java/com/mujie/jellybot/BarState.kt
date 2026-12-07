package com.mujie.jellybot

/**
 * v2.32 control bar auto-hide (user 12/07). Pure state machine, JVM-tested in BarStateTest; Overlay wires it to the views.
 *  - no touch on the bar for [hideAfterMs] (5 s) -> HIDDEN: only a small handle stays where the bar was;
 *  - while HIDDEN the first touch only brings the bar back (the whole gesture is swallowed: nothing under the finger fires);
 *  - controls react from the second touch on; a short guard ([guardMs]) after the reveal swallows a fast double tap and the
 *    end of the revealing gesture (the fade-in animation runs during it);
 *  - every touch of the bar (tap, drag) restarts the 5 s; text the bot writes into the bar does not;
 *  - the bar never hides while a finger is down on it (dragging) or while [pinned].
 */
class BarState(var hideAfterMs: Long = 5_000L, var guardMs: Long = 350L) {
    enum class Mode { SHOWN, HIDDEN }
    enum class Touch { REVEAL, SWALLOW, PASS }

    var mode = Mode.SHOWN; private set
    var pinned = false
    private var lastTouchAt = 0L
    private var revealedAt = Long.MIN_VALUE / 2
    private var down = false
    private var swallowing = false
    var reveals = 0; private set
    var swallowed = 0; private set

    fun start(now: Long) { mode = Mode.SHOWN; lastTouchAt = now; down = false; swallowing = false }

    /** a finger touched the bar window */
    fun onDown(now: Long): Touch {
        down = true; lastTouchAt = now
        return when {
            mode == Mode.HIDDEN -> { mode = Mode.SHOWN; revealedAt = now; swallowing = true; reveals++; Touch.REVEAL }
            now - revealedAt < guardMs -> { swallowing = true; swallowed++; Touch.SWALLOW }
            else -> { swallowing = false; Touch.PASS }
        }
    }

    /** the rest of that gesture: it goes to the controls only when its DOWN was PASS */
    fun onMove(now: Long): Touch { lastTouchAt = now; return if (swallowing) Touch.SWALLOW else Touch.PASS }

    fun onUp(now: Long): Touch { lastTouchAt = now; down = false; val t = if (swallowing) Touch.SWALLOW else Touch.PASS; swallowing = false; return t }

    /** a control did something (also restarts the idle time) */
    fun onAction(now: Long) { lastTouchAt = now }

    /** call regularly; true exactly once when the bar has to hide now */
    fun tick(now: Long): Boolean {
        if (mode == Mode.SHOWN && !down && !pinned && now - lastTouchAt >= hideAfterMs) { mode = Mode.HIDDEN; return true }
        return false
    }

    /** ms until the bar hides (Long.MAX_VALUE when it won't by itself) */
    fun msUntilHide(now: Long): Long = if (mode != Mode.SHOWN || down || pinned) Long.MAX_VALUE else (lastTouchAt + hideAfterMs - now).coerceAtLeast(0L)

    /** show it again without a touch (e.g. the bot stopped and the user has to act) */
    fun forceShow(now: Long) { if (mode == Mode.HIDDEN) { mode = Mode.SHOWN; revealedAt = now }; lastTouchAt = now }
}
