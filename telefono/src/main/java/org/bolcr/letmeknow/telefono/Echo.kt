package org.bolcr.letmeknow.telefono

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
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
    private var silence: AudioTrack? = null
    private val main = Handler(Looper.getMainLooper())
    /** Each play has a number, so a late start or end of an older one does nothing. */
    private var turn = 0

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
            // The car's Bluetooth cuts the last moment: the sound is let go only a little after the end.
            p.setOnCompletionListener { done -> val mine = turn; main.postDelayed({ if (mine == turn && player === done) hush() }, TAIL_MS) }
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
            // The Bluetooth to the car wakes up with the first sound and loses it: silence goes first, then the words.
            silence = quiet(LEAD_MS + TAIL_MS)?.also { runCatching { it.play() } }
            val mine = turn
            main.postDelayed({ if (mine == turn && player === p) runCatching { p.start() } }, LEAD_MS)
        } catch (e: Exception) {
            if (player === p) hush() else runCatching { p.release() }
        }
    }

    /** Stops it (the radio stopped reading) and gives the sound back, so the music goes up again. */
    fun hush() {
        turn++
        silence?.let { runCatching { it.stop() }; runCatching { it.release() } }
        silence = null
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }
        player = null
        focus?.let { r -> manager?.let { runCatching { it.abandonAudioFocusRequest(r) } } }
        focus = null
        manager = null
    }

    /** [ms] of silence, played the same way as the words, so the Bluetooth is awake when they start. */
    private fun quiet(ms: Long): AudioTrack? = runCatching {
        val rate = 16_000
        val bytes = (rate * ms / 1000).toInt() * 2
        AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(bytes)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
            .also { it.write(ByteArray(bytes), 0, bytes) }
    }.getOrNull()

    /** Silence before the words, and how long the sound is kept after them. */
    private const val LEAD_MS = 900L
    private const val TAIL_MS = 1_200L
}
