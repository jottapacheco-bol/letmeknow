package org.bolcr.letmeknow.radio

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView

/**
 * Test (radio's screen panel): the FM obeys only its own home-screen widget, whose middle button shows ▶ or ⏸. So
 * LetMeKnow keeps that widget inside itself, reads its buttons and can press them, to learn whether pausing and
 * playing the FM that way works before using it when a message sounds.
 */
class WidgetLab(private val c: Context) {
    private val manager = AppWidgetManager.getInstance(c)
    private val host = AppWidgetHost(c, HOST_ID)
    var view: AppWidgetHostView? = null
        private set

    /** Every widget the radio offers, the likely FM ones first. */
    fun providers(): List<AppWidgetProviderInfo> =
        manager.installedProviders.sortedByDescending { looksLikeRadio(it) }

    fun looksLikeRadio(p: AppWidgetProviderInfo): Boolean {
        val words = (runCatching { p.loadLabel(c.packageManager) }.getOrDefault("") + " " + p.provider.flattenToString()).lowercase()
        return "radio" in words || "fm" in words
    }

    fun name(p: AppWidgetProviderInfo) =
        runCatching { p.loadLabel(c.packageManager) }.getOrDefault("") + " (" + p.provider.flattenToShortString() + ")"

    /** Binds [p]; false when the radio must ask the pastor first ([askIntent], answered in the activity). */
    fun bind(p: AppWidgetProviderInfo): Pair<Int, Boolean> {
        prefs().getInt(KEY, -1).takeIf { it >= 0 }?.let { runCatching { host.deleteAppWidgetId(it) } }
        val id = host.allocateAppWidgetId()
        prefs().edit().putInt(KEY, id).apply()
        return id to manager.bindAppWidgetIdIfAllowed(id, p.provider)
    }

    fun askIntent(id: Int, p: AppWidgetProviderInfo) = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, p.provider)

    /** The bound widget, made into a view that keeps updating while the panel is open. */
    fun show(a: Activity): AppWidgetHostView? {
        val id = prefs().getInt(KEY, -1).takeIf { it >= 0 } ?: return null
        val info = manager.getAppWidgetInfo(id) ?: return null
        runCatching { host.startListening() }
        view = host.createView(a, id, info)
        return view
    }

    /** Every button-like piece of the widget: its name in the radio's app, what it says, and whether it can be pressed. */
    fun buttons(): String {
        val v = view ?: return "Primero «Usar este widget»."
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

    /** Presses the widget's button whose name contains [part] (play, pause…), or the [index]-th clickable one. */
    fun press(part: String?, index: Int = -1): String {
        val v = view ?: return "Primero «Usar este widget»."
        val clickable = ArrayList<View>()
        walk(v) { if (it.isClickable && it !== v) clickable += it }
        val target = (if (part != null) clickable.firstOrNull { entry(it).lowercase().contains(part) } else clickable.getOrNull(index))
            ?: return "No encontré ese botón (el widget tiene ${clickable.size} que se tocan)."
        return if (target.performClick()) "Toqué «${entry(target)}»." else "«${entry(target)}» no respondió al toque."
    }

    /**
     * Whether the FM plays, by the middle button's picture: ⏸ (two bars) has its centre empty, ▶ (a triangle) has it
     * filled. Null when it can't tell.
     */
    fun fmPlaying(): Boolean? {
        val v = view ?: return null
        var button: ImageView? = null
        walk(v) { if (button == null && it is ImageView && entry(it).contains("close")) button = it }
        val d = button?.drawable ?: return null
        val w = d.intrinsicWidth.takeIf { it > 0 } ?: 64
        val h = d.intrinsicHeight.takeIf { it > 0 } ?: 64
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val old = d.copyBounds()
        d.setBounds(0, 0, w, h)
        d.draw(canvas)
        d.bounds = old
        // A few points around the centre, so a thin line doesn't fool it.
        val filled = listOf(0.5f to 0.5f, 0.48f to 0.5f, 0.52f to 0.5f, 0.5f to 0.4f, 0.5f to 0.6f)
            .count { (x, y) -> android.graphics.Color.alpha(bmp.getPixel((w * x).toInt(), (h * y).toInt())) > 128 }
        bmp.recycle()
        return filled < 3
    }

    fun state(): String = when (fmPlaying()) {
        true -> "El botón muestra ⏸: el FM está sonando."
        false -> "El botón muestra ▶: el FM está en pausa."
        null -> "No pude leer el botón."
    }

    fun stop() { runCatching { host.stopListening() } }

    private fun entry(v: View): String = if (v.id == View.NO_ID) v.javaClass.simpleName
        else runCatching { v.resources.getResourceEntryName(v.id) }.getOrElse { "id ${v.id}" }

    private fun walk(v: View, each: (View) -> Unit) {
        each(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), each)
    }

    private fun prefs() = c.getSharedPreferences("widget-lab", Context.MODE_PRIVATE)

    companion object {
        private const val HOST_ID = 4780
        private const val KEY = "id"
        const val ASK = 47
    }
}
