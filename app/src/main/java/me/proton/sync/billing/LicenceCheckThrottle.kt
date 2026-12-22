package me.proton.sync.billing

/**
 * How often the direct version's background licence check asks the licence proxy (2.2.10, B-010).
 *
 * It ran at every start of the app's process, and Android starts the process for background syncs once it has ended
 * it: up to about 96 checks a day on a 15-minute interval, and two more for each opening of the settings screen. The
 * proxy logged 4,324 checks from 50 subscriptions in a week (2026-11-28 to 2026-12-05), a few phones about 75 a day:
 * network wakeups and battery for nothing, and needless calls from the proxy to Paddle. Now a background check (the
 * app's start, a settings import: SubscriptionManager.connect) asks at most once per [INTERVAL_MS], counted from the
 * last check of the stored id, whatever its answer (KEY_LICENSE_LAST_CHECK). In between, the stored state stands: the
 * gate reads it, and the scheduling observer arms or disarms the schedules from it. Settings, an entered or restored
 * id, the re-check after Paddle's payment page and the debug fixtures check at once; Settings unless a check ended
 * moments before ([SETTINGS_FRESH_MS]). The play version has no licence proxy and is not throttled. Pure: a JVM test
 * runs it.
 */
internal object LicenceCheckThrottle {

    /** The least time between two background checks: about an hour. */
    const val INTERVAL_MS = 60 * 60 * 1000L

    /**
     * How old a check may be for a settings opening to take its answer instead of asking again: seconds. The user's
     * opening of the app starts its process, whose background check, when due, holds the check lock while the screen's
     * check waits; that one then asked the proxy a second time a moment later, for the same answer. Short, so every later
     * opening checks as before.
     */
    const val SETTINGS_FRESH_MS = 10_000L

    /**
     * Whether a background check asks the proxy now. Always when it costs nothing or the stored answer cannot stand:
     * no id stored ([idStored]: the check finds that on the phone, no request), no state stored yet ([stateKnown]: the
     * gate stays closed until one is), no check recorded ([lastCheckMs] 0), or a check recorded after [nowMs] (the clock
     * was set back). Otherwise once [intervalMs] has passed since the last check.
     */
    fun isDue(idStored: Boolean, stateKnown: Boolean, lastCheckMs: Long, nowMs: Long, intervalMs: Long = INTERVAL_MS): Boolean =
        !idStored || !stateKnown || lastCheckMs <= 0L || nowMs < lastCheckMs || nowMs - lastCheckMs >= intervalMs
}
