package me.proton.sync.calendar

/**
 * ical4j's own time-zone updater: switched OFF for good, at app start, before anything can parse iCal.
 *
 * It fetches `https://www.tzurl.org/zoneinfo/<zone>` for a zone ical4j loads, with HttpURLConnection, so the platform's `http.agent` (Android version, phone
 * model, build ID) goes with it. Through ical4j 3.2.14 it was ON unless told otherwise, and up to 1.11.4 the app never switched it off; 1.11.5's first pass made
 * it the "Update time zones online" switch.
 *
 * Since 1.11.5 no event time comes from ical4j at all (DownloadTimes computes them with java.time from the raw text, and ical4j misread tzurl's current files
 * anyway: America/Vancouver nine hours early from 2026-11-01). The switch now chooses the RULE SOURCE ([TimeZoneRuleSource], [OnlineTimeZoneRules]), fetched by
 * the app's own client ([TzurlClient]) with a generic User-Agent. So nothing may ever turn ical4j's updater on: [disable] is the only thing this object does,
 * and it only ever writes "false".
 *
 * What the library does since 4.5.0 (TimeZoneUpdater, Configurator): only "true" turns it on, in any spelling, no value at all is off, and both timeouts are ten
 * seconds by themselves. [disable] stays, so that no other default of a later version, and nothing else in the process, decides it.
 */
object IcalTimeZoneUpdates {

    /** ical4j's own key (TimeZoneUpdater.UPDATE_ENABLED). */
    const val PROPERTY = "net.fortuna.ical4j.timezone.update.enabled"

    /** ical4j's connect and read timeouts for the download, in milliseconds. */
    const val CONNECT_TIMEOUT_PROPERTY = "net.fortuna.ical4j.timezone.update.timeout.connect"
    const val READ_TIMEOUT_PROPERTY = "net.fortuna.ical4j.timezone.update.timeout.read"

    /** Short, should anything ever get past the flag. */
    const val TIMEOUT_MS = 10_000

    /** Switch ical4j's updater off for the whole process. Writes exactly "false", never anything else. */
    fun disable() {
        System.setProperty(CONNECT_TIMEOUT_PROPERTY, TIMEOUT_MS.toString())
        System.setProperty(READ_TIMEOUT_PROPERTY, TIMEOUT_MS.toString())
        System.setProperty(PROPERTY, "false")
    }
}
