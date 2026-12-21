package org.bolcr.letmeknow.radio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel

/**
 * The radio's own system service (`com.syu.ms` on FYT units such as this Atoto): the FM and the car's Bluetooth are
 * run by the radio's chip through it, not by Android. Switching its sound source to 0 silences whichever was playing,
 * with no screen opened, and switching back brings it back (confirmed by the pastor, radio 1.0.60).
 *
 * The service speaks AIDL (`com.syu.ipc.*`); the calls are written by hand here, so no copy of those files is needed.
 * The test panel also uses it to watch every part of the service (to find how Google Maps gets the FM lowered).
 */
object Syu {
    private const val TOOLKIT = "com.syu.ipc.IRemoteToolkit"
    private const val MODULE = "com.syu.ipc.IRemoteModule"
    private const val CALLBACK = "com.syu.ipc.IModuleCallback"
    /** The main module: its update 0 is the sound source in use, its cmd 0 switches it (0 = none). */
    const val MAIN = 0
    /** The source the radio switches to by itself when an Android app (ours too) plays sound. */
    const val ANDROID = 10
    /** The FM (seen with the FM playing). */
    const val FM = 1
    private val NOISE = setOf(77, 138, 146)

    private val main = Handler(Looper.getMainLooper())
    private var toolkit: IBinder? = null
    private val modules = HashMap<Int, IBinder>()
    private val listening = HashSet<Int>()
    private var connection: ServiceConnection? = null

    /** The sound source the radio last reported (null until it has). */
    @Volatile var source: Int? = null
        private set
    /** Told (on the main thread) each time the source changes. */
    var onSource: (Int) -> Unit = {}

    val ready: Boolean get() = toolkit != null && source != null

    // ---------------------------------------------------------------- log, for the test panel

    private val log = ArrayDeque<String>()
    var onLog: (String) -> Unit = {}
    /** The last value seen of each update, so only changes are written down. */
    private val seen = HashMap<String, String>()

    private fun note(s: String) {
        main.post {
            log.addLast(s)
            while (log.size > 16) log.removeFirst()
            show()
        }
    }

    fun show() = onLog("Fuente ahora [0]: ${source ?: "?"}\n" + log.joinToString("\n"))

    /** Empties the list (what was already seen stays known, so only new changes show up). */
    fun clear() { log.clear(); show() }

    // ---------------------------------------------------------------- connection

    /** Binds the service (once; Android binds it again by itself if the service restarts) and listens to the source. */
    fun connect(c: Context): String {
        if (toolkit != null) return "Ya conectado."
        if (connection != null) return "Conectando…"
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                toolkit = service
                modules.clear()
                val again = listening.toList().ifEmpty { listOf(MAIN) }
                listening.clear()
                note("Conectado.")
                again.forEach { listen(it) }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                toolkit = null
                modules.clear()
                note("Desconectado.")
            }
        }
        val ok = runCatching {
            c.applicationContext.bindService(Intent("com.syu.ms.toolkit").setPackage("com.syu.ms"), conn, Context.BIND_AUTO_CREATE)
        }.getOrElse { note("Error: ${it.message}"); false }
        if (ok) connection = conn
        return if (ok) "Conectando con com.syu.ms…" else "El radio no dejó conectar con com.syu.ms."
    }

    private fun module(code: Int): IBinder? = modules[code] ?: runCatching {
        val t = toolkit ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(TOOLKIT)
            data.writeInt(code)
            t.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
            reply.readException()
            reply.readStrongBinder()
        } finally { data.recycle(); reply.recycle() }
    }.onFailure { note("Módulo $code: ${it.message}") }.getOrNull()?.also { modules[code] = it }

    /** A listener for module [module]: its updates come here, on one of the service's threads. */
    private fun callback(module: Int) = object : Binder() {
        init { attachInterface(null, CALLBACK) }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            runCatching {
                data.enforceInterface(CALLBACK)
                val what = data.readInt()
                val ints = data.createIntArray()
                val flts = data.createFloatArray()
                val strs = data.createStringArray()
                if (module == MAIN && what == 0 && ints != null && ints.isNotEmpty()) {
                    val s = ints[0]
                    if (s != source) { source = s; main.post { onSource(s) } }
                }
                // Noise that says nothing about sound: touches (77), the app in front (138), a sensor-like counter (146).
                if (module == MAIN && what in NOISE) return true
                val value = listOfNotNull(ints?.joinToString(), flts?.joinToString(), strs?.joinToString()).joinToString(" | ")
                // The app list (main 39) comes one by one: keyed by name, each shows once.
                val listed = module == MAIN && what == 39
                val key = if (listed && strs?.isNotEmpty() == true) "$module:$what/${strs[0]}" else "$module:$what"
                synchronized(seen) {
                    if (seen[key] == value) return true
                    val first = seen[key] == null
                    seen[key] = value
                    if (listed && first) return true
                }
                note((if (module == MAIN) "" else "m$module ") + "[$what] $value")
            }
            return true
        }
    }

    /** Asks module [code] to tell us every update it has (now and when it changes). */
    fun listen(code: Int): String {
        if (code in listening) return "Ya escuchando el módulo $code."
        val m = module(code) ?: return "No hay módulo $code."
        val cb = callback(code)
        var n = 0
        for (u in 0 until 200) runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(MODULE)
                data.writeStrongBinder(cb)
                data.writeInt(u)
                data.writeInt(1)
                m.transact(IBinder.FIRST_CALL_TRANSACTION + 2, data, reply, 0)
                reply.readException()
                n++
            } finally { data.recycle(); reply.recycle() }
        }
        listening += code
        return "Escuchando $n datos del módulo $code."
    }

    /** Sends cmd [cmd] with [values] to module [code]; true if the service took it. */
    fun send(code: Int, cmd: Int, vararg values: Int): Boolean = transact(code, cmd, values, null)

    /** Sends cmd [cmd] with [texts] (and no numbers) to module [code], as the radio's Settings do with names. */
    fun sendText(code: Int, cmd: Int, vararg texts: String): Boolean = transact(code, cmd, null, arrayOf(*texts))

    private fun transact(code: Int, cmd: Int, values: IntArray?, texts: Array<String>?): Boolean {
        val m = module(code) ?: return false
        return runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(MODULE)
                data.writeInt(cmd)
                data.writeIntArray(values)
                data.writeFloatArray(null)
                data.writeStringArray(texts)
                m.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
                reply.readException()
            } finally { data.recycle(); reply.recycle() }
            true
        }.getOrDefault(false)
    }

    /** Switches the sound source ([MAIN] cmd 0). */
    fun setSource(s: Int): Boolean = send(MAIN, 0, s)
}
