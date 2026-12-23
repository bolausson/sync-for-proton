package me.proton.sync

import android.Manifest
import android.accounts.Account
import android.content.ContentResolver
import android.content.Context
import android.content.SyncResult
import android.content.pm.PackageManager
import android.os.Bundle

/**
 * Android's permissions for contacts and calendar, without which a type cannot sync (2.2.12, B-130). Android then ends its syncs before
 * the adapter's onPerformSync: it cannot open the provider for it. Through 2.2.11 nothing said so, neither the log nor the settings, which
 * went on "waiting for the first sync". The sign-in screen asks for them once, and the question can be refused or go unanswered; the user
 * can take one away again later, and so does Android for an app that was not used for long.
 */
object SyncPermissions {
    const val CONTACTS = "contacts"
    const val CALENDAR = "calendar"

    /** What a sync that ends this way records as its failure; SyncNotificationHelper.friendlyMessageRes has its text. */
    const val REASON = "no permission for this data on the phone"

    /** Under this a refusal came from Android itself, which shows no question any more; its own app for that may have to start first. */
    private const val ANSWERED_BY_ANDROID_MS = 2_000L

    /** The types the app's screens showed without access: one for all of them, as Android makes the settings screen anew. */
    val waiting = Waiting()

    fun of(type: String): List<String> = when (type) {
        CONTACTS -> listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        else -> listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    }

    fun allowed(context: Context, type: String): Boolean =
        of(type).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** The types of [switchedOn] the app has no access to, contacts first. Pure but for [allowed]. */
    fun missing(switchedOn: Set<String>, allowed: (String) -> Boolean): List<String> = listOf(CONTACTS, CALENDAR).filter { it in switchedOn && !allowed(it) }

    /**
     * After the app asked for permissions and got none: whether only Android's settings can give them now. Android answers by itself then,
     * soon ([elapsedMs] since the question). shouldShowRequestPermissionRationale tells that apart from the user's own refusal: it is
     * true after the first ([explains]) and, before the second, still true as the app asks ([explained]). Pure.
     */
    fun onlyInSettings(elapsedMs: Long, explained: Boolean, explains: Boolean): Boolean = !explained && !explains && elapsedMs < ANSWERED_BY_ANDROID_MS

    /**
     * Whether a sync Android could not start for want of permission counts as failed: not while its type is switched off, nor while the
     * subscription lets none run, whose card says so. Pure.
     */
    fun recordsFailure(switchedOn: Boolean, syncAllowed: Boolean): Boolean = switchedOn && syncAllowed

    /**
     * The types the settings screen showed without access, until each has it and got its sync: one given in Android's settings shows in
     * the next drawing of the status card already, behind them, before the user is back on the screen that starts the sync.
     */
    class Waiting {
        private val types = LinkedHashSet<String>()

        fun saw(missing: List<String>) { types += missing }

        /** The ones allowed by now, each once. */
        fun takeAllowed(missingNow: List<String>): List<String> = types.filter { it !in missingNow }.also { types -= it.toSet() }
    }

    /**
     * The end of a sync of [type] Android could not open the provider for (AbstractThreadedSyncAdapter.onSecurityException): its reason is
     * kept and shown as any failure's, on the card, in its dialog and in the notification. No retry: only the user can change it.
     */
    fun endsRun(context: Context, account: Account, parentName: String, authority: String, type: String, extras: Bundle, syncResult: SyncResult, tag: String) {
        if (me.proton.sync.recovery.DataRecovery.endsSync(context, account, authority, extras, syncResult)) return
        val label = type.replaceFirstChar { it.uppercase() }
        val on = ContentResolver.getSyncAutomatically(account, authority)
        if (!recordsFailure(on, me.proton.sync.billing.SubscriptionGate.isSyncAllowedCached(context))) return
        if (SyncScheduling.endsStaleManualRun(context, parentName, extras, label, tag) || SyncScheduling.endsUnaskedRun(context, parentName, extras, label, tag)) return
        // Android can refuse the provider for another reason, which giving the permission would not end.
        val reason = if (allowed(context, type)) "Android did not open the phone's $type for the app" else REASON
        SyncLog.w(tag, "$label sync of $parentName cannot start: $reason")
        SyncUtils.savePostSyncResult(
            context, parentName, type, label, SecurityException(reason), syncResult, tag, syncStartedMs = System.currentTimeMillis()
        )
        syncResult.stats.numIoExceptions = 0
    }
}
