package org.bolcr.letmeknow.shared

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * What the phone and the radio say to each other over the phone's Wi-Fi: one JSON object per line, over one TCP
 * connection that the radio opens to the phone.
 *
 * Phone to radio: `hello`, `all` (every notification shown now, after hello), `post` (a new or changed one),
 * `remove` (it was read or dismissed on the phone), `pong`. Version 2 adds to a notification the picture, video
 * frame or audio that came in it (`media`, `video`, `length`, `audio`, `audioType`) and whether it came from the
 * work profile (`work`); an older radio ignores them. Version 4 adds `newest`, when the newest message was written,
 * so the radio announces only messages it hasn't heard yet. Version 5 adds `chat`, the app's own name for the chat,
 * which stays the same while the title changes ("Sara (4 mensajes)"). Version 6: each line has its time (`t`), the
 * notification says whether it can be marked as read (`read`), and the radio may ask `markread`.
 * Radio to phone: `hello`, `open` (do what touching the notification on the phone does), `reply` (answer the chat
 * with a text, dictated or quick), `ping`. Version 7: the radio says which conversation its window shows (`window`,
 * `key` empty when none); when the phone is unlocked with one shown, the phone opens it and says `opened`.
 * Version 9: the radio sends what it says aloud (`play`, `audio` base64 and `type`) and `hush` when it stops; the
 * phone plays it too while it sounds through Bluetooth, since the car mutes the radio's own sound in its Bluetooth app.
 * Version 10: the phone says its battery (`battery`, `level` 0 to 100 and `charging`) after `all` and when it changes,
 * and its missed calls come as notifications with `missed` (and `cancall`); the radio asks `call` to call one back.
 */
object Protocol {
    /** The phone listens here. */
    const val PORT = 47800
    /** How the phone is announced on the network (NSD / mDNS). */
    const val SERVICE_TYPE = "_letmeknow._tcp."
    const val SERVICE_NAME = "LetMeKnow"
    const val VERSION = 10

    /** The radio pings this often, and gives up on a connection that said nothing for [SILENT_MS]. */
    const val PING_MS = 10_000L
    const val SILENT_MS = 30_000L

    const val HELLO = "hello"
    const val ALL = "all"
    const val POST = "post"
    const val REMOVE = "remove"
    /** The phone's own notification tone (`sound`, base64, and `name`), sent after `all`; the radio plays it on arrival. */
    const val TONE = "tone"
    const val OPEN = "open"
    const val REPLY = "reply"
    /** Radio to phone: press the notification's "Marcar como leído" (version 6). */
    const val MARK_READ = "markread"
    /** Phone to radio: the phone was just unlocked; the radio presses «En el teléfono» if a conversation is open (version 8). */
    const val UNLOCKED = "unlocked"
    /** Radio to phone: play this too (`audio`, base64; `type`), in case the car is on its Bluetooth app (version 9). */
    const val PLAY = "play"
    /** Radio to phone: stop what [PLAY] started (version 9). */
    const val HUSH = "hush"
    /** Phone to radio: its battery, `level` (0 to 100) and `charging` (version 10). */
    const val BATTERY = "battery"
    /** Radio to phone: call back the missed call `key` (version 10). */
    const val CALL = "call"
    const val PING = "ping"
    const val PONG = "pong"

    fun message(type: String, build: JSONObject.() -> Unit = {}): String =
        JSONObject().put("t", type).apply(build).toString()
}

/** One line of a conversation (WhatsApp sends the last few messages of a chat in one notification). */
/** One message of a chat: who, what, and when it was written by the phone's clock (0 if unknown; version 6). */
data class Line(val sender: String, val text: String, val time: Long = 0)

/** A notification as the radio shows it. */
data class Notice(
    /** The phone's key for it: the same chat keeps the same key while new messages come. */
    val key: String,
    val pkg: String,
    val app: String,
    val title: String,
    val text: String,
    val lines: List<Line>,
    val time: Long,
    /** A voice message: the notification has no audio, only says it is one. */
    val voice: Boolean,
    /** The app lets answer from the notification (WhatsApp's "Responder"). */
    val canReply: Boolean,
    val icon: Bitmap?,
    /** The contact's photo, when the app gives one. */
    val photo: Bitmap?,
    /** A picture that came in the message, or the first frame of a video (version 2). */
    val media: Bitmap? = null,
    /** [media] is a video; [length] is how long it lasts, like "0:24", when known. */
    val video: Boolean = false,
    val length: String = "",
    /** A voice or audio message that came inside the notification, to play on the radio. */
    val audio: ByteArray? = null,
    val audioType: String = "",
    /** It came from the phone's work profile (version 2). */
    val work: Boolean = false,
    /**
     * When the newest message of it was written, by the phone's clock (version 4): the same when the app shows the
     * notification again without anything new. 0 if unknown.
     */
    val newest: Long = 0,
    /** The app's own id of the chat (its conversation shortcut or tag; version 5), empty if it gives none. */
    val chat: String = "",
    /** The app lets mark it as read from the notification (WhatsApp's "Marcar como leído"; version 6). */
    val canRead: Boolean = false,
    /** Missed calls of one person, one line each (version 10). */
    val missed: Boolean = false,
    /** The phone can call that person back: the number isn't hidden and it is allowed (version 10). */
    val canCall: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("key", key)
        .put("pkg", pkg)
        .put("app", app)
        .put("title", title)
        .put("text", text)
        .put("lines", JSONArray().apply { lines.forEach { put(JSONObject().put("s", it.sender).put("x", it.text).apply { if (it.time > 0) put("t", it.time) }) } })
        .put("time", time)
        .put("voice", voice)
        .put("reply", canReply)
        .apply {
            icon?.let { put("icon", Images.encode(it)) }
            photo?.let { put("photo", Images.encode(it)) }
            media?.let { put("media", Images.encode(it, photo = true)) }
            if (video) put("video", true)
            if (work) put("work", true)
            if (newest > 0) put("newest", newest)
            if (chat.isNotEmpty()) put("chat", chat)
            if (canRead) put("read", true)
            if (missed) put("missed", true)
            if (canCall) put("cancall", true)
            if (length.isNotEmpty()) put("length", length)
            audio?.let { put("audio", Base64.encodeToString(it, Base64.NO_WRAP)).put("audioType", audioType) }
        }

    companion object {
        fun fromJson(o: JSONObject): Notice {
            val lines = o.optJSONArray("lines")
            return Notice(
                key = o.getString("key"),
                pkg = o.optString("pkg"),
                app = o.optString("app"),
                title = o.optString("title"),
                text = o.optString("text"),
                lines = (0 until (lines?.length() ?: 0)).map {
                    val l = lines!!.getJSONObject(it)
                    Line(l.optString("s"), l.optString("x"), l.optLong("t"))
                },
                time = o.optLong("time", System.currentTimeMillis()),
                voice = o.optBoolean("voice"),
                canReply = o.optBoolean("reply"),
                icon = Images.decode(o.optString("icon")),
                photo = Images.decode(o.optString("photo")),
                media = Images.decode(o.optString("media")),
                video = o.optBoolean("video"),
                length = o.optString("length"),
                audio = o.optString("audio").takeIf { it.isNotEmpty() }?.let {
                    try { Base64.decode(it, Base64.DEFAULT) } catch (e: IllegalArgumentException) { null }
                },
                audioType = o.optString("audioType"),
                work = o.optBoolean("work"),
                newest = o.optLong("newest"),
                chat = o.optString("chat"),
                canRead = o.optBoolean("read"),
                missed = o.optBoolean("missed"),
                canCall = o.optBoolean("cancall"),
            )
        }
    }
}

object Images {
    /** Icons go as PNG (sharp edges); [photo]s as JPEG, much smaller over the Wi-Fi. */
    fun encode(b: Bitmap, photo: Boolean = false): String {
        val out = ByteArrayOutputStream()
        if (photo) b.compress(Bitmap.CompressFormat.JPEG, 82, out) else b.compress(Bitmap.CompressFormat.PNG, 100, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun decode(s: String?): Bitmap? {
        if (s.isNullOrEmpty()) return null
        return try {
            val bytes = Base64.decode(s, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
