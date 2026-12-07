package com.mujie.jellybot

import android.content.Context

/**
 * What carries over from one level to the next. Move sequences don't (every level has its own deck),
 * but the planner's judgement does: how much to fear dead weight in the holder, and how many free
 * slots to keep. A loss teaches caution; clean first-try wins slowly relax it back toward the defaults.
 */
class Lessons(ctx: Context) {
    private val p = ctx.getSharedPreferences("lessons", 0)

    /** penalty per holder slot whose jelly has nothing exposed to hit */
    var deadW: Double get() = p.getFloat("deadW", 120f).toDouble(); private set(v) { p.edit().putFloat("deadW", v.toFloat()).apply() }
    /** penalty per holder slot that is still useful (a slot is never free) */
    var liveW: Double get() = p.getFloat("liveW", 25f).toDouble(); private set(v) { p.edit().putFloat("liveW", v.toFloat()).apply() }
    /** keep one slot free for jellies that may come back, even while the belt is idle */
    var spareSlot: Boolean get() = p.getBoolean("spare", false); private set(v) { p.edit().putBoolean("spare", v).apply() }
    var losses: Int get() = p.getInt("losses", 0); private set(v) { p.edit().putInt("losses", v).apply() }
    var wins: Int get() = p.getInt("wins", 0); private set(v) { p.edit().putInt("wins", v).apply() }

    /**
     * A lost attempt. [deadAtEnd] = holder slots that were dead weight when it was lost.
     * Holder clogged with useless jellies -> fear dead weight more; otherwise -> keep more room.
     */
    fun onLoss(deadAtEnd: Int, log: StringBuilder) {
        losses = losses + 1
        if (deadAtEnd >= 2) deadW = minOf(320.0, deadW * 1.25)
        else liveW = minOf(70.0, liveW * 1.2)
        if (losses - wins >= 2) spareSlot = true
        log.append("lessons: loss #$losses (dead slots $deadAtEnd) -> ${summary()}\n")
    }

    /** A level was cleared; [firstTry] = without any lost attempt. */
    fun onWin(firstTry: Boolean, log: StringBuilder) {
        wins = wins + 1
        if (firstTry) {
            deadW = maxOf(120.0, deadW * 0.95)
            liveW = maxOf(25.0, liveW * 0.95)
            if (wins >= losses + 3) spareSlot = false
        }
        log.append("lessons: win (first try=$firstTry) -> ${summary()}\n")
    }

    fun apply(pl: Planner) { pl.deadW = deadW; pl.liveW = liveW; pl.spareSlot = spareSlot }

    fun summary() = "dead=%.0f live=%.0f spare=$spareSlot (W$wins/L$losses)".format(deadW, liveW)

    fun reset() { p.edit().clear().apply() }
}
