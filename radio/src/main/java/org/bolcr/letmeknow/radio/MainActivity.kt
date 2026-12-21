package org.bolcr.letmeknow.radio

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PorterDuff
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The radio's own screen, used rarely: the two permissions, whether the phone is connected, a test bubble, the look
 * and the sound. Everything else happens in the bubbles.
 */
class MainActivity : Activity() {
    private lateinit var look: Look
    private lateinit var state: TextView
    private val refresh: () -> Unit = { runOnUiThread { paintState() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Crash.install(this)
        Settings.load(this)
        RadioService.start(this)
        RadioService.watchers.add(refresh)
    }

    private val lab by lazy { PauseLab(this) }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FmWidget.ASK) { FmWidget.start(this); build() }
    }

    override fun onDestroy() {
        lab.close()
        // The widget lives on in the background, without a place on this screen.
        FmWidget.view?.let { (it.parent as? ViewGroup)?.removeView(it) }
        RadioService.watchers.remove(refresh)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    private fun build() {
        look = Look(this)
        val bg = if (look.dark) 0xFF0E1014.toInt() else 0xFFEEF0F3.toInt()
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.px(48), look.px(36), look.px(48), look.px(36))
        }
        val head = row()
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_bell)
            setColorFilter(Look.ON_ORANGE, PorterDuff.Mode.SRC_IN)
            background = look.round(Look.ORANGE, 16)
            setPadding(look.px(12), look.px(12), look.px(12), look.px(12))
        }, LinearLayout.LayoutParams(look.px(56), look.px(56)))
        head.addView(text("LetMeKnow", 34f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(16) })
        head.addView(pill("Probar", Look.ORANGE, Look.ON_ORANGE) { RadioService.start(this, RadioService.ACTION_TEST) })
        col.addView(head)

        state = text("", 22f, look.ink, true)
        col.addView(card(state), spaced())
        paintState()

        val overlayOk = AndroidSettings.canDrawOverlays(this)
        col.addView(card(permission("Mostrar burbujas encima de las apps", overlayOk) {
            startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }), spaced())
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        col.addView(card(permission("Micrófono para responder dictando", micOk) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }), spaced())
        // Seeing what plays needs "notification access" on Android; LetMeKnow reads none, it only pauses a video.
        col.addView(card(permission("Pausar el video al abrir un mensaje", MediaWatch.allowed(this)) {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }), spaced())
        col.addView(card(permission("Saber si abrió la app del Bluetooth", FmWidget.usageAllowed(this)) {
            runCatching { startActivity(Intent(AndroidSettings.ACTION_USAGE_ACCESS_SETTINGS)) }
        }), spaced())

        // Everything silenced for a while (one conversation is silenced holding its bubble).
        val quiet = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val muted = Settings.muted()
        val quietHead = row()
        quietHead.addView(ImageView(this).apply {
            setImageResource(if (muted) R.drawable.ic_bell_off else R.drawable.ic_bell)
            setColorFilter(if (muted) Look.PURPLE else look.ink, PorterDuff.Mode.SRC_IN)
        }, LinearLayout.LayoutParams(look.px(34), look.px(34)))
        val left = Settings.mutedUntil - System.currentTimeMillis()
        quietHead.addView(text(when {
            !muted -> "Silenciar todo"
            Settings.mutedUntil == Settings.UNTIL_OFF -> "En silencio hasta apagar el carro"
            else -> "En silencio, ${left / 60_000 + 1} min más"
        }, 22f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(14) })
        if (muted) quietHead.addView(pill("Quitar silencio", Look.ORANGE, Look.ON_ORANGE) { Settings.mutedUntil = 0L; build() })
        quiet.addView(quietHead)
        val times = row()
        listOf(15 to "15 min", 30 to "30 min", 60 to "1 h", 120 to "2 h", -1 to "Hasta apagar").forEachIndexed { i, (m, label) ->
            times.addView(pill(label, look.chip, look.ink) {
                Settings.mutedUntil = if (m < 0) Settings.UNTIL_OFF else System.currentTimeMillis() + m * 60_000L
                build()
            }.apply {
                if (m < 0) {
                    // The radio's font has no power glyph: draw the icon instead.
                    val power = getDrawable(R.drawable.ic_power)!!.mutate()
                    power.setTint(look.ink)
                    power.setBounds(0, 0, look.px(30), look.px(30))
                    text = android.text.SpannableString("  $label").apply {
                        setSpan(android.text.style.ImageSpan(power, android.text.style.DynamicDrawableSpan.ALIGN_BOTTOM), 0, 1, 0)
                    }
                }
            }, LinearLayout.LayoutParams(0, look.px(72), if (m < 0) 1.8f else 1f).apply { if (i < 4) marginEnd = look.px(12) })
        }
        quiet.addView(times, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(14) })
        col.addView(card(quiet), spaced())

        // Conversations silenced for good, each with "Volver a oír". Only when there is one.
        val forever = Settings.forever()
        if (forever.isNotEmpty()) {
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            list.addView(row().apply {
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_infinity)
                    setColorFilter(Look.WORK, PorterDuff.Mode.SRC_IN)
                }, LinearLayout.LayoutParams(look.px(40), look.px(34)))
                addView(text("Silenciados para siempre", 22f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(14) })
            })
            forever.forEach { f ->
                val r = row().apply {
                    background = look.round(look.chip, 20)
                    setPadding(look.px(14), look.px(12), look.px(14), look.px(12))
                }
                r.addView(text(f.name.take(1).uppercase(), 24f, android.graphics.Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    background = look.oval(Look.avatarColor(f.name))
                }, LinearLayout.LayoutParams(look.px(56), look.px(56)))
                r.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(f.name, 22f, look.ink, true).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END })
                    addView(text(f.app, 16f, look.soft, false))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(16); marginEnd = look.px(12) })
                val again = pill("Volver a oír", Look.GREEN, Look.ON_GREEN) {}
                again.setOnClickListener {
                    // A green check, then it leaves the list; from now on it shows and sounds again.
                    again.text = "✓"
                    r.animate().translationX(look.px(120).toFloat()).alpha(0f).setStartDelay(350).setDuration(300)
                        .withEndAction { Settings.hearAgain(this, f.id); build() }.start()
                }
                r.addView(again)
                list.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(12) })
            }
            col.addView(card(list), spaced())
        }

        // The last time the app fell: what went wrong, for a photo.
        Crash.last(this)?.let { what ->
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            box.addView(row().apply {
                val at = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(Crash.at(this@MainActivity)))
                addView(text("La app se cerró ($at)", 22f, Look.RED, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(pill("Borrar", look.chip, look.ink) { Crash.clear(this@MainActivity); build() })
            })
            box.addView(text(what, 14f, look.soft, false).apply { typeface = android.graphics.Typeface.MONOSPACE },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
            col.addView(card(box), spaced())
        }

        col.addView(card(pauseLab()), spaced())

        val looks = row()
        listOf("Como el radio", "Claro", "Oscuro").forEachIndexed { i, name ->
            val on = Settings.theme(this) == i
            looks.addView(pill(name, if (on) look.strong else look.chip, if (on) look.strongInk else look.ink) {
                Settings.setTheme(this, i)
                build()
            }, LinearLayout.LayoutParams(0, look.px(72), 1f).apply { if (i < 2) marginEnd = look.px(12) })
        }
        col.addView(card(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Apariencia", 22f, look.ink, true))
            addView(looks, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(14) })
        }), spaced())

        val size = row()
        val sample = text("Aa", 30f * Settings.textScale(this), look.ink, true)
        size.addView(text("Tamaño del texto", 22f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        size.addView(sample, LinearLayout.LayoutParams(look.px(110), ViewGroup.LayoutParams.WRAP_CONTENT))
        listOf("A−" to -0.1f, "A+" to 0.1f).forEach { (label, by) ->
            size.addView(pill(label, look.chip, look.ink) {
                Settings.setTextScale(this, Settings.textScale(this) + by)
                sample.setTextSize(TypedValue.COMPLEX_UNIT_SP, look.sp(30f * Settings.textScale(this)))
            }, LinearLayout.LayoutParams(look.px(96), look.px(72)).apply { marginStart = look.px(12) })
        }
        col.addView(card(size), spaced())

        // Google's voice: works, or why not (so the pastor can tell what to fix).
        val voiceState = text("", 20f, look.soft, false)
        val voiceRow = row()
        voiceRow.addView(text("Voz de Google", 22f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        voiceRow.addView(pill("Probar la voz", Look.BLUE, Look.ON_BLUE) {
            voiceState.text = "Probando…"
            voiceState.setTextColor(look.soft)
            Thread {
                val voice = if (Settings.femaleVoice(this)) CloudVoice.FEMALE else CloudVoice.MALE
                val ok = CloudVoice(this).say("Hola, soy la voz de LetMeKnow. " + System.currentTimeMillis() % 1000, voice) != null
                runOnUiThread {
                    voiceState.text = if (ok) "✓ Funciona" else "✗ " + (CloudVoice.problem ?: "No respondió")
                    voiceState.setTextColor(if (ok) Look.GREEN else Look.RED)
                }
            }.start()
        })
        // What happens when a message arrives, for all of them.
        col.addView(card(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Al llegar un mensaje", 22f, look.ink, true))
            // One of three: the voice says who, or only the tone, or nothing (the bubble only). Never both sounds.
            val now = Settings.arrival(this@MainActivity)
            listOf(
                Triple(Settings.VOICE, "Anunciar con voz", "«Notificación nueva de Sara. Tiene 3 mensajes sin leer.»"),
                Triple(Settings.SOUND, "Solo el sonido", "El tono del teléfono, sin voz"),
                Triple(Settings.NONE, "Nada", "Solo aparece la burbuja"),
            ).forEach { (id, label, sub) ->
                val icon = when (id) { Settings.VOICE -> R.drawable.ic_chat; Settings.SOUND -> R.drawable.ic_bell; else -> R.drawable.ic_bell_off }
                addView(choiceRow(icon, label, sub, now == id) { Settings.setArrival(this@MainActivity, id); build() },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
                if (id == Settings.VOICE && now == Settings.VOICE) {
                    addView(switchRow(R.drawable.ic_quick, "Decir cuántos mensajes sin leer", Settings.announceCount(this@MainActivity)) { Settings.setAnnounceCount(this@MainActivity, it) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = look.px(56) })
                }
            }
            addView(text("«Leer en voz alta solo» se escoge en cada conversación, con su engranaje. Si se lee solo, no hace falta el anuncio: ya dice de quién es. Con una ventana abierta solo se anuncia, y se lee al cerrarla.", 16f, look.soft, false),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(8) })
        }), spaced())

        // The voice for conversations without their own (each one is chosen holding its bubble).
        val voices = row()
        listOf(false to "Hombre", true to "Mujer").forEachIndexed { i, (female, label) ->
            val on = Settings.femaleVoice(this) == female
            voices.addView(pill(label, if (on) Look.BLUE else look.chip, if (on) Look.ON_BLUE else look.ink) {
                Settings.setFemaleVoice(this, female)
                build()
            }.apply {
                val d = getDrawable(if (female) R.drawable.ic_female else R.drawable.ic_male)!!.mutate()
                d.setTint(if (on) Look.ON_BLUE else look.ink)
                d.setBounds(0, 0, look.px(28), look.px(28))
                text = android.text.SpannableString("  $label").apply {
                    setSpan(android.text.style.ImageSpan(d, android.text.style.DynamicDrawableSpan.ALIGN_BOTTOM), 0, 1, 0)
                }
            }, LinearLayout.LayoutParams(0, look.px(72), 1f).apply { if (i == 0) marginEnd = look.px(12) })
        }
        col.addView(card(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(voiceRow)
            addView(text("Para las conversaciones que no tienen una escogida:", 18f, look.soft, false),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(12) })
            addView(voices, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
            addView(voiceState, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        }), spaced())
        CloudVoice.problem?.let { voiceState.text = "✗ $it"; voiceState.setTextColor(Look.RED) }

        // When dragging the bubbles, how far behind each one follows the one next to it.
        val steps = row()
        listOf(0L to "Juntas", 100L to "0,1 s", 200L to "0,2 s", 300L to "0,3 s").forEachIndexed { i, (ms, label) ->
            val on = Settings.stagger(this) == ms
            steps.addView(pill(label, if (on) Look.ORANGE else look.chip, if (on) Look.ON_ORANGE else look.ink) {
                Settings.setStagger(this, ms)
                build()
            }, LinearLayout.LayoutParams(0, look.px(72), 1f).apply { if (i > 0) marginStart = look.px(12) })
        }
        col.addView(card(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Al arrastrar las burbujas", 22f, look.ink, true))
            addView(text("Cuánto tarda cada una en seguir a la de al lado:", 18f, look.soft, false),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(8) })
            addView(steps, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        }), spaced())

        val address = EditText(this).apply {
            setText(Settings.phoneAddress(this@MainActivity))
            hint = "Se busca solo"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, look.sp(22f))
            setTextColor(look.ink)
            setHintTextColor(look.soft)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setOnFocusChangeListener { _, has -> if (!has) Settings.setPhoneAddress(this@MainActivity, text.toString()) }
        }
        col.addView(card(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Dirección del teléfono (solo si no lo encuentra)", 20f, look.soft, false))
            addView(address)
        }), spaced())

        setContentView(ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(col)
        })
    }

    override fun onPause() {
        super.onPause()
        currentFocus?.clearFocus()
    }

    private fun paintState() {
        if (!::state.isInitialized) return
        val phone = RadioService.phone
        state.text = if (phone != null) "●  Teléfono conectado ($phone)" else "○  Buscando el teléfono en el Wi-Fi…"
        state.setTextColor(if (phone != null) Look.GREEN else look.soft)
    }

    private fun permission(label: String, ok: Boolean, ask: () -> Unit): View {
        val r = row()
        r.addView(text(label, 22f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (ok) r.addView(text("✓ Listo", 22f, Look.GREEN, true))
        else r.addView(pill("Dar permiso", Look.BLUE, Look.ON_BLUE, ask))
        return r
    }

    private fun card(v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = look.round(if (look.dark) 0xFF181C22.toInt() else 0xFFFFFFFF.toInt(), 24, stroke = true)
        setPadding(look.px(26), look.px(22), look.px(26), look.px(22))
        addView(v)
    }

    /** Test bench: ways of pausing the FM so our voice is heard (see [PauseLab]). */
    private fun pauseLab(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(text("Pruebas del sonido", 22f, look.ink, true))
        // The screen is built again when the pastor comes back: what a test wrote stays.
        val result = text(testLog, 20f, look.ink, false)
        val playing = text(lab.sessions(), 18f, look.soft, false)
        fun line(vararg buttons: Pair<String, () -> String>) {
            val r = row()
            buttons.forEachIndexed { i, (label, act) ->
                r.addView(pill(label, look.chip, look.ink) {
                    result.text = act()
                    playing.postDelayed({ playing.text = lab.sessions() }, 600)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = look.px(12) })
            }
            box.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(12) })
        }
        // Ways of sounding over the FM without pausing it: one button per kind of sound.
        box.addView(text("Sonar encima del FM", 20f, look.ink, true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(14) })
        box.addView(text("Ponga el FM, toque cada prueba y anote cuáles se oyen encima del FM.", 18f, look.soft, false))
        val heard = text("", 20f, look.ink, false)
        lab.ways.withIndex().chunked(2).forEach { pair ->
            line(*pair.map { (i, way) ->
                "${i + 1}. ${way.name}" to {
                    heard.text = "Preparando la prueba ${i + 1}…"
                    lab.over(i + 1, way) { heard.text = it }
                    result.text.toString()
                }
            }.toTypedArray())
        }
        box.addView(heard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        // Plays the FM again between tests: pressing the widget sends the radio to its own screen, so this one comes
        // back on top a moment later.
        line("▶ Volver a poner el FM" to {
            if (FmWidget.playing() == true) "El FM ya está sonando."
            else if (!FmWidget.press()) "No encontré el botón del FM."
            else {
                val app = applicationContext
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    runCatching {
                        app.startActivity(Intent(app, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                    }
                }, 1_500)
                "FM puesto."
            }
        })
        // What the widget's ▶/⏸ sends, and sending it straight (without touching the widget, so nothing opens).
        line("¿Qué orden manda ▶/⏸?" to { heard.text = FmWidget.orderInfo(); result.text.toString() })
        line("Mandar la orden directo" to { heard.text = FmWidget.sendOrder(); result.text.toString() })
        // The radio's own service (com.syu.ms): switching the sound source there, with no screen opened.
        box.addView(text("Servicio del radio", 20f, look.ink, true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(20) })
        box.addView(text("Con el FM sonando: «Escuchar todo el servicio», «Borrar registro», haga hablar a Google Maps y vea qué cambia.", 18f, look.soft, false))
        val syuLog = text("", 18f, look.ink, false)
        Syu.onLog = { syuLog.text = it }
        // Coming back from another app (Google Maps), what was noted meanwhile shows again.
        if (Syu.source != null) Syu.show()
        val number = EditText(this).apply {
            hint = "Número"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, look.sp(22f))
            setTextColor(look.ink)
            setHintTextColor(look.soft)
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
        }
        var before: Int? = null
        line("Conectar" to { syuLog.text = Syu.connect(this); result.text.toString() },
            "Borrar registro" to { Syu.clear(); result.text.toString() })
        line("Escuchar todo el servicio" to {
            syuLog.text = (1..12).joinToString("\n") { Syu.listen(it) }
            result.text.toString()
        })
        box.addView(number, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        line("Fuente = número" to {
            val n = number.text.toString().toIntOrNull()
            if (n == null) syuLog.text = "Escriba un número."
            else { if (before == null) before = Syu.source; heard.text = Syu.cmd(Syu.MAIN, 0, n) }
            result.text.toString()
        }, "Volver a la de antes" to {
            val b = before
            heard.text = if (b == null) "No hay fuente anotada." else Syu.cmd(Syu.MAIN, 0, b).also { before = null }
            result.text.toString()
        })
        // Google Maps gets the FM lowered (not paused) with main [111] = 1 while it speaks: the same order from us?
        line("Probar bajar el FM" to {
            val sent = Syu.send(Syu.MAIN, 111, 1)
            heard.text = if (sent) "Mandé 111 = 1. Hablando…" else "Primero toque «Conectar»."
            if (sent) lab.over(1, lab.ways[0], ended = {
                Syu.send(Syu.MAIN, 111, 0)
                heard.text = heard.text.toString() + "\nTerminó: mandé 111 = 0."
            }) { heard.text = "Mandé 111 = 1. " + it }
            result.text.toString()
        })
        fun field(h: String) = EditText(this).apply {
            hint = h
            setTextSize(TypedValue.COMPLEX_UNIT_SP, look.sp(22f))
            setTextColor(look.ink)
            setHintTextColor(look.soft)
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
        }
        val order = field("Orden")
        val value = field("Valor")
        box.addView(row().apply {
            addView(order, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(value, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(12) })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        val found = text("", 18f, look.ink, false)
        line("Buscar ajustes de navegación" to { found.text = lab.navSettings(); result.text.toString() })
        line("Buscar la lista de Maps y Waze" to {
            found.text = "Buscando… (puede tardar unos segundos)"
            Thread { val r = lab.findNaviList(); found.post { found.text = r } }.start()
            result.text.toString()
        })
        line("¿Cómo carga la lista?" to {
            found.text = "Buscando…"
            Thread { val r = lab.howNaviListLoads(); found.post { found.text = r } }.start()
            result.text.toString()
        })
        line("Leer ajustes de navegación del radio" to {
            found.text = "Leyendo…"
            Thread { val r = lab.naviProps(); found.post { found.text = r } }.start()
            result.text.toString()
        })
        line("¿Quién cambia la app de navegación?" to {
            found.text = "Buscando… (puede tardar unos segundos)"
            Thread { val r = lab.whoSetsNavi(); found.post { found.text = r } }.start()
            result.text.toString()
        })
        line("¿Qué orden escoge la navegación?" to {
            found.text = "Buscando… (puede tardar unos segundos)"
            Thread { val r = lab.naviOrder(); found.post { found.text = r } }.start()
            result.text.toString()
        })
        box.addView(found)
        line("Mandar orden" to {
            val o = order.text.toString().toIntOrNull()
            val v = value.text.toString().toIntOrNull()
            heard.text = if (o == null || v == null) "Escriba la orden y el valor." else Syu.cmd(Syu.MAIN, o, v)
            result.text.toString()
        })
        box.addView(syuLog, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        box.addView(row().apply {
            addView(text("Qué suena ahora", 20f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(pill("Ver", look.chip, look.ink) { playing.text = lab.sessions() })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(14) })
        box.addView(playing)
        box.addView(text("Pausar el radio: ponga el FM, toque un botón y luego «Hablar» para ver si se oye.", 18f, look.soft, false),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(14) })
        line("1. Pausar apps" to { lab.sessionPause(play = false) }, "1. Play apps" to { lab.sessionPause(play = true) })
        line("2. Tecla pausa" to { lab.key(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, "pausa") },
            "2. Tecla play" to { lab.key(android.view.KeyEvent.KEYCODE_MEDIA_PLAY, "play") })
        line("3. Tecla play/pausa" to { lab.key(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "play/pausa") })
        line("4. Tomar el sonido" to { lab.takeSound() }, "4. Soltarlo" to { lab.release() })
        line("5. Abrir Bluetooth" to { lab.openBluetooth() }, "5. Abrir radio" to { lab.openRadio() })
        // The FM's own widget, kept here: read its buttons and press them.
        box.addView(text("Widget del radio", 20f, look.ink, true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(20) })
        FmWidget.start(this)?.let { w ->
            (w.parent as? ViewGroup)?.removeView(w)
            box.addView(w, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(300)).apply { topMargin = look.px(10) })
        } ?: box.addView(text("Escoja el widget del radio:", 18f, look.soft, false))
        FmWidget.providers(this).take(4).forEach { p ->
            box.addView(pill("Usar: " + FmWidget.name(this, p), look.chip, look.ink) {
                val (id, ok) = FmWidget.bind(this, p)
                if (ok) { FmWidget.start(this); build() }
                else runCatching { startActivityForResult(FmWidget.askIntent(id, p), FmWidget.ASK) }
                    .onFailure { result.text = "El radio no deja usar widgets: ${it.message}" }
            }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, look.sp(16f)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        }
        line("Leer botones" to { FmWidget.buttons() }, "¿Suena el FM?" to { FmWidget.state() })
        line("Prueba: abrir Bluetooth" to {
            // Opens the Bluetooth app from here (no home screen in between), then reads the widget, asks it to
            // refresh and reads it again; the lines stay written here for when the pastor comes back.
            val log = StringBuilder()
            fun note(s: String) { log.append(s).append('\n'); testLog = log.toString(); result.text = testLog }
            fun read() = when (FmWidget.playing()) { true -> "⏸"; false -> "▶"; null -> "?" }
            note("Antes: el widget dice " + read())
            lab.openBluetooth()
            playing.postDelayed({
                note("Con el Bluetooth abierto (3 s): " + read() + " — " + FmWidget.state())
            }, 3_000)
            "Abriendo el Bluetooth…"
        })
        line("Tocar ▶/⏸" to { if (FmWidget.press()) "Toqué el botón del centro." else "No encontré el botón del centro." })
        box.addView(pill("Hablar", Look.BLUE, Look.ON_BLUE) { result.text = "Preparando la voz…"; lab.speak { result.text = it } },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(16) })
        box.addView(result, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(10) })
        return box
    }

    private fun spaced() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = look.px(18) }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun text(s: String, sp: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, look.sp(sp))
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun pill(s: String, fill: Int, ink: Int, onClick: () -> Unit) = text(s, 22f, ink, true).apply {
        gravity = Gravity.CENTER
        background = look.round(fill, 20, stroke = fill == look.chip)
        setPadding(look.px(26), look.px(16), look.px(26), look.px(16))
        setOnClickListener { onClick() }
    }

    /** A line with an icon, words and the green switch, like the ones in the bubbles' window. */
    /** One of several choices: a round mark (filled orange when chosen), its icon, the name and a line below. */
    private fun choiceRow(res: Int, label: String, sub: String, on: Boolean, choose: () -> Unit): View {
        val r = row().apply {
            setPadding(look.px(18), look.px(14), look.px(18), look.px(14))
            background = if (on) look.round(android.graphics.Color.argb(26, 255, 138, 76), 20).apply { setStroke(look.px(2), Look.ORANGE) }
                else look.round(look.chip, 20, stroke = true)
            setOnClickListener { choose() }
        }
        val mark = android.widget.FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setStroke(look.px(3), if (on) Look.ORANGE else look.soft)
            }
            if (on) addView(View(this@MainActivity).apply { background = look.oval(Look.ORANGE) },
                android.widget.FrameLayout.LayoutParams(look.px(18), look.px(18), Gravity.CENTER))
        }
        r.addView(mark, LinearLayout.LayoutParams(look.px(36), look.px(36)))
        r.addView(ImageView(this).apply {
            setImageResource(res)
            setColorFilter(look.ink, PorterDuff.Mode.SRC_IN)
        }, LinearLayout.LayoutParams(look.px(30), look.px(30)).apply { marginStart = look.px(16) })
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(label, 20f, look.ink, true))
        words.addView(text(sub, 15f, look.soft, false))
        r.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(14) })
        return r
    }

    private fun switchRow(res: Int, label: String, on: Boolean, change: (Boolean) -> Unit): View {
        val r = row().apply { setPadding(0, look.px(10), 0, look.px(10)) }
        r.addView(ImageView(this).apply {
            setImageResource(res)
            setColorFilter(look.ink, PorterDuff.Mode.SRC_IN)
        }, LinearLayout.LayoutParams(look.px(32), look.px(32)))
        r.addView(text(label, 20f, look.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = look.px(16) })
        val track = android.widget.FrameLayout(this)
        val knob = View(this).apply { background = look.oval(android.graphics.Color.WHITE) }
        track.addView(knob, android.widget.FrameLayout.LayoutParams(look.px(36), look.px(36), Gravity.CENTER_VERTICAL))
        var state = on
        fun paint(animate: Boolean) {
            track.background = look.round(if (state) Look.GREEN else look.off, 22)
            val x = if (state) look.px(36).toFloat() else look.px(4).toFloat()
            if (animate) knob.animate().translationX(x).setDuration(160).start() else knob.translationX = x
        }
        paint(false)
        r.addView(track, LinearLayout.LayoutParams(look.px(76), look.px(44)))
        r.setOnClickListener { state = !state; change(state); paint(true) }
        return r
    }

    companion object {
        /** What the last automatic test wrote, kept while the radio is on. */
        private var testLog = ""
    }
}
