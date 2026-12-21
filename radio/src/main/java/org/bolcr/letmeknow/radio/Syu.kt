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
 * Its main module's cmd 9 chooses the radio's navigation app (the one whose sound lowers the FM), see [FmWidget].
 *
 * The service speaks AIDL (`com.syu.ipc.*`); the calls are written by hand here, so no copy of those files is needed.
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

    private val main = Handler(Looper.getMainLooper())
    private var toolkit: IBinder? = null
    private val modules = HashMap<Int, IBinder>()
    private var connection: ServiceConnection? = null

    /** The sound source the radio last reported (null until it has). */
    @Volatile var source: Int? = null
        private set
    /** Told (on the main thread) each time the source changes. */
    var onSource: (Int) -> Unit = {}

    val ready: Boolean get() = toolkit != null && source != null

    // ---------------------------------------------------------------- connection

    /** Binds the service (once; Android binds it again by itself if the service restarts) and listens to the source. */
    fun connect(c: Context) {
        if (toolkit != null || connection != null) return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                toolkit = service
                modules.clear()
                listen()
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                toolkit = null
                modules.clear()
            }
        }
        val ok = runCatching {
            c.applicationContext.bindService(Intent("com.syu.ms.toolkit").setPackage("com.syu.ms"), conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (ok) connection = conn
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
    }.getOrNull()?.also { modules[code] = it }

    /** A listener for the main module: its updates come here, on one of the service's threads. */
    private val callback = object : Binder() {
        init { attachInterface(null, CALLBACK) }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            runCatching {
                data.enforceInterface(CALLBACK)
                val what = data.readInt()
                val ints = data.createIntArray()
                if (what == 0 && ints != null && ints.isNotEmpty()) {
                    val s = ints[0]
                    if (s != source) { source = s; main.post { onSource(s) } }
                }
            }
            return true
        }
    }

    /** Asks the main module to tell us its sound source (now and each time it changes). */
    private fun listen() {
        val m = module(MAIN) ?: return
        runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(MODULE)
                data.writeStrongBinder(callback)
                data.writeInt(0)
                data.writeInt(1)
                m.transact(IBinder.FIRST_CALL_TRANSACTION + 2, data, reply, 0)
                reply.readException()
            } finally { data.recycle(); reply.recycle() }
        }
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
