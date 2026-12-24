package org.bolcr.letmeknow.radio

import android.content.Context
import android.content.res.Configuration

/** The radio's choices, kept on the radio. */
object Settings {
    private fun prefs(c: Context) = c.getSharedPreferences("radio", Context.MODE_PRIVATE)


    fun lastPhone(c: Context): String? = prefs(c).getString("last", null)
    fun setLastPhone(c: Context, v: String) = prefs(c).edit().putString("last", v).apply()

    /**
     * What happens when a message arrives, one of three: [VOICE] says "Notificación nueva de …", [SOUND] plays the
     * phone's tone, [NONE] only shows the bubble. Before version 1.0.8 they were two switches.
     */
    const val VOICE = "voice"
    const val SOUND = "sound"
    const val NONE = "none"

    fun arrival(c: Context): String = prefs(c).getString("arrival", null) ?: when {
        prefs(c).getBoolean("announce", false) -> VOICE
        prefs(c).getBoolean("sound", true) -> SOUND
        else -> NONE
    }
    fun setArrival(c: Context, v: String) = prefs(c).edit().putString("arrival", v).apply()

    /** When dragging, how long each bubble waits after the one next to it (0 = all together). Chosen in Ajustes. */
    // 0,2 and 0,3 s were too slow and are no longer offered: those become 0,1 s.
    fun stagger(c: Context): Long = prefs(c).getLong("stagger", 100L).coerceAtMost(100L)
    fun setStagger(c: Context, ms: Long) = prefs(c).edit().putLong("stagger", ms).apply()

    /** The tone when a notification arrives. */
    fun sound(c: Context): Boolean = arrival(c) == SOUND

    /** Say "Notificación nueva de …" when one arrives and is not read whole. */
    fun announce(c: Context): Boolean = arrival(c) == VOICE

    /** How many times each emoji was sent, for the ten shown first in "Rápidas". */
    fun emojiUses(c: Context): Map<String, Int> = try {
        val o = org.json.JSONObject(prefs(c).getString("emojis", "{}"))
        o.keys().asSequence().associateWith { o.optInt(it) }
    } catch (e: Exception) {
        emptyMap()
    }

    fun usedEmoji(c: Context, e: String) {
        val m = emojiUses(c).toMutableMap()
        m[e] = (m[e] ?: 0) + 1
        val o = org.json.JSONObject()
        m.forEach { (k, v) -> o.put(k, v) }
        prefs(c).edit().putString("emojis", o.toString()).apply()
    }

    /** The announcement also says how many unread messages that conversation has. Off by default. */
    fun announceCount(c: Context): Boolean = prefs(c).getBoolean("announceCount", false)
    fun setAnnounceCount(c: Context, v: Boolean) = prefs(c).edit().putBoolean("announceCount", v).apply()

    /** The message's letters: 0.8 to 1.6 times the drawn size (A− and A+). */
    fun textScale(c: Context): Float = prefs(c).getFloat("textScale", 1f)
    fun setTextScale(c: Context, v: Float) =
        prefs(c).edit().putFloat("textScale", (Math.round(v * 10) / 10f).coerceIn(0.8f, 1.6f)).apply()

    /** 0 as the radio (its night mode follows the car's lights), 1 light, 2 dark. */
    fun theme(c: Context): Int = prefs(c).getInt("theme", 0)
    fun setTheme(c: Context, v: Int) = prefs(c).edit().putInt("theme", v).apply()

    fun dark(c: Context): Boolean = when (theme(c)) {
        1 -> false
        2 -> true
        else -> c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }

    /** Where the bubbles were left (dragged), from the top of the screen. */
    fun bubblesY(c: Context): Int = prefs(c).getInt("bubblesY", -1)
    fun setBubblesY(c: Context, v: Int) = prefs(c).edit().putInt("bubblesY", v).apply()
    fun bubblesX(c: Context): Int = prefs(c).getInt("bubblesX", -1)
    fun setBubblesX(c: Context, v: Int) = prefs(c).edit().putInt("bubblesX", v).apply()
    fun bubblesLeft(c: Context): Boolean = prefs(c).getBoolean("bubblesLeft", false)
    fun setBubblesLeft(c: Context, v: Boolean) = prefs(c).edit().putBoolean("bubblesLeft", v).apply()

    /** Compact mode: one bubble for everyone (the newest), with how many conversations wait, instead of one each. */
    fun compact(c: Context): Boolean = prefs(c).getBoolean("compact", false)
    fun setCompact(c: Context, v: Boolean) {
        prefs(c).edit().putBoolean("compact", v).apply()
        // The bubbles are drawn again at once, one or several.
        changed()
    }

    /** The phone's battery on the radio: the bell's ring, the low battery's capsule and what the voice says of it. */
    fun battery(c: Context): Boolean = prefs(c).getBoolean("battery", true)
    fun setBattery(c: Context, v: Boolean) {
        prefs(c).edit().putBoolean("battery", v).apply()
        changed()
    }

    /** Compact mode: the conversations come out above the bell instead of below it. */
    fun spreadUp(c: Context): Boolean = prefs(c).getBoolean("spreadUp", false)
    fun setSpreadUp(c: Context, v: Boolean) = prefs(c).edit().putBoolean("spreadUp", v).apply()

    /** Where the message window was left (moved with the finger), its top-left corner. -1: as drawn. */
    fun panelX(c: Context): Int = prefs(c).getInt("panelX", -1)
    fun panelY(c: Context): Int = prefs(c).getInt("panelY", -1)
    fun setPanelPlace(c: Context, x: Int, y: Int) = prefs(c).edit().putInt("panelX", x).putInt("panelY", y).apply()

    /** Everything silenced until this time (from the radio's screen); [UNTIL_OFF] = until the car is turned off. */
    @Volatile var mutedUntil: Long = 0L
        set(v) { field = v; changed() }
    const val UNTIL_OFF = Long.MAX_VALUE

    fun muted(): Boolean = System.currentTimeMillis() < mutedUntil

    /** One conversation silenced (holding its bubble), until a time. Kept until the car is turned off. */
    private val quiet = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Which conversation a notification is: the chat's own id from the phone, which stays while WhatsApp's title
     * changes ("Sara (4 mensajes)"; with the title, silencing for good and the rest were lost at the next message).
     */
    private fun conversation(n: org.bolcr.letmeknow.shared.Notice) =
        n.pkg + (if (n.work) "@work" else "") + "|" + if (n.chat.isNotEmpty()) "#" + n.chat else n.title.ifBlank { n.key }

    /** How it was named before version 1.0.8, for what was saved then. */
    private fun older(n: org.bolcr.letmeknow.shared.Notice) = n.pkg + (if (n.work) "@work" else "") + "|" + n.title.ifBlank { n.key }

    private fun <T> Map<String, T>.of(n: org.bolcr.letmeknow.shared.Notice): T? = this[conversation(n)] ?: this[older(n)]

    fun muted(n: org.bolcr.letmeknow.shared.Notice): Boolean =
        muted() || conversation(n) in foreverIds || older(n) in foreverIds ||
            (quiet[conversation(n)] ?: 0L) > System.currentTimeMillis()

    /** A conversation silenced for good ("Siempre"), kept on the radio until "Volver a oír". */
    data class Forever(val id: String, val name: String, val app: String)

    @Volatile private var forever: List<Forever> = emptyList()
    @Volatile private var foreverIds: Set<String> = emptySet()

    fun forever(): List<Forever> = forever

    /** Reads the ones silenced for good; once, when the radio's service starts. */
    fun load(c: Context) {
        val arr = try { org.json.JSONArray(prefs(c).getString("forever", "[]")) } catch (e: Exception) { org.json.JSONArray() }
        val list = (0 until arr.length()).map { i ->
            arr.getJSONObject(i).let { Forever(it.optString("id"), it.optString("name"), it.optString("app")) }
        }.filter { it.id.isNotEmpty() }
        forever = list
        foreverIds = list.map { it.id }.toSet()
        voices = flags(c, "voices")
        reads = flags(c, "reads")
        heard = strings(c, "heard")
        ignored = strings(c, "ignored")
    }

    /**
     * The newest message already heard of each conversation, kept after the radio is turned off: the phone shows
     * old notifications again (when the radio connects, when WhatsApp reposts them) and those are not announced.
     */
    private var heard = LinkedHashMap<String, String>()

    private fun mark(n: org.bolcr.letmeknow.shared.Notice): String =
        if (n.newest > 0) "t${n.newest}" else "x" + (n.lines.lastOrNull()?.text ?: n.text)

    /** Whether [n] brings a message not heard before; from now on it counts as heard. */
    fun fresh(c: Context, n: org.bolcr.letmeknow.shared.Notice): Boolean {
        val id = conversation(n)
        val m = mark(n)
        val before = heard[id]
        if (before == m) return false
        val newer = before == null || !before.startsWith("t") || !m.startsWith("t") ||
            n.newest > (before.drop(1).toLongOrNull() ?: 0)
        if (newer) remember(c, mapOf(id to m))
        return newer
    }

    /**
     * "Listo" (or answering) on a conversation: its messages up to now are not shown again on the radio, also after
     * turning it off; only newer ones. Nothing changes on the phone.
     */
    private var ignored = LinkedHashMap<String, String>()

    fun ignore(c: Context, n: org.bolcr.letmeknow.shared.Notice) {
        ignored.remove(conversation(n))
        ignored[conversation(n)] = mark(n)
        while (ignored.size > 300) ignored.remove(ignored.keys.first())
        save(c, "ignored", ignored)
    }

    /** When the newest ignored message of [n]'s conversation was written (0: none, or unknown). */
    fun ignoredTime(n: org.bolcr.letmeknow.shared.Notice): Long =
        ignored[conversation(n)]?.takeIf { it.startsWith("t") }?.drop(1)?.toLongOrNull() ?: 0

    /** Whether [n] brings nothing newer than what was ignored with "Listo". */
    fun ignored(n: org.bolcr.letmeknow.shared.Notice): Boolean {
        val before = ignored[conversation(n)] ?: return false
        val m = mark(n)
        if (before == m) return true
        if (!before.startsWith("t") || !m.startsWith("t")) return false
        return n.newest <= (before.drop(1).toLongOrNull() ?: 0)
    }

    private fun save(c: Context, name: String, map: Map<String, String>) {
        val o = org.json.JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        prefs(c).edit().putString(name, o.toString()).apply()
    }

    private fun strings(c: Context, name: String): LinkedHashMap<String, String> = try {
        val o = org.json.JSONObject(prefs(c).getString(name, "{}"))
        o.keys().asSequence().associateWithTo(LinkedHashMap()) { o.optString(it) }
    } catch (e: Exception) {
        LinkedHashMap()
    }

    /** Everything the phone shows when the radio connects: shown as bubbles, not announced. */
    fun hearAll(c: Context, list: List<org.bolcr.letmeknow.shared.Notice>) {
        remember(c, list.associate { conversation(it) to mark(it) })
    }

    private fun remember(c: Context, marks: Map<String, String>) {
        marks.forEach { (k, v) -> heard.remove(k); heard[k] = v }
        while (heard.size > 300) heard.remove(heard.keys.first())
        save(c, "heard", heard)
    }

    private fun flags(c: Context, name: String): Map<String, Boolean> = try {
        val o = org.json.JSONObject(prefs(c).getString(name, "{}"))
        o.keys().asSequence().associateWith { o.optBoolean(it) }
    } catch (e: Exception) {
        emptyMap()
    }

    private fun saveFlags(c: Context, name: String, map: Map<String, Boolean>) {
        val o = org.json.JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        prefs(c).edit().putString(name, o.toString()).apply()
    }

    private fun saveForever(c: Context, list: List<Forever>) {
        forever = list
        foreverIds = list.map { it.id }.toSet()
        val arr = org.json.JSONArray()
        list.forEach { arr.put(org.json.JSONObject().put("id", it.id).put("name", it.name).put("app", it.app)) }
        prefs(c).edit().putString("forever", arr.toString()).apply()
        changed()
    }

    fun muteForever(c: Context, n: org.bolcr.letmeknow.shared.Notice) {
        val id = conversation(n)
        val app = if (n.work) "${n.app} · Trabajo" else n.app
        saveForever(c, forever.filter { it.id != id && it.id != older(n) } + Forever(id, n.title.ifBlank { n.app }, app))
    }

    fun hearAgain(c: Context, id: String) = saveForever(c, forever.filter { it.id != id })

    /** The voice that reads each conversation: true a woman's, false a man's; the others take [femaleVoice]. */
    @Volatile private var voices: Map<String, Boolean> = emptyMap()

    fun female(c: Context, n: org.bolcr.letmeknow.shared.Notice): Boolean = voices.of(n) ?: femaleVoice(c)

    fun setFemale(c: Context, n: org.bolcr.letmeknow.shared.Notice, female: Boolean) {
        voices = voices + (conversation(n) to female)
        saveFlags(c, "voices", voices)
    }

    /** The conversations read aloud by themselves when a message arrives (chosen one by one); the others are not. */
    @Volatile private var reads: Map<String, Boolean> = emptyMap()

    fun autoRead(n: org.bolcr.letmeknow.shared.Notice): Boolean = reads.of(n) ?: false

    fun setAutoRead(c: Context, n: org.bolcr.letmeknow.shared.Notice, on: Boolean) {
        reads = reads + (conversation(n) to on)
        saveFlags(c, "reads", reads)
    }

    /** The voice for conversations without their own: a man's (Charon, as Levite) unless chosen otherwise. */
    fun femaleVoice(c: Context): Boolean = prefs(c).getBoolean("femaleVoice", false)
    fun setFemaleVoice(c: Context, v: Boolean) = prefs(c).edit().putBoolean("femaleVoice", v).apply()

    fun mute(n: org.bolcr.letmeknow.shared.Notice, until: Long) {
        if (until == 0L) quiet.remove(conversation(n)) else quiet[conversation(n)] = until
        changed()
    }

    /** Forgets silences that ended; true if one did (the bubbles come back). */
    fun tidy(): Boolean {
        val now = System.currentTimeMillis()
        var ended = quiet.entries.removeIf { it.value <= now }
        if (mutedUntil != 0L && mutedUntil <= now) { mutedUntil = 0L; ended = true }
        return ended
    }

    /** Told when a silence starts or ends (the bubbles, the radio's screen). */
    val watchers = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()
    private fun changed() = watchers.forEach { it() }
}
