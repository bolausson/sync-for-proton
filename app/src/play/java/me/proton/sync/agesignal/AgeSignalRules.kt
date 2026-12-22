package me.proton.sync.agesignal

import com.google.android.gms.common.api.ApiException
import com.google.android.play.agesignals.model.AgeSignalsStatus
import com.google.android.play.agesignals.model.ApplicableAgeFeature
import kotlinx.coroutines.TimeoutCancellationException

/** The decisions of [AgeSignalCheck], and every line it may log. Pure: JVM tests run them. */
internal object AgeSignalRules {

    /** The least time between two checks while no request was made: a day. */
    const val INTERVAL_MS = 24 * 60 * 60 * 1000L

    /**
     * Whether a check starts at [nowMs]: never once the request was made ([askedMs]), otherwise at most once a day,
     * counted from the last check ([lastCheckMs]) whatever came of it, or at once when the clock was set back before it.
     * Only times of this install count ([ofThisInstall]); 0 is none.
     */
    fun isDue(askedMs: Long, lastCheckMs: Long, installedMs: Long, nowMs: Long): Boolean {
        if (ofThisInstall(askedMs, installedMs, nowMs)) return false
        if (!ofThisInstall(lastCheckMs, installedMs, nowMs)) return true
        return nowMs < lastCheckMs || nowMs - lastCheckMs >= INTERVAL_MS
    }

    /**
     * Whether [recordedMs] was recorded by this install, made at [installedMs] (Android's firstInstallTime, which an update
     * keeps). The settings backup never carries the two times, and Android copies none of the app's files to a new phone
     * (data_extraction_rules.xml). This is the second safeguard, for a copy made by a tool with access of its own: a time
     * from before this install is the old phone's, and this one is a new install, which asks again. While the clock stands
     * before the install itself nothing can be told from the times, so a recorded one counts.
     */
    fun ofThisInstall(recordedMs: Long, installedMs: Long, nowMs: Long): Boolean =
        recordedMs > 0L && (recordedMs >= installedMs || nowMs < installedMs)

    /**
     * Whether the law applies here, as Google tells it ([features]: ApplicableAgeFeaturesResult.features): only then is
     * access requested. Without it Google would show its age sharing prompt, which nobody may see because of this app.
     */
    fun isMandatory(features: Set<Int>): Boolean = ApplicableAgeFeature.MANDATORY_SHARING in features

    /**
     * Whether an answered request goes with the one call that fetches the signal ([status]:
     * AgeSignalsAccessResult.ageSignalsStatus): only when the age range is shared. Not shared, or Google wants the user's
     * age verified first: nothing more, no message and no way to the Play Store.
     */
    fun isShared(status: Int?): Boolean = status == AgeSignalsStatus.SHARED

    /**
     * What stopped a check, for the log: the error's code (AgeSignalsErrorCode: -2 no Play Store, -3 no network, -5 it could
     * not be reached, -6 it is too old, -9 the app does not come from Google Play), "no answer" once the time limit has
     * passed, else the exception's class. Never its text.
     */
    fun reason(e: Throwable): String = when (e) {
        is ApiException -> "error ${e.statusCode}"
        is TimeoutCancellationException -> "no answer"
        else -> e.javaClass.simpleName
    }

    // Every line AgeSignalCheck logs, one for each check. The one after a request is the same for every answer, and an
    // error's is the same whichever call failed: a line about the fetch would tell that an age range was shared.

    const val LINE_NOT_MANDATORY = "Not mandatory here: Google Play was not asked for the age signal"

    const val LINE_ASKED = "Google Play was asked for the age signal, as a law here requires; its answer is not kept"

    fun lineFailed(e: Throwable): String =
        "Google Play was not asked for the age signal (${reason(e)}); the next try is a day from now at the earliest"
}
