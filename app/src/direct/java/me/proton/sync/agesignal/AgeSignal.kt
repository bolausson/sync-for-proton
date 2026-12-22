package me.proton.sync.agesignal

import android.app.Application
import android.content.Context
import android.content.Intent
import me.proton.sync.BuildConfig
import me.proton.sync.SyncLog

/**
 * The direct version asks nobody for an age signal ([AgeSignalRequester]): Google gives it only to apps Google Play
 * updates, and this version comes from GitHub, Uptodown or the Galaxy Store.
 */
object AgeSignal : AgeSignalRequester {

    override fun register(app: Application) = Unit

    override fun debugCommand(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG) {
            SyncLog.i("DebugCommand", "age_signal: not applicable in the direct flavor (only the Google Play version asks for it)")
        }
    }
}
