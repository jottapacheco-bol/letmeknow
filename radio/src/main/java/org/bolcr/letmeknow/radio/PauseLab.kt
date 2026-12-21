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

    /** One way of sounding over the FM: a kind of sound as Android names it, and the volume it uses. */
    class Way(val name: String, val attributes: AudioAttributes, val stream: Int)

    private fun usage(u: Int, stream: Int, name: String) = Way(name,
        AudioAttributes.Builder().setUsage(u).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(), stream)

    private fun legacy(stream: Int, name: String) = Way(name,
        AudioAttributes.Builder().setLegacyStreamType(stream).build(), stream)

    /** The kinds of sound to try over the FM (without pausing it); the pastor says which ones are heard. */
    val ways = listOf(
        usage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioManager.STREAM_MUSIC, "Navegación"),
        usage(AudioAttributes.USAGE_ALARM, AudioManager.STREAM_ALARM, "Alarma"),
        usage(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioManager.STREAM_VOICE_CALL, "Llamada"),
        usage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE, AudioManager.STREAM_RING, "Timbre"),
        usage(AudioAttributes.USAGE_NOTIFICATION, AudioManager.STREAM_NOTIFICATION, "Notificación"),
        usage(AudioAttributes.USAGE_ASSISTANT, AudioManager.STREAM_MUSIC, "Asistente"),
        usage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioManager.STREAM_ACCESSIBILITY, "Accesibilidad"),
        usage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioManager.STREAM_SYSTEM, "Sistema"),
        usage(AudioAttributes.USAGE_MEDIA, AudioManager.STREAM_MUSIC, "Música"),
        legacy(AudioManager.STREAM_SYSTEM, "Sistema (antiguo)"),
        legacy(AudioManager.STREAM_DTMF, "Teclado de llamada"),
    )

    /** Says «Prueba [n]» as the kind of sound [way], without pausing anything; tells its volume. */
    fun over(n: Int, way: Way, ended: () -> Unit = {}, done: (String) -> Unit) {
        val vol = runCatching { "volumen ${am.getStreamVolume(way.stream)} de ${am.getStreamMaxVolume(way.stream)}" }.getOrDefault("volumen ?")
        Thread {
            val file = CloudVoice(c).say("Prueba $n. ${way.name}.", CloudVoice.MALE)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (file == null) { done("✗ La voz de Google no respondió."); ended(); return@post }
                voice?.release()
                voice = runCatching {
                    MediaPlayer().apply {
                        setAudioAttributes(way.attributes)
                        setDataSource(file.path)
                        setOnCompletionListener { it.release(); if (voice === it) voice = null; ended() }
                        prepare()
                        start()
                    }
                }.getOrNull()
                if (voice == null) ended()
                done(if (voice != null) "Prueba $n (${way.name}) sonando, $vol." else "✗ Prueba $n (${way.name}): no se pudo reproducir.")
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Android's own settings tables (anyone may read them) whose name or value speaks of navigation, GPS or maps:
     * the radio may keep there the list of apps whose sound lowers the FM.
     */
    fun navSettings(): String {
        val words = Regex("(?i)nav|gps|map|waze|mix|duck")
        val out = StringBuilder()
        for (table in listOf("system", "global", "secure")) {
            runCatching {
                c.contentResolver.query(android.net.Uri.parse("content://settings/$table"), arrayOf("name", "value"), null, null, null)?.use { cur ->
                    var n = 0
                    while (cur.moveToNext()) {
                        n++
                        val name = cur.getString(0) ?: continue
                        val value = cur.getString(1) ?: ""
                        if (words.containsMatchIn(name) || words.containsMatchIn(value))
                            out.append("$table: $name = ${value.take(200)}\n")
                    }
                    out.append("($table: $n ajustes leídos)\n")
                }
            }.onFailure { out.append("$table: no se deja leer (${it.message})\n") }
        }
        return out.toString().ifBlank { "No encontré nada." }
    }

    /**
     * Reads (only reads) the radio's own programs looking for where Google Maps and Waze are named: the list of apps
     * whose sound lowers the FM is likely written there. Shows each program, file and the words found around them.
     */
    fun findNaviList(): String {
        val pm = c.packageManager
        val hit = Regex("(?i)waze|apps\\.maps|autonavi|navitel|sygic|navi_?pkg|navipkg|gps_?app|navi_?app|mapapp")
        val out = StringBuilder()
        val apps = pm.getInstalledApplications(0).filter {
            it.packageName.startsWith("com.syu") || it.packageName.contains("launcher") || it.packageName.startsWith("com.fyt")
        }
        for (a in apps) runCatching {
            java.util.zip.ZipFile(a.sourceDir).use { zip ->
                for (e in zip.entries()) {
                    val name = e.name
                    val found = when {
                        name.endsWith(".dex") -> dexStrings(zip.getInputStream(e).readBytes()).filter { hit.containsMatchIn(it) }
                        name.startsWith("assets/") && e.size in 1..200_000 ->
                            String(zip.getInputStream(e).readBytes(), Charsets.ISO_8859_1).lines().filter { hit.containsMatchIn(it) }
                        else -> emptyList()
                    }
                    if (found.isNotEmpty()) {
                        val list = found.distinct()
                        out.append("• ${a.packageName} / $name: ${list.size}\n")
                        // Only the radio's service in detail, and only the words that name Waze or Maps.
                        if (a.packageName == "com.syu.ms")
                            list.filter { it.contains("waze", true) || it.contains("apps.maps", true) }.take(12)
                                .forEach { out.append("   ").append(it.take(120)).append('\n') }
                    }
                }
            }
        }.onFailure { out.append("• ${a.packageName}: no se deja leer\n") }
        return out.toString().ifBlank { "No encontré la lista (revisé ${apps.size} programas del radio)." }
    }

    /**
     * How the radio's service loads its navigation list: the words in its code about that file, any outside path or
     * system property it names (a place for a replacement list), and the names of its list files.
     */
    fun howNaviListLoads(): String {
        val a = runCatching { c.packageManager.getApplicationInfo("com.syu.ms", 0) }.getOrNull() ?: return "No encontré com.syu.ms."
        val about = Regex("(?i)navi_app|property/|app_category")
        val path = Regex("^/(sdcard|data|oem|system|mnt|storage|vendor|product|cache)/\\S*")
        val prop = Regex("^(persist|sys|ro|fyt|syu)\\.[\\w.]*(navi|gps|map|app)[\\w.]*$", RegexOption.IGNORE_CASE)
        val out = StringBuilder()
        return runCatching {
            java.util.zip.ZipFile(a.sourceDir).use { zip ->
                val names = zip.entries().toList().map { it.name }
                out.append("Archivos: ").append(names.filter { it.startsWith("assets/property/") || it.startsWith("assets/app_category/") }
                    .joinToString { it.substringAfterLast('/') }).append("\n")
                val strings = names.filter { it.endsWith(".dex") }.flatMap { dexStrings(zip.getInputStream(zip.getEntry(it)).readBytes()) }.distinct()
                strings.filter { about.containsMatchIn(it) }.take(12).forEach { out.append("código: ").append(it.take(120)).append("\n") }
                strings.filter { path.containsMatchIn(it) }.take(20).forEach { out.append("ruta: ").append(it.take(120)).append("\n") }
                strings.filter { prop.containsMatchIn(it) }.take(12).forEach { out.append("ajuste: ").append(it.take(120)).append("\n") }
            }
            out.toString()
        }.getOrElse { "No se deja leer: ${it.message}" }
    }

    /**
     * The radio's navigation settings: the values of its system properties, the lines of its customer config that
     * speak of navigation, and which of the radio's programs name the chosen navigation app (one of them sets it).
     */
    fun naviProps(): String {
        val out = StringBuilder()
        val get = runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java) }.getOrNull()
        listOf("persist.sys.navi.packagename", "sys.navi.packagename", "ro.fyt.navi_package", "ro.fyt.navi_mix",
            "ro.fyt.navimix_enable", "ro.fyt.nonavi_mix", "ro.syu.naviMix", "ro.fyt.navi_onboot", "sys.app_id").forEach { k ->
            val v = runCatching { get?.invoke(null, k) as? String }.getOrNull()
            out.append("$k = ${if (v.isNullOrEmpty()) "(vacío)" else v}\n")
        }
        runCatching {
            java.io.File("/oem/app/customer_config.properties").readLines()
                .filter { it.contains("navi", true) || it.contains("gps", true) || it.contains("mix", true) }
                .take(10).forEach { out.append("config: ").append(it.take(120)).append('\n') }
        }.onFailure { out.append("config: no se deja leer\n") }
        val who = c.packageManager.getInstalledApplications(0).filter { it.packageName.startsWith("com.syu") || it.packageName.contains("launcher") }
            .filter { a ->
                runCatching {
                    java.util.zip.ZipFile(a.sourceDir).use { zip ->
                        zip.entries().toList().filter { it.name.endsWith(".dex") }
                            .any { e -> dexStrings(zip.getInputStream(e).readBytes()).any { it.contains("navi.packagename") } }
                    }
                }.getOrDefault(false)
            }.map { it.packageName }
        out.append("Lo nombran: ${who.joinToString().ifEmpty { "ninguno" }}\n")
        return out.toString()
    }

    /**
     * Who changes the chosen navigation app (only reads): in the radio's programs that name it, each method that uses
     * that setting, with the other words it uses and what it calls. Shows if there is an order we could send.
     */
    fun whoSetsNavi(): String {
        val want = { s: String -> s.contains("navi.packagename") || s.contains("navi_app") }
        val out = StringBuilder()
        for (pkg in listOf("com.syu.ms", "com.syu.settings", "com.android.launcher6")) runCatching {
            val a = c.packageManager.getApplicationInfo(pkg, 0)
            java.util.zip.ZipFile(a.sourceDir).use { zip ->
                val found = zip.entries().toList().filter { it.name.endsWith(".dex") }
                    .flatMap { Dex.uses(zip.getInputStream(it).readBytes(), want) }
                out.append("• $pkg: ${found.size}\n")
                found.take(6).forEach { out.append("   ").append(it.take(300)).append('\n') }
            }
        }.onFailure { out.append("• $pkg: no se deja leer\n") }
        return out.toString()
    }

    /**
     * The order behind the radio's navigation app page (only reads): what the Settings' setNaviPackageName sends, and
     * in the radio's service who uses the chosen app (callers of aj.b, the reader, and h.d, the setter). Names come
     * from this radio's build of those programs.
     */
    fun naviOrder(): String {
        val out = StringBuilder()
        fun look(pkg: String, match: (Dex.Method) -> Boolean) = runCatching {
            val a = c.packageManager.getApplicationInfo(pkg, 0)
            java.util.zip.ZipFile(a.sourceDir).use { zip ->
                val found = zip.entries().toList().filter { it.name.endsWith(".dex") }
                    .flatMap { Dex.scan(zip.getInputStream(it).readBytes(), match) }
                out.append("• $pkg: ${found.size}\n")
                found.take(8).forEach { out.append("   ").append(it.toString().take(300)).append('\n') }
            }
        }.onFailure { out.append("• $pkg: no se deja leer\n") }
        look("com.syu.settings") { it.name == "setNaviPackageName" }
        look("com.syu.ms") { m -> m.calls.any { it == "aj.b" || it == "h.d" } }
        return out.toString()
    }

    /** Every string in a dex file (its string table). */
    private fun dexStrings(b: ByteArray): List<String> {
        fun u32(o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8) or
            ((b[o + 2].toInt() and 255) shl 16) or ((b[o + 3].toInt() and 255) shl 24)
        if (b.size < 0x70) return emptyList()
        val count = u32(0x38)
        val ids = u32(0x3C)
        val out = ArrayList<String>(count)
        for (i in 0 until count) {
            var o = u32(ids + i * 4)
            // Skip the length (uleb128), then read up to the 0 that ends it.
            while (b[o].toInt() and 0x80 != 0) o++
            o++
            var end = o
            while (end < b.size && b[end].toInt() != 0) end++
            out += String(b, o, end - o, Charsets.UTF_8)
        }
        return out
    }

    fun close() {
        release()
        voice?.release()
        voice = null
    }
}
