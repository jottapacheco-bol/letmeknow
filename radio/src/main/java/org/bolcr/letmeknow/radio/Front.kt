package org.bolcr.letmeknow.radio

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager

/**
 * The Atoto gives the speakers only to the app in front (its FM radio, its Bluetooth app) and lets only Google Maps
 * through over it. So before anything of ours sounds, an invisible screen of LetMeKnow comes to the front (the radio
 * then gives us the sound and the FM goes quiet), and once everything is quiet it goes away: what was in front before
 * comes back, with its sound. The radio takes a moment to switch, so the sound starts only after [WARM_MS].
 */
object Front {
    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var readyAt = 0L
    private var quietChecks = 0
    private var screen: Activity? = null

    /** Whether anything of ours is still sounding or about to (set by the overlay). */
    var sounding: () -> Boolean = { false }

    /** Something of ours is about to sound. */
    fun hold(c: Context) {
        quietChecks = 0
        if (active) return
        val opened = runCatching {
            c.startActivity(Intent(c, FrontScreen::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }.isSuccess
        if (!opened) return
        active = true
        readyAt = SystemClock.uptimeMillis() + WARM_MS
        main.postDelayed(::check, readyAt - SystemClock.uptimeMillis() + CHECK_MS)
    }

    /** Runs [sound] once the radio has given us the speakers (at once if it already has). */
    fun whenReady(sound: () -> Unit) {
        val wait = readyAt - SystemClock.uptimeMillis()
        if (!active || wait <= 0) sound() else main.postDelayed(sound, wait)
    }

    /** Goes away only after a moment of quiet, so messages in a row don't switch the radio back and forth. */
    private fun check() {
        if (!active) return
        quietChecks = if (runCatching { sounding() }.getOrDefault(false)) 0 else quietChecks + 1
        if (quietChecks < QUIET_CHECKS) { main.postDelayed(::check, CHECK_MS); return }
        active = false
        screen?.let { runCatching { it.finish() } }
        screen = null
    }

    internal fun opened(a: Activity): Boolean {
        if (!active) return false
        screen = a
        return true
    }

    internal fun closed(a: Activity) { if (screen === a) screen = null }

    /** How long the radio takes to give us the speakers after the screen comes to the front. */
    private const val WARM_MS = 1_500L
    private const val CHECK_MS = 400L
    /** About 1.2 s of quiet before the screen goes away. */
    private const val QUIET_CHECKS = 3
}

/** The invisible screen of [Front]: one pixel, lets every touch through to what is behind. */
class FrontScreen : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Neither touches nor keys: the back button still reaches the message window.
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        window.setLayout(1, 1)
        if (!Front.opened(this)) finish()
    }

    override fun onDestroy() {
        Front.closed(this)
        super.onDestroy()
    }
}
