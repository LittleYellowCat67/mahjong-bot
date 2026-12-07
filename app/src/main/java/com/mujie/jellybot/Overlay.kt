package com.mujie.jellybot

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * v2.32 (user 12/07): the bot's two windows.
 *  1. Control bar (▶/⏸, 📤, 👁, status). Hides after 5 s without a touch and leaves a small handle (a dot whose colour
 *     says running / paused / observing / needs you). While hidden the first touch only brings it back; controls work
 *     from the second touch on (rules in [BarState]). Its position survives restarts (dragged position is saved).
 *  2. Remaining-cubes counter, fixed in the top-right corner, right-aligned, above the game's pause button. Not touchable
 *     (taps go through to the game), independent of the bar, redrawn only when the number changes (tabular digits, fixed
 *     minimum width: no jumping, no flicker). Shown only while a level is on screen (ads read their corner X buttons
 *     from the screen, so it must not sit on them).
 * Both rectangles are reported to the analyzer (masked out of the board read) and to the timelapse (painted over when the
 * window screenshot isn't available).
 */
class Overlay(private val svc: AccessibilityService, private val cb: Callbacks) {
    interface Callbacks { fun onToggle(); fun onShare(); fun onObserve(); fun onRectsChanged() }

    private val ui = Handler(Looper.getMainLooper())
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val d = svc.resources.displayMetrics.density
    private val prefs = svc.getSharedPreferences("cfg", 0)
    val state = BarState(hideAfterMs = prefs.getLong("barHideMs", 5_000L).coerceIn(2_000L, 600_000L))

    var bar: LinearLayout? = null; private set
    var barLp: WindowManager.LayoutParams? = null; private set
    private var handle: TextView? = null
    private var playBtn: TextView? = null
    private var statusTv: TextView? = null
    private val controls = ArrayList<View>()
    private var counter: TextView? = null
    private var counterLp: WindowManager.LayoutParams? = null
    @Volatile private var barRect: IntArray? = null
    @Volatile private var counterRect: IntArray? = null
    @Volatile private var counterShown = false
    private var lastRemain: Int? = null
    private var running = false; private var observing = false; private var attention = false
    private val shownBg by lazy { GradientDrawable().apply { setColor(0xCC202040.toInt()); cornerRadius = 14 * d } }
    private val hiddenBg by lazy { GradientDrawable().apply { setColor(0x55202040); cornerRadius = 14 * d } }

    private fun now() = System.currentTimeMillis()

    /** the touch rules live in BarState; this root view only applies them before its children see anything */
    @SuppressLint("ViewConstructor")
    private inner class BarLayout(ctx: Context) : LinearLayout(ctx) {
        private var swallow = false
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val t = now()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val r = state.onDown(t)
                    swallow = r != BarState.Touch.PASS
                    if (r == BarState.Touch.REVEAL) { reveal(); BotLog.d("bar: hidden -> shown by a touch (that touch does nothing else)") }
                    else if (r == BarState.Touch.SWALLOW) BotLog.d("bar: touch ${t - lastRevealAt} ms after the reveal swallowed (guard ${state.guardMs} ms)")
                    if (swallow) return true
                }
                MotionEvent.ACTION_MOVE -> { state.onMove(t); if (swallow) return true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    state.onUp(t); scheduleTick()
                    if (swallow) { swallow = false; return true }
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }
    private var lastRevealAt = 0L

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    fun show() {
        val box = BarLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shownBg
            setPadding((6 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
        }
        val hd = TextView(svc).apply {
            text = "●"; textSize = 15f; setTextColor(Color.GRAY); gravity = Gravity.CENTER
            minWidth = (30 * d).toInt(); minHeight = (30 * d).toInt(); visibility = View.GONE
        }
        val b = TextView(svc).apply { text = "▶"; textSize = 20f; setTextColor(Color.WHITE); setPadding((6 * d).toInt(), 0, (8 * d).toInt(), 0) }
        val share = TextView(svc).apply { text = "📤"; textSize = 18f; setPadding((2 * d).toInt(), 0, (8 * d).toInt(), 0) }
        val eye = TextView(svc).apply { text = "👁"; textSize = 18f; setPadding((2 * d).toInt(), 0, (8 * d).toInt(), 0) }
        val st = TextView(svc).apply { text = "JellyBot 待命"; textSize = 11f; setTextColor(Color.WHITE); maxLines = 2; maxWidth = (150 * d).toInt() }
        box.addView(hd); box.addView(b); box.addView(share); box.addView(eye); box.addView(st)
        controls.clear(); controls += listOf(b, share, eye, st)
        val dm = svc.resources.displayMetrics
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // default: grey strip between the conveyor and the holder (right side); v2.32: the dragged position is kept
            x = prefs.getInt("barX", (dm.widthPixels * 0.55f).toInt()).coerceIn(0, dm.widthPixels - (40 * d).toInt())
            y = prefs.getInt("barY", (dm.widthPixels * 1.345f).toInt()).coerceIn(0, dm.heightPixels - (40 * d).toInt())
        }
        var downX = 0f; var downY = 0f; var sx = 0; var sy = 0; var moved = false
        fun dragger(onTap: () -> Unit) = View.OnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; sx = lp.x; sy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (moved || dx * dx + dy * dy > 200) {
                        moved = true; lp.x = sx + dx.toInt(); lp.y = sy + dy.toInt()
                        try { wm.updateViewLayout(box, lp) } catch (_: Throwable) {}
                        box.postDelayed({ refreshRects() }, 60)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    state.onAction(now())
                    if (!moved) onTap() else { prefs.edit().putInt("barX", lp.x).putInt("barY", lp.y).apply(); box.postDelayed({ refreshRects() }, 100) }
                }
            }
            true
        }
        b.setOnTouchListener(dragger { cb.onToggle() })
        st.setOnTouchListener(dragger { cb.onToggle() })
        share.setOnTouchListener(dragger { cb.onShare() })
        eye.setOnTouchListener(dragger { cb.onObserve() })
        wm.addView(box, lp)
        bar = box; barLp = lp; handle = hd; playBtn = b; statusTv = st
        box.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refreshRects() }
        box.postDelayed({ refreshRects() }, 200)
        state.start(now()); scheduleTick()
        addCounter()
    }

    private fun addCounter() {
        val tv = TextView(svc).apply {
            textSize = 18f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            fontFeatureSettings = "tnum"                     // tabular digits: 1010 -> 999 doesn't jump
            includeFontPadding = false
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setShadowLayer(2.5f * d, 0f, 0f, Color.BLACK)
            background = GradientDrawable().apply { setColor(0xB8101018.toInt()); cornerRadius = 9 * d }
            setPadding((9 * d).toInt(), (3 * d).toInt(), (9 * d).toInt(), (4 * d).toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            text = label(8888)
            measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            minWidth = measuredWidth                         // fixed width: the window never resizes on an update
            text = ""
            visibility = View.INVISIBLE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (5 * d).toInt(); y = (4 * d).toInt()
        }
        try { wm.addView(tv, lp); counter = tv; counterLp = lp } catch (e: Throwable) { BotLog.e("counter overlay failed", e) }
        tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refreshRects() }
    }

    private fun label(n: Int): CharSequence {
        val s = SpannableString("剩 $n")
        s.setSpan(RelativeSizeSpan(0.62f), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }

    /** remaining cubes, or null = no level on screen (hidden). Only a changed value touches the view. */
    fun setRemaining(n: Int?) {
        if (n == lastRemain) return
        lastRemain = n
        ui.post {
            val tv = counter ?: return@post
            if (n == null) { tv.visibility = View.INVISIBLE; counterShown = false }
            else { tv.text = label(n); if (tv.visibility != View.VISIBLE) tv.visibility = View.VISIBLE; counterShown = true }
            refreshRects()
        }
    }

    /** status text from the bot. [attention] = it stopped and needs the user: the bar comes back by itself. */
    fun setStatus(s: String, running: Boolean, observing: Boolean, attention: Boolean) = ui.post {
        statusTv?.text = s
        playBtn?.text = if (running) "⏸" else "▶"
        this.running = running; this.observing = observing
        val was = this.attention
        this.attention = attention
        // only the change to "needs you" brings the bar back (the same message every second doesn't keep it up)
        if (attention && !was && state.mode == BarState.Mode.HIDDEN) { state.forceShow(now()); reveal(); scheduleTick() }
        paintHandle()
    }

    private fun paintHandle() {
        handle?.setTextColor(when {
            attention -> 0xFFFF5040.toInt()
            observing -> 0xFF40A0FF.toInt()
            running -> 0xFF40D060.toInt()
            else -> Color.LTGRAY
        })
    }

    private val tick = object : Runnable {
        override fun run() {
            val t = now()
            if (state.tick(t)) { hide(); return }
            val left = state.msUntilHide(t)
            if (left != Long.MAX_VALUE) ui.postDelayed(this, minOf(left + 20, 1000L))
        }
    }
    private fun scheduleTick() { ui.removeCallbacks(tick); ui.postDelayed(tick, 250) }

    private fun hide() {
        val box = bar ?: return
        for (v in controls) v.animate().cancel()
        controls.forEachIndexed { k, v ->
            val a = v.animate().alpha(0f).setDuration(180)
            if (k == 0) a.withEndAction {
                // a touch during the fade brought it back: then nothing is hidden
                if (state.mode != BarState.Mode.HIDDEN) return@withEndAction
                for (c in controls) c.visibility = View.GONE
                box.background = hiddenBg
                handle?.let { h -> h.visibility = View.VISIBLE; h.alpha = 0f; h.animate().alpha(0.9f).setDuration(150) }
                paintHandle()
            }
        }
    }

    private fun reveal() {
        val box = bar ?: return
        lastRevealAt = now()
        handle?.animate()?.cancel(); handle?.visibility = View.GONE
        box.background = shownBg
        for (v in controls) { v.animate().cancel(); v.visibility = View.VISIBLE; v.alpha = 0f; v.animate().alpha(1f).setDuration(150) }
        scheduleTick()
    }

    private fun refreshRects() {
        barRect = bar?.let { v -> if (!v.isAttachedToWindow || v.width == 0) null else { val l = IntArray(2); v.getLocationOnScreen(l); intArrayOf(l[0], l[1], l[0] + v.width, l[1] + v.height) } }
        counterRect = counter?.let { v -> if (!v.isAttachedToWindow || v.width == 0) null else { val l = IntArray(2); v.getLocationOnScreen(l); intArrayOf(l[0], l[1], l[0] + v.width, l[1] + v.height) } }
        cb.onRectsChanged()
    }

    /** screen rectangles of our own windows that are visible now (x0, y0, x1, y1) */
    fun maskRects(): List<IntArray> = listOfNotNull(barRect, counterRect?.takeIf { counterShown })

    /** keep the screen on while waiting (the bar window carries the flag) */
    fun keepScreenOn(on: Boolean) {
        val lp = barLp ?: return; val v = bar ?: return
        val f = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val nf = if (on) lp.flags or f else lp.flags and f.inv()
        if (nf == lp.flags) return
        lp.flags = nf
        ui.post { try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {} }
    }

    fun destroy() {
        ui.removeCallbacks(tick)
        bar?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        counter?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        bar = null; counter = null
    }
}
