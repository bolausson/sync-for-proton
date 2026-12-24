package me.proton.sync.rating

/** When the Google Play version may ask for a rating ([RatingCheck]). Pure: JVM tests run it. */
internal object RatingRules {

    private const val DAY_MS = 24 * 60 * 60 * 1000L

    /** How long the app has to be installed first. */
    const val INSTALLED_MS = 30 * DAY_MS

    /** How recent the last successful sync has to be: syncing works now, and did not only once. */
    const val WORKS_MS = 7 * DAY_MS

    /** Google Play never says whether it showed the card, so it is asked a few times in all, months apart. */
    const val MOST_REQUESTS = 3
    const val BETWEEN_REQUESTS_MS = 120 * DAY_MS

    /** The least time between two tries, a request Google Play could not take among them. */
    const val BETWEEN_TRIES_MS = DAY_MS

    /** One switched-on sync type of one account: when it last succeeded and last failed (0: never), and until when its account's syncs are paused (0: not). */
    class Sync(val succeededMs: Long, val failedMs: Long, val pausedUntilMs: Long = 0L)

    /**
     * All the decision goes by. [stopped]: the subscription lets no sync start. [signIn]: an account has to sign in again, which no failed sync need
     * record. [questions]: how many of the app's own questions wait for an answer, whether or not a notification shows them.
     */
    class State(
        val installedMs: Long, val syncs: List<Sync>, val requests: Int, val lastRequestMs: Long, val lastTryMs: Long,
        val stopped: Boolean = false, val signIn: Boolean = false, val questions: Int = 0
    )

    /**
     * Why Google Play is not asked at [nowMs], for the log, or null: it is. Never before [INSTALLED_MS], and only while syncing works: something
     * synced within [WORKS_MS], nothing failed since it last succeeded, nothing is paused or stopped, no account has to sign in again, and no
     * question waits. A clock set back counts as no time passed.
     */
    fun whyNot(state: State, nowMs: Long): String? = when {
        state.requests >= MOST_REQUESTS -> "asked $MOST_REQUESTS times already"
        state.requests > 0 && nowMs - state.lastRequestMs < BETWEEN_REQUESTS_MS -> "asked less than four months ago"
        nowMs - state.installedMs < INSTALLED_MS -> "installed less than 30 days ago"
        state.lastTryMs > 0 && nowMs - state.lastTryMs in 0 until BETWEEN_TRIES_MS -> "tried within a day"
        state.stopped -> "the subscription lets no sync start"
        state.signIn -> "an account has to sign in again"
        state.questions > 0 -> "a question waits for an answer"
        state.syncs.any { it.failedMs > it.succeededMs } -> "a sync failed last"
        state.syncs.any { it.pausedUntilMs > nowMs } -> "an account's syncs are paused"
        state.syncs.none { it.succeededMs > 0 && nowMs - it.succeededMs < WORKS_MS } -> "nothing synced within 7 days"
        else -> null
    }
}
