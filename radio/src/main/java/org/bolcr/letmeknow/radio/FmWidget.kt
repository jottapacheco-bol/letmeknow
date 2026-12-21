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
 * The radio's FM keeps the speakers while it plays, lets nothing of ours through, and obeys no pause from outside
 * except its own home-screen widget. So LetMeKnow keeps that widget inside itself (chosen once on the radio's screen):
 * before anything of ours sounds, if its middle button shows ⏸ it is pressed (the FM pauses), and once everything is
 * quiet it is pressed again. With the button on ▶ (FM paused, or the Bluetooth playing) nothing is touched.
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

    /** Every button-like piece of the widget, by its name in the radio's app. */
    fun buttons(): String {
        val v = view ?: return "Primero escoja el widget del radio."
        val out = StringBuilder()
        walk(v) { child ->
            if (child.isClickable || child is ImageView) {
                out.append("• ").append(entry(child)).append(if (child.isClickable) " (se toca)" else "")
                child.contentDescription?.let { out.append(" «").append(it).append("»") }
                if (child is TextView && child.text.isNotBlank()) out.append(" «").append(child.text).append("»")
                out.append('\n')
            }
        }
        return out.toString().ifBlank { "El widget no tiene botones que se puedan leer." }
    }

    // ---------------------------------------------------------------- the order behind the middle button

    /** What the middle button sends when touched: the FM's own order, found inside its click listener. */
    private fun order(): android.app.PendingIntent? = middle()?.let { b ->
        runCatching {
            val info = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }.get(b)
            val listener = info?.javaClass?.getDeclaredField("mOnClickListener")?.apply { isAccessible = true }?.get(info)
            pending(listener, 0)
        }.getOrNull()
    }

    /** Looks for a PendingIntent in [o]'s fields, a few levels deep. */
    private fun pending(o: Any?, depth: Int): android.app.PendingIntent? {
        if (o == null || depth > 3) return null
        if (o is android.app.PendingIntent) return o
        if (o is View || o is Context || o is String || o is Number || o is Boolean) return null
        var k: Class<*>? = o.javaClass
        while (k != null && k != Any::class.java) {
            for (f in k.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
                pending(v, depth + 1)?.let { return it }
            }
            k = k.superclass
        }
        return null
    }

    /** For the test panel: what kind of order the middle button sends, and to which app. */
    fun orderInfo(): String {
        val p = order() ?: return "No encontré la orden detrás del botón."
        fun ask(name: String) = runCatching {
            android.app.PendingIntent::class.java.getMethod(name).invoke(p)?.toString()
        }.getOrElse { "?" }
        val intent = runCatching {
            (android.app.PendingIntent::class.java.getMethod("getIntent").invoke(p) as? Intent)?.toUri(0)
        }.getOrElse { "no se deja leer" }
        return "Va a: ${p.creatorPackage}\n" +
            "¿Abre una pantalla? ${ask("isActivity")}\n" +
            "¿Es un mensaje interno? ${ask("isBroadcast")}\n" +
            "¿Es un servicio? ${ask("isForegroundService")}\n" +
            "Orden: $intent"
    }

    /** For the test panel: sends the button's order straight, without touching the widget. */
    fun sendOrder(): String {
        val p = order() ?: return "No encontré la orden detrás del botón."
        return runCatching { p.send(); "Orden enviada sin tocar el widget." }.getOrElse { "La orden falló: ${it.message}" }
    }

    fun state(): String = when (shows()) {
        true -> if (bluetoothSince()) "El botón muestra ⏸, pero después se abrió el Bluetooth: el FM no suena." else "El botón muestra ⏸: el FM está sonando."
        false -> "El botón muestra ▶: el FM está en pausa."
        null -> "No pude leer el botón."
    }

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
    private const val CHECK_MS = 400L
    /** About 1.2 s of quiet before the FM plays again. */
    private const val QUIET_CHECKS = 3
}
