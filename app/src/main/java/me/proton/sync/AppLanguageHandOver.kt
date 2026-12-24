package me.proton.sync

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import android.os.Build
import androidx.preference.PreferenceManager

/**
 * The language picked in the app's Language row, between starts of the app (2.2.3).
 *
 * Android 13 and later keep an app's own language themselves, and AppCompat hands the Language row's choice to them.
 * Android 12 and older have no such store: AppCompat keeps the choice in a record of its own ([RECORD_FILE]) only with
 * the autoStoreLocales opt-in (AppLocalesMetadataHolderService in AndroidManifest.xml), and without it the app fell back
 * to the phone's language whenever its process ended. SyncPreferences.KEY_APP_LANGUAGE_TAG is the copy a settings backup
 * carries, which the Language row and a restore write next to AppCompat's. Start-up applies it on Android 12 and older
 * only, and only where it differs from AppCompat's record ([keepEarlierPick]); on Android 13 and later never, since
 * Android holds the language there and can change it in its own settings.
 *
 * The opt-in does one more thing, on Android 13 and later (AppCompat 1.7.0 and 1.8.0, AppCompatDelegate.syncLocalesToFramework):
 * the first time an activity starts with it, AppCompat hands its own record to Android, on a thread of its own, unless
 * Android already holds a language for the app. It asks Android through an activity it has registered, and the first
 * activity registers only in its onCreate, after that thread has started. When the thread is quicker it finds none,
 * reads "no language", and writes its record over the user's language. [protect] runs before any activity and settles
 * the hand-over itself, marking it done the way AppCompat does (the service enabled), whenever AppCompat's could only do
 * harm: when Android holds a language, and when there is no record to hand over (a record exists only after Android 12
 * or older ran 2.2.3 or later). Only a record kept on Android 12 before the phone was updated is left to AppCompat's
 * hand-over, with no language held yet, as intended.
 */
internal object AppLanguageHandOver {

    /** Where the opt-in is declared; its enabled state is AppCompat's mark that the hand-over is done. */
    const val HOLDER_SERVICE = "androidx.appcompat.app.AppLocalesMetadataHolderService"

    /**
     * AppCompat's own record of the language, in the app's files directory: written on Android 12 and older only, once
     * the opt-in is declared (androidx.core's AppLocalesStorageHelper, restricted to the library, so its name is copied;
     * AppLanguageKeptTest compares the two). Choosing "Auto" deletes it. [protect] asks whether it exists.
     */
    const val RECORD_FILE = "androidx.appcompat.app.AppCompatDelegate.application_locales_record_file"

    /**
     * From Application.onCreate, before any activity can start, on Android 12 and older: KEY_APP_LANGUAGE_TAG is handed
     * to AppCompat whenever it differs from AppCompat's record. There only the Language row and a restore change the
     * language, and both write the key, so the key is the later choice. It differs:
     * - after the update from a version before 2.2.3, which kept a pick only in memory (no opt-in, so AppCompat wrote
     *   no record) and in the key; the update ended the process, so without this the user would pick it once more;
     * - after a restore whose language AppCompat held only in memory when the app ended: applied while no AppCompat
     *   screen was registered (at start-up, with no screen left, or before super.onCreate of the screen that replaced
     *   the import's), it is written to the record only when the next screen attaches;
     * - after a downgrade to such a version and a pick there, which left the newer record behind.
     * AppCompat then writes its record (deletes it, for "Auto") when the first activity starts, and from then on the
     * two agree and this does nothing. No key (the Language row never used) leaves AppCompat's record alone. On Android
     * 13 and later nothing: Android keeps the language and can change it in its own settings. Never throws.
     */
    fun keepEarlierPick(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        try {
            val tag = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(SyncPreferences.KEY_APP_LANGUAGE_TAG, null) ?: return
            val wanted = androidx.core.os.LocaleListCompat.forLanguageTags(tag)
            // Below Android 13 this reads AppCompat's record, and gives an empty list without one.
            val recorded = androidx.core.app.LocaleManagerCompat.getApplicationLocales(context)
            if (wanted.toLanguageTags() == recorded.toLanguageTags()) return
            androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(wanted)
            SyncLog.i(
                ProtonSyncApp.TAG,
                "App language '${wanted.toLanguageTags().ifBlank { "Auto" }}' handed to AppCompat, " +
                    "whose record had '${recorded.toLanguageTags().ifBlank { "none" }}'"
            )
        } catch (e: Exception) {
            SyncLog.w(ProtonSyncApp.TAG, "Could not hand the app language to AppCompat: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Set when [realignRestoredScreen] asks Android to restart a screen, cleared when a restored screen shows the app's
     * language: a screen that still does not match after its own restart cannot ask again, and so cannot loop.
     */
    @Volatile
    private var realigned = false

    /**
     * Every screen of the app that is created again from its saved state gets [realignRestoredScreen] once its own
     * onCreate is done (2.2.10, B-026). 2.2.3 called it from the settings screen alone, so the sign-in screen, the log
     * viewer, the backup settings, the contact filter list and its editor and the licences came back from Recents in
     * the old language and kept it until they were left. After onCreate, so that a screen which finishes there (the
     * sign-in screen opening settings in its place, a verification screen the app outlived) is left alone: it goes
     * away anyway, Android does not restart a finishing screen, and a request made for it would use up the one turn
     * that the next stale screen needs (no restored screen would come back to match and give it back). A screen that
     * applied a restored language as it started (ImportManager.applyPendingLanguage) is restarted by Android in that
     * language already; setting the same list once more changes nothing there. Registered by ProtonSyncApp before any
     * activity can start; on every Android version, since [realignRestoredScreen] itself does nothing below 13.
     */
    val restoredScreens: Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (isRestoredScreen(savedInstanceState != null, activity.isFinishing)) realignRestoredScreen(activity)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    /**
     * Whether a screen just created is one [restoredScreens] checks: created again from its saved state ([restored]:
     * back from Recents after the app ended, or after a rotation or another change Android restarts screens for) and
     * not [finishing] already. A screen created anew takes the app's language when Android creates its record, so it
     * cannot be stale.
     */
    internal fun isRestoredScreen(restored: Boolean, finishing: Boolean): Boolean = restored && !finishing

    /**
     * Android 13 and later, for a screen created again from its saved state ([restoredScreens]): a screen's record takes
     * the app's language once, when it is first created, and Android updates the records of the running app only. One
     * kept while the app was not running (it came back from Recents) can show a language the app no longer has: the
     * sign-in screen above it applied a restored one (ImportManager.applyPendingLanguage), or the user picked one in
     * Android's own settings meanwhile. Setting Android's list again makes Android restart the screen in it.
     *
     * Android's own setting is the only reference: the app's process takes its language from the screen on top, so
     * the application context and the system resources show the stale language too. The screen is compared with
     * what a screen created now would show: Android's list for the app (the language set for it, then the phone's,
     * LocaleManager.systemLocales, which no app setting changes) resolved against the strings the app has, as
     * Android resolves it for a new screen. So a phone language the app lacks, or a set language without strings,
     * matches, while an old language that is also one of the phone's does not. Asks once until a restored screen
     * matches again, so a screen that never matches cannot restart in a loop, and a second stale screen still gets
     * its turn. Never throws.
     */
    fun realignRestoredScreen(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            val manager = activity.getSystemService(android.app.LocaleManager::class.java) ?: return
            val held = manager.applicationLocales
            val phone = manager.systemLocales
            val fresh = ((0 until held.size()).map { held[it] } + (0 until phone.size()).map { phone[it] }).distinct()
            val expected = activity.createConfigurationContext(
                Configuration().apply { setLocales(LocaleList(*fresh.toTypedArray())) }
            ).resources.configuration.locales[0]
            val shown = activity.resources.configuration.locales[0]
            if (shown == expected) {
                realigned = false
                return
            }
            if (realigned) return
            realigned = true
            manager.applicationLocales = held
            SyncLog.i(
                ProtonSyncApp.TAG,
                "Screen came back in '${shown.toLanguageTag()}' while a new screen shows " +
                    "'${expected.toLanguageTag()}': asked Android to restart it"
            )
        } catch (e: Exception) {
            SyncLog.w(ProtonSyncApp.TAG, "Could not check a restored screen's language: ${e.javaClass.simpleName}")
        }
    }

    /** From Application.onCreate, before any activity can start. Never throws. */
    fun protect(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            val pm = context.packageManager
            val holder = ComponentName(context, HOLDER_SERVICE)
            if (pm.getComponentEnabledSetting(holder) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return
            val held = context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales ?: return
            // A record exists only after Android 12 or older ran a build with the opt-in, and then AppCompat's hand-over
            // brings it over. Without one it could only write "no language", over a language set in Android's own
            // settings after this process started (a sync can start it long before the first screen).
            if (held.isEmpty && context.getFileStreamPath(RECORD_FILE).exists()) return
            pm.setComponentEnabledSetting(holder, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            SyncLog.i(
                ProtonSyncApp.TAG,
                if (held.isEmpty) {
                    "No app language and no AppCompat record: AppCompat's one-time hand-over is marked done"
                } else {
                    "App language ${held.toLanguageTags()} is kept by Android: AppCompat's one-time hand-over is marked done"
                }
            )
        } catch (e: Exception) {
            SyncLog.w(ProtonSyncApp.TAG, "Could not check AppCompat's app language hand-over: ${e.javaClass.simpleName}")
        }
    }
}
