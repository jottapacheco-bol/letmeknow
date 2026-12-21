package org.bolcr.letmeknow.radio

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView

/**
 * Gets our sounds heard over what the radio plays. First choice: for a moment LetMeKnow is the radio's navigation app
 * and asks for a lowering turn, so the radio lowers the FM or the car's Bluetooth like it does for maps. If its
 * service doesn't answer, the FM is paused (its source switched to none, or as a last resort its home-screen widget,
 * kept inside LetMeKnow) and played again once everything is quiet.
 */
object FmWidget {
    private const val HOST_ID = 4780
    private const val KEY = "id"
    const val ASK = 47

    private val main = Handler(Looper.getMainLooper())
    private var host: AppWidgetHost? = null
    var view: AppWidgetHostView? = null
        private set

    private var holding = false
    private var pausedByUs = false
    private var readyAt = 0L
    private var quietChecks = 0

    /** Whether anything of ours is still sounding or about to (set by the overlay). */
    var sounding: () -> Boolean = { false }

    private fun prefs(c: Context) = c.getSharedPreferences("widget-lab", Context.MODE_PRIVATE)

    private fun host(c: Context) = host ?: object : AppWidgetHost(c.applicationContext, HOST_ID) {
        // Notes each time the widget is drawn again, to know whether the Bluetooth app was opened after it.
        override fun onCreateView(context: Context, appWidgetId: Int, appWidget: AppWidgetProviderInfo?): AppWidgetHostView =
            object : AppWidgetHostView(context) {
                override fun updateAppWidget(remoteViews: android.widget.RemoteViews?) {
                    super.updateAppWidget(remoteViews)
                    // Only a change of ▶/⏸ counts: the widget may be drawn again for other things (the clock).
                    val now = shows(this)
                    if (now != lastShown) { lastShown = now; updatedAt = System.currentTimeMillis() }
                    // The FM shows ▶: it really stopped, so our sound may start after a short margin.
                    if (holding && now == false) {
                        readyAt = minOf(readyAt, SystemClock.uptimeMillis() + MARGIN_MS)
                        main.postDelayed(::flush, MARGIN_MS)
                    }
                }
            }
    }.also { host = it }

    /** When the widget's middle button last changed (▶/⏸), and what it showed then. */
    private var updatedAt = 0L
    private var lastShown: Boolean? = null
    private var app: Context? = null

    /** LetMeKnow may see which apps were opened (Android's «Acceso al uso»). */
    fun usageAllowed(c: Context): Boolean = runCatching {
        val ops = c.getSystemService(android.app.AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), c.packageName) ==
            android.app.AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /**
     * The car's Bluetooth app came to the front after the widget was last drawn: the FM no longer plays, though the
     * widget (drawn again only when the home screen shows) still says ⏸.
     */
    fun bluetoothSince(): Boolean {
        val c = app ?: return false
        val bt = CarAudio.packageName(c) ?: return false
        return runCatching {
            val usage = c.getSystemService(android.app.usage.UsageStatsManager::class.java)
            val events = usage.queryEvents(updatedAt.coerceAtLeast(1) - 1_000, System.currentTimeMillis())
            val e = android.app.usage.UsageEvents.Event()
            var opened = false
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                @Suppress("DEPRECATION")
                if (e.packageName == bt && e.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND &&
                    e.timeStamp >= updatedAt) opened = true
            }
            opened
        }.getOrDefault(false)
    }

    /** Loads the chosen widget (when the radio starts, and after choosing it). */
    fun start(c: Context): AppWidgetHostView? {
        val app = c.applicationContext
        this.app = app
        val id = prefs(app).getInt(KEY, -1).takeIf { it >= 0 } ?: return null
        val info = AppWidgetManager.getInstance(app).getAppWidgetInfo(id) ?: return null
        val h = host(app)
        runCatching { h.startListening() }
        if (view?.appWidgetId != id) view = runCatching { h.createView(app, id, info) }.getOrNull()
        return view
    }

    // ---------------------------------------------------------------- choosing it (radio's screen)

    /** Every widget the radio offers, the likely FM ones first. */
    fun providers(c: Context): List<AppWidgetProviderInfo> =
        AppWidgetManager.getInstance(c).installedProviders.sortedByDescending { looksLikeRadio(c, it) }

    private fun looksLikeRadio(c: Context, p: AppWidgetProviderInfo): Boolean {
        val words = (runCatching { p.loadLabel(c.packageManager) }.getOrDefault("") + " " + p.provider.flattenToString()).lowercase()
        return "radio" in words || "fm" in words
    }

    fun name(c: Context, p: AppWidgetProviderInfo) =
        runCatching { p.loadLabel(c.packageManager) }.getOrDefault("") + " (" + p.provider.flattenToShortString() + ")"

    /** Binds [p]; false when the radio must ask the pastor first ([askIntent], answered in the activity). */
    fun bind(c: Context, p: AppWidgetProviderInfo): Pair<Int, Boolean> {
        val h = host(c)
        prefs(c).getInt(KEY, -1).takeIf { it >= 0 }?.let { runCatching { h.deleteAppWidgetId(it) } }
        view = null
        val id = h.allocateAppWidgetId()
        prefs(c).edit().putInt(KEY, id).apply()
        return id to AppWidgetManager.getInstance(c).bindAppWidgetIdIfAllowed(id, p.provider)
    }

    fun askIntent(id: Int, p: AppWidgetProviderInfo) = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, p.provider)

    // ---------------------------------------------------------------- the middle button

    private fun middle(v: View? = view): ImageView? {
        v ?: return null
        var button: ImageView? = null
        walk(v) { if (button == null && it is ImageView && it.isClickable && entry(it).contains("close")) button = it }
        return button
    }

    /**
     * Whether the FM plays, by the middle button's picture: ⏸ (two bars) has its centre empty, ▶ (a triangle) has it
     * filled. Null when it can't tell.
     */
    fun playing(): Boolean? = shows()?.let { it && !bluetoothSince() }

    /** What the middle button shows: true for ⏸. */
    private fun shows(root: View? = view): Boolean? {
        val d = middle(root)?.drawable ?: return null
        val w = d.intrinsicWidth.takeIf { it > 0 } ?: 64
        val h = d.intrinsicHeight.takeIf { it > 0 } ?: 64
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val old = d.copyBounds()
        d.setBounds(0, 0, w, h)
        d.draw(Canvas(bmp))
        d.bounds = old
        // A few points around the centre, so a thin line doesn't fool it.
        val filled = listOf(0.5f to 0.5f, 0.48f to 0.5f, 0.52f to 0.5f, 0.5f to 0.4f, 0.5f to 0.6f)
            .count { (x, y) -> Color.alpha(bmp.getPixel((w * x).toInt(), (h * y).toInt())) > 128 }
        bmp.recycle()
        return filled < 3
    }

    /** Presses the middle button (pause or play, whichever it shows). */
    fun press(): Boolean = middle()?.performClick() == true

    // ---------------------------------------------------------------- around our sounds

    /**
     * Something of ours is about to sound: what plays is quieted. First through the radio's service (its source goes
     * to none and comes back after; nothing opens on the screen); if the service doesn't answer, by the FM's widget.
     */
    fun hold(c: Context) {
        quietChecks = 0
        if (holding) return
        // First choice: the radio lowers what plays (FM or the car's Bluetooth) under our sound, as it does for maps.
        if (duck(c)) {
            holding = true
            readyAt = SystemClock.uptimeMillis() + DUCK_MS
            main.postDelayed(::check, DUCK_MS + CHECK_MS)
            return
        }
        val s = Syu.source
        // Only the FM is quieted this way: with the car's Bluetooth the phone says it too and lowers its own music.
        if (Syu.ready && s == Syu.FM && Syu.setSource(0)) {
            mutedFrom = s
            holding = true
            readyAt = SystemClock.uptimeMillis() + MAX_WAIT_MS
            main.postDelayed(::check, MAX_WAIT_MS + CHECK_MS)
            return
        }
        // The service answers and the FM is not playing: nothing to quiet here.
        if (Syu.ready) return
        if (view == null) start(c)
        if (playing() != true || !press()) return
        holding = true
        pausedByUs = true
        readyAt = SystemClock.uptimeMillis() + MAX_WAIT_MS
        main.postDelayed(::check, MAX_WAIT_MS + CHECK_MS)
    }

    /**
     * Runs [sound] once the FM has let go of the speakers (at once if it was not playing): a moment after its widget
     * shows ▶, since how long the FM takes to stop changes every time, or at most [MAX_WAIT_MS] after the pause.
     */
    fun whenReady(sound: () -> Unit) {
        val wait = readyAt - SystemClock.uptimeMillis()
        if (!holding || wait <= 0) { sound(); return }
        ready += sound
        main.postDelayed(::flush, wait)
    }

    // ---------------------------------------------------------------- lowering instead of pausing

    private var focus: android.media.AudioFocusRequest? = null
    private var audio: android.media.AudioManager? = null
    /** The navigation app the radio had chosen before we took its place (given back when we're done). */
    private var naviBefore: String? = null
    /** LetMeKnow's own package name, noted when we first lower. */
    private var appId: String? = null

    /**
     * Makes LetMeKnow the radio's navigation app for a moment (it forgets the choice on restart, and maps take it
     * back when they come to the front) and asks Android for a turn that lowers others: the radio's service then
     * lowers the FM or the Bluetooth under our sound. False when the service doesn't take it (then we pause).
     */
    private fun duck(c: Context): Boolean {
        if (!Syu.ready) return false
        val mine = c.packageName
        appId = mine
        val before = naviApp()
        if (before != mine && !Syu.sendText(Syu.MAIN, NAVI_CMD, mine)) return false
        val am = c.getSystemService(android.media.AudioManager::class.java) ?: return false
        val r = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { }
            .build()
        val granted = runCatching { am.requestAudioFocus(r) }.getOrNull() == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        naviBefore = before
        if (!granted) { giveBack(mine); return false }
        focus = r
        audio = am
        return true
    }

    /** Our turn ends, and the navigation app the radio had (a map) is chosen again, if we still hold its place. */
    private fun giveBack(mine: String) {
        focus?.let { f -> runCatching { audio?.abandonAudioFocusRequest(f) } }
        focus = null
        val before = naviBefore
        naviBefore = null
        if (!before.isNullOrEmpty() && before != mine && naviApp() == mine) Syu.sendText(Syu.MAIN, NAVI_CMD, before)
    }

    /** The navigation app the radio has chosen now (its system property), or null when it can't be read. */
    fun naviApp(): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "sys.navi.packagename") as? String
    }.getOrNull()

    /** The source that played before we switched it to none (null when the widget was used instead). */
    private var mutedFrom: Int? = null

    init {
        // The radio says the source is now none: the speakers are ours after a short margin.
        Syu.onSource = { s ->
            if (holding && mutedFrom != null && s == 0) {
                readyAt = minOf(readyAt, SystemClock.uptimeMillis() + MARGIN_MS)
                main.postDelayed(::flush, MARGIN_MS)
            }
        }
    }

    /** Sounds waiting for the FM to stop. */
    private val ready = mutableListOf<() -> Unit>()

    private fun flush() {
        if (SystemClock.uptimeMillis() < readyAt - 5) return
        val now = ready.toList()
        ready.clear()
        now.forEach { it() }
    }

    /** Plays the FM again only after a moment of quiet, so messages in a row don't start and stop it between them. */
    private fun check() {
        if (!holding) return
        quietChecks = if (runCatching { sounding() }.getOrDefault(false)) 0 else quietChecks + 1
        if (quietChecks < QUIET_CHECKS) { main.postDelayed(::check, CHECK_MS); return }
        holding = false
        if (focus != null) { appId?.let { giveBack(it) }; return }
        // The source back, only if it is still none, or Android's own (our sound itself makes the radio switch to
        // it): any other one, the pastor chose meanwhile.
        mutedFrom?.let { from -> if (Syu.source == 0 || Syu.source == Syu.ANDROID) Syu.setSource(from) }
        mutedFrom = null
        // Only if it is still paused: the pastor may have played it, or changed to the Bluetooth, meanwhile.
        if (pausedByUs && playing() == false) press()
        pausedByUs = false
    }

    private fun entry(v: View): String = if (v.id == View.NO_ID) v.javaClass.simpleName
        else runCatching { v.resources.getResourceEntryName(v.id) }.getOrElse { "id ${v.id}" }

    private fun walk(v: View, each: (View) -> Unit) {
        each(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), each)
    }

    /** The longest wait for the FM to stop after the pause, and the margin after its widget shows ▶. */
    private const val MAX_WAIT_MS = 1_500L
    private const val MARGIN_MS = 500L
    /** After asking for a lowering turn, a moment for the radio to lower what plays before our sound starts. */
    private const val DUCK_MS = 300L
    /** The radio service's order (main module) that chooses its navigation app, as its Settings page sends it. */
    const val NAVI_CMD = 9
    private const val CHECK_MS = 400L
    /** About 1.2 s of quiet before the FM plays again. */
    private const val QUIET_CHECKS = 3
}
