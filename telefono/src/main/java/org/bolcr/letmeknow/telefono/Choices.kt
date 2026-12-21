package org.bolcr.letmeknow.telefono

import android.content.Context

/**
 * Which apps send their notifications to the radio, by [id]: the package for the personal profile, the package
 * and "@work" for the same app in the work profile. WhatsApp (personal) is on from the start.
 */
object Choices {
    private const val FILE = "choices"
    private const val APPS = "apps"
    private const val PAUSED = "paused"
    private const val OPEN_ON_UNLOCK = "open_on_unlock"
    private const val ECHO = "echo"
    const val WORK = "@work"
    val FIRST = setOf("com.whatsapp", "com.whatsapp.w4b")

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun apps(c: Context): Set<String> = prefs(c).getStringSet(APPS, null)?.toSet() ?: FIRST

    fun id(pkg: String, work: Boolean) = if (work) "$pkg$WORK" else pkg

    fun isOn(c: Context, id: String): Boolean = !paused(c) && id in apps(c)

    fun set(c: Context, pkg: String, on: Boolean) {
        val now = apps(c).toMutableSet()
        if (on) now.add(pkg) else now.remove(pkg)
        prefs(c).edit().putStringSet(APPS, now).apply()
    }

    /** Everything stops going to the radio for a while, without losing the list. */
    fun paused(c: Context): Boolean = prefs(c).getBoolean(PAUSED, false)

    fun setPaused(c: Context, p: Boolean) = prefs(c).edit().putBoolean(PAUSED, p).apply()

    /** Unlocking the phone opens the conversation the radio has open (on unless turned off). */
    fun openOnUnlock(c: Context): Boolean = prefs(c).getBoolean(OPEN_ON_UNLOCK, true)

    fun setOpenOnUnlock(c: Context, on: Boolean) = prefs(c).edit().putBoolean(OPEN_ON_UNLOCK, on).apply()

    /** The phone also plays, through Bluetooth only, what the radio says aloud ([Echo]; off unless turned on: the radio lowers the Bluetooth by itself since 1.1.0). */
    fun echo(c: Context): Boolean = prefs(c).getBoolean(ECHO, false)

    fun setEcho(c: Context, on: Boolean) = prefs(c).edit().putBoolean(ECHO, on).apply()
}
