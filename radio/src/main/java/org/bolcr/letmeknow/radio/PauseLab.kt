package org.bolcr.letmeknow.radio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent

/**
 * A test bench (on the radio's screen) for the ways of pausing the radio's FM so our voice is heard: the pastor
 * tries them one by one and says which works. Each one answers with a line of what it did.
 */
class PauseLab(private val c: Context) {
    private val am = c.getSystemService(AudioManager::class.java)
    private var focus: AudioFocusRequest? = null
    private var voice: MediaPlayer? = null

    /** What is playing on the radio, as Android sees it (needs the "Pausar el video" permission). */
    fun sessions(): String = runCatching {
        val m = c.getSystemService(MediaSessionManager::class.java)
        val list = m.getActiveSessions(ComponentName(c, MediaWatch::class.java))
        if (list.isEmpty()) "Android no ve ninguna app sonando."
        else list.joinToString("\n") { "• ${label(it.packageName)} (${it.packageName}): ${state(it.playbackState?.state)}" }
    }.getOrElse { "Falta el permiso «Pausar el video al abrir un mensaje»." }

    private fun state(s: Int?) = when (s) {
        PlaybackState.STATE_PLAYING -> "sonando"
        PlaybackState.STATE_PAUSED -> "en pausa"
        PlaybackState.STATE_STOPPED -> "detenida"
        null -> "sin estado"
        else -> "estado $s"
    }

    private fun label(pkg: String) = runCatching {
        c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /** 1. Pause or play every app Android sees, through its own controls (like the on-screen widget). */
    fun sessionPause(play: Boolean): String = runCatching {
        val m = c.getSystemService(MediaSessionManager::class.java)
        val list = m.getActiveSessions(ComponentName(c, MediaWatch::class.java)).filter { it.packageName != c.packageName }
        if (list.isEmpty()) return "No hay apps que pausar."
        list.forEach { if (play) it.transportControls.play() else it.transportControls.pause() }
        (if (play) "Play enviado a: " else "Pausa enviada a: ") + list.joinToString { label(it.packageName) }
    }.getOrElse { "Falta el permiso «Pausar el video al abrir un mensaje»." }

    /** 2. The media keys, like the steering wheel's: [code] is KEYCODE_MEDIA_PAUSE, _PLAY or _PLAY_PAUSE. */
    fun key(code: Int, name: String): String = runCatching {
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        "Tecla «$name» enviada."
    }.getOrElse { "La tecla falló: ${it.message}" }

    /** 3. Take the sound like a music app does (the other app should stop), and give it back. */
    fun takeSound(): String {
        release()
        val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener { }
            .build()
        val got = runCatching { am.requestAudioFocus(r) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        focus = r
        return if (got == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "Sonido tomado (Android dijo que sí)." else "Android dijo que no ($got)."
    }

    fun release(): String {
        focus?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        val had = focus != null
        focus = null
        return if (had) "Sonido soltado." else "No había sonido tomado."
    }

    /** 4. Open the car's Bluetooth app (it silences the FM) or the radio's FM app again. */
    fun openBluetooth(): String { CarAudio.open(c); return "Se pidió abrir la app del Bluetooth." }

    fun openRadio(): String {
        val pm = c.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val names = Regex("(?i)^(radio|fm|r[aá]dio\\s*fm|fm\\s*radio)\\b")
        val app = pm.queryIntentActivities(launcher, 0).firstOrNull {
            it.activityInfo.packageName != c.packageName && names.containsMatchIn(it.loadLabel(pm).toString().trim())
        } ?: return "No encontré la app del radio."
        c.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(app.activityInfo.packageName, app.activityInfo.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        return "Se pidió abrir «${app.loadLabel(pm)}» (${app.activityInfo.packageName})."
    }

    /** Says a short sentence the same way LetMeKnow reads, to hear whether it gets through now. */
    fun speak(ended: () -> Unit = {}, done: (String) -> Unit) {
        Thread {
            val file = CloudVoice(c).say("Prueba de LetMeKnow. ¿Me oye?", CloudVoice.MALE)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (file == null) { done("✗ La voz de Google no respondió."); ended(); return@post }
                voice?.release()
                voice = runCatching {
                    MediaPlayer().apply {
                        setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        setDataSource(file.path)
                        setOnCompletionListener { it.release(); if (voice === it) voice = null; ended() }
                        prepare()
                        start()
                    }
                }.getOrNull()
                done(if (voice != null) "Hablando ahora." else "✗ No se pudo reproducir.")
                if (voice == null) ended()
            }
        }.apply { isDaemon = true }.start()
    }

    fun close() {
        release()
        voice?.release()
        voice = null
    }
}
