package me.proton.sync.agesignal

import android.app.Application
import android.content.Context
import android.content.Intent

/**
 * The age signal a law can make every app ask its app store for (2.2.10, B-002; decided by the owner on 2026-12-21).
 *
 * California's AB 1043 has every app ask the store that delivered it for the user's age range when it is first opened,
 * also one like this without content, ads or analytics: from 2027-01-01 for new installs, and by 2027-07-01 for the ones
 * made before. So the app asks, and does nothing with the answer: no feature depends on it and nothing is blocked, not for
 * a child either (Google Play itself lets a parent approve or withdraw an app). It keeps only when it asked and when it last
 * checked whether it has to. The answer (an age range, whether one was shared, where it comes from, Google's install id) is
 * read no further than finishing the request needs, never stored, logged or sent, and is in no backup and no report.
 *
 * Like the billing code this has one version per flavour, `object AgeSignal` in src/play and in src/direct:
 *  - play asks Google Play through its Play Age Signals library, once per install, and only where Google says that sharing
 *    the age range is mandatory (AgeSignalCheck). Nobody else is asked anything, so nobody else sees Google's prompt.
 *  - direct does nothing: Google gives the signal only to an app that Google Play updates, and Samsung's own service covers
 *    Texas only (December 2026).
 *
 * Google's terms for the library, for whoever changes this: the signals may be used only to provide age-appropriate content
 * and experiences in compliance with laws, never for advertising, analytics or profiling, and only by an app Google Play
 * updates.
 */
interface AgeSignalRequester {

    /**
     * Called once, by ProtonSyncApp.onCreate. The play version then checks, each time a screen of the app has come to the
     * front, whether the request is due; a process Android starts for a sync opens no screen and asks nothing.
     */
    fun register(app: Application)

    /**
     * Debug builds: the age_signal command. mode = show (read-only: whether and when it was asked, the last check, whether
     * one is due), reset (forgets both times) or fake (forgets them too, and the next check is answered on the phone, as
     * the extra answer names it, not by Google). The direct version logs that it does not apply.
     */
    fun debugCommand(context: Context, intent: Intent)
}
