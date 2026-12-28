package org.bolcr.letmeknow.radio

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.cos

/**
 * The phone's battery, for the notice that is not a bubble (drawing 25). Compact mode's ring shows it whenever there
 * are messages; without them, and in normal mode's capsule, only at 20 % or less while it isn't charging ([shown]). The voice says it on connecting, and again at 10 % and at 5 %.
 */
class PhoneBattery {
    var level = -1
        private set
    var charging = false
        private set
    /** When the charger was connected (the ring's animation counts from here). */
    var chargingSince = 0L
        private set
    /** The last thing that was hidden with a touch: it shows again at the next step down. */
    private var hiddenStep = 0
    private var saidStep = 0
    private var saidAt = 0L
    /** The phone just connected, and hasn't said its battery yet. */
    private var greeting = true

    /** 0 enough, 1 at 20 % or less, 2 at 10 %, 3 at 5 %. */
    val step: Int get() = when {
        level < 0 || charging || level > 20 -> 0
        level > 10 -> 1
        level > 5 -> 2
        else -> 3
    }

    val shown: Boolean get() = step > hiddenStep

    fun hide() { hiddenStep = step }

    /** The phone's Wi-Fi was found (again). */
    fun connected() { greeting = true }

    /** Without the phone its battery is no longer known. */
    fun forget() { level = -1; charging = false }

    /** What changed: whether the charger was just connected while it was on screen, and what to say, if anything. */
    class Change(val charged: Boolean, val words: String?)

    fun update(newLevel: Int, nowCharging: Boolean): Change {
        val wasShown = shown
        level = newLevel
        if (nowCharging && !charging) chargingSince = SystemClock.uptimeMillis()
        charging = nowCharging
        if (step == 0) {
            hiddenStep = 0
            saidStep = 0
            greeting = false
            return Change(charged = wasShown && nowCharging, words = null)
        }
        val now = SystemClock.elapsedRealtime()
        // The Wi-Fi may come and go on the way: "on connecting" is once per trip, not once per cut.
        val first = greeting && (saidStep == 0 || now - saidAt > AGAIN_MS)
        val lower = step > 1 && step > saidStep
        greeting = false
        if (!first && !lower) return Change(charged = false, words = null)
        saidStep = step
        saidAt = now
        return Change(charged = false,
            words = if (first) "El teléfono tiene $level por ciento de batería." else "Batería del teléfono: $level por ciento.")
    }

    private companion object {
        const val AGAIN_MS = 30 * 60_000L
    }
}

/** A battery lying down, filled as much as it has ([level] 0 to 100). */
class BatteryArt(private val edge: Int, private val fill: Int) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = edge }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Drawn on a 36 x 18 grid, from [x], [y], [w] wide. */
    fun draw(canvas: Canvas, x: Float, y: Float, w: Float, level: Int) {
        val u = w / 36f
        line.strokeWidth = 2.4f * u
        canvas.drawRoundRect(x + 1.5f * u, y + 1.5f * u, x + 31.5f * u, y + 16.5f * u, 4.5f * u, 4.5f * u, line)
        solid.color = edge
        canvas.drawRoundRect(x + 33f * u, y + 6f * u, x + 36f * u, y + 12f * u, 1.5f * u, 1.5f * u, solid)
        solid.color = fill
        val long = (26f * level / 100f).coerceIn(2.5f, 26f)
        canvas.drawRoundRect(x + 3.7f * u, y + 3.7f * u, x + (3.7f + long) * u, y + 14.3f * u, 2f * u, 2f * u, solid)
    }
}

/** The little lightning of the charger, on a 24 grid. */
private fun bolt(x: Float, y: Float, size: Float) = Path().apply {
    val u = size / 24f
    moveTo(x + 13.5f * u, y + 2f * u); lineTo(x + 5f * u, y + 13.5f * u); lineTo(x + 10.5f * u, y + 13.5f * u)
    lineTo(x + 9.5f * u, y + 22f * u); lineTo(x + 19f * u, y + 9.8f * u); lineTo(x + 13f * u, y + 9.8f * u)
    close()
}

/** Normal mode: the battery (or the charger's lightning) in the capsule, before its number. */
class BatteryIcon(context: Context, private val level: Int, private val charging: Boolean, edge: Int, fill: Int) : View(context) {
    private val art = BatteryArt(edge, fill)
    private val green = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }

    override fun onDraw(canvas: Canvas) {
        if (charging) {
            val s = minOf(width, height).toFloat()
            canvas.drawPath(bolt((width - s) / 2f, (height - s) / 2f, s), green)
        } else {
            val w = minOf(width.toFloat(), height * 2f)
            art.draw(canvas, (width - w) / 2f, (height - w / 2f) / 2f, w, level)
        }
    }
}

/**
 * Compact mode: the bell's edge is the battery (drawings 25 and 27). It is drawn over the bell, [BOX] wide for a bell
 * of 84; [unit] is one of those in pixels. The charge comes out of the symbol at the bottom, goes up the left side and
 * around back to it. Green with no symbol; [low], red with a small battery; [charging], blue with the lightning, and at
 * 100 % with a full green battery.
 *
 * While it charges, light fills the charged part from the lightning and nudges its tip ([FILL_MS]), and then that part
 * breathes ([BREATHE_MS]); at 100 % no more energy comes in and the whole ring only breathes. [since] is when charging
 * began, so the ring goes on where it was each time the bubbles are drawn again.
 */
class BatteryRing(
    context: Context, private val level: Int, private val low: Boolean, private val charging: Boolean, private val unit: Float,
    private val since: Long = 0L,
) : View(context) {
    private val full = charging && level >= 100
    private val color = if (charging) Look.CHARGE else if (low) Look.RED else Look.GREEN
    private val under = line(DARK, 7f)
    private val track = line(color, LINE).apply { alpha = 72 }
    private val arc = line(color, LINE).apply { strokeCap = Paint.Cap.ROUND }
    private val light = line(Look.CHARGE_LIGHT, LINE).apply { strokeCap = Paint.Cap.ROUND }
    private val glow = line(color, 4f)
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val art = BatteryArt(android.graphics.Color.rgb(242, 244, 247), if (full) Look.GREEN else Look.RED)
    private val circle = RectF()
    private var beat: ValueAnimator? = null
    private val again = Runnable { invalidate() }

    private fun line(c: Int, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = c; strokeWidth = w * unit }

    /** The red beats softly a few times when it appears. */
    fun pulse() {
        beat = ValueAnimator.ofFloat(1f, 0.35f, 1f).apply {
            duration = 900
            repeatCount = 4
            addUpdateListener { arc.alpha = (255 * (it.animatedValue as Float)).toInt(); invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        beat?.cancel()
        removeCallbacks(again)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        // The symbol hides this much of the ring at each side of the bottom: the charge begins and ends at its edges.
        val hidden = if (full || low) 33f else if (charging) 25f else 0f
        val start = 90f + hidden
        val whole = 360f - 2 * hidden
        val charged = whole * level.coerceIn(0, 100) / 100f
        var sweep = charged
        if (charging) {
            val breath: Float
            var lit = 0f
            if (full) breath = wave((SystemClock.uptimeMillis() - since) % FULL_BREATH_MS / FULL_BREATH_MS.toFloat())
            else {
                val t = (SystemClock.uptimeMillis() - since) % (FILL_MS + BREATHE_MS)
                // After the fill: the light goes out in the first second while the tip comes back to its place.
                val after = (t - FILL_MS).toFloat()
                val push = if (after < 0) ease((after + PUSH_MS) / PUSH_MS) else 1 - ease((after - 100) / 800)
                val nudge = (charged + 10 * push).coerceAtMost(whole) - charged
                sweep = charged + nudge
                lit = charged * ease(t / FILL_MS.toFloat()) + if (after > -PUSH_MS) nudge else 0f
                light.alpha = (242 * (t / 80f).coerceAtMost(1f) * (1 - ease(after / 1000))).toInt()
                breath = if (after < 0) push else 1 - wave(after % BREATH_MS / BREATH_MS)
                next(fast = after < 1000)
                arc.alpha = if (after < 0) 255 else dim(breath)
            }
            if (full) { arc.alpha = dim(breath); next(fast = false) }
            // Only outside the ring: inside is the bell.
            glow.alpha = (77 * breath).toInt()
            canvas.drawArc(around(cx, cy, 50.5f), start, sweep, false, glow)
            canvas.drawCircle(cx, cy, RADIUS * unit, under)
            canvas.drawCircle(cx, cy, RADIUS * unit, track)
            canvas.drawArc(around(cx, cy, RADIUS), start, sweep, false, arc)
            if (lit > 0 && light.alpha > 0) canvas.drawArc(circle, start, lit, false, light)
        } else {
            canvas.drawCircle(cx, cy, RADIUS * unit, under)
            canvas.drawCircle(cx, cy, RADIUS * unit, track)
            canvas.drawArc(around(cx, cy, RADIUS), start, sweep, false, arc)
        }
        if (low || charging) symbol(canvas, cx, cy)
    }

    private fun symbol(canvas: Canvas, cx: Float, cy: Float) {
        val lightning = charging && !full
        val half = (if (lightning) 20 else 25) * unit
        val chip = RectF(cx - half, cy + 32 * unit, cx + half, cy + 60 * unit)
        solid.color = if (full) Look.GREEN else color
        canvas.drawRoundRect(chip, 14 * unit, 14 * unit, solid)
        chip.inset(2 * unit, 2 * unit)
        solid.color = DARK
        canvas.drawRoundRect(chip, 12 * unit, 12 * unit, solid)
        if (lightning) {
            solid.color = color
            canvas.drawPath(bolt(cx - 9 * unit, cy + 37 * unit, 18 * unit), solid)
        } else art.draw(canvas, cx - 14 * unit, cy + 39 * unit, 28 * unit, level)
    }

    private fun around(cx: Float, cy: Float, radius: Float) =
        circle.apply { set(cx - radius * unit, cy - radius * unit, cx + radius * unit, cy + radius * unit) }

    /**
     * The next picture. Breathing is slow and the bubbles' window is drawn without the graphics chip, so 20 pictures
     * a second are enough for it. It goes from drawing to drawing: hidden, nothing is drawn and it stops by itself.
     */
    private fun next(fast: Boolean) {
        removeCallbacks(again)
        if (fast) postOnAnimation(again) else postDelayed(again, 50)
    }

    private fun dim(breath: Float) = (255 * (0.45f + 0.55f * breath)).toInt()

    /** 0 at both ends and 1 in the middle, softly. */
    private fun wave(k: Float) = (1 - cos(2 * PI * k).toFloat()) / 2

    private fun ease(k: Float): Float {
        val x = k.coerceIn(0f, 1f)
        return if (x < 0.5f) 2 * x * x else 1 - 2 * (1 - x) * (1 - x)
    }

    companion object {
        const val BOX = 124
        private const val RADIUS = 45f
        private const val LINE = 4.2f
        /** The pastor chose these times: a quick fill, and 5 seconds until the next one. */
        private const val FILL_MS = 600L
        private const val BREATHE_MS = 5_000L
        /** Two breaths between fills. */
        private const val BREATH_MS = 2_500f
        private const val FULL_BREATH_MS = 5_000L
        /** The end of the fill, when the light pushes the tip. */
        private const val PUSH_MS = 180f
        private val DARK = android.graphics.Color.rgb(20, 23, 28)
    }
}

/** The white line that empties around the X while there is still time to cancel a call ([from] is when it began). */
class CountRing(context: Context, private val from: Long, private val lasts: Long, stroke: Float) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = android.graphics.Color.WHITE; strokeWidth = stroke
    }

    override fun onDraw(canvas: Canvas) {
        val left = 1f - (SystemClock.uptimeMillis() - from).toFloat() / lasts
        if (left <= 0f) return
        val p = paint.strokeWidth / 2f
        canvas.drawArc(RectF(p, p, width - p, height - p), -90f, 360f * left.coerceAtMost(1f), false, paint)
        postInvalidateDelayed(40)
    }
}
