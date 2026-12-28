package org.bolcr.letmeknow.radio

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.HapticFeedbackConstants
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.bolcr.letmeknow.shared.Notice
import org.bolcr.letmeknow.shared.Protocol
import kotlin.math.abs

/**
 * What floats over the radio's apps (one or two on screen): the bubbles, one per conversation, and the panel that
 * grows out of a bubble when it is touched. Nothing here opens a screen of its own, so the apps behind stay as they
 * are.
 */
class Overlay(private val context: Context, private val send: (String) -> Unit) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val speaker = Speaker(context)
    private var look = Look(context)

    private var bubbles: LinearLayout? = null
    private var bubblesParams: WindowManager.LayoutParams? = null
    private var panel: FrameLayout? = null
    private var card: LinearLayout? = null
    /** The conversation open in the panel. */
    private var openKey: String? = null

    /** The phone was just unlocked: if a conversation is open here, the same as touching «En el teléfono». */
    fun phoneUnlocked() {
        val key = openKey ?: return
        if (card == null) return
        toPhone(key)
    }
    /**
     * The conversation the window shows, kept even if the phone takes its notification away (opening WhatsApp on
     * the phone clears them): the window stays as it was until the driver closes it or moves on.
     */
    private var kept: Notice? = null

    private fun find(key: String): Notice? = Inbox.get(key) ?: kept?.takeIf { it.key == key }
    private var dictation: Dictation? = null
    private var pulse: ObjectAnimator? = null

    private val watcher: (Notice?) -> Unit = { arrived -> changed(arrived) }

    private val tick = object : Runnable {
        override fun run() {
            Settings.tidy()
            refreshBubbles(null)
            main.postDelayed(this, 30_000)
        }
    }

    private val silence: () -> Unit = { main.post { refreshBubbles(null) } }

    fun start() {
        // A reading that ends lets the next thing in line sound.
        speaker.onIdle = { if (!readNext()) next() }
        Settings.watchers.add(silence)
        Inbox.watch(watcher)
        main.post(tick)
    }

    fun stop() {
        Settings.watchers.remove(silence)
        Inbox.unwatch(watcher)
        main.removeCallbacks(tick)
        settling.values.forEach { main.removeCallbacks(it) }
        settling.clear()
        closePanel(animated = false)
        bubbles?.let { runCatching { wm.removeView(it) } }
        bubbles = null
        dropFan()
        main.removeCallbacks(forgetBattery)
        main.removeCallbacks(leave)
        main.removeCallbacks(placeCall)
        ready?.second?.let { runCatching { it.release() } }
        ready = null
        speaker.shutdown()
    }

    private fun allowed() = AndroidSettings.canDrawOverlays(context)

    private companion object {
        /** How long a bubble shows its name before folding into its ball. */
        const val FOLD_MS = 5_000L
        /** Several messages of one person in a row (41 photos): said once, this long after the last one came. */
        const val SETTLE_MS = 1_200L
        /** How often the moved bubble's place is kept for the others to follow: a few times a second. */
        const val SAMPLE_MS = 80L
        /** How long ☰ says who just wrote, with a window open on another conversation. */
        const val FLASH_MS = 5_000L
        /** Tag of the one bubble of compact mode. */
        const val COMPACT = "compact"
        /** Tag of LetMeKnow's bell in compact mode's bubble. */
        const val BELL = "bell"
        /** Tag of the battery's ring around that bell. */
        const val RING = "ring"
        /** Tag of the bell when it is out only for the battery, with no conversations. */
        const val LONE = "lone"
        /** How long there is to cancel after touching the green button of a missed call. */
        const val CALL_MS = 3_000L
        /** How long the notice stays green after the charger is connected. */
        const val CHARGED_MS = 2_200L
        /** Compact mode without conversations: how long the bell comes out when the charger is connected. */
        const val PLUGGED_MS = 5_000L
        /** The phone's Wi-Fi may be back in a moment: its battery is kept on screen this long without it. */
        const val GONE_MS = 60_000L
    }

    private fun changed(arrived: Notice?) {
        if (arrived?.audio != null) preload(arrived)
        if (arrived != null && !Settings.muted(arrived)) {
            // One sound for a burst of messages, at the first one.
            if (Settings.sound(context) && arrived.key !in settling) speaker.chime()
            arrive(arrived)
        }
        val open = openKey
        if (open != null) {
            when {
                // Gone from the phone (read there): the window keeps showing it, nothing closes by itself.
                Inbox.get(open) == null -> Unit
                // Not while reading the conversation aloud: the new one waits at the bottom until the reading ends.
                arrived?.key == open && mode == Mode.READ && chain.isEmpty() -> showRead(open, fade = false)
            }
        }
        // The window's bar learns about it too (a new conversation, or one that went away), staying on this one.
        if (arrived != null) arrivedElsewhere(arrived) else refreshNav?.invoke()
        refreshBubbles(arrived)
    }

    // ---------------------------------------------------------------- the bubbles

    private fun refreshBubbles(arrivedNow: Notice?) {
        if (!allowed()) return
        var arrived = arrivedNow
        // Not while the bubbles move: taking them away under the finger lost the touch and froze them.
        if (flying) { refreshLater = true; return }
        look = Look(context)
        // Silenced conversations (or everything, from the radio's screen) are not shown until the silence ends.
        var notices = if (Settings.muted()) emptyList() else Inbox.all.filter { !Settings.muted(it) }
        // While a call can still be cancelled, its bubble is on top and stays, whatever else comes in.
        notices.firstOrNull { it.key == calling }?.let { c ->
            notices = listOf(c) + (notices - c)
            if (Settings.compact(context) && !spread) arrived = null
        }
        // Compact mode: with messages the bell's ring always says the battery; without them the bell comes out only
        // when it is low, or for a moment when the charger is connected. Normal mode: the capsule, only when it is low.
        val power = Settings.battery(context) && !Settings.muted() &&
            (battery.shown || charged || (Settings.compact(context) && notices.isNotEmpty() && battery.level >= 0))
        if ((notices.isEmpty() && !power) || panel != null) {
            if (!power) { capsuleShown = false; drawnStep = 0 }
            bubbles?.visibility = View.GONE
            dropFan()
            return
        }
        val root = bubbles ?: createBubbles()
        // Compact mode: the bell already on screen opens in place for a new message, instead of coming in again.
        val bellShown = root.visibility == View.VISIBLE &&
            (bellIn(root) != null || (0 until root.childCount).any { root.getChildAt(it).tag == LONE })
        root.visibility = View.VISIBLE
        root.removeAllViews()
        rowOf.clear()
        val compact = Settings.compact(context)
        root.gravity = if (Settings.bubblesLeft(context)) Gravity.START else Gravity.END
        if (!compact) spread = false
        if (!spread) dropFan()
        // The one that just arrived comes in whole, with its name, and folds in 5 seconds (spread out from the
        // compact bubble, they all show their names already).
        arrived?.let { if (!spread) unfolded[it.key] = unfolded[it.key] ?: Runnable {} }
        // How the battery notice comes in: it beats only when it is news (a step down), not each time it is redrawn.
        val beat = power && !charged && battery.step > 0 && battery.step != drawnStep
        drawnStep = if (power) battery.step else 0
        if (compact && notices.isEmpty()) {
            spread = false
            dropFan()
            val lone = loneBell(beat)
            root.addView(lone, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(84)))
            if (!bellShown) slideIn(lone, fade = false)
            return
        }
        // Compact: LetMeKnow's own bubble, counting conversations. Folded it is the bell; a new message opens it with
        // who wrote for 5 seconds. Held, every conversation comes out under it, or above it ([Settings.spreadUp]),
        // until it is touched again ([spread]). The bell itself stays where it is on the screen.
        if (compact) {
            val newest = notices.first()
            val bell = bubble(newest, notices.size)
            if (power) ringOn((bell as ViewGroup).getChildAt(0) as FrameLayout, beat)
            if (spread) fold(bell as ViewGroup, animated = false)
            else {
                rowOf[newest.key] = bell
                // Drawn again while it is open (the battery went down one, a call is being returned): still who it is,
                // not the bell over the photo.
                if (unfolded[newest.key] != null) shape(bell as ViewGroup, folded = false, animated = false)
                if (newest.key == arrived?.key) foldLater(newest.key, bell)
            }
            root.addView(bell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(84)))
            // Downward they come out in the bell's own window, which only grows down. Upward they come out in a
            // window of their own ([fan]) above it: growing the bell's window upward meant moving it too, and the
            // radio drew the bell in the wrong place for a moment.
            if (spread && !(Settings.spreadUp(context) && showFan(notices, arrived))) {
                dropFan()
                addConversations(root, notices, arrived, upward = false)
            }
            if (!spread && newest.key == arrived?.key) {
                if (bellShown) {
                    // From the bell to who wrote: the same unfolding as the other bubbles, once it is laid out.
                    fold(bell as ViewGroup, animated = false)
                    bell.post { if (bell.isAttachedToWindow) { unfold(newest.key, bell); popBell() } }
                } else enter(bell)
            }
            return
        }
        // Normal mode: the battery's capsule on top of the bubbles, or alone in their place. It moves with them.
        if (power) {
            val cap = capsule()
            val wasThere = capsuleShown
            root.addView(cap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(50)))
            if (!wasThere) slideIn(cap)
            if (beat) pulseTimes(cap, 1.07f, 3, delay = if (wasThere) 0 else 600)
        }
        capsuleShown = power
        addConversations(root, notices, arrived, upward = false)
    }

    // ---------------------------------------------------------------- the phone's battery

    private val battery = PhoneBattery()
    /**
     * The charger was just connected. Normal mode: the low battery's capsule is green for a moment, then goes. Compact
     * mode: without conversations the bell comes out for 5 seconds, in blue, then goes.
     */
    private var charged = false
    /** The step the notice was last drawn with, so it beats only when it goes down one. */
    private var drawnStep = 0
    private var capsuleShown = false
    private val forgetBattery = Runnable { battery.forget(); refreshBubbles(null) }

    fun phoneConnected() {
        main.removeCallbacks(forgetBattery)
        battery.connected()
    }

    fun phoneGone() {
        main.removeCallbacks(forgetBattery)
        main.postDelayed(forgetBattery, GONE_MS)
    }

    fun phoneBattery(level: Int, charging: Boolean) {
        if (level < 0) return
        val stepBefore = battery.step
        val before = battery.level
        val wasCharging = battery.charging
        val change = battery.update(level, charging)
        val compact = Settings.compact(context)
        // Also when the phone arrives already charging: in the car it is often plugged in before the radio finds it.
        val plugged = charging && !wasCharging
        if (change.charged || (plugged && compact)) {
            charged = true
            main.removeCallbacks(leave)
            main.postDelayed(leave, if (compact) PLUGGED_MS else CHARGED_MS)
        } else if (!charging) charged = false
        if (change.words != null && Settings.battery(context) && !Settings.muted() && Settings.arrival(context) != Settings.NONE) {
            queue.add(Turn("", whole = false, words = change.words))
            next()
        }
        val seen = Settings.compact(context) || battery.shown
        if (charged || battery.step != stepBefore || (seen && (before != level || wasCharging != charging))) refreshBubbles(null)
    }

    private val leave = Runnable { leaveCharged() }

    /** The charger's notice fades away, and what is under it stays. */
    private fun leaveCharged() {
        if (!charged) return
        // Touched open to read it: it leaves once it folds.
        if (unfolded[LONE] != null) { main.postDelayed(leave, 1_000); return }
        // Compact mode: over messages the ring stays, blue while it charges; the bell alone leaves whole.
        val v = bubbles?.findViewWithTag<View>(if (Settings.compact(context)) LONE else RING)
        if (v == null || !v.isAttachedToWindow || flying) { charged = false; refreshBubbles(null); return }
        val alone = v.tag == LONE
        // The bell alone shrinks away instead of fading (see [slideIn]).
        v.animate().alpha(if (alone) 1f else 0f).scaleX(if (alone) 0f else 0.6f).scaleY(if (alone) 0f else 0.6f).setDuration(320)
            .withEndAction { charged = false; refreshBubbles(null) }.start()
    }

    /** The battery's ring over the bell, under the small number (which must stay the last child). */
    private fun ringOn(face: FrameLayout, beat: Boolean) {
        val ring = BatteryRing(context, battery.level.coerceAtLeast(0), battery.step > 0, battery.charging, look.px(84) / 84f,
            battery.chargingSince).apply {
            tag = RING
            contentDescription = "Batería del teléfono: ${battery.level} %" + if (battery.charging) ", cargando" else ""
        }
        val side = look.px(BatteryRing.BOX)
        val out = -(side - look.px(64)) / 2
        val lp = FrameLayout.LayoutParams(side, side, Gravity.CENTER).apply { setMargins(out, out, out, out) }
        face.addView(ring, face.childCount - 1, lp)
        // Only around the bell: open, the bubble is the person's.
        ring.alpha = face.findViewWithTag<View>(BELL)?.alpha ?: 1f
        if (beat) ring.pulse()
    }

    /**
     * Compact mode without conversations: the bell comes out only for the low battery, and for a moment when the charger
     * is connected. A touch opens it for 5 seconds with what is happening and how much is left; the bell and its ring
     * stay. Built like [bubble], so [shape] opens it.
     */
    private fun loneBell(beat: Boolean): View {
        val row = row(Gravity.CENTER_VERTICAL).apply {
            tag = LONE
            clipChildren = false
            clipToPadding = false
            background = FloatShadow(look.ringed(look.glass, 42),
                android.graphics.Color.argb(if (look.dark) 245 else 170, 0, 0, 0), look.px(22).toFloat(), look.px(12).toFloat())
            contentDescription = "Batería del teléfono: ${battery.level} %"
        }
        val face = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            addView(bell(), FrameLayout.LayoutParams(look.px(84), look.px(84), Gravity.CENTER).apply {
                setMargins(-look.px(10), -look.px(10), -look.px(10), -look.px(10))
            })
            // Where [shape] looks for the small number: here there is none.
            addView(View(context).apply { visibility = View.GONE })
        }
        row.addView(face, LinearLayout.LayoutParams(look.px(64), look.px(64)))
        ringOn(face, beat)
        val words = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // The ring sticks out of the bell.
            setPadding(look.px(14), 0, 0, 0)
        }
        words.addView(text(if (!battery.charging) "Batería baja" else if (battery.level >= 100) "Batería llena" else "Cargando", 24f, look.ink, bold = true).apply { isSingleLine = true })
        words.addView(text("Teléfono: ${battery.level} %", 19f, if (battery.charging) look.soft else look.missed, bold = true).apply { isSingleLine = true })
        row.addView(words, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // Nor is there a big number.
        row.addView(View(context).apply { visibility = View.GONE }, LinearLayout.LayoutParams(0, 0))
        rowOf[LONE] = row
        shape(row, folded = unfolded[LONE] == null, animated = false)
        drag(row) {
            val open = unfolded.remove(LONE)
            if (open == null) { unfold(LONE, row); foldLater(LONE, row) }
            else { main.removeCallbacks(open); fold(row, animated = true) }
        }
        return row
    }

    /** Normal mode: a small glass capsule, not a bubble: a battery and its number. A touch hides it until the next step. */
    private fun capsule(): View {
        val full = !charged && battery.step == 3
        val color = if (charged) Look.GREEN else Look.RED
        val ink = if (full) Look.ON_RED else look.ink
        val cap = row(Gravity.CENTER_VERTICAL).apply {
            tag = RING
            background = FloatShadow(look.round(if (full) Look.RED else look.glass, 16).apply { setStroke(look.ringWidth, color) },
                android.graphics.Color.argb(if (look.dark) 245 else 170, 0, 0, 0), look.px(16).toFloat(), look.px(9).toFloat())
            setPadding(look.px(14), 0, look.px(18), 0)
            contentDescription = "Batería del teléfono: ${battery.level} %"
        }
        cap.addView(BatteryIcon(context, battery.level.coerceAtLeast(0), charged, ink, if (full) Look.ON_RED else color),
            LinearLayout.LayoutParams(look.px(if (charged) 24 else 40), look.px(if (charged) 24 else 20)))
        cap.addView(text("${battery.level} %", 23f, ink, bold = true).apply { includeFontPadding = false; isSingleLine = true },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(10) })
        drag(cap) { hideBattery(cap) }
        return cap
    }

    private fun hideBattery(v: View) {
        if (charged) return
        battery.hide()
        v.animate().cancel()
        v.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(220).withEndAction { refreshBubbles(null) }.start()
    }

    /** Without [fade], for the bell alone: while it fades, its ring, which sticks out of it, is cut into a box. */
    private fun slideIn(v: View, fade: Boolean = true) {
        v.translationX = look.px(if (Settings.bubblesLeft(context)) -160 else 160).toFloat()
        v.scaleX = 0.6f; v.scaleY = 0.6f
        if (fade) v.alpha = 0f
        v.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
            .setDuration(600).setInterpolator(OvershootInterpolator(1.4f)).start()
    }

    private fun pulseTimes(v: View, big: Float, times: Int, delay: Long) {
        ObjectAnimator.ofPropertyValuesHolder(v,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, big, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, big, 1f)).apply {
            duration = 900
            startDelay = delay
            repeatCount = times
            start()
        }
    }

    // ---------------------------------------------------------------- calling back

    /** The missed call about to be returned, while it can still be cancelled, and since when. */
    private var calling: String? = null
    private var callingSince = 0L
    private val placeCall = Runnable {
        val key = calling ?: return@Runnable
        calling = null
        unfolded.remove(key)?.let { main.removeCallbacks(it) }
        val n = Inbox.get(key)
        when {
            // Answered or called back on the phone meanwhile.
            n == null -> refreshBubbles(null)
            RadioService.phone == null -> {
                queue.add(Turn("", whole = false, words = "El teléfono no está conectado."))
                next()
                refreshBubbles(null)
            }
            else -> {
                send(Protocol.message(Protocol.CALL) { put("key", key) })
                Settings.ignore(context, n)
                Inbox.remove(key)
            }
        }
    }

    /** The green button: three seconds to cancel, in the bubble itself, then the phone calls. */
    private fun callBack(key: String) {
        if (calling != null) return
        // Nothing of ours talks over the call.
        settling.remove(key)?.let { main.removeCallbacks(it) }
        queue.removeAll { it.key == key }
        later.remove(key)
        speaker.stop()
        calling = key
        callingSince = android.os.SystemClock.uptimeMillis()
        // It stays open until it calls (or is cancelled).
        unfolded.put(key, Runnable {})?.let { main.removeCallbacks(it) }
        main.postDelayed(placeCall, CALL_MS)
        if (panel != null) closePanel() else refreshBubbles(null)
    }

    private fun cancelCall() {
        val key = calling ?: return
        main.removeCallbacks(placeCall)
        calling = null
        refreshBubbles(null)
        rowOf[key]?.let { foldLater(key, it) }
        next()
    }

    /** The round button at the end of a missed call's bubble: green to call back, or the X while it can be cancelled. */
    private fun callButton(n: Notice): View {
        val cancel = n.key == calling
        return FrameLayout(context).apply {
            background = look.oval(if (cancel) Look.RED else Look.GREEN)
            minimumWidth = look.px(64)
            minimumHeight = look.px(64)
            contentDescription = if (cancel) "Cancelar la llamada" else "Devolver la llamada a ${n.title}"
            addView(icon(if (cancel) R.drawable.ic_close_bold else R.drawable.ic_call, if (cancel) Look.ON_RED else Look.ON_GREEN, 32, null),
                FrameLayout.LayoutParams(look.px(32), look.px(32), Gravity.CENTER))
            if (cancel) addView(CountRing(context, callingSince, CALL_MS, look.px(4).toFloat()), FrameLayout.LayoutParams(look.px(64), look.px(64), Gravity.CENTER))
            setOnClickListener { pressed(this); if (cancel) cancelCall() else callBack(n.key) }
        }
    }

    /**
     * Every conversation's bubble (four at most, then «+N»), the newest on top. Coming out upward ([upward]) changes
     * only where they come from, not their order: the newest is still on top, and «+N» ends next to the bell.
     */
    private fun addConversations(root: LinearLayout, notices: List<Notice>, arrived: Notice?, upward: Boolean) {
        val views = ArrayList<Pair<View, LinearLayout.LayoutParams>>()
        notices.take(4).forEach { n ->
            val b = bubble(n)
            // Out of the compact bubble: with their names, to choose one.
            if (spread) shape(b as ViewGroup, folded = false, animated = false)
            rowOf[n.key] = b
            if (n.key == arrived?.key && !spread) foldLater(n.key, b)
            views += b to LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(84)).apply { topMargin = look.px(22) }
        }
        if (notices.size > 4) {
            val more = text("+${notices.size - 4}", 20f, look.soft, bold = true).apply {
                background = look.ringed(look.glass, 24)
                setPadding(look.px(18), look.px(8), look.px(18), look.px(8))
            }
            drag(more) { openAll() }
            views += more to LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(12) }
        }
        views.forEach { (v, lp) ->
            if (root.childCount == 0) lp.topMargin = 0
            root.addView(v, lp)
        }
        notices.take(4).forEach { n -> if (n.key == arrived?.key) rowOf[n.key]?.let { enter(it) } }
    }

    /** The compact bell, wherever it is among the bubbles, or null. */
    private fun bellIn(root: ViewGroup): View? = (0 until root.childCount).map { root.getChildAt(it) }.firstOrNull { it.tag == COMPACT }

    /** Compact mode, spread upward: the conversations' own window, just above the bell's. */
    private var fan: LinearLayout? = null

    /** False, showing nothing, when the bell's window isn't there. */
    private fun showFan(notices: List<Notice>, arrived: Notice?): Boolean {
        val p = bubblesParams ?: return false
        val left = Settings.bubblesLeft(context)
        val pad = look.px(38)
        val box = fan ?: object : LinearLayout(context) {
            /** This gesture began off the bubbles here: it belongs to whatever is under it in the bell's window. */
            private var through = false

            // Its empty bottom edge (room for the last shadow) lies over the top of the bell: touches there go on to
            // the bell's window, as if this one weren't there.
            override fun dispatchTouchEvent(e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    val x = e.x.toInt(); val y = e.y.toInt()
                    val r = android.graphics.Rect()
                    through = (0 until childCount).none { getChildAt(it).let { c -> c.getHitRect(r); r.contains(x, y) } }
                }
                if (!through) return super.dispatchTouchEvent(e)
                val under = bubbles ?: return false
                val at = IntArray(2).also { under.getLocationOnScreen(it) }
                val copy = MotionEvent.obtain(e)
                copy.setLocation(e.rawX - at[0], e.rawY - at[1])
                val done = under.dispatchTouchEvent(copy)
                copy.recycle()
                return done
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            // Room for the shadows, as in the bell's window.
            setPadding(pad, pad, pad, pad)
        }
        box.removeAllViews()
        box.gravity = if (left) Gravity.START else Gravity.END
        addConversations(box, notices, arrived, upward = true)
        box.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        // The nearest bubble ends the usual gap above the bell, at the same side of the screen.
        var y = p.y + pad - look.px(22) - (box.measuredHeight - box.paddingBottom)
        // No room for all of them above the bell (and under Android's top bar, when it shows): the bell comes down
        // just enough, as when it is let go there.
        val highest = (topBar() - pad).coerceAtLeast(0)
        if (y < highest) {
            p.y += highest - y
            y = highest
            Settings.setBubblesY(context, p.y)
            bubbles?.let { b -> runCatching { wm.updateViewLayout(b, p) } }
        }
        val attached = box.isAttachedToWindow
        val params = (if (attached) box.layoutParams as? WindowManager.LayoutParams else null)
            ?: overlayParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.gravity = Gravity.TOP or if (left) Gravity.START else Gravity.END
        params.x = p.x
        params.y = y
        runCatching { if (attached) wm.updateViewLayout(box, params) else wm.addView(box, params) }
        fan = box
        box.post { alignFan() }
        return true
    }

    /**
     * Where the bell really is may not be where its window was asked to go: near the bottom edge the radio pushes the
     * window up. Once both are on screen, the conversations are put the usual gap above where the bell really is.
     */
    private fun alignFan() {
        val f = fan ?: return
        val root = bubbles ?: return
        val bell = bellIn(root) ?: return
        if (!f.isAttachedToWindow || !root.isAttachedToWindow || f.childCount == 0) return
        val params = f.layoutParams as? WindowManager.LayoutParams ?: return
        val rootAt = IntArray(2).also { root.getLocationOnScreen(it) }
        val fanAt = IntArray(2).also { f.getLocationOnScreen(it) }
        val bellTop = rootAt[1] + bell.top
        val lastBottom = fanAt[1] + f.getChildAt(f.childCount - 1).bottom
        val off = bellTop - look.px(22) - lastBottom
        if (off == 0 || params.y + off < (topBar() - f.paddingTop).coerceAtLeast(0)) return
        params.y += off
        runCatching { wm.updateViewLayout(f, params) }
    }

    /** How tall Android's bar at the top of the screen is, while it shows; no bubble goes under it. */
    private fun topBar(): Int {
        val b = bubbles ?: return 0
        // The radio's own bar (back, home, the clock) is at the top too, and the insets don't always count it: the
        // part of the screen left free for apps says where it ends.
        val free = android.graphics.Rect().also { b.getWindowVisibleDisplayFrame(it) }
        val inset = b.rootWindowInsets?.systemWindowInsetTop ?: 0
        return maxOf(inset, free.top).coerceIn(0, context.resources.displayMetrics.heightPixels / 3)
    }

    private fun dropFan() {
        fan?.let { f -> runCatching { wm.removeView(f) } }
        fan = null
    }

    /**
     * The bubbles out of the bell, the nearest to it first, each with how far it is from the bell (to fly from or to
     * it). Upward they are in [fan], whose bottom edge touches the bell's side.
     */
    private fun outOfBell(): List<Pair<View, Float>> {
        fan?.let { f ->
            val h = if (f.height > 0) f.height else f.measuredHeight
            // Not past the window's bottom edge (by then shrunk to a third, centered): beyond it they were cut off.
            val end = h - look.px(84) * 0.3f / 2 - look.px(4)
            return (f.childCount - 1 downTo 0).map { f.getChildAt(it) }.map { v -> v to (end - (v.top + v.height / 2f)) }
        }
        val root = bubbles ?: return emptyList()
        val bell = bellIn(root) ?: return emptyList()
        return (0 until root.childCount).map { root.getChildAt(it) }.filter { it !== bell }
            .sortedBy { abs(it.top - bell.top) }.map { v -> v to (bell.top - v.top).toFloat() }
    }

    private fun createBubbles(): LinearLayout {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            // Room for the bubbles' shadow, which is big on purpose.
            val p = look.px(38)
            setPadding(p, p, p, p)
        }
        val params = overlayParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or if (Settings.bubblesLeft(context)) Gravity.START else Gravity.END
            x = Settings.bubblesX(context).takeIf { it >= 0 } ?: look.px(12)
            y = Settings.bubblesY(context).takeIf { it >= 0 } ?: look.px(30)
        }
        wm.addView(root, params)
        bubbles = root
        bubblesParams = params
        return root
    }

    /** One conversation: the photo with the app's icon, the name, the app and time, and how many messages. */
    private fun bubble(n: Notice, conversations: Int = 0): View {
        // Compact mode's own bubble ([conversations] > 0): LetMeKnow's bell when folded, [n] when open, and one
        // number, how many conversations wait, always on the photo.
        val compact = conversations > 0
        val count = if (compact) conversations else Inbox.count(n.key)
        val row = object : LinearLayout(context) {
            // Fading (coming out, gathering) must not draw the bubble in a layer of its own size: that cut its
            // shadow, which spills outside, into a box for a moment.
            override fun hasOverlappingRendering() = false
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // A deep, dark shadow drawn by hand (Android's own is barely visible on the radio): the bubble floats
            // apart from everything behind it. It spills over the bubbles' padding, which doesn't clip it.
            background = FloatShadow(look.ringed(look.glass, 42),
                android.graphics.Color.argb(if (look.dark) 245 else 170, 0, 0, 0), look.px(22).toFloat(), look.px(12).toFloat())
            setPadding(look.px(10), 0, look.px(12), 0)
            contentDescription = "${n.title}, ${n.app}"
            // The numbers and marks on the photo's corners stick out of it; they must not be cut.
            clipChildren = false
            clipToPadding = false
        }
        row.addView(avatar(n, 64), LinearLayout.LayoutParams(look.px(64), look.px(64)))
        // The bell covers the whole ball (the photo and the row's edge around it), so nothing peeks out around it.
        if (compact) (row.getChildAt(0) as FrameLayout).addView(bell(), FrameLayout.LayoutParams(look.px(84), look.px(84), Gravity.CENTER).apply {
            setMargins(-look.px(10), -look.px(10), -look.px(10), -look.px(10))
        })
        val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(n.title.ifBlank { n.app }, 24f, look.ink, bold = true).apply {
            maxWidth = look.px(230)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        words.addView(text("${appLine(n)} · ${ago(n.time)}", 16f, look.soft))
        if (n.missed) {
            val calls = Inbox.count(n.key)
            if (n.key == calling) {
                (words.getChildAt(0) as TextView).text = if (n.title.any { it.isLetter() }) "Llamando a ${n.title.substringBefore(' ')}…" else "Llamando…"
                (words.getChildAt(1) as TextView).text = "Toque la X para cancelar"
            } else (words.getChildAt(1) as TextView).apply {
                text = (if (calls > 1) "$calls llamadas perdidas" else "Llamada perdida") + " · ${ago(n.time)}"
                setTextColor(look.missed)
            }
        }
        row.addView(words, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = look.px(14)
            marginEnd = look.px(14)
        })
        val badge = text(count.toString(), 20f, Look.ON_ORANGE, bold = true).apply {
            gravity = Gravity.CENTER
            background = look.round(Look.ORANGE, 20)
            minWidth = look.px(40)
            setPadding(look.px(8), 0, look.px(8), 0)
        }
        // A missed call has its green button there instead of the number.
        val callable = n.missed && n.canCall
        if (callable) row.addView(callButton(n), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(64)))
        else row.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(40)))
        // The small number on the ball's photo, for when the bubble is folded.
        val mini = text(count.toString(), 15f, Look.ON_ORANGE, bold = true).apply {
            gravity = Gravity.CENTER
            background = look.round(Look.ORANGE, 15)
            minWidth = look.px(30)
            includeFontPadding = false
            setPadding(look.px(6), 0, look.px(6), 0)
            alpha = 0f
            scaleX = 0.4f; scaleY = 0.4f
        }
        (row.getChildAt(0) as FrameLayout).addView(mini, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(30),
            (if (n.work) Gravity.START else Gravity.END) or Gravity.TOP).apply {
            if (n.work) marginStart = -look.px(6) else marginEnd = -look.px(6)
            topMargin = -look.px(6)
        })
        // One message only: no number, it isn't needed. Compact: the big number is never shown, only the small one.
        if (count < 2 || (n.missed && !compact)) { badge.visibility = View.GONE; mini.visibility = View.GONE }
        if (compact) { badge.visibility = View.GONE; row.tag = COMPACT }
        if (compact) { mini.alpha = 1f; mini.scaleX = 1f; mini.scaleY = 1f }
        if (unfolded[n.key] == null) fold(row, animated = false)
        if (compact) drag(row, onHold = { if (spread) gather() else spreadOut() }) {
            // The bell: a touch opens the newest conversation, or gathers the ones that came out.
            if (spread) gather() else openPanel(n.key)
        } else drag(row, onHold = { openMute(n) }) {
            // Folded: the first touch shows the name again; the next one opens the message.
            // Out of the compact bubble: the touch opens that conversation right away.
            if (spread || unfolded[n.key] != null) openPanel(n.key) else { unfold(n.key, row); foldLater(n.key, row) }
        }
        return row
    }

    /** LetMeKnow's round bell, over the photo of compact mode's bubble while it is folded. */
    private fun bell(): View = View(context).apply {
        tag = BELL
        background = BellBall(context.getDrawable(R.drawable.ic_launcher_foreground)!!.mutate(), look.ringWidth.toFloat(), look.ring)
    }

    /** Compact mode, held: every conversation's bubble is out under the bell, until the bell is touched again or a window opens. */
    private var spread = false

    /** While the bubbles fly back into the bell: a second touch waits. */
    private var gathering = false

    /** The bubbles that came out fly into the bell, shrinking and fading, the farthest first, then it is alone. */
    private fun gather() {
        if (gathering) return
        spread = false
        val all = outOfBell()
        if (all.isEmpty()) { refreshBubbles(null); return }
        gathering = true
        all.reversed().forEachIndexed { i, (v, toBell) ->
            v.pivotX = if (Settings.bubblesLeft(context)) 0f else v.width.toFloat()
            v.animate()
                .translationY(toBell)
                .scaleX(0.3f).scaleY(0.3f).alpha(0f)
                .setStartDelay(i * 60L)
                .setDuration(320)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { if (i == all.size - 1) { gathering = false; refreshBubbles(null); popBell() } }
                .start()
        }
    }

    /** The bell swallows them: it bounces a little, its number too. */
    private fun popBell() {
        val bell = bubbles?.let { bellIn(it) } ?: return
        ObjectAnimator.ofPropertyValuesHolder(bell,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f, 1f)).apply {
            duration = 360
            interpolator = OvershootInterpolator(2f)
            start()
        }
    }

    private fun spreadOut() {
        spread = true
        refreshBubbles(null)
        popBell()
        // They come out one after the other from the bell, the nearest first, growing as they go to their places
        // (down, or up when chosen so).
        val holder: ViewGroup = fan ?: bubbles ?: return
        val bell = bubbles?.let { bellIn(it) }
        for (i in 0 until holder.childCount) holder.getChildAt(i).let { if (it !== bell) it.alpha = 0f }
        holder.post {
            outOfBell().forEachIndexed { i, (v, fromBell) ->
                v.pivotX = if (Settings.bubblesLeft(context)) 0f else v.width.toFloat()
                v.translationY = fromBell
                v.scaleX = 0.3f; v.scaleY = 0.3f
                v.animate().translationY(0f).scaleX(1f).scaleY(1f).alpha(1f)
                    .setStartDelay(i * 70L).setDuration(460)
                    .setInterpolator(OvershootInterpolator(1.2f)).start()
            }
        }
    }

    /** The bubble shown now for each conversation. */
    private val rowOf = HashMap<String, View>()

    /** Conversations showing their name now (just arrived, or touched once); the others are just the ball. */
    private val unfolded = HashMap<String, Runnable>()

    /** In 5 seconds, if nothing else happened, [row] folds into its ball. */
    private fun foldLater(key: String, row: View) {
        unfolded[key]?.let { main.removeCallbacks(it) }
        val r = Runnable {
            // The bubbles may have been drawn again since: the one shown now for this conversation folds.
            if (flying) { foldLater(key, row); return@Runnable }
            if (unfolded.remove(key) == null) return@Runnable
            val now = rowOf[key]?.takeIf { it.isAttachedToWindow } ?: row.takeIf { it.isAttachedToWindow }
            now?.let { fold(it as ViewGroup, animated = true) }
        }
        unfolded[key] = r
        main.postDelayed(r, FOLD_MS)
    }

    /**
     * Folds the bubble into a ball: the name fades and narrows away, the big number too, and a small number appears
     * on the photo. [unfold] does the reverse.
     */
    private fun fold(row: ViewGroup, animated: Boolean) = shape(row, folded = true, animated = animated)

    private fun unfold(key: String, row: View) {
        unfolded[key] = unfolded[key] ?: Runnable {}
        shape(row as ViewGroup, folded = false, animated = true)
    }

    private fun shape(row: ViewGroup, folded: Boolean, animated: Boolean) {
        val words = row.getChildAt(1)
        val badge = row.getChildAt(2)
        val mini = (row.getChildAt(0) as ViewGroup).let { it.getChildAt(it.childCount - 1) }
        fun natural(v: View): Int {
            v.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            return v.measuredWidth
        }
        val wordsW = natural(words)
        val badgeW = natural(badge)
        val gap = look.px(14)
        val endPad = look.px(12)
        val ballPad = look.px(10)
        fun at(k: Float) {
            // k = 1 open, 0 folded.
            (words.layoutParams as LinearLayout.LayoutParams).apply {
                width = (wordsW * k).toInt()
                marginStart = (gap * k).toInt(); marginEnd = (gap * k).toInt()
            }
            badge.layoutParams.width = (badgeW * k).toInt()
            words.alpha = (k * 1.6f - 0.6f).coerceIn(0f, 1f)
            badge.alpha = k
            // Compact: the bell shows only folded, and then the photo and its marks (app, briefcase) are hidden under
            // it; the small number stays on the photo, open or folded. The bell alone (low battery) is always the bell.
            val face = row.getChildAt(0) as ViewGroup
            if (row.tag != LONE) face.findViewWithTag<View>(BELL)?.let { bell ->
                bell.alpha = 1 - k
                for (i in 0 until face.childCount) face.getChildAt(i).let {
                    if (it.tag == RING) it.alpha = (1 - k).coerceAtLeast(0f) else if (it !== bell && it !== mini) it.alpha = k
                }
            }
            if (row.tag == COMPACT) { mini.alpha = 1f; mini.scaleX = 1f; mini.scaleY = 1f } else {
                mini.alpha = 1 - k
                mini.scaleX = 0.4f + 0.6f * (1 - k); mini.scaleY = mini.scaleX
            }
            row.setPadding(ballPad, 0, (ballPad + (endPad - ballPad) * k).toInt(), 0)
            row.requestLayout()
        }
        val from = if (folded) 1f else 0f
        val to = 1f - from
        if (!animated) { at(to); return }
        // The window keeps one size while the bubble changes: resizing the window every frame was so slow on the
        // radio that a folding bubble stayed half open for seconds.
        val root = bubbles
        val held = root != null && row.parent === root && holdWidth(
            if (folded) root.width
            else root.width.coerceAtLeast(root.paddingLeft + row.width + wordsW + badgeW + 2 * gap + (endPad - ballPad) + look.px(16) + root.paddingRight))
        ValueAnimator.ofFloat(from, to).apply {
            duration = 420
            interpolator = if (folded) DecelerateInterpolator(1.6f) else OvershootInterpolator(1.1f)
            addUpdateListener { at((it.animatedValue as Float).coerceIn(0f, 1.05f)) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    // Back to its own size when open, so a longer name later still fits.
                    if (!folded) { words.layoutParams.width = ViewGroup.LayoutParams.WRAP_CONTENT; badge.layoutParams.width = ViewGroup.LayoutParams.WRAP_CONTENT; row.requestLayout() }
                    if (held) releaseWidth()
                }
            })
            start()
        }
    }

    /** Bubbles changing shape now; while any is, the bubbles' window keeps a fixed width. */
    private var widthHolds = 0

    private fun holdWidth(w: Int): Boolean {
        val root = bubbles ?: return false
        val p = bubblesParams ?: return false
        widthHolds++
        val target = maxOf(w, if (p.width > 0) p.width else root.width)
        if (p.width != target) { p.width = target; runCatching { wm.updateViewLayout(root, p) } }
        return true
    }

    private fun releaseWidth() {
        if (--widthHolds > 0) return
        widthHolds = 0
        val root = bubbles ?: return
        val p = bubblesParams ?: return
        if (p.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
            p.width = ViewGroup.LayoutParams.WRAP_CONTENT
            runCatching { wm.updateViewLayout(root, p) }
        }
    }

    /** The new one slides in from the edge, then its number beats a few times. */
    private fun enter(v: View) {
        val fromRight = !Settings.bubblesLeft(context)
        v.translationX = look.px(if (fromRight) 160 else -160).toFloat()
        v.scaleX = 0.6f
        v.scaleY = 0.6f
        v.alpha = 0f
        v.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
            .setDuration(600).setInterpolator(OvershootInterpolator(1.4f)).start()
        val row = v as? ViewGroup ?: return
        // Compact mode's bubble shows only the small number, on the photo.
        val badge = if (row.tag == COMPACT) (row.getChildAt(0) as ViewGroup).let { it.getChildAt(it.childCount - 1) } else row.getChildAt(2) ?: return
        ObjectAnimator.ofPropertyValuesHolder(badge,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.25f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.25f, 1f)).apply {
            duration = 700
            startDelay = 600
            repeatCount = 3
            start()
        }
    }

    /**
     * Touching opens. Dragging moves the touched bubble with the finger, and the others follow it as a wave: the ones
     * next to it [Settings.stagger] later, the next ones twice that, and so on, above and below ([Wave]). Holding still
     * fills an orange ring around the photo and opens [onHold] by itself. Ignoring is done from the window.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun drag(v: View, onHold: (() -> Unit)? = null, onTap: () -> Unit) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downY = 0f
        var downX = 0f
        // 0 nothing yet, 1 moving the bubbles, 4 the hold already opened its window.
        var gesture = 0
        val ring = if (onHold != null) HoldRing(look.px(10) + look.px(32), look.px(42).toFloat(), look.px(5).toFloat()).also { v.foreground = it } else null
        var filling: ValueAnimator? = null
        var wave: Wave? = null
        var fromLeft = 0
        var fromTop = 0
        fun stopFilling() {
            filling?.cancel()
            filling = null
            ring?.progress = 0f
        }
        v.setOnTouchListener { view, e ->
            // While the bubbles settle, a new touch waits; the touch that is moving them goes on (refusing its own
            // moves left the bubbles stuck until the 6-second safety let go).
            if (bubblesParams == null) return@setOnTouchListener false
            if (flying && wave == null) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; gesture = 0
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
                    if (ring != null) {
                        filling = ValueAnimator.ofFloat(0f, 1f).apply {
                            startDelay = 150
                            duration = 750
                            addUpdateListener { ring.progress = it.animatedValue as Float }
                            addListener(object : android.animation.AnimatorListenerAdapter() {
                                private var cancelled = false
                                override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
                                override fun onAnimationEnd(a: android.animation.Animator) {
                                    if (cancelled || gesture != 0) return
                                    gesture = 4
                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                                    ring.progress = 0f
                                    onHold?.invoke()
                                }
                            })
                            start()
                        }
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (gesture == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                        stopFilling()
                        view.animate().cancel()
                        view.scaleX = 1f; view.scaleY = 1f
                        gesture = 1
                        wave = if (gesture == 1) startWave(view)?.also { fromLeft = it.lead.left; fromTop = it.lead.top } else null
                    }
                    if (gesture == 1) {
                        val dm = context.resources.displayMetrics
                        wave?.moveTo((fromLeft + dx).toInt().coerceIn(0, (dm.widthPixels - view.width).coerceAtLeast(0)),
                            (fromTop + dy).toInt().coerceIn(0, (dm.heightPixels - view.height).coerceAtLeast(0)), e.rawX)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stopFilling()
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    val w = wave
                    wave = null
                    when (gesture) {
                        1 -> w?.letGo(e.rawX)
                        0 -> if (e.actionMasked == MotionEvent.ACTION_UP) onTap()
                    }
                }
            }
            true
        }
    }

    /** While the bubbles fly to their new place: touching them waits until they are there. */
    private var flying = false
    /** Something changed while they flew: the bubbles are drawn again when they land. */
    private var refreshLater = false

    /**
     * One window over the whole screen that can't be touched, only while the bubbles move: their pictures slide in it.
     * Moving a picture inside one window is cheap; moving several windows many times a second froze the radio.
     */
    private inner class Stage {
        val frame = FrameLayout(context).apply { clipChildren = false }
        /** Where the stage's corner is on the screen (the status bar can push it down). */
        var ox = 0
            private set
        var oy = 0
            private set

        init {
            runCatching {
                wm.addView(frame, WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        // Drawn by the graphics chip: only pictures move here, and redrawing the whole screen by hand
                        // every frame is too slow for the radio.
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT,
                ).apply { gravity = Gravity.TOP or Gravity.START })
            }
            frame.post {
                val at = IntArray(2)
                frame.getLocationOnScreen(at)
                ox = at[0]; oy = at[1]
            }
        }

        fun remove() { runCatching { wm.removeView(frame) } }
    }

    /** A picture of a bubble (with its shadow) on the [Stage]. [left] and [top] are where the bubble is on screen. */
    private inner class Flyer(from: View, private val stage: Stage) {
        private val pad = look.px(40)
        private val view = ImageView(context)
        var left = 0
            private set
        var top = 0
            private set

        init {
            val w = (from.width + 2 * pad).coerceAtLeast(1)
            val h = (from.height + 2 * pad).coerceAtLeast(1)
            val picture = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = Canvas(picture)
            canvas.translate(pad.toFloat(), pad.toFloat())
            from.draw(canvas)
            view.setImageBitmap(picture)
            stage.frame.addView(view, FrameLayout.LayoutParams(w, h))
            val at = IntArray(2)
            from.getLocationOnScreen(at)
            moveTo(at[0], at[1])
        }

        fun moveTo(x: Int, y: Int) {
            left = x; top = y
            view.translationX = (x - pad - stage.ox).toFloat()
            view.translationY = (y - pad - stage.oy).toFloat()
        }
    }

    /**
     * All the bubbles moving together: the touched one ([lead]) with the finger, each of the others where the touched
     * one was [Settings.stagger] times its distance in the line ago, so the movement goes out from it like a wave, up and
     * down. Where the touched one goes is kept a few times a second ([SAMPLE_MS]); in between the others glide
     * smoothly from one kept point to the next. Their pictures move on a [Stage]; the real ones wait hidden.
     */
    private inner class Wave(private val v: View, private val root: ViewGroup) {
        private val stage = Stage()
        /** Between one bubble and the next, as chosen in Ajustes. */
        private val stagger = Settings.stagger(context)
        /**
         * How often the touched one's place is kept: at most half the delay between bubbles. Kept less often than
         * that, a short delay asked for a place not kept yet, so the others stood still and then jumped.
         */
        private val sample = (stagger / 2).coerceIn(16L, SAMPLE_MS)
        /** Compact, spread upward: the conversations above the bell (in their own window) move with it. */
        private val above = fan
        private val rows = (above?.let { f -> (0 until f.childCount).map { f.getChildAt(it) } } ?: emptyList()) +
            (0 until root.childCount).map { root.getChildAt(it) }
        private val at = rows.indexOf(v)
        private val flyers = rows.map { Flyer(it, stage) }
        val lead: Flyer get() = flyers[at]
        /** How far below the touched one each is on the screen (they may be in two windows). */
        private val below = flyers.map { it.top - flyers[at].top }
        /** The first one in the bell's window: where it lands says where that window goes. */
        private val anchor = rows.indexOfFirst { it.parent === root }
        /** Where the touched one was, and when: a few points a second. */
        private val trail = ArrayList<Triple<Long, Int, Int>>()
        private var left = !(bubblesParams?.let { it.gravity and Gravity.END == Gravity.END } ?: true)
        private var endsAt = Long.MAX_VALUE
        private var lastTouch = now()
        private var released = false
        private var over = false
        private var done: (() -> Unit)? = null
        private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { step() }
        }

        init {
            flying = true
            root.alpha = 0f
            above?.let { it.animate().cancel(); it.alpha = 0f }
            trail += Triple(now(), lead.left, lead.top)
            ticker.start()
        }

        private fun now() = android.os.SystemClock.uptimeMillis()

        /** Where [c]'s left edge goes when the touched one is at [x]: lined up on the side of the screen it is on. */
        private fun xOf(c: View, x: Int) = if (left) x else x + v.width - c.width

        private fun keep(x: Int, y: Int, force: Boolean = false) {
            val t = now()
            if (!force && t - trail.last().first < sample) return
            trail += Triple(t, x, y)
            if (trail.size > 120) trail.subList(0, 60).clear()
        }

        /** How high and how low the touched one may go so that none of them leaves the screen, above or below. */
        private val topmost = topBar() - below.minOrNull()!!
        private val deepest get() = context.resources.displayMetrics.heightPixels -
            rows.indices.maxOf { below[it] + rows[it].height }

        fun moveTo(x: Int, y: Int, fingerX: Float) {
            lastTouch = now()
            left = fingerX < context.resources.displayMetrics.widthPixels / 2
            val inside = y.coerceIn(topmost, deepest.coerceAtLeast(topmost))
            lead.moveTo(x, inside)
            keep(x, inside)
        }

        /** The touched one's place [back] ms ago, between the two kept points around then. */
        private fun place(back: Long): Pair<Int, Int> {
            val i = trail.indexOfLast { it.first <= back }
            if (i < 0) return trail.first().let { it.second to it.third }
            val a = trail[i]
            val b = trail.getOrNull(i + 1) ?: return a.second to a.third
            val k = ((back - a.first).toFloat() / (b.first - a.first).coerceAtLeast(1)).coerceIn(0f, 1f)
            return (a.second + (b.second - a.second) * k).toInt() to (a.third + (b.third - a.third) * k).toInt()
        }

        private fun step() {
            // The touch was lost (the bubbles were redrawn, the finger left the screen unseen): let go where it is.
            if (!released && (!v.isAttachedToWindow || now() - lastTouch > 6000)) letGo(lead.left + v.width / 2f)
            val t = now()
            for ((i, f) in flyers.withIndex()) {
                if (i == at) continue
                val (x, y) = place(t - abs(i - at) * stagger)
                f.moveTo(xOf(rows[i], x), y + below[i])
            }
            if (t >= endsAt) finish()
        }

        /** Let go: they settle where the touched one is, a little higher or lower if they don't all fit there. */
        fun letGo(fingerX: Float) {
            if (released) return
            released = true
            val params = bubblesParams
            if (params == null || !root.isAttachedToWindow) { finish(); return }
            // Whatever happens, never left flying.
            main.postDelayed({ finish() }, abs(rows.size) * stagger + 1500)
            val dm = context.resources.displayMetrics
            val width = dm.widthPixels
            left = fingerX < width / 2
            val wasLeft = params.gravity and Gravity.END != Gravity.END
            val pad = root.paddingLeft
            val rootAt = IntArray(2)
            root.getLocationOnScreen(rootAt)
            val insetY = rootAt[1] - params.y
            val insetX = if (wasLeft) rootAt[0] - params.x else 0
            val right = if (wasLeft) width else rootAt[0] + root.width + params.x
            val lowest = (dm.heightPixels - root.height + root.paddingBottom).coerceAtLeast(insetY)
            // Spread upward, the conversations above the bell must fit under the top of the screen too.
            // Under Android's top bar when it shows; spread upward, the conversations above the bell fit there too.
            val bar = topBar()
            val own = (bar - root.paddingTop).coerceAtLeast(0)
            val fanNeeds = above?.let { f ->
                look.px(22) + f.height - f.paddingBottom - root.paddingTop + (bar - f.paddingTop).coerceAtLeast(0)
            } ?: 0
            val highest = (insetY + maxOf(own, fanNeeds)).coerceAtMost(lowest)
            val a = rows[anchor]
            val winTop = (lead.top + below[anchor] - a.top).coerceIn(highest, lowest)
            val room = (width - root.width).coerceAtLeast(0)
            val x = (if (left) lead.left - pad - insetX else right - pad - (lead.left + v.width)).coerceIn(0, room)
            val leadX = if (left) insetX + x + pad else right - x - pad - v.width
            val leadY = winTop + a.top - below[anchor]
            // The touched one slides to its place (only if they didn't fit); the others keep following it.
            val fx = lead.left
            val fy = lead.top
            keep(fx, fy, force = true)
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (fx == leadX && fy == leadY) 1 else 220
                interpolator = DecelerateInterpolator(1.4f)
                addUpdateListener {
                    val k = it.animatedValue as Float
                    lead.moveTo((fx + (leadX - fx) * k).toInt(), (fy + (leadY - fy) * k).toInt())
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: android.animation.Animator) {
                        keep(leadX, leadY, force = true)
                        val far = rows.indices.maxOf { abs(it - at) }
                        endsAt = now() + far * stagger + 60
                    }
                })
                start()
            }
            done = {
                params.y = winTop - insetY
                params.x = x
                Settings.setBubblesY(context, params.y)
                Settings.setBubblesX(context, params.x)
                if (left != wasLeft) {
                    Settings.setBubblesLeft(context, left)
                    params.gravity = Gravity.TOP or if (left) Gravity.START else Gravity.END
                    refreshLater = true
                }
                runCatching { wm.updateViewLayout(root, params) }
            }
        }

        private fun finish() {
            if (over) return
            over = true
            ticker.cancel()
            done?.invoke()
            done = null
            root.alpha = 1f
            flying = false
            // Compact mode, spread upward: the conversations are drawn again above the bell where it landed (or
            // under it, if they no longer fit above).
            if (above != null) {
                refreshLater = false
                main.post {
                    refreshBubbles(null)
                    fan?.alpha = 1f
                    main.post { stage.remove() }
                }
                return
            }
            // The real ones show at the new place first, then the pictures go: nothing blinks.
            main.post { stage.remove() }
            if (refreshLater) {
                refreshLater = false
                main.post { refreshBubbles(null) }
            }
        }
    }

    /** The wave for dragging [v], when it is one of the bubbles. */
    private fun startWave(v: View): Wave? {
        val root = bubbles ?: return null
        if (v.parent !== root && (fan == null || v.parent !== fan)) return null
        return Wave(v, root)
    }

    // ---------------------------------------------------------------- the panel

    private enum class Mode { READ, REPLY, QUICK, MUTE, LIST, EMOJI }
    private var mode = Mode.READ

    private fun createPanel(): LinearLayout {
        closePanel(animated = false)
        look = Look(context)
        // The radio's back button closes the window.
        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                    if (event.action == android.view.KeyEvent.ACTION_UP && panel === this) {
                        if (big != null) closeBig() else if (mode == Mode.LIST && listFrom != null) backFromList() else closePanel()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusableInTouchMode = true
            setBackgroundColor(look.scrim)
            setOnClickListener { closePanel() }
            alpha = 0f
            animate().alpha(1f).setDuration(250).start()
        }
        val c = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // The whole screen, solid: what is behind (a video) doesn't show through.
            setBackgroundColor(look.solidBack)
            setPadding(look.px(34), look.px(30), look.px(34), look.px(30))
            isClickable = true
        }
        val onLeft = !Settings.bubblesLeft(context)
        root.addView(c, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // Focusable, unlike the bubbles, so it hears the back button.
        wm.addView(root, overlayParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            flags = (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        })
        // The whole screen, also over the radio's bar (back, home, the clock): the window has the focus, so it may
        // hide the bars while it is open; a swipe from the edge shows them for a moment.
        @Suppress("DEPRECATION")
        root.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        root.requestFocus()
        listenHome()
        panel = root
        card = c
        // It grows out of the bubbles' corner.
        c.post {
            c.pivotX = if (onLeft) c.width.toFloat() else 0f
            c.pivotY = 0f
            c.scaleX = 0.2f
            c.scaleY = 0.2f
            c.alpha = 0f
            c.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(420).setInterpolator(DecelerateInterpolator(2f)).start()
        }
        bubbles?.visibility = View.GONE
        // A video behind stops while the window covers it; music goes on.
        MediaWatch.pauseVideos(context)
        return c
    }

    /** The radio's home (and recent apps) button: no app hears it, but Android tells everyone it closes its menus. */
    private var home: android.content.BroadcastReceiver? = null

    private fun listenHome() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val why = i.getStringExtra("reason")
                if (why == "homekey" || why == "recentapps") main.post { closePanel() }
            }
        }
        @Suppress("DEPRECATION")
        val filter = android.content.IntentFilter(android.content.Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(r, filter)
            home = r
        } catch (_: Exception) {
        }
    }

    fun openPanel(key: String) {
        if (!allowed()) return
        // Its X would no longer be in sight: the call isn't made.
        cancelCall()
        // Compact mode: leaving the window always comes back to the bell alone.
        spread = false
        createPanel()
        showRead(key, fade = false)
    }

    /** «+6»: the window with every conversation, to choose one. */
    fun openAll() {
        if (!allowed()) return
        cancelCall()
        // Compact mode: leaving the window always comes back to the bell alone.
        spread = false
        createPanel()
        showAll()
    }

    /** Every conversation, newest on top: the photo, who, the app, the last message and how many; a touch opens it. */
    /** The conversation the list was opened from: going back returns to it. */
    private var listFrom: String? = null
    private var listFromNotice: Notice? = null

    /** Back from the list to the conversation it was opened from (or closed, if that one is gone). */
    private fun backFromList() {
        val from = listFromNotice
        listFrom = null
        listFromNotice = null
        // Kept even if the phone took it away meanwhile, like the window keeps it.
        if (from == null) { closePanel(); return }
        if (Inbox.get(from.key) == null) kept = from
        showRead(from.key, fade = true)
    }

    private fun showAll() {
        val c = card ?: return
        listFromNotice = openKey?.let { find(it) }
        listFrom = listFromNotice?.key
        mode = Mode.LIST
        openKey = null
        kept = null
        stopChain()
        speaker.stop()
        stopAudio()
        dictation?.stop()
        fill(c, whole = false)
        c.gravity = Gravity.TOP
        val all = Inbox.all.filter { !Settings.muted(it) }
        val h = row(Gravity.CENTER_VERTICAL)
        if (listFrom != null) {
            h.addView(small(R.drawable.ic_prev, "Volver a la conversación") { backFromList() }, LinearLayout.LayoutParams(look.px(64), look.px(64)).apply { marginEnd = look.px(14) })
        }
        h.addView(icon(R.drawable.ic_list, look.ink, 34, null), LinearLayout.LayoutParams(look.px(34), look.px(34)))
        h.addView(text("Todas las conversaciones · ${all.size}", 30f, look.ink, bold = true).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(14) })
        h.addView(small(R.drawable.ic_close, "Cerrar") { closePanel() })
        c.addView(h, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = look.px(14) })
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        all.forEachIndexed { i, n ->
            val r = row(Gravity.CENTER_VERTICAL).apply {
                background = if (i == 0) look.round(android.graphics.Color.argb(26, 255, 138, 76), 24, stroke = true) else look.round(look.chip, 24, stroke = true)
                setPadding(look.px(20), look.px(12), look.px(20), look.px(12))
                contentDescription = "${n.title}, ${n.app}"
                setOnClickListener { showRead(n.key, fade = true) }
            }
            r.addView(avatar(n, 60), LinearLayout.LayoutParams(look.px(60), look.px(60)))
            val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val top = android.text.SpannableStringBuilder(n.title.ifBlank { n.app })
            val nameEnd = top.length
            top.append("  ${appLine(n)} · ${ago(n.time)}")
            top.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, nameEnd, 0)
            top.setSpan(android.text.style.ForegroundColorSpan(look.soft), nameEnd, top.length, 0)
            top.setSpan(android.text.style.RelativeSizeSpan(0.68f), nameEnd, top.length, 0)
            words.addView(text("", 25f, look.ink).apply { text = Emoji.of(top); isSingleLine = true; ellipsize = TextUtils.TruncateAt.END })
            val last = n.lines.lastOrNull()
            words.addView(text(if (n.voice) "Mensaje de voz" else said(n, last?.sender.orEmpty(), last?.text ?: n.text), 20f, look.soft).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END })
            r.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(18); marginEnd = look.px(12) })
            val count = Inbox.count(n.key)
            if (count > 1) {
                r.addView(text(count.toString(), 19f, Look.ON_ORANGE, bold = true).apply {
                    gravity = Gravity.CENTER
                    background = look.round(Look.ORANGE, 18)
                    minWidth = look.px(36)
                    setPadding(look.px(10), 0, look.px(10), 0)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(36)))
            }
            list.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) topMargin = look.px(12) })
            r.alpha = 0f
            r.translationY = look.px(16).toFloat()
            r.animate().alpha(1f).translationY(0f).setStartDelay(minOf(i, 8) * 50L).setDuration(320).start()
        }
        c.addView(ScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun closePanel(animated: Boolean = true) {
        val root = panel ?: return
        refreshNav = null
        headerShown = false
        main.post { releaseLater() }
        home?.let { runCatching { context.unregisterReceiver(it) } }
        home = null
        stopAudio()
        stopChain()
        MediaWatch.resumeVideos()
        shownMsgs.clear()
        chatScroll = null
        big = null
        dictation?.stop()
        dictation = null
        pulse?.cancel()
        speaker.stop()
        openKey = null
        kept = null
        panel = null
        card = null
        if (animated) {
            root.animate().alpha(0f).setDuration(200).withEndAction { runCatching { wm.removeView(root) } }.start()
        } else {
            runCatching { wm.removeView(root) }
        }
        main.post { refreshBubbles(null) }
    }

    private fun showNextOrClose() {
        val next = Inbox.all.firstOrNull()
        if (next == null) closePanel() else showRead(next.key, fade = true)
    }

    /** The way each kind of window sits in the card: the message uses all of it, the others are centred. */
    private fun fill(c: LinearLayout, whole: Boolean) {
        c.removeAllViews()
        refreshNav = null
        if (whole) {
            c.setPadding(0, 0, 0, 0)
            c.gravity = Gravity.TOP
        } else {
            c.setPadding(look.px(34), look.px(26), look.px(34), look.px(26))
            c.gravity = Gravity.CENTER_VERTICAL
        }
    }

    /**
     * The message: on the left, the driver's side, a column with the big buttons (they grow or shrink to the
     * radio's height); on top the name with A−, A+, silence, the others, Listo and close; the words get the rest.
     */
    private fun showRead(key: String, fade: Boolean) {
        val c = card ?: return
        val n = find(key) ?: return closePanel()
        kept = n
        // Another conversation: what was being read stops, so the speaker button is ready to read this one.
        if (openKey != null && openKey != key && (chain.isNotEmpty() || chainNow != null || speaker.speaking)) { stopChain(); speaker.stop() }
        stopChain()
        mode = Mode.READ
        if (openKey != key) lastSender = null
        openKey = key
        dictation?.stop()
        stopAudio()
        // It arrived while another one was open: now that it is in front, it is read (or its audio plays).
        if (later.remove(key)) {
            if (n.audio != null) startRow = key
            else main.postDelayed({ if (openKey == key && !busy()) readOne(n) else queue.addFirst(Turn(key, whole = true)) }, 500)
        }
        fill(c, whole = true)
        val whole = row(Gravity.TOP)
        c.addView(whole, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // The column of buttons.
        val dm = context.resources.displayMetrics
        val label = look.px(28)
        val room = (c.height.takeIf { it > 0 } ?: (dm.heightPixels - look.px(120))) - look.px(20)
        // A missed call has nothing to read or answer: calling back takes the place of those buttons.
        val count = (if (n.missed) (if (n.canCall) 1 else 0) else if (n.canReply) 3 else 1) + 1 + (if (n.canRead) 1 else 0)
        // As big as they fit, keeping a gap under each label like the one above it, so a label never touches
        // the next button.
        val gap = look.px(10)
        val size = ((room - count * (label + gap)) / count).coerceIn(look.px(64), look.px(124))
        val rail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(look.px(16), look.px(10), look.px(16), look.px(10))
            background = look.round(look.chip, 36)
        }
        fun place(v: View, i: Int) {
            rail.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 1f))
            v.alpha = 0f
            v.translationX = -look.px(24).toFloat()
            v.animate().alpha(1f).translationX(0f).setStartDelay(i * 60L).setDuration(300).start()
        }
        if (n.missed) {
            speaker.onSpeaking = {}
            speaker.onSound = {}
            if (n.canCall) place(action(R.drawable.ic_call, "Llamar", Look.GREEN, Look.ON_GREEN, size = size) { callBack(key) }, 0)
        } else {
        val listen = action(R.drawable.ic_speaker, "Voz alta", Look.ORANGE, Look.ON_ORANGE, size = size) {
            if (chain.isNotEmpty() || speaker.speaking) { stopChain(); speaker.stop(); next() } else readFromHere()
        }
        place(listen, 0)
        speaker.onSpeaking = { on -> beat(listen.getChildAt(0), on || chain.isNotEmpty()) }
        speaker.onSound = { sounding(listen.getChildAt(0)) }
        }
        if (n.canReply) {
            place(action(R.drawable.ic_mic, "Responder", Look.BLUE, Look.ON_BLUE, size = size) { showReply(key) }, 1)
            place(action(R.drawable.ic_smile, "Rápidas", look.chip, look.ink, accent = Look.ORANGE, size = size) { showQuick(key) }, 2)
        }
        // Ignorar: not shown again on the radio (nothing changes on the phone). Leído: also read in WhatsApp.
        place(action(R.drawable.ic_eye_off, "Ignorar", look.chip, look.ink, size = size) { done(key, closeAfter = false) }, 3)
        if (n.canRead) {
            place(action(R.drawable.ic_done_all, "Leído", Look.GREEN, Look.ON_GREEN, size = size) {
                send(Protocol.message(Protocol.MARK_READ) { put("key", key) })
                done(key, closeAfter = false)
            }, 4)
        }
        whole.addView(rail, LinearLayout.LayoutParams(maxOf(size + look.px(40), look.px(132)), ViewGroup.LayoutParams.MATCH_PARENT))
        // The first time the window opens its real height isn't known yet and the guess was too big (the buttons
        // came out larger and got cut, then smaller after the list): once it is laid out, they take their true size.
        if (c.height <= 0) rail.post {
            val real = rail.height - rail.paddingTop - rail.paddingBottom
            if (real <= 0) return@post
            val fit = ((real - count * (label + gap)) / count).coerceIn(look.px(64), look.px(124))
            if (fit == size) return@post
            for (i in 0 until rail.childCount) {
                val col = rail.getChildAt(i) as? LinearLayout ?: continue
                val btn = col.getChildAt(0) as? FrameLayout ?: continue
                btn.layoutParams = LinearLayout.LayoutParams(fit, fit)
                btn.getChildAt(0)?.let { it.layoutParams = FrameLayout.LayoutParams((fit * 0.45f).toInt(), (fit * 0.45f).toInt(), Gravity.CENTER) }
            }
            rail.layoutParams = rail.layoutParams.apply { width = maxOf(fit + look.px(40), look.px(132)) }
            rail.requestLayout()
        }

        // The name on top, the whole conversation below: the newest message big at the bottom, the earlier ones
        // above it, a finger's scroll away.
        val right = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.px(28), look.px(20), look.px(24), look.px(20))
        }
        whole.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        right.addView(header(n, full = true))
        right.addView(View(context).apply { setBackgroundColor(look.edge) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(1).coerceAtLeast(1)).apply { topMargin = look.px(16); bottomMargin = look.px(14) })

        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val msgs = messagesOf(key)
        keptMsgs = msgs
        shownMsgs.clear()
        val scale = Settings.textScale(context)
        msgs.forEachIndexed { i, m ->
            val newest = i == msgs.lastIndex
            val fit = when {
                m.text.length > 400 -> 0.72f
                m.text.length > 220 -> 0.85f
                else -> 1f
            }
            // The newest big; a long one shrinks a little by itself, never below what can be read from the seat.
            val size = if (newest) (42f * scale * fit).coerceAtLeast(30f) else 25f * scale
            // Who wrote it, a little smaller than its own message: it grows and shrinks with it (A+ and A−).
            val nameSize = size * 0.8f
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = look.round(look.chip, 22, stroke = true)
                setPadding(look.px(20), look.px(12), look.px(20), look.px(14))
            }
            val top = row(Gravity.CENTER_VERTICAL)
            top.addView(text(m.sender.ifBlank { n.title.ifBlank { n.app } }, nameSize, look.soft, bold = true).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (m.time > 0) top.addView(text(clockOf(m.time), nameSize, look.soft, bold = true))
            card.addView(top)
            val audioHere = newest && n.audio != null && m.audio != null
            val voiceHere = newest && n.voice && m.voice
            if (audioHere) {
                card.addView(audioRow(n), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(8) })
            } else if (voiceHere) {
                card.addView(voiceRow(n), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(8) })
            } else {
                val words = if (newest) text(m.text, size, look.ink, bold = true).apply { setLineSpacing(0f, 1.12f) }
                    else text(m.text, size, look.ink)
                val media = m.media
                if (media != null) {
                    val side = if (newest) minOf(look.px(300), (room * 0.48f).toInt()) else look.px(170)
                    val withPicture = row(Gravity.TOP)
                    withPicture.addView(thumb(n.copy(video = m.video, length = m.length), media, side), LinearLayout.LayoutParams(side, side))
                    withPicture.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(20) })
                    card.addView(withPicture, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(6) })
                } else {
                    card.addView(words, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(4) })
                }
            }
            body.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) topMargin = look.px(12) })
            shownMsgs += card to m
        }
        // Earlier messages above: the window opens at the bottom, on the newest; a small sign says there are more.
        // Two fingers on the words make the letters bigger or smaller, as A+ and A− do: they grow under the fingers
        // and the new size is kept when the fingers lift.
        val scroll = object : ScrollView(context) {
            private var pinching = false
            private var k = 1f
            private val sizes = ArrayList<Pair<TextView, Float>>()
            private fun collect(v: View) {
                if (v is TextView) sizes += v to v.textSize
                if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
            private val pinch = android.view.ScaleGestureDetector(context, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: android.view.ScaleGestureDetector): Boolean {
                    pinching = true
                    k = 1f
                    sizes.clear()
                    collect(body)
                    // Whatever the first finger had started (a scroll, a touch on a picture) is called off.
                    val cancel = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    superDispatch(cancel)
                    cancel.recycle()
                    return true
                }
                override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                    k = (k * d.scaleFactor).coerceIn(0.8f / scale, 1.6f / scale)
                    sizes.forEach { (t, px) -> t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px * k) }
                    return true
                }
                override fun onScaleEnd(d: android.view.ScaleGestureDetector) {
                    val next = scale * k
                    if (abs(next - scale) >= 0.05f) {
                        Settings.setTextScale(context, next)
                        main.post { showRead(key, fade = true) }
                    } else sizes.forEach { (t, px) -> t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px) }
                }
            })
            fun superDispatch(e: MotionEvent) = super.dispatchTouchEvent(e)
            override fun dispatchTouchEvent(e: MotionEvent): Boolean {
                pinch.onTouchEvent(e)
                val swallow = pinching
                if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) pinching = false
                return if (swallow) true else super.dispatchTouchEvent(e)
            }
        }.apply { addView(body); isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = true }
        chatScroll = scroll
        val earlier = (msgs.size - 1).coerceAtLeast(0)
        val more = row(Gravity.CENTER).apply {
            background = look.round(look.solidBack, 22, stroke = true)
            setPadding(look.px(16), 0, look.px(18), 0)
            addView(icon(R.drawable.ic_up, look.soft, 22, null), LinearLayout.LayoutParams(look.px(22), look.px(22)))
            addView(text(if (earlier == 1) "1 mensaje antes" else "$earlier mensajes antes", 16f, look.soft, bold = true),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(8) })
            visibility = View.GONE
            setOnClickListener { scroll.smoothScrollTo(0, 0) }
        }
        val textBox = FrameLayout(context).apply {
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(more, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(44), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = look.px(6) })
        }
        right.addView(textBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        scroll.post {
            scroll.scrollTo(0, body.height)
            if (earlier > 0 && scroll.canScrollVertically(-1)) {
                more.visibility = View.VISIBLE
                more.alpha = 0f
                more.animate().alpha(1f).setDuration(250).start()
            }
            scroll.setOnScrollChangeListener { v, _, _, _, _ ->
                val top = !v.canScrollVertically(-1)
                more.animate().alpha(if (top || earlier == 0) 0f else 1f).setDuration(150).start()
            }
        }

        // Several conversations: a low bar at the bottom, and a sideways swipe on the words does the same. The bar is
        // drawn again when a message of another conversation arrives, without leaving this one.
        fun go(by: Int) {
            val all = Inbox.all
            if (all.none { it.key != key }) return
            val at = all.indexOfFirst { it.key == key }
            val next = all[((at + by) % all.size + all.size) % all.size].key
            textBox.animate().translationX(-by * look.px(80).toFloat()).alpha(0f).setDuration(140)
                .withEndAction { showRead(next, fade = true) }.start()
        }
        val nav = FrameLayout(context)
        right.addView(nav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        fillNav(nav, key, ::go)
        refreshNav = { fillNav(nav, key, ::go) }

        val far = look.px(110)
        var sx = 0f
        var sy = 0f
        scroll.setOnTouchListener { _, e ->
            if (Inbox.all.none { it.key != key }) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx
                    if (abs(dx) > abs(e.rawY - sy) * 1.5f) textBox.translationX = dx * 0.5f
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = e.rawX - sx
                    val swiped = e.actionMasked == MotionEvent.ACTION_UP && abs(dx) > far && abs(dx) > abs(e.rawY - sy) * 1.5f
                    // To the left shows the next one, to the right the one before, like turning pages.
                    if (swiped) go(if (dx < 0) 1 else -1) else textBox.animate().translationX(0f).setDuration(150).start()
                }
            }
            false
        }
        body.alpha = 0f
        body.translationY = look.px(16).toFloat()
        body.animate().alpha(1f).translationY(0f).setStartDelay(if (fade) 0 else 300).setDuration(380).start()
    }

    /** Draws the bottom bar of the open window again (null when the window shows something else). */
    private var refreshNav: (() -> Unit)? = null
    /** A message of another conversation just came: ☰ shows who for a few seconds, and a touch opens it. */
    private var flash: String? = null
    private val unflash = Runnable {
        val who = flashName
        if (who == null || !who.isAttachedToWindow) { flash = null; refreshNav?.invoke(); return@Runnable }
        // The name closes back into ☰ before the button turns gray again.
        val lp = who.layoutParams
        val from = who.width
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 300
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener {
                val k = it.animatedValue as Float
                lp.width = (from * k).toInt()
                who.alpha = k
                who.requestLayout()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { flash = null; refreshNav?.invoke() }
            })
            start()
        }
    }
    /** The name shown now on ☰, and which conversation already had its opening animation. */
    private var flashName: View? = null
    private var flashGrown: String? = null
    /** The window's buttons already came in (they don't come in again when the window is redrawn). */
    private var headerShown = false
    /** How many conversations the bar showed, to animate a new dot or the bar appearing. */
    private var navCount = 0

    /** Another conversation got a message while this window is open: the bar shows it, this one stays. */
    private fun arrivedElsewhere(n: Notice) {
        if (refreshNav == null) return
        if (!Settings.muted(n) && n.key != openKey) {
            flash = n.key
            main.removeCallbacks(unflash)
            main.postDelayed(unflash, FLASH_MS)
        }
        refreshNav?.invoke()
    }

    /** ☰, the arrows and a dot per conversation; with only this one, nothing. */
    private fun fillNav(nav: FrameLayout, key: String, go: (Int) -> Unit) {
        nav.removeAllViews()
        val all = Inbox.all
        val before = navCount
        navCount = all.size
        if (all.none { it.key != key }) { navCount = 0; return }
        val at = all.indexOfFirst { it.key == key }
        val bar = row(Gravity.CENTER_VERTICAL)
        fun flat(res: Int, description: String, by: Int) = FrameLayout(context).apply {
            background = look.round(look.chip, 26, stroke = true)
            contentDescription = description
            setOnClickListener { pressed(this); go(by) }
            addView(icon(res, look.ink, 30, null).apply { minimumWidth = 0; minimumHeight = 0 },
                FrameLayout.LayoutParams(look.px(30), look.px(30), Gravity.CENTER))
        }
        // Every conversation, as a menu, left of the arrows. Just after a new message it also says who, for a few
        // seconds; touching it then opens that conversation.
        val news = flash?.let { k -> all.firstOrNull { it.key == k && it.key != key } }
        val menu = row(Gravity.CENTER).apply {
            background = if (news != null) look.round(Look.ORANGE, 26) else look.round(look.chip, 26, stroke = true)
            setPadding(look.px(26), 0, look.px(if (news != null) 22 else 26), 0)
            contentDescription = if (news != null) "Abrir ${news.title}" else "Todas las conversaciones"
            setOnClickListener {
                pressed(this)
                if (news != null) { flash = null; main.removeCallbacks(unflash); showRead(news.key, fade = true) } else showAll()
            }
            addView(icon(R.drawable.ic_list, if (news != null) Look.ON_ORANGE else look.ink, 30, null), LinearLayout.LayoutParams(look.px(30), look.px(30)))
        }
        if (news != null) {
            val who = text(news.title.ifBlank { news.app }, 21f, Look.ON_ORANGE, bold = true).apply {
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = look.px(260)
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(10) }
            menu.addView(who, lp)
            flashName = who
            if (flashGrown != news.key) {
                // The name opens to the right, out of ☰, and the button turns orange.
                flashGrown = news.key
                who.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
                val full = who.measuredWidth.coerceAtMost(look.px(260))
                lp.width = 0
                who.alpha = 0f
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 380
                    interpolator = DecelerateInterpolator(1.6f)
                    addUpdateListener {
                        val k = it.animatedValue as Float
                        lp.width = (full * k).toInt()
                        who.alpha = k
                        who.requestLayout()
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(a: android.animation.Animator) { lp.width = ViewGroup.LayoutParams.WRAP_CONTENT; who.requestLayout() }
                    })
                    start()
                }
                menu.scaleX = 0.9f; menu.scaleY = 0.9f
                menu.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator(2f)).setDuration(320).start()
            }
        } else {
            flashName = null
            flashGrown = null
        }
        bar.addView(menu, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(52)).apply { marginEnd = look.px(12) })
        bar.addView(flat(R.drawable.ic_prev, "Anterior", -1), LinearLayout.LayoutParams(look.px(if (news != null) 120 else 170), look.px(52)))
        val dots = row(Gravity.CENTER)
        all.take(8).forEachIndexed { i, it ->
            val color = when { i == at -> Look.ORANGE; it.key == news?.key -> Look.ORANGE; else -> look.off }
            val d = View(context).apply { background = look.round(color, 5); alpha = if (i != at && it.key == news?.key) 0.6f else 1f }
            dots.addView(d, LinearLayout.LayoutParams(look.px(if (i == at) 26 else 10), look.px(10)).apply { marginStart = look.px(4); marginEnd = look.px(4) })
            // The new conversation's dot pops in.
            if (before in 1 until all.size && it.key == news?.key) {
                d.scaleX = 0f; d.scaleY = 0f
                d.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator(3f)).setDuration(360).start()
            }
        }
        bar.addView(dots, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(flat(R.drawable.ic_next, "Siguiente", 1), LinearLayout.LayoutParams(look.px(if (news != null) 120 else 170), look.px(52)))
        nav.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(12) })
        // A second conversation came while reading the only one: the bar rises from below.
        if (before == 0 && refreshNav != null && nav.isAttachedToWindow) {
            bar.alpha = 0f
            bar.translationY = look.px(30).toFloat()
            bar.animate().alpha(1f).translationY(0f).setDuration(320).setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
    }

    // ---------------------------------------------------------------- the whole conversation, read aloud

    /** The messages shown in the window, each with its card, oldest first. */
    private val shownMsgs = ArrayList<Pair<View, Msg>>()
    private var chatScroll: ScrollView? = null
    /** What the window showed, kept if the phone takes the notification away. */
    private var keptMsgs: List<Msg> = emptyList()

    private fun messagesOf(key: String): List<Msg> {
        val now = Inbox.messages(key)
        if (now.isNotEmpty()) return now
        if (kept?.key == key && keptMsgs.isNotEmpty()) return keptMsgs
        val n = find(key) ?: return emptyList()
        val l = n.lines.lastOrNull()
        return listOf(Msg(l?.sender.orEmpty(), l?.text ?: n.text, n.newest, n.media, n.video, n.length, n.audio, n.voice))
    }

    /** The points A+ added to the earlier messages (25 at normal size): the names grow by the same, not by a share. */
    private fun nameGrowth(): Float = 25f * (Settings.textScale(context) - 1f)

    private fun clockOf(time: Long): String =
        java.text.SimpleDateFormat("h:mm a", java.util.Locale("es", "CR")).format(java.util.Date(time))

    /** The messages still to read, after the one being read now; empty when not reading. */
    private val chain = ArrayDeque<Pair<View, Msg>>()
    private var chainNow: View? = null

    /** From the first message seen at the top of the window to the newest, one after the other. */
    private fun readFromHere() {
        val n = openKey?.let { find(it) } ?: return
        val scroll = chatScroll ?: return
        stopChain()
        val y = scroll.scrollY
        val first = shownMsgs.indexOfFirst { (v, _) -> v.bottom > y + look.px(8) }.coerceAtLeast(0)
        shownMsgs.drop(first).forEach { chain.addLast(it) }
        readNext(n, first = true)
    }

    /** Says the next one in [chain]; false when there is nothing more (the line goes on with what waits). */
    private fun readNext(n: Notice? = openKey?.let { find(it) }, first: Boolean = false): Boolean {
        chainNow?.let { mark(it, false) }
        chainNow = null
        val (v, m) = chain.removeFirstOrNull() ?: return false
        if (n == null) { chain.clear(); return false }
        mark(v, true)
        chainNow = v
        chatScroll?.smoothScrollTo(0, (v.top - look.px(8)).coerceAtLeast(0))
        if (first) lastSender = null
        // An audio with its play button here: it is played instead of saying that it is one; the reading goes on
        // when it ends.
        if (m.audio != null) playButton(v)?.let { speaker.stop(); it.performClick(); return true }
        val what = if (m.voice || m.audio != null) "Un mensaje de voz." else m.text
        speaker.say(inWindow(n, m.sender, what), if (Settings.female(context, n)) CloudVoice.FEMALE else CloudVoice.MALE)
        return true
    }

    /** The audio's play button inside a message's view, if it has one that can play now. */
    private fun playButton(v: View): View? {
        if (v.contentDescription == "Oír el audio" && v.hasOnClickListeners()) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) playButton(v.getChildAt(i))?.let { return it }
        return null
    }

    /** Who said the last message read in the open window, so the same person in a row is not named again. */
    private var lastSender: String? = null

    /**
     * What is said for a message while its conversation is open: the window already says with whom, so in a chat
     * with one person no name at all; in a group, the name only when it is someone else than the one before.
     */
    private fun inWindow(n: Notice, sender: String, what: String): String {
        val who = sender.takeIf { it.isNotBlank() && it != n.title } ?: return what
        if (who == lastSender) return what
        lastSender = who
        return "$who: $what"
    }

    /** A message read whole: without names that aren't needed if its window is open, with them if not. */
    private fun readOne(n: Notice) {
        if (panel == null || openKey != n.key) { speaker.read(n); return }
        val l = n.lines.lastOrNull()
        val what = if (n.voice) "Un mensaje de voz." else l?.text ?: n.text
        speaker.say(inWindow(n, l?.sender.orEmpty(), what), if (Settings.female(context, n)) CloudVoice.FEMALE else CloudVoice.MALE)
    }

    private fun stopChain() {
        chain.clear()
        chainNow?.let { mark(it, false) }
        chainNow = null
    }

    /** The message being read: light blue around it. */
    private fun mark(v: View, on: Boolean) {
        v.background = if (on) look.round(android.graphics.Color.argb(40, 56, 198, 244), 22).apply { setStroke(look.px(2), Look.BLUE) }
            else look.round(look.chip, 22, stroke = true)
    }

    private fun appLine(n: Notice) = if (n.work) "${n.app} · Trabajo" else n.app

    /** "Ana: ..." in a group; just the text in a chat with one person. */
    private fun said(n: Notice, sender: String, text: String): String =
        if (sender.isNotBlank() && sender != n.title) "$sender: $text" else text

    /**
     * Who, and the small buttons. [full] (the message window) adds A− and A+, silencing this conversation and the
     * green Listo, all in the same line.
     */
    private fun header(n: Notice, full: Boolean = false): View {
        val h = row(Gravity.CENTER_VERTICAL)
        h.addView(avatar(n, 68), LinearLayout.LayoutParams(look.px(68), look.px(68)))
        val names = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        names.addView(text(n.title.ifBlank { n.app }, if (full) 28f + nameGrowth() else 28f, look.ink, bold = true).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false })
        val unread = Inbox.count(n.key)
        val sub = android.text.SpannableStringBuilder("${appLine(n)} · ${ago(n.time)}")
        if (full && unread > 1) {
            val from = sub.length
            sub.append(" · $unread sin leer")
            sub.setSpan(android.text.style.ForegroundColorSpan(Look.ORANGE), from, sub.length, 0)
            sub.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), from, sub.length, 0)
        }
        names.addView(text("", 16f, look.soft).apply { text = Emoji.of(sub); isSingleLine = true; ellipsize = TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(4) })
        h.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(16); marginEnd = look.px(10) })
        val side = look.px(if (full) 56 else 64)
        fun gap() = h.addView(View(context).apply { setBackgroundColor(look.edge) },
            LinearLayout.LayoutParams(look.px(1).coerceAtLeast(1), look.px(44)).apply { marginStart = look.px(8); marginEnd = look.px(8) })
        fun smallAt(v: View, first: Boolean = false) = h.addView(v, LinearLayout.LayoutParams(side, side).apply { if (!first) marginStart = look.px(8) })
        val all = Inbox.all
        val at = all.indexOfFirst { it.key == n.key }
        if (full) {
            // «En el teléfono», the letter, this conversation's settings and a big, clear X to close.
            h.addView(pill(R.drawable.ic_phone, "En el teléfono", look.chip, look.ink, stroke = true) { toPhone(n.key) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, side))
            smallAt(smallText("A−", "Letra más pequeña") { Settings.setTextScale(context, Settings.textScale(context) - 0.1f); showRead(n.key, fade = true) })
            smallAt(smallText("A+", "Letra más grande") { Settings.setTextScale(context, Settings.textScale(context) + 0.1f); showRead(n.key, fade = true) })
            smallAt(small(R.drawable.ic_settings, "Ajustes de esta conversación") { openMute(n, fromWindow = true) })
            val x = look.px(76)
            h.addView(FrameLayout(context).apply {
                background = look.round(android.graphics.Color.argb(70, 255, 255, 255), 38)
                contentDescription = "Cerrar"
                setOnClickListener { v -> pressed(v); main.postDelayed({ closePanel() }, 120) }
                addView(icon(R.drawable.ic_close_bold, android.graphics.Color.WHITE, 44, null), FrameLayout.LayoutParams(look.px(44), look.px(44), Gravity.CENTER))
            }, LinearLayout.LayoutParams(x, x).apply { marginStart = look.px(12) })
            // The buttons on the right come in one after the other, the X last.
            if (!headerShown) {
                headerShown = true
                val first = h.childCount - 5
                for (i in first until h.childCount) {
                    val b = h.getChildAt(i)
                    b.alpha = 0f
                    b.translationX = look.px(24).toFloat()
                    b.animate().alpha(1f).translationX(0f).setStartDelay((i - first) * 50L).setDuration(280).start()
                }
            }
            return h
        } else if (all.size > 1) {
            smallAt(small(R.drawable.ic_prev, "Anterior") { showRead(all[(at - 1 + all.size) % all.size].key, fade = true) })
            val dots = row(Gravity.CENTER).apply { setPadding(look.px(6), 0, look.px(6), 0) }
            all.take(6).forEachIndexed { i, _ ->
                val d = View(context).apply { background = look.round(if (i == at) Look.ORANGE else look.off, 5) }
                dots.addView(d, LinearLayout.LayoutParams(look.px(if (i == at) 24 else 9), look.px(9)).apply { marginStart = look.px(3); marginEnd = look.px(3) })
            }
            h.addView(dots, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(6) })
            smallAt(small(R.drawable.ic_next, "Siguiente") { showRead(all[(at + 1) % all.size].key, fade = true) })
        }
        smallAt(small(R.drawable.ic_close, "Cerrar") { closePanel() })
        return h
    }

    /** A rounded button with an icon and a word (Ignorar, Leído). */
    private fun pill(res: Int, words: String, fill: Int, ink: Int, stroke: Boolean = false, onClick: () -> Unit) = row(Gravity.CENTER).apply {
        background = look.round(fill, 28, stroke = stroke)
        setPadding(look.px(14), 0, look.px(20), 0)
        contentDescription = words
        addView(icon(res, ink, 28, null), LinearLayout.LayoutParams(look.px(28), look.px(28)))
        addView(text(words, 19f, ink, bold = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(8) })
        setOnClickListener {
            animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).withEndAction { animate().scaleX(1f).scaleY(1f).setDuration(140).start() }.start()
            onClick()
        }
    }

    /** The picture shown big over the whole window, if it is. */
    private var big: View? = null

    /** The thumbnail: the picture cut square, a play sign and the length on a video, and the corner arrows. */
    private fun thumb(n: Notice, media: android.graphics.Bitmap, side: Int): View {
        val f = FrameLayout(context).apply {
            background = look.round(look.chip, 22)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            contentDescription = if (n.video) "Ver el video en grande" else "Ver la foto en grande"
            setOnClickListener { showBig(n, media) }
        }
        f.addView(ImageView(context).apply { setImageBitmap(media); scaleType = ImageView.ScaleType.CENTER_CROP },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val shade = android.graphics.Color.argb(140, 0, 0, 0)
        if (n.video) {
            val play = (side * 0.27f).toInt()
            f.addView(icon(R.drawable.ic_play, android.graphics.Color.WHITE, 34, null).apply {
                background = look.oval(shade)
                val p = (play * 0.28f).toInt()
                setPadding(p, p, p, p)
            }, FrameLayout.LayoutParams(play, play, Gravity.CENTER))
            if (n.length.isNotEmpty()) {
                f.addView(text(n.length, 16f, android.graphics.Color.WHITE, bold = true).apply {
                    background = look.round(shade, 10)
                    setPadding(look.px(10), look.px(4), look.px(10), look.px(4))
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.BOTTOM).apply {
                    marginEnd = look.px(12); bottomMargin = look.px(12)
                })
            }
        }
        f.addView(icon(R.drawable.ic_expand, android.graphics.Color.WHITE, 22, null).apply {
            background = look.oval(shade)
            setPadding(look.px(9), look.px(9), look.px(9), look.px(9))
        }, FrameLayout.LayoutParams(look.px(40), look.px(40), Gravity.START or Gravity.TOP).apply {
            marginStart = look.px(12); topMargin = look.px(12)
        })
        f.scaleX = 0.4f; f.scaleY = 0.4f; f.alpha = 0f
        f.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(450).setInterpolator(OvershootInterpolator(1.2f)).start()
        return f
    }

    /** The picture as big as the window lets; touching anywhere (or the radio's back button) goes back. */
    /**
     * Two fingers make the picture bigger or smaller, around where they are; one finger moves a big picture; two quick
     * touches go to twice and a half, or back. A touch beside the picture closes it, only at its normal size (so a
     * finger lifted after zooming doesn't close it by mistake).
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun zoomable(cover: FrameLayout, pic: View) {
        var zoom = 1f
        fun room(z: Float) = ((pic.width * z - cover.width) / 2f).coerceAtLeast(0f) to ((pic.height * z - cover.height) / 2f).coerceAtLeast(0f)
        fun keepIn() {
            val (mx, my) = room(zoom)
            pic.translationX = pic.translationX.coerceIn(-mx, mx)
            pic.translationY = pic.translationY.coerceIn(-my, my)
        }
        val scaler = android.view.ScaleGestureDetector(context, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                pic.animate().cancel()
                val next = (zoom * d.scaleFactor).coerceIn(1f, 5f)
                val f = next / zoom
                // The spot under the fingers stays under them.
                val cx = cover.width / 2f + pic.translationX
                val cy = cover.height / 2f + pic.translationY
                pic.translationX += (cx - d.focusX) * (f - 1)
                pic.translationY += (cy - d.focusY) * (f - 1)
                zoom = next
                pic.scaleX = zoom; pic.scaleY = zoom
                keepIn()
                return true
            }
        })
        val gestures = android.view.GestureDetector(context, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (zoom < 1.02f) closeBig()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val to = if (zoom > 1.02f) 1f else 2.5f
                val f = to / zoom
                val cx = cover.width / 2f + pic.translationX
                val cy = cover.height / 2f + pic.translationY
                val (mx, my) = room(to)
                val tx = if (to == 1f) 0f else (pic.translationX + (cx - e.x) * (f - 1)).coerceIn(-mx, mx)
                val ty = if (to == 1f) 0f else (pic.translationY + (cy - e.y) * (f - 1)).coerceIn(-my, my)
                zoom = to
                pic.animate().scaleX(to).scaleY(to).translationX(tx).translationY(ty).setDuration(260).setInterpolator(DecelerateInterpolator(1.6f)).start()
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (zoom <= 1f || scaler.isInProgress) return false
                pic.translationX -= dx
                pic.translationY -= dy
                keepIn()
                return true
            }
        })
        cover.setOnTouchListener { _, e ->
            scaler.onTouchEvent(e)
            gestures.onTouchEvent(e)
            true
        }
    }

    private fun showBig(n: Notice, media: android.graphics.Bitmap) {
        val root = panel as? FrameLayout ?: return
        closeBig()
        speaker.stop()
        val cover = FrameLayout(context).apply {
            setBackgroundColor(android.graphics.Color.argb(210, 0, 0, 0))
            isClickable = true
            alpha = 0f
            animate().alpha(1f).setDuration(200).start()
        }
        val dm = context.resources.displayMetrics
        val room = minOf(dm.widthPixels, dm.heightPixels) - look.px(80)
        val k = minOf(room.toFloat() / media.width, room.toFloat() / media.height, 3f)
        val pic = ImageView(context).apply {
            setImageBitmap(media)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = look.round(android.graphics.Color.BLACK, 26)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            scaleX = 0.4f; scaleY = 0.4f
            animate().scaleX(1f).scaleY(1f).setDuration(450).setInterpolator(OvershootInterpolator(1.1f)).start()
        }
        cover.addView(pic, FrameLayout.LayoutParams((media.width * k).toInt(), (media.height * k).toInt(), Gravity.CENTER))
        zoomable(cover, pic)
        if (n.video) {
            // The radio only has the first frame: the video itself plays on the phone.
            cover.addView(row(Gravity.CENTER).apply {
                background = look.round(Look.ORANGE, 36)
                setPadding(look.px(24), 0, look.px(26), 0)
                contentDescription = "Ver el video en el teléfono"
                addView(icon(R.drawable.ic_play_phone, Look.ON_ORANGE, 32, null), LinearLayout.LayoutParams(look.px(32), look.px(32)))
                addView(text("Teléfono", 20f, Look.ON_ORANGE, bold = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(10) })
                setOnClickListener {
                    send(Protocol.message(Protocol.OPEN) { put("key", n.key) })
                    CarAudio.open(context)
                    done(n.key, closeAfter = true)
                }
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(72), Gravity.START or Gravity.BOTTOM).apply {
                marginStart = look.px(30); bottomMargin = look.px(30)
            })
        }
        cover.addView(icon(R.drawable.ic_close, android.graphics.Color.WHITE, 28, "Volver").apply {
            background = look.oval(android.graphics.Color.argb(40, 255, 255, 255))
            setPadding(look.px(18), look.px(18), look.px(18), look.px(18))
            setOnClickListener { closeBig() }
        }, FrameLayout.LayoutParams(look.px(64), look.px(64), Gravity.END or Gravity.TOP).apply {
            marginEnd = look.px(30); topMargin = look.px(30)
        })
        root.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        big = cover
    }

    private fun closeBig() {
        val v = big ?: return
        big = null
        v.animate().alpha(0f).setDuration(180).withEndAction { (v.parent as? ViewGroup)?.removeView(v) }.start()
    }

    private var player: android.media.MediaPlayer? = null
    /** Moves the audio row's line and time while it plays; only the current one keeps going. */
    private var progress: Runnable? = null

    /** The audio of the last message that brought one, already loaded so it starts at the touch. */
    private var ready: Pair<String, android.media.MediaPlayer>? = null

    // ---------------------------------------------------------------- what sounds, one after the other

    /** One thing to say or play: the whole message ([whole], its audio if it brought one) or just who sent it. */
    private class Turn(val key: String, val whole: Boolean, /** Something of LetMeKnow's own to say, of no message. */ val words: String? = null)

    /** What waits to sound, in order; nothing starts while something else sounds. */
    private val queue = ArrayDeque<Turn>()
    /** Messages to read whole once the window closes (they arrived while it was open), or when opened on them. */
    private val later = LinkedHashSet<String>()
    /** The audio that should start by itself as soon as it finishes loading. */
    private var waitingAudio: String? = null

    /**
     * A new message: with "leer solo" it is read (or its audio played); with the window open on another one it is
     * only announced and read when the window closes; with "anunciar" just who sent it.
     */
    private fun arrive(n: Notice) {
        // It waits until that person stops sending for a moment; then it is said once, with how many came.
        settling.remove(n.key)?.let { main.removeCallbacks(it) }
        val r = Runnable { settling.remove(n.key); settled(n.key) }
        settling[n.key] = r
        main.postDelayed(r, SETTLE_MS)
    }

    /** Conversations still receiving a burst of messages, and what says them once it ends. */
    private val settling = HashMap<String, Runnable>()

    private fun settled(key: String) {
        val n = Inbox.get(key) ?: return
        if (Settings.muted(n)) return
        val whole = Settings.autoRead(n)
        queue.removeAll { it.key == key }
        when {
            whole && panel != null && openKey != n.key -> { later.add(n.key); queue.add(Turn(n.key, whole = false)) }
            whole -> queue.add(Turn(n.key, whole = true))
            Settings.announce(context) -> queue.add(Turn(n.key, whole = false))
            else -> return
        }
        next()
    }

    init {
        speaker.echo = { bytes -> echo(bytes, "audio/mpeg") }
        speaker.hush = { hush() }
        // The FM plays again only when nothing of ours sounds or waits to.
        FmWidget.sounding = { busy() || speaker.chiming || queue.isNotEmpty() || settling.isNotEmpty() }
    }

    /**
     * The phone plays it too: with the car's Bluetooth app open the radio's own sound is muted, and then the phone's,
     * through the car, is the one heard.
     */
    private fun echo(bytes: ByteArray, type: String) =
        send(Protocol.message(Protocol.PLAY) { put("audio", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)).put("type", type) })

    private fun hush() = send(Protocol.message(Protocol.HUSH))

    private fun busy(): Boolean =
        speaker.speaking || waitingAudio != null ||
            runCatching { player?.isPlaying == true || ready?.second?.isPlaying == true }.getOrDefault(false)

    /** Starts the next thing in line, if nothing is sounding. */
    private fun next() {
        // About to call someone: nothing talks meanwhile.
        if (busy() || calling != null) return
        while (true) {
            val t = queue.removeFirstOrNull() ?: return
            if (t.words != null) { speaker.say(t.words, if (Settings.femaleVoice(context)) CloudVoice.FEMALE else CloudVoice.MALE); return }
            val n = Inbox.get(t.key) ?: continue
            if (t.whole && panel != null && openKey != t.key) { later.add(t.key); continue }
            if (!t.whole) { speaker.announce(n, if (Settings.announceCount(context)) Inbox.count(n.key) else 0); return }
            if (n.audio != null) playAlone(n) else readOne(n)
            return
        }
    }

    /** Its audio, with nothing open: from the loaded player, or as soon as it loads. */
    private fun playAlone(n: Notice) {
        val r = ready
        if (r == null || r.first != audioId(n)) { waitingAudio = audioId(n); preload(n); return }
        speaker.stop()
        FmWidget.hold(context)
        r.second.setOnCompletionListener { it.seekTo(0); main.post { next() } }
        n.audio?.let { echo(it, n.audioType) }
        FmWidget.whenReady { runCatching { r.second.start() }.onFailure { main.post { next() } } }
    }

    /** The window closed: what waited is read now, in the order it came. */
    private fun releaseLater() {
        later.forEach { queue.add(Turn(it, whole = true)) }
        later.clear()
        main.postDelayed({ next() }, 400)
    }

    /** Which audio: the conversation and the audio's size (a new voice message in the same chat is another one). */
    private fun audioId(n: Notice) = n.key + "#" + (n.audio?.size ?: 0)

    /**
     * Loads [n]'s audio in the background as soon as it arrives; with [play], it starts by itself once loaded (after
     * the arrival sound), through the car's speakers.
     */
    private val loading = HashSet<String>()

    private fun preload(n: Notice) {
        val id = audioId(n)
        if (n.audio == null || ready?.first == id || !loading.add(id)) return
        Thread {
            val mp = prepareAudio(n) ?: run {
                // The radio can't play it: the words are read instead.
                main.post { loading.remove(id); if (waitingAudio == id) { waitingAudio = null; readOne(n) } }
                return@Thread
            }
            main.post {
                loading.remove(id)
                ready?.second?.let { old ->
                    // One that is still playing by itself finishes first; it is let go when it ends.
                    if (runCatching { old.isPlaying }.getOrDefault(false)) old.setOnCompletionListener { it.release() }
                    else runCatching { old.release() }
                }
                ready = audioId(n) to mp
                if (waitingAudio == audioId(n)) { waitingAudio = null; playAlone(n) }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun takeReady(n: Notice): android.media.MediaPlayer? {
        val (key, mp) = ready ?: return null
        if (key != audioId(n)) return null
        ready = null
        return mp
    }

    /** A player for the audio, from a file it can read; null if the radio can't play that kind of audio. */
    private fun prepareAudio(n: Notice): android.media.MediaPlayer? {
        val bytes = n.audio ?: return null
        val ext = n.audioType.substringAfter('/').substringBefore(';').ifBlank { "audio" }
        val file = java.io.File(context.cacheDir, "audio-${n.key.hashCode().toUInt()}.$ext")
        val mp = android.media.MediaPlayer()
        return try {
            file.writeBytes(bytes)
            mp.setAudioAttributes(android.media.AudioAttributes.Builder()
                // The same way as the reading voice, which the radio lets through at once.
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.setDataSource(file.path)
            mp.prepare()
            mp
        } catch (e: Exception) {
            mp.release()
            null
        }
    }

    private var playerKey: String? = null
    /** The message whose audio row starts playing as soon as it is shown. */
    private var startRow: String? = null

    /** Stops the audio; the player stays loaded for that message, so opening it again starts at once too. */
    private fun stopAudio() {
        progress?.let { main.removeCallbacks(it) }
        progress = null
        val mp = player ?: return
        player = null
        if (runCatching { mp.isPlaying }.getOrDefault(false)) hush()
        val key = playerKey
        try {
            if (mp.isPlaying) mp.pause()
            mp.seekTo(0)
            mp.setOnCompletionListener(null)
            if (key != null && find(key.substringBeforeLast('#')) != null) {
                ready?.second?.let { runCatching { it.release() } }
                ready = key to mp
                return
            }
        } catch (_: Exception) {
        }
        runCatching { mp.release() }
    }

    /**
     * Audio that came inside the notification: it plays here, through the car's speakers. The button plays and
     * pauses; the bars move and the line fills while it plays, and the time says how much is left.
     */
    private fun audioRow(n: Notice): View {
        val r = row(Gravity.CENTER_VERTICAL).apply {
            background = look.round(android.graphics.Color.argb(26, 56, 198, 244), 28)
            setPadding(look.px(26), look.px(24), look.px(26), look.px(24))
        }
        val button = icon(R.drawable.ic_play, Look.ON_BLUE, 40, "Oír el audio").apply {
            background = look.oval(Look.BLUE)
            setPadding(look.px(28), look.px(28), look.px(28), look.px(28))
        }
        r.addView(button, LinearLayout.LayoutParams(look.px(96), look.px(96)))
        val mid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val wave = Wave(context, Look.BLUE)
        wave.alpha = 0.45f
        mid.addView(wave, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(54)))
        val track = FrameLayout(context).apply { background = look.round(look.off, 4) }
        val line = View(context).apply { background = look.round(Look.BLUE, 4); pivotX = 0f; scaleX = 0f }
        track.addView(line, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        mid.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(8)).apply { topMargin = look.px(12) })
        r.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(22); marginEnd = look.px(22) })
        val time = text("", 26f, look.ink, bold = true)
        r.addView(time)

        fun clock(ms: Long) = (ms / 1000).let { "%d:%02d".format(it / 60, it % 60) }
        // Usually ready already (prepared when the message arrived); if not, prepared now.
        val mp = takeReady(n) ?: prepareAudio(n) ?: return voiceRow(n)
        playerKey = audioId(n)
        player = mp
        val total = mp.duration.toLong().coerceAtLeast(1)
        // Always from where the player really is, never from an animation: Android's animation speed setting can
        // make animations run faster than real seconds, and then the line and the time end before the audio.
        fun show(at: Long) {
            val done = at.coerceIn(0, total)
            line.scaleX = done.toFloat() / total
            val left = clock(total - done + 999)
            if (time.text.toString() != left) time.text = left
        }
        show(0)
        val follow = object : Runnable {
            override fun run() {
                if (progress !== this || player !== mp) return
                val on = runCatching { show(mp.currentPosition.toLong()); mp.isPlaying }.getOrDefault(false)
                if (on) main.postDelayed(this, 50)
            }
        }
        progress = follow
        fun startFollowing() { main.removeCallbacks(follow); follow.run() }
        fun playing(on: Boolean) {
            button.setImageResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
            button.contentDescription = if (on) "Pausa" else "Oír el audio"
            wave.animate().alpha(if (on) 1f else 0.45f).setDuration(200).start()
        }
        mp.setOnCompletionListener {
            playing(false)
            main.removeCallbacks(follow)
            show(0)
            it.seekTo(0)
            // Played while reading aloud: the reading goes on with the next message.
            if (!readNext()) next()
        }
        if (startRow == n.key) { startRow = null; button.post { if (!mp.isPlaying) button.performClick() } }
        // Already playing by itself ("leer solo"): the line and the button pick it up where it is.
        if (mp.isPlaying) {
            startFollowing()
            playing(true)
        }
        button.setOnClickListener {
            if (player !== mp) return@setOnClickListener
            if (mp.isPlaying) {
                mp.pause(); main.removeCallbacks(follow); playing(false)
                hush()
            } else {
                speaker.stop()
                FmWidget.hold(context)
                // The phone has no "go on from here": it starts over only from the beginning.
                if (mp.currentPosition < 500) n.audio?.let { echo(it, n.audioType) }
                playing(true)
                FmWidget.whenReady {
                    if (player !== mp) return@whenReady
                    runCatching { mp.start() }
                    startFollowing()
                }
            }
        }
        return r
    }

    /** A voice message: the radio can't play it; "Oír" opens it on the phone, which plays through the car. */
    private fun voiceRow(n: Notice): View {
        val r = row(Gravity.CENTER_VERTICAL).apply {
            background = look.round(look.chip, 28, stroke = true)
            setPadding(look.px(26), look.px(22), look.px(26), look.px(22))
        }
        r.addView(icon(R.drawable.ic_mic, Look.BLUE, 42, null).apply {
            background = look.oval(android.graphics.Color.argb(40, 56, 198, 244))
            setPadding(look.px(20), look.px(20), look.px(20), look.px(20))
        }, LinearLayout.LayoutParams(look.px(84), look.px(84)))
        r.addView(Wave(context, if (look.dark) 0xFF7FD8F7.toInt() else 0xFF1689B3.toInt()),
            LinearLayout.LayoutParams(0, look.px(70), 1f).apply { marginStart = look.px(22); marginEnd = look.px(22) })
        val play = row(Gravity.CENTER).apply {
            background = look.round(Look.ORANGE, 42)
            setPadding(look.px(26), 0, look.px(26), 0)
            contentDescription = "Oír en el teléfono"
            addView(icon(R.drawable.ic_play_phone, Look.ON_ORANGE, 34, null), LinearLayout.LayoutParams(look.px(34), look.px(34)))
            addView(text("Oír", 22f, Look.ON_ORANGE, bold = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(10) })
            setOnClickListener {
                send(Protocol.message(Protocol.OPEN) { put("key", n.key) })
                CarAudio.open(context)
                done(n.key, closeAfter = true)
            }
        }
        r.addView(play, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(84)))
        ObjectAnimator.ofFloat(play, View.TRANSLATION_X, 0f, look.px(6).toFloat(), 0f).apply {
            duration = 1400; repeatCount = ValueAnimator.INFINITE; start()
        }
        return r
    }

    /** Dictating the answer: a big microphone with rings, the words as they are said, and send. */
    private fun showReply(key: String) {
        val c = card ?: return
        val n = find(key) ?: return
        mode = Mode.REPLY
        speaker.stop()
        stopAudio()
        fill(c, whole = false)
        val h = row(Gravity.CENTER_VERTICAL)
        h.addView(avatar(n, 56), LinearLayout.LayoutParams(look.px(56), look.px(56)))
        h.addView(text("→ ${n.title.ifBlank { n.app }}", 28f, look.ink, bold = true).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(16) })
        c.addView(h)

        val ripples = Ripples(context, Look.BLUE)
        val micSize = look.px(140)
        val mic = icon(R.drawable.ic_mic, Look.ON_BLUE, 72, "Escuchando").apply {
            background = look.oval(Look.BLUE)
            setPadding(look.px(38), look.px(38), look.px(38), look.px(38))
            elevation = look.px(12).toFloat()
        }
        val micBox = FrameLayout(context).apply {
            addView(ripples, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(mic, FrameLayout.LayoutParams(micSize, micSize, Gravity.CENTER))
        }
        // The microphone takes what is left, so the buttons below always fit on the radio's screen.
        c.addView(micBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // Three lines tall; a longer answer scrolls by itself so the last words said are always the ones seen.
        val words = text("", 36f, look.ink, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val wordsBox = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(words, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        c.addView(wordsBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, words.lineHeight * 3 + words.paddingTop + words.paddingBottom).apply { bottomMargin = look.px(12) })
        fun showWords(s: String) {
            words.text = s
            wordsBox.post { wordsBox.scrollTo(0, (words.height - wordsBox.height).coerceAtLeast(0)) }
        }

        var said = ""
        val d = Dictation(context,
            onWords = { w, final -> said = w; showWords(if (final) w else "$w…") },
            onLevel = { level -> mic.scaleX = 1f + level * 0.12f; mic.scaleY = mic.scaleX },
            onFail = { if (said.isBlank()) showWords("No le oí. Toque «Volver a dictar»."); ripples.stop() })
        dictation = d

        val actions = row(Gravity.CENTER)
        actions.addView(action(R.drawable.ic_close, "Cancelar", look.chip, Look.RED, size = look.px(104)) { showRead(key, fade = true) }, spaced())
        actions.addView(action(R.drawable.ic_redo, "Volver a dictar", look.chip, look.ink, size = look.px(104)) {
            said = ""; showWords(""); ripples.start(); d.start()
        }, spaced())
        actions.addView(action(R.drawable.ic_send, "Enviar", Look.GREEN, Look.ON_GREEN, size = look.px(104)) {
            if (said.isNotBlank()) {
                send(Protocol.message(Protocol.REPLY) { put("key", key).put("text", said) })
                done(key, closeAfter = false)
            }
        }, spaced())
        c.addView(actions)

        if (!d.available) {
            showWords("Este radio no tiene dictado por voz. Use una respuesta rápida.")
            return
        }
        speaker.onSpeaking = {}
        speaker.onSound = {}
        ripples.start()
        d.start()
    }

    /** Answers of one touch: the ten emojis used most (and «+» for all of them), and four phrases. */
    private fun showQuick(key: String) {
        val c = card ?: return
        val n = find(key) ?: return
        mode = Mode.QUICK
        speaker.stop()
        stopChain()
        fill(c, whole = false)
        c.gravity = Gravity.TOP
        c.addView(header(n))
        fun label(words: String, top: Int) = c.addView(text(words, 17f, look.soft, bold = true).apply { letterSpacing = 0.08f },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(top); bottomMargin = look.px(12) })
        label("LOS QUE MÁS USA", 20)
        val faces = row(Gravity.CENTER_VERTICAL)
        favorites().forEachIndexed { i, e ->
            val b = emojiButton(e, 84, first = i == 0) { sendEmoji(key, e) }
            faces.addView(b, LinearLayout.LayoutParams(0, look.px(84), 1f).apply { if (i > 0) marginStart = look.px(10) })
            b.alpha = 0f
            b.scaleX = 0.5f; b.scaleY = 0.5f
            b.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(i * 35L).setDuration(300).setInterpolator(OvershootInterpolator(1.6f)).start()
        }
        val plus = icon(R.drawable.ic_add, Look.ON_ORANGE, 40, "Todos los emojis").apply {
            background = look.round(Look.ORANGE, 22)
            setPadding(look.px(22), look.px(22), look.px(22), look.px(22))
            setOnClickListener { showEmojis(key, 0) }
        }
        faces.addView(plus, LinearLayout.LayoutParams(0, look.px(84), 1f).apply { marginStart = look.px(10) })
        c.addView(faces, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        label("FRASES", 22)
        val quick = listOf(
            Triple(R.drawable.ic_car, "Voy manejando", Look.ORANGE),
            Triple(R.drawable.ic_thumb, "Ok, perfecto", Look.GREEN),
            Triple(R.drawable.ic_call, "Te llamo luego", Look.BLUE),
            Triple(R.drawable.ic_clock, "Llego en 10 min", Look.PURPLE),
        )
        quick.chunked(2).forEachIndexed { r, pair ->
            val line = row(Gravity.CENTER_VERTICAL)
            pair.forEachIndexed { i, (ic, words, tint) ->
                val chip = row(Gravity.CENTER_VERTICAL).apply {
                    background = look.round(look.chip, 28, stroke = true)
                    setPadding(look.px(22), 0, look.px(22), 0)
                    contentDescription = words
                    val box = icon(ic, tint, 30, null).apply {
                        background = look.round(android.graphics.Color.argb(40, android.graphics.Color.red(tint), android.graphics.Color.green(tint), android.graphics.Color.blue(tint)), 18)
                        setPadding(look.px(11), look.px(11), look.px(11), look.px(11))
                    }
                    addView(box, LinearLayout.LayoutParams(look.px(52), look.px(52)))
                    addView(text(words, 26f, look.ink, bold = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(16) })
                    setOnClickListener {
                        send(Protocol.message(Protocol.REPLY) { put("key", key).put("text", words) })
                        done(key, closeAfter = false)
                    }
                }
                line.addView(chip, LinearLayout.LayoutParams(0, look.px(84), 1f).apply { if (i == 0) marginEnd = look.px(14) })
                chip.alpha = 0f
                chip.translationY = look.px(24).toFloat()
                chip.animate().alpha(1f).translationY(0f).setStartDelay(300 + (r * 2 + i) * 70L).setDuration(350).start()
            }
            c.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = look.px(14) })
        }
        c.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        val back = row(Gravity.CENTER)
        back.addView(action(R.drawable.ic_prev, "Volver", look.chip, look.ink, size = look.px(84)) { showRead(key, fade = true) })
        c.addView(back)
    }

    /** The ten shown first: the ones sent most, then the usual ones. */
    private fun favorites(): List<String> {
        val uses = Settings.emojiUses(context)
        val usual = listOf("👍", "❤️", "😊", "🙏", "😂", "😢", "💔", "👏", "🔥", "✅")
        return (uses.entries.sortedByDescending { it.value }.map { it.key } + usual).distinct().take(10)
    }

    private fun emojiButton(e: String, sizeDp: Int, first: Boolean = false, onClick: () -> Unit) = text(e, sizeDp * 0.42f, look.ink).apply {
        gravity = Gravity.CENTER
        includeFontPadding = false
        background = if (first) look.round(android.graphics.Color.argb(46, 255, 138, 76), 22).apply { setStroke(look.px(2), Look.ORANGE) }
            else look.round(look.chip, 22, stroke = true)
        contentDescription = "Mandar $e"
        setOnClickListener {
            animate().scaleX(1.25f).scaleY(1.25f).setDuration(110).withEndAction { animate().scaleX(1f).scaleY(1f).setDuration(140).start() }.start()
            onClick()
        }
    }

    /** An emoji goes as the answer, like a phrase; it counts for the ten used most. */
    private fun sendEmoji(key: String, e: String) {
        Settings.usedEmoji(context, e)
        send(Protocol.message(Protocol.REPLY) { put("key", key).put("text", e) })
        main.postDelayed({ if (openKey == key || mode == Mode.QUICK || mode == Mode.EMOJI) done(key, closeAfter = false) }, 180)
    }

    private val emojiGroups = listOf(
        "😊" to "Caritas" to listOf("😀", "😃", "😄", "😁", "😆", "🥹", "😅", "🤣", "😂", "🙂", "😉", "😊", "😇", "🥰", "😍", "🤩",
            "😘", "😋", "😜", "🤗", "🤔", "🤐", "😐", "😴", "😷", "🤒", "😎", "🥳", "😔", "😟", "😢", "😭", "😤", "😡", "😱", "🙄"),
        "👍" to "Manos" to listOf("👍", "👎", "👌", "✌️", "🤞", "🤝", "🙌", "👏", "🙏", "💪", "👋", "🤙", "👊", "✋", "☝️", "👉"),
        "❤️" to "Corazones" to listOf("❤️", "🧡", "💛", "💚", "💙", "💜", "🤍", "🖤", "💔", "❣️", "💕", "💖", "💗", "💘", "💝", "💯"),
        "🎉" to "Cosas" to listOf("🔥", "✨", "🎉", "🎂", "🎁", "✅", "❌", "⏰", "🚗", "⛪", "📖", "🎵", "☕", "🍕", "⚽", "🌹", "☀️", "🌧️", "📞", "🏠"),
    )

    /** «+»: every emoji, by groups; a touch sends it. */
    private fun showEmojis(key: String, group: Int) {
        val c = card ?: return
        val n = find(key) ?: return
        mode = Mode.EMOJI
        fill(c, whole = false)
        c.gravity = Gravity.TOP
        val h = row(Gravity.CENTER_VERTICAL)
        h.addView(small(R.drawable.ic_prev, "Volver") { showQuick(key) })
        h.addView(text("Todos los emojis", 28f, look.ink, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(16) })
        h.addView(avatar(n, 52), LinearLayout.LayoutParams(look.px(52), look.px(52)).apply { marginEnd = look.px(10) })
        h.addView(small(R.drawable.ic_close, "Cerrar") { closePanel() })
        c.addView(h)
        val tabs = row(Gravity.CENTER_VERTICAL)
        emojiGroups.forEachIndexed { i, (name, _) ->
            val on = i == group
            tabs.addView(text("${name.first} ${name.second}", 19f, if (on) Look.ON_ORANGE else look.ink, bold = true).apply {
                gravity = Gravity.CENTER
                background = if (on) look.round(Look.ORANGE, 29) else look.round(look.chip, 29, stroke = true)
                setPadding(look.px(20), 0, look.px(20), 0)
                setOnClickListener { if (!on) showEmojis(key, i) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, look.px(58)).apply { if (i > 0) marginStart = look.px(10) })
        }
        c.addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(14); bottomMargin = look.px(14) })
        val side = 78
        val width = context.resources.displayMetrics.widthPixels - look.px(68)
        val columns = (width / (look.px(side) + look.px(10))).coerceAtLeast(4)
        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        emojiGroups[group].second.chunked(columns).forEachIndexed { r, line ->
            val lr = row(Gravity.CENTER_VERTICAL)
            line.forEachIndexed { i, e ->
                val b = emojiButton(e, side) { sendEmoji(key, e) }
                lr.addView(b, LinearLayout.LayoutParams(look.px(side), look.px(side)).apply { if (i > 0) marginStart = look.px(10) })
                b.alpha = 0f
                b.animate().alpha(1f).setStartDelay((r * columns + i) * 12L).setDuration(200).start()
            }
            grid.addView(lr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (r > 0) topMargin = look.px(10) })
        }
        c.addView(ScrollView(context).apply { addView(grid) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /**
     * The gear (or holding a bubble): this conversation's settings. Hide it for a while or for good, its voice and
     * whether it is read aloud by itself. From the message window ([fromWindow]) closing goes back to the message.
     */
    private fun openMute(n: Notice, fromWindow: Boolean = false) {
        if (!allowed()) return
        val c = if (fromWindow) card ?: return else createPanel()
        mode = Mode.MUTE
        if (!fromWindow) openKey = null
        speaker.stop()
        stopAudio()
        fill(c, whole = false)
        c.gravity = Gravity.TOP
        val h = row(Gravity.CENTER_VERTICAL)
        h.addView(avatar(n, 64), LinearLayout.LayoutParams(look.px(64), look.px(64)))
        val names = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        names.addView(row(Gravity.CENTER_VERTICAL).apply {
            addView(icon(R.drawable.ic_settings, look.ink, 30, null), LinearLayout.LayoutParams(look.px(30), look.px(30)))
            addView(text("Ajustes de esta conversación", 28f, look.ink, bold = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(10) })
        })
        names.addView(text("${n.title.ifBlank { n.app }} · ${appLine(n)}", 20f, look.soft).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END })
        h.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(18) })
        h.addView(small(R.drawable.ic_close, "Cerrar") { if (fromWindow) showRead(n.key, fade = true) else closePanel() })
        c.addView(h)
        c.addView(row(Gravity.CENTER_VERTICAL).apply {
            addView(icon(R.drawable.ic_clock, look.soft, 22, null), LinearLayout.LayoutParams(look.px(22), look.px(22)))
            addView(text("OCULTAR POR UN RATO", 17f, look.soft, bold = true).apply { letterSpacing = 0.06f },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(10) })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(18) })

        fun mute(until: Long) {
            Settings.mute(n, until)
            closePanel()
        }
        val minutes = listOf(15 to "15", 30 to "30", 60 to "60")
        val grid = row(Gravity.CENTER_VERTICAL)
        minutes.forEach { (m, label) ->
            val b = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = look.round(look.chip, 24, stroke = true)
                contentDescription = "Silenciar $m minutos"
                addView(text(label, 34f, look.ink, bold = true).apply { gravity = Gravity.CENTER; includeFontPadding = false },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(text("min", 16f, look.soft, bold = true).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                setOnClickListener { mute(System.currentTimeMillis() + m * 60_000L) }
            }
            grid.addView(b, LinearLayout.LayoutParams(0, look.px(92), 1f).apply { marginEnd = look.px(14) })
        }
        val untilOff = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            background = look.round(look.strong, 24)
            contentDescription = "Hasta apagar el carro"
            addView(icon(R.drawable.ic_power, look.strongInk, 40, null), LinearLayout.LayoutParams(look.px(40), look.px(40)))
            setOnClickListener { mute(Settings.UNTIL_OFF) }
        }
        grid.addView(untilOff, LinearLayout.LayoutParams(0, look.px(92), 1f).apply { marginEnd = look.px(14) })
        // For good: also after turning the car off, until "Volver a oír" on the radio's LetMeKnow screen.
        val always = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = look.round(look.chip, 24).apply { setStroke(look.px(2), look.soft) }
            contentDescription = "Ocultar para siempre"
            addView(icon(R.drawable.ic_infinity, look.ink, 44, null), LinearLayout.LayoutParams(look.px(44), look.px(36)))
            addView(text("Siempre", 17f, look.ink, bold = true).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnClickListener { Settings.muteForever(context, n); closePanel() }
        }
        grid.addView(always, LinearLayout.LayoutParams(0, look.px(92), 1.25f))
        val beatAlways = ObjectAnimator.ofPropertyValuesHolder(always,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.05f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.05f, 1f)).apply {
            duration = 1600; repeatCount = ValueAnimator.INFINITE; start()
        }
        always.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = beatAlways.cancel()
        })
        c.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(12) })

        c.addView(View(context).apply { setBackgroundColor(look.edge) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(1).coerceAtLeast(1)).apply { topMargin = look.px(22); bottomMargin = look.px(12) })
        // The voice that reads this conversation; touching one says a sample with it.
        val voiceLine = row(Gravity.CENTER_VERTICAL)
        voiceLine.addView(icon(R.drawable.ic_speaker, Look.BLUE, 32, null), LinearLayout.LayoutParams(look.px(32), look.px(32)))
        voiceLine.addView(text("Voz", 24f, look.ink, bold = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(16); marginEnd = look.px(18) })
        val chips = mutableListOf<Pair<Boolean, LinearLayout>>()
        fun paintChips() {
            val female = Settings.female(context, n)
            chips.forEach { (isFemale, chip) ->
                val on = isFemale == female
                chip.background = if (on) look.round(Look.BLUE, 24) else look.round(look.chip, 24, stroke = true)
                val ink = if (on) Look.ON_BLUE else look.ink
                (chip.getChildAt(0) as ImageView).setColorFilter(ink, PorterDuff.Mode.SRC_IN)
                (chip.getChildAt(1) as TextView).setTextColor(ink)
            }
        }
        listOf(false to "Hombre", true to "Mujer").forEachIndexed { i, (isFemale, label) ->
            val chip = row(Gravity.CENTER).apply {
                contentDescription = "Voz de $label"
                addView(icon(if (isFemale) R.drawable.ic_female else R.drawable.ic_male, look.ink, 30, null), LinearLayout.LayoutParams(look.px(30), look.px(30)))
                addView(text(label, 22f, look.ink, bold = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(10) })
                setOnClickListener {
                    Settings.setFemale(context, n, isFemale)
                    paintChips()
                    animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).withEndAction { animate().scaleX(1f).scaleY(1f).setDuration(160).start() }.start()
                    speaker.say("Así le leo los mensajes de ${n.title.ifBlank { n.app }}.", if (isFemale) CloudVoice.FEMALE else CloudVoice.MALE)
                }
            }
            chips += isFemale to chip
            voiceLine.addView(chip, LinearLayout.LayoutParams(0, look.px(72), 1f).apply { if (i == 0) marginEnd = look.px(12) })
        }
        paintChips()
        c.addView(voiceLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = look.px(6) })
        // Only this conversation; the others keep theirs (or the one in the radio's settings).
        c.addView(toggle(R.drawable.ic_speaker, "Leer en voz alta solo", Settings.autoRead(n)) { Settings.setAutoRead(context, n, it) })
    }

    /** "Listo": a green check grows, then the next conversation (or the panel closes). */
    /** «En el teléfono» (touched, or the phone was unlocked): the phone opens the chat and the radio's window closes. */
    private fun toPhone(key: String) {
        send(Protocol.message(Protocol.OPEN) { put("key", key) })
        if (find(key)?.voice == true) CarAudio.open(context)
        done(key, closeAfter = true)
    }

    private fun done(key: String, closeAfter: Boolean) {
        val c = card ?: return
        // Its messages up to now don't come back to the radio, not even after turning it off.
        find(key)?.let { Settings.ignore(context, it) }
        dictation?.stop()
        c.removeAllViews()
        val check = icon(R.drawable.ic_check, Look.ON_GREEN, 80, "Listo").apply {
            background = look.oval(Look.GREEN)
            setPadding(look.px(40), look.px(40), look.px(40), look.px(40))
            scaleX = 0.3f; scaleY = 0.3f
        }
        val box = FrameLayout(context).apply { addView(check, FrameLayout.LayoutParams(look.px(160), look.px(160), Gravity.CENTER)) }
        c.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(300)))
        check.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator(2f)).setDuration(380).start()
        main.postDelayed({
            if (card !== c) return@postDelayed
            openKey = null
            Inbox.remove(key)
            if (closeAfter || Inbox.all.isEmpty()) closePanel() else showNextOrClose()
        }, 800)
    }

    // ---------------------------------------------------------------- pieces

    private fun overlayParams(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    )

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = Emoji.of(s)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, look.sp(sp))
        setTextColor(color)
        typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private fun icon(res: Int, color: Int, sizeDp: Int, description: String?) = ImageView(context).apply {
        setImageResource(res)
        setColorFilter(color, PorterDuff.Mode.SRC_IN)
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = description
        minimumWidth = look.px(sizeDp)
        minimumHeight = look.px(sizeDp)
    }


    private fun row(gravity: Int) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
    }

    private fun weighted() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun spaced() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        marginStart = look.px(34); marginEnd = look.px(34)
    }

    /** A big round button with one word under it. */
    private fun action(res: Int, label: String, fill: Int, ink: Int, accent: Int? = null, size: Int = look.px(124), onClick: () -> Unit): LinearLayout {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val btn = FrameLayout(context).apply {
            background = if (fill == look.chip) look.round(fill, 62, stroke = true) else look.oval(fill)
            contentDescription = label
            isClickable = true
            setOnClickListener {
                animate().scaleX(0.9f).scaleY(0.9f).setDuration(80).withEndAction {
                    animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                }.start()
                onClick()
            }
            val inner = (size * 0.45f).toInt()
            addView(icon(res, accent ?: ink, 56, null).apply { minimumWidth = 0; minimumHeight = 0 }, FrameLayout.LayoutParams(inner, inner, Gravity.CENTER))
        }
        col.addView(btn, LinearLayout.LayoutParams(size, size))
        col.addView(text(label, 16f, look.soft, bold = true).apply { includeFontPadding = false; isSingleLine = true }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(8) })
        return col
    }

    /** A touched button sinks a little and comes back, so the finger feels it. */
    private fun pressed(v: View) {
        v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator(2f)).setDuration(180).start()
        }.start()
    }

    private fun smallText(words: String, description: String, onClick: () -> Unit) = FrameLayout(context).apply {
        background = look.round(look.chip, 32, stroke = true)
        contentDescription = description
        setOnClickListener { pressed(this); onClick() }
        addView(text(words, 22f, look.ink, bold = true).apply { gravity = Gravity.CENTER; includeFontPadding = false },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        layoutParams = LinearLayout.LayoutParams(look.px(64), look.px(64))
    }

    private fun small(res: Int, description: String, tint: Int? = null, onClick: () -> Unit) = FrameLayout(context).apply {
        background = if (tint != null) look.round(android.graphics.Color.argb(40, android.graphics.Color.red(tint), android.graphics.Color.green(tint), android.graphics.Color.blue(tint)), 32)
            else look.round(look.chip, 32, stroke = true)
        contentDescription = description
        setOnClickListener { pressed(this); onClick() }
        addView(icon(res, tint ?: look.ink, 28, null), FrameLayout.LayoutParams(look.px(28), look.px(28), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(look.px(64), look.px(64))
    }

    private fun toggle(res: Int, label: String, on: Boolean, change: (Boolean) -> Unit): View {
        val r = row(Gravity.CENTER_VERTICAL).apply { setPadding(look.px(6), look.px(10), look.px(6), look.px(10)) }
        r.addView(icon(res, look.ink, 32, null), LinearLayout.LayoutParams(look.px(32), look.px(32)))
        r.addView(text(label, 24f, look.ink, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(16) })
        val track = FrameLayout(context)
        val knob = View(context).apply { background = look.oval(android.graphics.Color.WHITE) }
        track.addView(knob, FrameLayout.LayoutParams(look.px(36), look.px(36), Gravity.CENTER_VERTICAL))
        var state = on
        fun paint(animate: Boolean) {
            track.background = look.round(if (state) Look.GREEN else look.off, 22)
            val x = if (state) look.px(36).toFloat() else look.px(4).toFloat()
            if (animate) knob.animate().translationX(x).setDuration(160).start() else knob.translationX = x
        }
        paint(false)
        r.addView(track, LinearLayout.LayoutParams(look.px(76), look.px(44)))
        r.setOnClickListener { state = !state; change(state); paint(true) }
        return r
    }

    /** The contact's photo (or initial) in a circle, with the app's own icon at its corner. */
    private fun avatar(n: Notice, sizeDp: Int): View {
        val size = look.px(sizeDp)
        val frame = FrameLayout(context).apply { clipChildren = false }
        val face: View = if (n.photo != null) {
            ImageView(context).apply {
                setImageBitmap(n.photo)
                scaleType = ImageView.ScaleType.CENTER_CROP
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
                }
                clipToOutline = true
            }
        } else {
            text((n.title.ifBlank { n.app }).take(1).uppercase(), sizeDp * 0.42f, android.graphics.Color.WHITE, bold = true).apply {
                gravity = Gravity.CENTER
                background = look.oval(Look.avatarColor(n.title))
            }
        }
        frame.addView(face, FrameLayout.LayoutParams(size, size))
        if (n.missed) {
            // Without a name there is no initial worth showing.
            if (n.photo == null && n.title.none { it.isLetter() }) {
                (face as TextView).text = ""
                frame.addView(icon(R.drawable.ic_call, android.graphics.Color.WHITE, (sizeDp * 0.45f).toInt(), null),
                    FrameLayout.LayoutParams(look.px(sizeDp * 0.45f), look.px(sizeDp * 0.45f), Gravity.CENTER))
            }
            val b = look.px(sizeDp * 0.46f)
            val mark = ImageView(context).apply {
                setImageResource(R.drawable.ic_call_missed)
                setColorFilter(Look.ON_RED, PorterDuff.Mode.SRC_IN)
                background = look.oval(Look.RED)
                val p = (b * 0.2f).toInt()
                setPadding(p, p, p, p)
                contentDescription = "Llamada perdida"
            }
            frame.addView(mark, FrameLayout.LayoutParams(b, b, Gravity.END or Gravity.BOTTOM))
        }
        n.icon?.let { bmp ->
            val b = look.px(sizeDp * 0.42f)
            val badge = ImageView(context).apply {
                setImageBitmap(bmp)
                background = look.oval(look.solidBack)
                val p = look.px(2)
                setPadding(p, p, p, p)
            }
            frame.addView(badge, FrameLayout.LayoutParams(b, b, Gravity.END or Gravity.BOTTOM).apply {
                // Inside the photo's square: anything sticking out was cut by the window's rows.
                marginEnd = 0; bottomMargin = 0
            })
        }
        if (n.work) {
            // From the phone's work profile: a purple briefcase on top.
            val b = look.px(sizeDp * 0.4f)
            val work = ImageView(context).apply {
                setImageResource(R.drawable.ic_work)
                setColorFilter(android.graphics.Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN)
                background = look.oval(Look.WORK)
                val p = (b * 0.2f).toInt()
                setPadding(p, p, p, p)
                contentDescription = "Trabajo"
            }
            frame.addView(work, FrameLayout.LayoutParams(b, b, Gravity.END or Gravity.TOP).apply {
                marginEnd = -look.px(4); topMargin = -look.px(4)
            })
        }
        return frame
    }

    /**
     * While it reads, the speaker button shows what is happening inside it (nothing grows): three dots while the voice
     * is being made, and bars that move like a voice once it sounds ([sounding]).
     */
    private fun beat(v: View, on: Boolean) {
        pulse?.cancel()
        val btn = v as? FrameLayout ?: return
        val icon = btn.getChildAt(0)
        val bars = btn.findViewWithTag<View>("bars")
        // Between two messages read one after the other, the next one is being made: dots again.
        if (on && bars != null && speaker.sounding) return
        btn.findViewWithTag<View>("dots")?.let { btn.removeView(it) }
        bars?.let { btn.removeView(it) }
        icon.alpha = if (on) 0f else 1f
        if (!on) return
        val dots = LoadDots(context, Look.ON_ORANGE).apply { tag = "dots" }
        btn.addView(dots, FrameLayout.LayoutParams(look.px(64), look.px(52), Gravity.CENTER))
    }

    /** The voice sounds now: the dots give way to the bars. */
    private fun sounding(v: View) {
        val btn = v as? FrameLayout ?: return
        if (btn.findViewWithTag<View>("bars") != null) return
        btn.findViewWithTag<View>("dots")?.let { btn.removeView(it) }
        btn.getChildAt(0).alpha = 0f
        val bars = SpeakBars(context, Look.ON_ORANGE).apply { tag = "bars"; alpha = 0f }
        btn.addView(bars, FrameLayout.LayoutParams(look.px(64), look.px(52), Gravity.CENTER))
        bars.animate().alpha(1f).setDuration(150).start()
    }

    private fun ago(time: Long): String {
        val min = (System.currentTimeMillis() - time) / 60_000
        return when {
            min < 1 -> "ahora"
            min < 60 -> "hace $min min"
            else -> "hace ${min / 60} h"
        }
    }
}

/** Three rings that grow out of the microphone while it listens. */
class Ripples(context: Context, private val color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * context.resources.displayMetrics.density
    }
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2100; repeatCount = ValueAnimator.INFINITE
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }

    fun start() { if (!anim.isRunning) anim.start() }
    fun stop() { anim.cancel(); t = 0f; invalidate() }

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); anim.cancel() }

    override fun onDraw(canvas: Canvas) {
        if (!anim.isRunning) return
        val max = minOf(width, height) / 2f
        val base = max * 0.53f
        for (i in 0 until 3) {
            val p = (t + i / 3f) % 1f
            paint.color = color
            paint.alpha = ((1f - p) * 180).toInt()
            canvas.drawCircle(width / 2f, height / 2f, base + (max - base) * p, paint)
        }
    }
}

/** Three dots that rise and fall softly one after the other: the voice is being made, it doesn't sound yet. */
class LoadDots(context: Context, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1100; repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); anim.cancel() }

    override fun onDraw(canvas: Canvas) {
        val r = minOf(width / 10f, height / 6f)
        val gap = r * 3.2f
        val cx = width / 2f
        val cy = height / 2f
        for (i in 0 until 3) {
            // Each one a third of a turn after the one before.
            val k = (kotlin.math.sin((t - i / 6f) * Math.PI * 2).toFloat() * 0.5f + 0.5f)
            paint.alpha = (110 + 145 * k).toInt()
            canvas.drawCircle(cx + (i - 1) * gap, cy - r * 1.1f * k, r * (0.85f + 0.15f * k), paint)
        }
    }
}

/** Five bars that rise and fall like someone talking, for the speaker button while it reads. */
class SpeakBars(context: Context, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val speed = floatArrayOf(1.0f, 1.7f, 1.3f, 2.1f, 1.5f)
    private val phase = floatArrayOf(0f, 1.1f, 2.3f, 0.6f, 1.8f)
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, (Math.PI * 20).toFloat()).apply {
        duration = 9000; repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); anim.cancel() }

    override fun onDraw(canvas: Canvas) {
        val n = speed.size
        val bar = width / (n * 1.8f)
        val gap = (width - bar * n) / (n - 1)
        for (i in 0 until n) {
            // Two waves together, so it never looks like a regular pulse.
            val k = 0.25f + 0.75f * ((kotlin.math.sin(t * speed[i] + phase[i]) * 0.6f + kotlin.math.sin(t * 2.7f + i) * 0.4f) * 0.5f + 0.5f)
            val h = height * k
            val x = i * (bar + gap)
            canvas.drawRoundRect(x, (height - h) / 2, x + bar, (height + h) / 2, bar / 2, bar / 2, paint)
        }
    }
}

/** The bars of a voice message, moving softly. */
class Wave(context: Context, private val color: Int) : View(context) {
    private val heights = floatArrayOf(.3f, .5f, .75f, .55f, .9f, .4f, .65f, 1f, .5f, .35f, .8f, .9f, .5f, .3f, .6f, .85f, .45f, .7f, .95f, .55f, .4f, .7f, .5f, .35f, .6f, .4f, .3f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
        duration = 1400; repeatCount = ValueAnimator.INFINITE
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); anim.cancel() }

    override fun onDraw(canvas: Canvas) {
        val n = heights.size
        val gap = width / (n * 1.8f)
        val bar = gap * 0.8f
        for (i in 0 until n) {
            val k = 0.7f + 0.3f * kotlin.math.sin(t + i * 0.6f)
            val h = height * heights[i] * k
            val x = i * (bar + gap)
            canvas.drawRoundRect(x, (height - h) / 2, x + bar, (height + h) / 2, bar / 2, bar / 2, paint)
        }
    }
}

/** The orange ring that fills around a bubble's photo while it is held; full, the silence window opens. */
class HoldRing(private val centerX: Int, private val radius: Float, stroke: Float) : android.graphics.drawable.Drawable() {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = android.graphics.Color.argb(60, 255, 255, 255) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = Look.ORANGE; strokeCap = Paint.Cap.ROUND }
    var progress = 0f
        set(v) { field = v; invalidateSelf() }

    override fun draw(canvas: Canvas) {
        if (progress <= 0f) return
        val cy = bounds.exactCenterY()
        val r = android.graphics.RectF(centerX - radius, cy - radius, centerX + radius, cy + radius)
        canvas.drawOval(r, track)
        canvas.drawArc(r, -90f, 360f * progress, false, fill)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** [glass] with a soft shadow around and below it, outside the bubble's own edges, never behind the glass itself. */
class FloatShadow(private val glass: android.graphics.drawable.Drawable, color: Int, private val blur: Float, private val drop: Float) :
    android.graphics.drawable.Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL)
    }
    private val shape = android.graphics.Path()

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        glass.bounds = bounds
        shape.reset()
        val r = bounds.height() / 2f
        shape.addRoundRect(android.graphics.RectF(bounds), r, r, android.graphics.Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val r = b.height() / 2f
        // No clipping around the glass (a clipped edge has no smoothing and looked jagged on the radio): the shadow
        // goes under the glass, which is nearly solid anyway.
        canvas.drawRoundRect(b.left - blur * 0.15f, b.top + drop * 0.6f, b.right + blur * 0.15f, b.bottom + drop, r, r, paint)
        glass.draw(canvas)
    }

    override fun getOutline(outline: Outline) = glass.getOutline(outline)
    override fun setAlpha(alpha: Int) { glass.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { glass.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * LetMeKnow's bell as a ball: a dark disc with a light, smooth edge, the launcher's drawing big inside it. Drawn by hand
 * and clipped with a path: the bubbles' window isn't hardware accelerated, so a view's round outline doesn't clip there
 * (that left the photo's edge showing as a dotted ring).
 */
class BellBall(private val art: android.graphics.drawable.Drawable, private val stroke: Float, edge: Int) :
    android.graphics.drawable.Drawable() {
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF14171C.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = edge }
    private val clip = android.graphics.Path()

    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val r = minOf(bounds.width(), bounds.height()) / 2f
        canvas.drawCircle(cx, cy, r, disc)
        // The orange circle is about a third of the launcher's drawing: 1.4 times the ball makes it half of the ball,
        // with the light-blue waves still inside the edge.
        val half = (r * 1.4f).toInt()
        clip.reset()
        clip.addCircle(cx, cy, r - stroke, android.graphics.Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        art.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
        art.draw(canvas)
        canvas.restore()
        canvas.drawCircle(cx, cy, r - stroke / 2, ring)
    }

    override fun setAlpha(alpha: Int) { disc.alpha = alpha; ring.alpha = alpha; art.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
