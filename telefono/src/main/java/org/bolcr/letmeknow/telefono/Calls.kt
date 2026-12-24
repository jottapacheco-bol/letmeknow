package org.bolcr.letmeknow.telefono

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import org.bolcr.letmeknow.shared.Line
import org.bolcr.letmeknow.shared.Notice
import org.bolcr.letmeknow.shared.Protocol
import java.util.concurrent.Executors

/**
 * Missed calls for the radio, from Android's own call log, so they don't depend on which app shows the calls. One
 * notice per number. The name comes from the contacts; without one, from what the calling app (Truecaller) says in
 * its notification ([named]); without that, the number.
 */
class Calls(private val context: Context, private val named: (number: String, time: Long) -> String?) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var watching = false

    /** What the radio was last told of each caller. */
    private val sent = HashMap<String, String>()
    /** Whom to call for each key, kept after the notice is gone (the radio may still be counting down). */
    private val callers = HashMap<String, Caller>()
    /** Calls some app marked as seen the moment they were missed: that isn't the person having seen them. */
    private val seenAtOnce = HashSet<Long>()

    private class Caller(val number: String, val account: PhoneAccountHandle?)
    private class Missed(val time: Long)

    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = recheck()
    }
    private val check = Runnable { worker.execute { update() } }

    /** Starts watching the call log, once it is allowed. */
    fun start() {
        if (watching || !allowed(context)) return
        watching = runCatching { context.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer) }.isSuccess
        recheck()
    }

    fun stop() {
        main.removeCallbacks(check)
        if (watching) runCatching { context.contentResolver.unregisterContentObserver(observer) }
        watching = false
        worker.shutdown()
    }

    /** The log (or the calling app's notification) changed: a moment later, when both have finished, it is read. */
    fun recheck() {
        main.removeCallbacks(check)
        main.postDelayed(check, SETTLE_MS)
    }

    /** Everything missed and not seen yet, for a radio that just connected. */
    @Synchronized
    fun current(): List<Notice> {
        sent.clear()
        return pending().onEach { sent[it.key] = signature(it) }
    }

    @Synchronized
    private fun update() {
        val now = pending()
        if (Server.radio == null) return
        for (n in now) {
            val s = signature(n)
            if (sent[n.key] == s) continue
            sent[n.key] = s
            Server.send(Protocol.message(Protocol.POST) { put("n", n.toJson()) })
        }
        val keys = now.map { it.key }.toSet()
        for (gone in sent.keys.filter { it !in keys }) {
            sent.remove(gone)
            Server.send(Protocol.message(Protocol.REMOVE) { put("key", gone) })
        }
    }

    private fun signature(n: Notice) = "${n.title}\u0000${n.lines.size}\u0000${n.newest}"

    private fun pending(): List<Notice> {
        if (!allowed(context) || Choices.paused(context)) return emptyList()
        return try { read() } catch (e: Exception) {
            Log.w("LetMeKnow", "Could not read the call log", e)
            emptyList()
        }
    }

    private fun read(): List<Notice> {
        val now = System.currentTimeMillis()
        val missed = LinkedHashMap<String, MutableList<Missed>>()
        val names = HashMap<String, String>()
        // Numbers answered or called back since: nothing is owed to them any more.
        val settled = HashSet<String>()
        context.contentResolver.query(CallLog.Calls.CONTENT_URI, COLUMNS, "${CallLog.Calls.DATE} > ?",
            arrayOf((now - KEEP_MS).toString()), "${CallLog.Calls.DATE} DESC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val shown = c.getInt(2) == CallLog.Calls.PRESENTATION_ALLOWED
                val number = if (shown) c.getString(1).orEmpty() else ""
                val time = c.getLong(3)
                val key = key(number)
                when (c.getInt(4)) {
                    CallLog.Calls.MISSED_TYPE -> {
                        if (key in settled) continue
                        if (c.getInt(5) == 1) {
                            if (now - time < AT_ONCE_MS) seenAtOnce.add(id)
                            if (id !in seenAtOnce) continue
                        }
                        missed.getOrPut(key) { ArrayList() }.add(Missed(time))
                        c.getString(6)?.takeIf { it.isNotBlank() }?.let { names.getOrPut(key) { it } }
                        if (number.isNotEmpty()) callers[key] = Caller(number, account(c.getString(7), c.getString(8)))
                    }
                    CallLog.Calls.BLOCKED_TYPE, CallLog.Calls.VOICEMAIL_TYPE -> Unit
                    else -> settled.add(key)
                }
            }
        }
        return missed.map { (key, calls) -> notice(key, calls, names[key]) }
    }

    private fun notice(key: String, calls: List<Missed>, cached: String?): Notice {
        val number = callers[key]?.number.orEmpty()
        val newest = calls.first().time
        val contact = if (number.isEmpty()) null else contact(number)
        val fromApp = if (contact == null && cached == null && number.isNotEmpty()) named(number, newest) else null
        val title = contact?.first ?: cached ?: fromApp ?: number.ifEmpty { "Número oculto" }
        lastCall = clock(newest) + ", " + when {
            number.isEmpty() -> "número oculto"
            contact != null || cached != null -> "nombre de los contactos"
            fromApp != null -> "nombre de la aplicación de llamadas"
            else -> "sin nombre, solo el número"
        }
        return Notice(
            key = key,
            pkg = "llamadas",
            app = "Teléfono",
            title = title,
            text = "Llamada perdida",
            lines = calls.reversed().map { Line("", "Llamada perdida", it.time) },
            time = newest,
            voice = false,
            canReply = false,
            icon = null,
            photo = contact?.second,
            newest = newest,
            chat = key,
            missed = true,
            canCall = number.isNotEmpty() && granted(context, Manifest.permission.CALL_PHONE),
        )
    }

    private fun clock(time: Long) = java.text.SimpleDateFormat("h:mm a", java.util.Locale("es")).format(java.util.Date(time))

    /** The same person with or without the country's code: the last 8 digits. */
    private fun key(number: String): String {
        val digits = number.filter { it.isDigit() }
        return KEY + digits.takeLast(8).ifEmpty { "oculto" }
    }

    private fun account(component: String?, id: String?): PhoneAccountHandle? {
        val name = component?.let { ComponentName.unflattenFromString(it) } ?: return null
        return id?.takeIf { it.isNotEmpty() }?.let { PhoneAccountHandle(name, it) }
    }

    private fun contact(number: String): Pair<String, Bitmap?>? {
        if (!granted(context, Manifest.permission.READ_CONTACTS)) return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME,
                ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val name = c.getString(0)?.takeIf { it.isNotBlank() } ?: return null
                val photo = c.getString(1)?.let { p ->
                    runCatching { context.contentResolver.openInputStream(Uri.parse(p))?.use { BitmapFactory.decodeStream(it) } }.getOrNull()
                }
                name to photo
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Calls that person back, from the same line they called to. Android itself starts the call. */
    @Synchronized
    fun call(key: String) {
        val who = callers[key] ?: return
        if (!granted(context, Manifest.permission.CALL_PHONE)) return
        val extras = Bundle().apply { who.account?.let { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) } }
        try {
            context.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", who.number, null), extras)
        } catch (e: Exception) {
            Log.w("LetMeKnow", "Could not call back", e)
        }
    }

    /** «En el teléfono»: the phone's list of calls. */
    fun open() {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW).setType(CallLog.Calls.CONTENT_TYPE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w("LetMeKnow", "Could not open the calls", it) }
    }

    companion object {
        /** Every caller's key begins with this. */
        const val KEY = "llamada:"
        private const val SETTLE_MS = 1_500L
        /** Older missed calls are no news for the radio. */
        private const val KEEP_MS = 6 * 60 * 60_000L
        private const val AT_ONCE_MS = 60_000L

        val PERMISSIONS = arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)

        private val COLUMNS = arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.NUMBER_PRESENTATION,
            CallLog.Calls.DATE, CallLog.Calls.TYPE, CallLog.Calls.IS_READ, CallLog.Calls.CACHED_NAME,
            CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME, CallLog.Calls.PHONE_ACCOUNT_ID)

        /** The last missed call and where its name came from, for the main screen. */
        @Volatile var lastCall = ""
            private set

        private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

        /** The log can be read: without it there are no missed calls at all. */
        fun allowed(c: Context) = granted(c, Manifest.permission.READ_CALL_LOG)

        fun allAllowed(c: Context) = PERMISSIONS.all { granted(c, it) }

        private val MISSED = Regex("(?:llamadas?\\s+perdidas?|missed\\s+calls?)(?:\\s+(?:de|from))?", RegexOption.IGNORE_CASE)

        fun saysMissed(s: String) = MISSED.containsMatchIn(s)

        /** The caller's name among a notification's words, without «Llamada perdida de»; null when there is none. */
        fun nameIn(words: List<String>, app: String): String? = words.asSequence()
            .flatMap { it.lineSequence() }
            .map { it.replace(MISSED, "").replace(Regex("\\(\\d+\\)|^\\d+\\s*$"), "").trim(' ', ':', '·', '-', ',', '.') }
            .firstOrNull { s -> s.count { it.isLetter() } >= 2 && s.length <= 60 && !s.equals(app, ignoreCase = true) }
    }
}
