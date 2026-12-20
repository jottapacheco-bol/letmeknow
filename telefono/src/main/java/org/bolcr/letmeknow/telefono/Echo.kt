package org.bolcr.letmeknow.telefono

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import java.io.File

/**
 * Plays on the phone what the radio is saying (its voice, or a message's audio), but only while the phone sounds
 * through Bluetooth. With the car's Bluetooth app open the radio mutes its own sound, so the words then come from
 * the phone through the car; with the radio's FM open, the radio's own sound is the one heard. The phone's music
 * goes down while it plays.
 */
object Echo {
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var manager: AudioManager? = null

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun play(c: Context, bytes: ByteArray, type: String) {
        hush()
        if (!Choices.echo(c)) return
        val am = c.getSystemService(AudioManager::class.java) ?: return
        // Not in the car: the phone's own speaker must not start talking.
        val bluetooth = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        }.getOrDefault(false)
        if (!bluetooth || bytes.isEmpty()) return
        val ext = type.substringAfter('/').substringBefore(';').ifBlank { "audio" }
        val file = File(c.cacheDir, "del-radio.$ext")
        val p = MediaPlayer()
        try {
            file.writeBytes(bytes)
            p.setAudioAttributes(attributes)
            p.setDataSource(file.path)
            p.setOnCompletionListener { if (player === it) hush() }
            p.setOnErrorListener { mp, _, _ -> if (player === mp) hush(); true }
            p.prepare()
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener { }
                .build()
            runCatching { am.requestAudioFocus(r) }
            focus = r
            manager = am
            player = p
            p.start()
        } catch (e: Exception) {
            if (player === p) hush() else runCatching { p.release() }
        }
    }

    /** Stops it (the radio stopped reading) and gives the sound back, so the music goes up again. */
    fun hush() {
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }
        player = null
        focus?.let { r -> manager?.let { runCatching { it.abandonAudioFocusRequest(r) } } }
        focus = null
        manager = null
    }
}
