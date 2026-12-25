package me.proton.sync.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The app's archive code over the real bridge (2.3.2, B-047): what no other test of either side sees is the way across. It needs the bridge built for this
 * computer, native/gopenpgp-bridge/desktop-jvm.sh, and is skipped without; after a change of bridge.go run that again.
 */
class BackupBridgeTest {

    @get:Rule val folder = TemporaryFolder()

    private val native = File("../native/gopenpgp-bridge")

    @Test
    fun `an archive is made and opened by the app's code over the real bridge, and leaves nothing behind`() {
        val library = File(native, "desktop/libgojni.so")
        assumeTrue("no $library: native/gopenpgp-bridge/desktop-jvm.sh makes it", library.exists())
        val source = MessageDigest.getInstance("SHA-256").digest(File(native, "bridge.go").readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("$library is older than bridge.go: run desktop-jvm.sh again", source, File(native, "desktop/bridge.go.sha256").readText().trim())

        val run = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx64m", "-XX:+UseSerialGC", "-Djava.library.path=${library.parentFile.absolutePath}",
            "-cp", System.getProperty("java.class.path"), "me.proton.sync.backup.BackupBridgeProbe", File(native, "testdata/archive-1.5.8.txt").path, folder.root.path,
        ).redirectErrorStream(true).redirectOutput(folder.newFile("said")).start()
        val ended = run.waitFor(5, TimeUnit.MINUTES)
        if (!ended) run.destroyForcibly().waitFor()
        val said = File(folder.root, "said")
        val out = said.readText()
        said.delete()
        assertTrue("it did not end:\n$out", ended)
        assertEquals(
            listOf(0, 1, 65_535, 65_536, 65_537, 3_000_001).map { "trip $it [user@example.test/contacts.vcf] true" } + listOf(
                "1.5.8 [user@example.test/Made-up.ics 45, user@example.test/contacts.vcf 56]",
                "wrong WrongPassphraseException: Wrong passphrase or corrupt backup file",
                "cut WrongPassphraseException: Wrong passphrase or corrupt backup file",
                "source IOException: the document is gone",
                "sink Failed: full",
                "ended the archive has ended",
                // Until the encryption review of 2.3.2 each of them stayed until the app ended, its key and last data with it.
                "held 0",
            ),
            out.lines().filter { it.isNotBlank() },
        )
        assertEquals(0, folder.root.list()!!.size)
    }
}
