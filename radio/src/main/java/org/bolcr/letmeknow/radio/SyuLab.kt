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
 * Test bench for the radio's own system service (`com.syu.ms` on FYT units such as this Atoto): the FM is run by
 * the radio's chip through it, not by Android. Other apps bind it to switch the sound source without opening any
 * screen; this finds out whether we can too, and which numbers mean what on this radio.
 *
 * The service speaks AIDL (`com.syu.ipc.*`); the calls are written by hand here, so no copy of those files is needed.
 */
object SyuLab {
    private const val TOOLKIT = "com.syu.ipc.IRemoteToolkit"
    private const val MODULE = "com.syu.ipc.IRemoteModule"
    private const val CALLBACK = "com.syu.ipc.IModuleCallback"
    /** The main module: its update 0 is the sound source in use, its cmd 0 switches it. */
    const val MAIN = 0

    private val main = Handler(Looper.getMainLooper())
    private var toolkit: IBinder? = null
    private val modules = HashMap<Int, IBinder>()
    private var connection: ServiceConnection? = null

    /** What the service has told us, newest last (a few lines). */
    private val log = ArrayDeque<String>()
    var onLog: (String) -> Unit = {}
    /** The last source number the main module reported. */
    var source: Int? = null
        private set

    /** The last value seen of each update, so only changes are written down. */
    private val seen = HashMap<String, String>()

    private fun note(s: String) {
        main.post {
            log.addLast(s)
            while (log.size > 16) log.removeFirst()
            show()
        }
    }

    private fun show() = onLog("Fuente ahora [0]: ${source ?: "?"}\n" + log.joinToString("\n"))

    /** Empties the list (what was already seen stays known, so only new changes show up). */
    fun clear() { log.clear(); show() }

    /** Binds the service and starts listening to the main module. */
    fun connect(c: Context): String {
        if (toolkit != null) return "Ya conectado."
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                toolkit = service
                note("Conectado: ${runCatching { service?.interfaceDescriptor }.getOrNull()}")
                listen(MAIN, 0 until 200)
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

    private val callback = object : Binder() {
        init { attachInterface(null, CALLBACK) }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            runCatching {
                data.enforceInterface(CALLBACK)
                val what = data.readInt()
                val ints = data.createIntArray()
                val flts = data.createFloatArray()
                val strs = data.createStringArray()
                if (what == 0 && ints != null && ints.isNotEmpty()) source = ints[0]
                val value = listOfNotNull(ints?.joinToString(), flts?.joinToString(), strs?.joinToString()).joinToString(" | ")
                // The app list ([39]) and the like come one by one: keyed by their name, so each shows once.
                val key = if (strs?.isNotEmpty() == true && what == 39) "$what/${strs[0]}" else "$what"
                if (seen[key] != value) {
                    val first = seen[key] == null
                    seen[key] = value
                    if (!(what == 39 && first)) note("[$what] $value")
                }
            }
            return true
        }
    }

    /** Asks the module [code] to tell us each of [updates] (now and when they change). */
    private fun listen(code: Int, updates: IntRange) {
        val m = module(code) ?: return
        var n = 0
        for (u in updates) runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(MODULE)
                data.writeStrongBinder(callback)
                data.writeInt(u)
                data.writeInt(1)
                m.transact(IBinder.FIRST_CALL_TRANSACTION + 2, data, reply, 0)
                reply.readException()
                n++
            } finally { data.recycle(); reply.recycle() }
        }.onFailure { note("Escuchar $u: ${it.message}") }
        note("Escuchando $n datos del módulo $code.")
    }

    /** Sends cmd [cmd] with [values] to module [code]. */
    fun cmd(code: Int, cmd: Int, vararg values: Int): String {
        val m = module(code) ?: return "Primero toque «Conectar»."
        return runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(MODULE)
                data.writeInt(cmd)
                data.writeIntArray(values)
                data.writeFloatArray(null)
                data.writeStringArray(null)
                m.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
                reply.readException()
            } finally { data.recycle(); reply.recycle() }
            "Mandé al módulo $code la orden $cmd con ${values.joinToString()}."
        }.getOrElse { "La orden falló: ${it.message}" }
    }
}
