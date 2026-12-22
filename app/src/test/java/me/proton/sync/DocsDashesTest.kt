package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * No em or en dash in our own documents (2.2.10): the owner's rule holds for every text, and tools/scan_user_text.py
 * gates only what a user reads (the strings, the release notes, README.md, the licences). docs/ still held about 160 from
 * before the rule, the manifests most of them, each now a colon, a comma, a semicolon or parentheses. The documents
 * are not part of the public source, whose build runs these tests from app/ alone, so the check skips there; the
 * bridge's README is, and is checked there too.
 */
class DocsDashesTest {

    /** Built from their code points, so this file holds neither character itself. */
    private val dashes = setOf(Char(0x2014), Char(0x2013))

    @Test
    fun `no document of ours holds an em or en dash`() {
        val docs = File("../docs")
        Assume.assumeTrue("no docs folder in this source tree", docs.isDirectory)
        val files = docs.listFiles { f -> f.isFile && f.name.endsWith(".md") }.orEmpty().sortedBy { it.name } +
            listOf(File("../PRIVACY_POLICY.md")).filter { it.isFile }
        // The manifests, the backlog, the runbook and the reviewer notes at least: a wrong folder would pass on nothing.
        assertTrue(files.map { it.name }.toString(), files.size >= 8)
        val found = files.flatMap { file ->
            file.readLines().withIndex()
                .filter { (_, line) -> line.any { it in dashes } }
                .map { (i, line) -> "${file.name}:${i + 1}: ${line.trim().take(120)}" }
        }
        assertEquals("A colon, a comma, a semicolon or parentheses instead", "", found.joinToString("\n"))
    }

    /**
     * The GopenPGP bridge's README too, which the public source carries (2.2.10, review finding SH-4) and which
     * tools/scan_user_text.py does not read. It is no input of the bridge's AAR, so an edit to it asks for no rebuild
     * (docs/RELEASING.md). Checked wherever the file is, the public source included.
     */
    @Test
    fun `the bridge's README holds no em or en dash`() {
        val readme = File("../native/gopenpgp-bridge/README.md")
        Assume.assumeTrue("no bridge README in this source tree", readme.isFile)
        val found = readme.readLines().withIndex()
            .filter { (_, line) -> line.any { it in dashes } }
            .map { (i, line) -> "${readme.name}:${i + 1}: ${line.trim().take(120)}" }
        assertEquals("A colon, a comma, a semicolon or parentheses instead", "", found.joinToString("\n"))
    }
}
