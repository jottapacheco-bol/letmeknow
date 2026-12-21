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

    /** What the radio sent while something was still playing here: it plays after, in order, never over it. */
    private val waiting = ArrayDeque<Pair<ByteArray, String>>()
    private var app: Context? = null
    /** Two files in turn, so the next one is written while the last one may still be read. */
    private var files = 0

    fun play(c: Context, bytes: ByteArray, type: String) {
        if (!Choices.echo(c)) return
        val am = c.getSystemService(AudioManager::class.java) ?: return
        // Not in the car: the phone's own speaker must not start talking.
        val bluetooth = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        }.getOrDefault(false)
        if (!bluetooth || bytes.isEmpty()) return
        app = c.applicationContext
        // The radio ends its own copy earlier (ours starts later, after the silence): the next one waits its turn.
        if (player != null) { waiting.addLast(bytes to type); return }
        start(c.applicationContext, am, bytes, type)
    }

    private fun start(c: Context, am: AudioManager, bytes: ByteArray, type: String) {
        // The Bluetooth to the car wakes up with the first sound and loses it: silence first, unless it is awake.
        val fresh = focus == null
        if (fresh) {
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener { }
                .build()
            runCatching { am.requestAudioFocus(r) }
            focus = r
            manager = am
            silence = quiet(LEAD_MS + TAIL_MS)?.also { runCatching { it.play() } }
        }
        val ext = type.substringAfter('/').substringBefore(';').ifBlank { "audio" }
        val file = File(c.cacheDir, "del-radio-${files++ % 2}.$ext")
        val p = MediaPlayer()
        try {
            file.writeBytes(bytes)
            p.setAudioAttributes(attributes)
            p.setDataSource(file.path)
            p.setOnCompletionListener { done -> if (player === done) finished(done) }
            p.setOnErrorListener { mp, _, _ -> if (player === mp) finished(mp); true }
            p.prepare()
            player = p
            val mine = turn
            if (fresh) main.postDelayed({ if (mine == turn && player === p) runCatching { p.start() } }, LEAD_MS)
            else p.start()
        } catch (e: Exception) {
            runCatching { p.release() }
            if (player === p) player = null
            next()
        }
    }

    private fun finished(p: MediaPlayer) {
        runCatching { p.release() }
        player = null
        next()
    }

    /** The next one waiting, or, when none is left, the sound is let go a little after the end (the car's Bluetooth cuts the last moment). */
    private fun next() {
        val (bytes, type) = waiting.removeFirstOrNull() ?: run {
            val mine = turn
            main.postDelayed({ if (mine == turn && player == null && waiting.isEmpty()) hush() }, TAIL_MS)
            return
        }
        val c = app ?: return
        val am = manager ?: c.getSystemService(AudioManager::class.java) ?: return
        start(c, am, bytes, type)
    }

    /** Stops it (the radio stopped reading) and gives the sound back, so the music goes up again. */
    fun hush() {
        turn++
        waiting.clear()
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
