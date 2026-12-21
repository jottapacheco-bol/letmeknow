package org.bolcr.letmeknow.radio

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper

/**
 * The radio's apps (its FM radio, a music app) keep the speakers to themselves: only Google Maps is heard over them.
 * So, before anything of ours sounds, what is playing on the radio is paused, and once everything is quiet it plays
 * again, the same as pausing the FM by hand. The car's Bluetooth app is left alone: the phone plays our voice through
 * it (and the phone's music only goes down). Seeing what plays needs the permission of [MediaWatch].
 */
object Quiet {
    private val main = Handler(Looper.getMainLooper())
    private val paused = ArrayList<MediaController>()
    private var holding = false
    private var quietChecks = 0

    /** Whether anything of ours is still sounding or about to (set by the overlay). */
    var sounding: () -> Boolean = { false }

    private val bluetooth = Regex("(?i)(bluetooth|a2dp|\\.bt\\b|\\.bt\\.|btmusic|bt_music)")

    /** Something of ours is about to sound. */
    fun hold(c: Context) {
        quietChecks = 0
        if (holding) return
        holding = true
        runCatching {
            val m = c.getSystemService(MediaSessionManager::class.java)
            for (s in m.getActiveSessions(ComponentName(c, MediaWatch::class.java))) {
                if (s.packageName == c.packageName || bluetooth.containsMatchIn(s.packageName)) continue
                if (s.playbackState?.state != PlaybackState.STATE_PLAYING) continue
                s.transportControls.pause()
                paused += s
            }
        }
        main.postDelayed(::check, CHECK_MS)
    }

    /** Plays again only after a moment of quiet, so messages in a row don't start and stop the radio between them. */
    private fun check() {
        if (!holding) return
        quietChecks = if (runCatching { sounding() }.getOrDefault(false)) 0 else quietChecks + 1
        if (quietChecks < QUIET_CHECKS) { main.postDelayed(::check, CHECK_MS); return }
        paused.forEach { runCatching { it.transportControls.play() } }
        paused.clear()
        holding = false
    }

    /** Gives away the paused ones that [take] wants (the window keeps a video paused until it closes). */
    fun handOver(take: (MediaController) -> Boolean): List<MediaController> {
        val mine = paused.filter(take)
        paused.removeAll(mine)
        return mine
    }

    private const val CHECK_MS = 400L
    /** About 1.2 s of quiet before the radio plays again. */
    private const val QUIET_CHECKS = 3
}
