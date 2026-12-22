package me.proton.sync.agesignal

import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager
import com.google.android.gms.tasks.Task
import com.google.android.play.agesignals.AgeSignalsAccessRequest
import com.google.android.play.agesignals.AgeSignalsAccessResult
import com.google.android.play.agesignals.AgeSignalsException
import com.google.android.play.agesignals.AgeSignalsManager
import com.google.android.play.agesignals.AgeSignalsRequest
import com.google.android.play.agesignals.AgeSignalsResult
import com.google.android.play.agesignals.ApplicableAgeFeaturesRequest
import com.google.android.play.agesignals.ApplicableAgeFeaturesResult
import com.google.android.play.agesignals.model.AgeSignalsErrorCode
import com.google.android.play.agesignals.model.AgeSignalsStatus
import com.google.android.play.agesignals.model.ApplicableAgeFeature
import com.google.android.play.agesignals.testing.FakeAgeSignalsManager
import me.proton.sync.SyncLog
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug builds' age_signal command (SyncSettingsActivity.handleDebugCommand): every path of [AgeSignalCheck] on a phone,
 * also before January 2027 and outside California. The settings screen a command opens is an opening of the app like any
 * other, so a check that is due starts [AgeSignal.AFTER_SCREEN_MS] after it.
 *  - show logs the two times and whether a check is due. It changes nothing.
 *  - reset forgets both times, as a new install: the check then asks Google.
 *  - fake does the same and has the next check answered by Google's own test class ([standIn]), once, not by Google.
 */
internal object AgeSignalDebug {

    private const val TAG = "DebugCommand"

    /** What the next check can be told in Google's place, by the name the command takes. */
    internal enum class Fake(val answer: String) {
        MANDATORY_SHARED("mandatory-shared"),
        MANDATORY_NOT_SHARED("mandatory-not-shared"),
        VERIFICATION_REQUIRED("verification-required"),
        NOT_APPLICABLE("not-applicable"),
        ERROR("error"),
        REQUEST_ERROR("request-error"),
        FETCH_ERROR("fetch-error"),
    }

    /** What answers the next check, once. In memory only, so it ends with the app's process. */
    private val armed = AtomicReference<Fake?>(null)

    /** The stand-in a fake command armed, for one check, or null: ask Google. */
    fun takeArmed(): AgeSignalsManager? = armed.getAndSet(null)?.let { fake -> standIn(fake) { SyncLog.i(TAG, it) } }

    fun run(context: Context, intent: Intent, installedMs: Long, checkRunning: Boolean) {
        val mode = intent.getStringExtra("mode")
        val answer = intent.getStringExtra("answer")
        intent.removeExtra("mode")
        intent.removeExtra("answer")
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (mode == "show") {
            val stored = state(
                AgeSignalMarker.askedMs(prefs), AgeSignalMarker.lastCheckMs(prefs), installedMs, System.currentTimeMillis(),
                ZoneId.systemDefault(),
            )
            SyncLog.i(TAG, "age_signal show: $stored" + if (checkRunning) "; a check is running" else "")
            return
        }
        val fake = Fake.entries.firstOrNull { it.answer == answer }
        if (mode != "reset" && (mode != "fake" || fake == null)) {
            SyncLog.w(TAG, "age_signal ignored: give show, reset, or fake with one of ${Fake.entries.joinToString { it.answer }}")
            return
        }
        // The end of a running check would note a time this has just forgotten.
        if (checkRunning) {
            SyncLog.w(TAG, "age_signal $mode ignored: a check is running; repeat the command after its AgeSignal line")
            return
        }
        AgeSignalMarker.forget(prefs)
        armed.set(if (mode == "fake") fake else null)
        val by = if (mode == "fake") "answered by the fake ${fake?.answer}, not by Google" else "answered by Google Play"
        SyncLog.i(
            TAG,
            "age_signal $mode: both times forgotten, as a new install; the check runs ${AgeSignal.AFTER_SCREEN_MS / 1000} s " +
                "after this screen opened, $by",
        )
    }

    /** The show command's line: the two times as stored, whose they are, and whether a check is due. */
    internal fun state(askedMs: Long, lastCheckMs: Long, installedMs: Long, nowMs: Long, zone: ZoneId): String {
        val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone)
        fun at(ms: Long) = time.format(Instant.ofEpochMilli(ms))
        fun recorded(ms: Long) = when {
            ms <= 0L -> "never"
            AgeSignalRules.ofThisInstall(ms, installedMs, nowMs) -> at(ms)
            else -> "${at(ms)} (an earlier install, not counted)"
        }
        val due = when {
            AgeSignalRules.isDue(askedMs, lastCheckMs, installedMs, nowMs) -> "yes"
            AgeSignalRules.ofThisInstall(askedMs, installedMs, nowMs) -> "no, asked"
            else -> "no, checked within a day; again from ${at(lastCheckMs + AgeSignalRules.INTERVAL_MS)}"
        }
        return "asked ${recorded(askedMs)}; last check ${recorded(lastCheckMs)}; installed ${at(installedMs)}; due: $due"
    }

    /**
     * Google's own test class set to [fake], logging each call that reaches it, so the log shows which calls a path makes:
     * no request where sharing is not mandatory, and the signal fetched only when it is shared. The made-up result is empty.
     */
    internal fun standIn(fake: Fake, log: (String) -> Unit): AgeSignalsManager {
        val google = FakeAgeSignalsManager()
        val error = AgeSignalsException(AgeSignalsErrorCode.NETWORK_ERROR)
        if (fake == Fake.ERROR) {
            google.setNextApplicableAgeFeaturesException(error)
        } else {
            val features = if (fake == Fake.NOT_APPLICABLE) emptySet() else setOf(ApplicableAgeFeature.MANDATORY_SHARING)
            google.setNextApplicableAgeFeaturesResult(ApplicableAgeFeaturesResult.builder().setFeatures(features).build())
        }
        if (fake == Fake.REQUEST_ERROR) {
            google.setNextRequestAgeSignalsAccessException(error)
        } else {
            val status = when (fake) {
                Fake.MANDATORY_NOT_SHARED -> AgeSignalsStatus.NOT_SHARED
                Fake.VERIFICATION_REQUIRED -> AgeSignalsStatus.VERIFICATION_REQUIRED
                else -> AgeSignalsStatus.SHARED
            }
            google.setNextAgeSignalsAccessResult(AgeSignalsAccessResult.builder().setAgeSignalsStatus(status).build())
        }
        if (fake == Fake.FETCH_ERROR) {
            google.setNextAgeSignalsException(error)
        } else {
            google.setNextAgeSignalsResult(AgeSignalsResult.builder().build())
        }
        return Traced(google) { call -> log("age_signal fake ${fake.answer}: $call called") }
    }

    private class Traced(private val google: AgeSignalsManager, private val called: (String) -> Unit) : AgeSignalsManager {

        override fun getApplicableAgeFeatures(request: ApplicableAgeFeaturesRequest): Task<ApplicableAgeFeaturesResult> {
            called("getApplicableAgeFeatures")
            return google.getApplicableAgeFeatures(request)
        }

        override fun requestAgeSignalsAccess(request: AgeSignalsAccessRequest): Task<AgeSignalsAccessResult> {
            called("requestAgeSignalsAccess")
            return google.requestAgeSignalsAccess(request)
        }

        override fun checkAgeSignals(request: AgeSignalsRequest): Task<AgeSignalsResult> {
            called("checkAgeSignals")
            return google.checkAgeSignals(request)
        }
    }
}
