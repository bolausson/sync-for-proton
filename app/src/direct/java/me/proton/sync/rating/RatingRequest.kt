package me.proton.sync.rating

import android.app.Application
import android.content.Context
import android.content.Intent
import me.proton.sync.BuildConfig
import me.proton.sync.SyncLog

/** The direct version never asks for a rating ([RatingRequester]): Google Play's card is for apps Google Play installed. */
object RatingRequest : RatingRequester {

    override fun register(app: Application) = Unit

    override fun debugCommand(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG) {
            SyncLog.i("DebugCommand", "rating: not applicable in the direct flavor (only the Google Play version asks)")
        }
    }
}
