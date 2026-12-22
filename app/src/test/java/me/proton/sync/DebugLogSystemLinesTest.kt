package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The debug log's system section is this process's own logcat, and Google's age signals library writes there which of its
 * calls was answered. The call for the signal itself is made only when the user's age range was shared, so its line would
 * tell that in every debug log a user sends (2.2.10, B-002): the section leaves that library's lines out.
 */
class DebugLogSystemLinesTest {

    /** Made up in logcat's -v time form, with the texts version 0.0.6 of the library logs. */
    private val logcat = """
        --------- beginning of main
        12-21 09:12:30.001 D/AgeSignal( 4711): not of that library, although it is about the age signal

        12-21 09:12:33.101 I/PlayCore( 4711): UID: [10234]  PID: [4711] AgeSignalsService : Initiate binding to the service.
        12-21 09:12:33.412 I/PlayCore( 4711): UID: [10234]  PID: [4711] OnGetApplicableAgeFeaturesCallback : onCompleteGetApplicableAgeFeatures
        12-21 09:12:33.613 I/PlayCore( 4711): UID: [10234]  PID: [4711] OnAgeSignalsAccessCallback : onCompleteRequestAgeSignalsAccess
        12-21 09:12:33.614 I/PlayCore(  711): UID: [10234]  PID: [711] OnCheckAgeSignalsCallback : onCompleteCheckAgeSignals
        12-21 09:12:33.615 E/PlayCore(14711): UID: [10234]  PID: [14711] OnCheckAgeSignalsCallback : onError(-3)
        --------- beginning of crash
        12-21 09:12:34.000 E/chromium( 4711): [ERROR:frame.cc(12)] a page that names I/PlayCore( 1): is kept
        12-21 09:12:35.000 W/PlayCoreHelper( 4711): another tag
    """.trimIndent()

    @Test
    fun `Google's lines about the age signal are left out and every other line stays`() {
        assertEquals(
            listOf(
                "12-21 09:12:30.001 D/AgeSignal( 4711): not of that library, although it is about the age signal",
                "12-21 09:12:34.000 E/chromium( 4711): [ERROR:frame.cc(12)] a page that names I/PlayCore( 1): is kept",
                "12-21 09:12:35.000 W/PlayCoreHelper( 4711): another tag",
            ),
            DebugLog.systemLines(logcat),
        )
    }

    @Test
    fun `the section is made of those lines, whatever the limit`() {
        val source = java.io.File("src/main/java/me/proton/sync/DebugLog.kt").readText().replace("\r\n", "\n")
        val section = source.substringAfter("private fun systemSection(): String = try {").substringBefore("\n    }\n")
        // logcat -v time is the form the filter reads, and it runs before the last lines are taken.
        assertTrue(section.contains("\"-v\", \"time\""))
        assertTrue(section.contains("LogRedaction.redact(systemLines(text).takeLast(MAX_SYSTEM_LINES)"))
        assertEquals("one way logcat gets into it", 1, Regex("arrayOf\\(\"logcat\"").findAll(source).count())
    }
}
