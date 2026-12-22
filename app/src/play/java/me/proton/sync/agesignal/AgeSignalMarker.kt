package me.proton.sync.agesignal

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences

/**
 * All the app keeps of the age signal, as two plain preferences: when Google Play was asked for it (0 = not yet) and when
 * the app last looked whether that is due. Never the answer. Neither is in a settings backup (BackupSettings lists what is).
 */
internal object AgeSignalMarker {

    fun askedMs(prefs: SharedPreferences): Long = prefs.getLong(SyncPreferences.KEY_AGE_SIGNAL_ASKED, 0L)

    fun lastCheckMs(prefs: SharedPreferences): Long = prefs.getLong(SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK, 0L)

    fun noteCheck(prefs: SharedPreferences, nowMs: Long) =
        prefs.edit().putLong(SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK, nowMs).apply()

    fun noteAsked(prefs: SharedPreferences, nowMs: Long) =
        prefs.edit().putLong(SyncPreferences.KEY_AGE_SIGNAL_ASKED, nowMs).apply()

    /** Debug builds: as a new install. */
    fun forget(prefs: SharedPreferences) =
        prefs.edit().remove(SyncPreferences.KEY_AGE_SIGNAL_ASKED).remove(SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK).apply()
}
