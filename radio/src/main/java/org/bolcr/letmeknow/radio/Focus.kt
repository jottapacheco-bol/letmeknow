package org.bolcr.letmeknow.radio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Asks the radio for the sound before anything of ours plays (voice, tone, audio of a message), and gives it back
 * once everything is quiet. Without asking, the car's "BT Música" keeps the speakers while the phone plays through
 * Bluetooth (or with just that app open) and nothing of ours is heard. Asking only for a moment (transient) was not
 * enough on the Atoto, so it asks for the sound outright, like a music app does, and gives it back when quiet.
 */
object Focus {
    private val main = Handler(Looper.getMainLooper())
    private var request: AudioFocusRequest? = null
    private var manager: AudioManager? = null
    private var quietChecks = 0

    /** Whether anything of ours is still sounding or about to (set by the overlay). */
    var sounding: () -> Boolean = { false }

    val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** Something of ours is about to sound. */
    fun hold(context: Context) {
        quietChecks = 0
        if (request != null) return
        val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            // Losing it back (a call, the navigation) changes nothing here: our sound goes on and we let go when done.
            .setOnAudioFocusChangeListener { }
            .build()
        val granted = runCatching { am.requestAudioFocus(r) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return
        request = r
        manager = am
        main.postDelayed(::check, CHECK_MS)
    }

    /** Let go only after a moment of quiet, so messages in a row don't start and stop the music between them. */
    private fun check() {
        if (request == null) return
        quietChecks = if (runCatching { sounding() }.getOrDefault(false)) 0 else quietChecks + 1
        if (quietChecks < QUIET_CHECKS) { main.postDelayed(::check, CHECK_MS); return }
        request?.let { r -> manager?.let { runCatching { it.abandonAudioFocusRequest(r) } } }
        request = null
        manager = null
    }

    private const val CHECK_MS = 400L
    /** About 1.2 s of quiet before the music comes back. */
    private const val QUIET_CHECKS = 3
}
