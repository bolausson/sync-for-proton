package me.proton.sync.rating

import android.app.Application
import android.content.Context
import android.content.Intent

/**
 * The Google Play version asks Google Play now and then to offer the user its rating card (2.2.15, B-112; the owner on 2026-12-13 and
 * 2026-12-24): only once the app has been installed for a month and its syncing works, at a calm moment on the settings screen.
 *
 * Google's rules for the card (Play In-App Review), for whoever changes this: Google Play decides whether it appears at all (each user sees it
 * seldom) and never tells the app whether it did or what the user chose; no question of the app's own may come before it or with it ("Do you like
 * the app?"), nothing may cover or change it, and no button may start it, as nothing may happen then.
 *
 * Like the age signal this has one version per flavour, `object RatingRequest` in src/play and in src/direct, where it does nothing: that version
 * comes from GitHub, Uptodown or the Galaxy Store, and carries no Google library.
 */
interface RatingRequester {

    /** Called once, by ProtonSyncApp.onCreate. The play version then looks, a few seconds after the settings screen opened, whether to ask. */
    fun register(app: Application)

    /** Debug builds' rating command (SyncSettingsActivity.handleDebugCommand). */
    fun debugCommand(context: Context, intent: Intent)
}
