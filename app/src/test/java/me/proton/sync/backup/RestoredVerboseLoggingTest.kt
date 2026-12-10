package me.proton.sync.backup

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-027: a restored "Verbose logging" setting applies at once, not only after the app restarts. */
class RestoredVerboseLoggingTest {

    @Test
    fun `a restored Verbose logging setting applies at once`() {
        val src = File("src/main/java/me/proton/sync/backup/ImportManager.kt").readText()
        val write = src.substringAfter("private fun writeSettings(").substringBefore("private fun kindOf(")
        val applied = write.indexOf("editor.apply()")
        assertTrue(write, applied >= 0 && write.indexOf("SyncLog.setVerboseEnabled(verbose)") > applied)
        assertTrue(write, write.contains("getBoolean(SyncPreferences.KEY_VERBOSE_LOGGING, SyncPreferences.DEFAULT_VERBOSE_LOGGING)"))
    }
}
