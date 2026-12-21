package org.bolcr.letmeknow.radio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer

/**
 * A test bench (on the radio's screen) for sounding over the radio's FM without stopping it: making LetMeKnow the
 * radio's chosen navigation app (as its hidden Settings page does), then trying kinds of sound the pastor listens to.
 */
class PauseLab(private val c: Context) {
    private val am = c.getSystemService(AudioManager::class.java)
    private var focus: AudioFocusRequest? = null
    private var voice: MediaPlayer? = null

    /** The navigation app the radio has chosen now (its system property), or null when it can't be read. */
    fun naviApp(): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "sys.navi.packagename") as? String
    }.getOrNull()

    fun naviLine(): String = when (val n = naviApp()) {
        null, "" -> "App de navegación del radio: ninguna"
        c.packageName -> "App de navegación del radio: LetMeKnow ✓"
        GOOGLE_MAPS -> "App de navegación del radio: Google Maps"
        else -> "App de navegación del radio: $n"
    }

    /** Makes [pkg] the radio's navigation app: main cmd 9 with its name, what the radio's Settings page sends. */
    fun setNavi(pkg: String): String =
        if (!Syu.ready) "El servicio del radio no está conectado."
        else if (Syu.sendText(Syu.MAIN, NAVI_CMD, pkg)) "Orden mandada."
        else "La orden falló."

    /** One way of sounding over the FM: a kind of sound as Android names it, and the turn it asks for (or none). */
    class Way(val name: String, val usage: Int, val stream: Int, val focus: Int?)

    /** The kinds of sound to try over the FM (without pausing it); the pastor says which ones lower the FM. */
    val ways = listOf(
        Way("Navegación", AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioManager.STREAM_MUSIC, null),
        Way("Navegación, pide bajar", AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK),
        Way("Navegación, pide turno", AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT),
        Way("Música, pide bajar", AudioAttributes.USAGE_MEDIA, AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK),
        Way("Asistente, pide bajar", AudioAttributes.USAGE_ASSISTANT, AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK),
        Way("Notificación", AudioAttributes.USAGE_NOTIFICATION, AudioManager.STREAM_NOTIFICATION, null),
    )

    /** Says «Prueba [n]» as the kind of sound [way], without pausing anything; asks for its turn first if it has one. */
    fun over(n: Int, way: Way, done: (String) -> Unit) {
        val attributes = AudioAttributes.Builder().setUsage(way.usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        Thread {
            val file = CloudVoice(c).say("Prueba $n. ${way.name}.", CloudVoice.MALE)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (file == null) { done("✗ La voz de Google no respondió."); return@post }
                voice?.release()
                release()
                val turn = way.focus?.let { kind ->
                    val r = AudioFocusRequest.Builder(kind).setAudioAttributes(attributes).setOnAudioFocusChangeListener { }.build()
                    focus = r
                    if (runCatching { am.requestAudioFocus(r) }.getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) " (turno dado)" else " (turno negado)"
                } ?: ""
                voice = runCatching {
                    MediaPlayer().apply {
                        setAudioAttributes(attributes)
                        setDataSource(file.path)
                        setOnCompletionListener { it.release(); if (voice === it) voice = null; release() }
                        prepare()
                        start()
                    }
                }.getOrNull()
                if (voice == null) release()
                done(if (voice != null) "Prueba $n (${way.name}) sonando$turn." else "✗ Prueba $n (${way.name}): no se pudo reproducir.")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun release() {
        focus?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        focus = null
    }

    fun close() {
        release()
        voice?.release()
        voice = null
    }

    companion object {
        const val GOOGLE_MAPS = "com.google.android.apps.maps"
        /** The radio service's order (main module) that chooses the navigation app, found in the radio's Settings. */
        private const val NAVI_CMD = 9
    }
}
