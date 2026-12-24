package org.bolcr.letmeknow.radio

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.View

/**
 * The phone's battery, for the notice that is not a bubble (drawing 25). Compact mode's ring shows it whenever there
 * are messages; without them, and in normal mode's capsule, only at 20 % or less while it isn't charging ([shown]). The voice says it on connecting, and again at 10 % and at 5 %.
 */
class PhoneBattery {
    var level = -1
        private set
    private var charging = false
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
 * Compact mode: the bell's edge is the battery. Low, the ring is red with a small battery at the bottom. It
 * is drawn over the bell, [BOX] wide for a bell of 84; [unit] is one of those in pixels. Not [low], the ring is green
 * and has nothing at the bottom; [charging] shows the lightning there, the moment the charger is connected.
 */
class BatteryRing(context: Context, private val level: Int, private val low: Boolean, private val charging: Boolean, private val unit: Float) : View(context) {
    private val color = if (low && !charging) Look.RED else Look.GREEN
    private val under = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = DARK; strokeWidth = 10 * unit }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = this@BatteryRing.color; alpha = 72; strokeWidth = 7 * unit
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = this@BatteryRing.color; strokeWidth = 7 * unit; strokeCap = Paint.Cap.ROUND
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val art = BatteryArt(android.graphics.Color.rgb(242, 244, 247), Look.RED)
    private var beat: ValueAnimator? = null

    /** The red beats softly a few times when it appears. */
    fun pulse() {
        beat = ValueAnimator.ofFloat(1f, 0.35f, 1f).apply {
            duration = 900
            repeatCount = 4
            addUpdateListener { arc.alpha = (255 * (it.animatedValue as Float)).toInt(); invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); beat?.cancel() }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = 46 * unit
        canvas.drawCircle(cx, cy, r, under)
        canvas.drawCircle(cx, cy, r, track)
        // From the top to the left: the right corner has the number of conversations.
        canvas.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -90f, -360f * level / 100f, false, arc)
        if (!low && !charging) return
        val chip = RectF(cx - 25 * unit, cy + 31 * unit, cx + 25 * unit, cy + 59 * unit)
        if (charging) { chip.left = cx - 20 * unit; chip.right = cx + 20 * unit }
        solid.color = color
        canvas.drawRoundRect(chip, 14 * unit, 14 * unit, solid)
        chip.inset(2 * unit, 2 * unit)
        solid.color = DARK
        canvas.drawRoundRect(chip, 12 * unit, 12 * unit, solid)
        if (charging) {
            solid.color = color
            canvas.drawPath(bolt(cx - 9 * unit, cy + 36 * unit, 18 * unit), solid)
        } else art.draw(canvas, cx - 14 * unit, cy + 38 * unit, 28 * unit, level)
    }

    companion object {
        const val BOX = 124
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
