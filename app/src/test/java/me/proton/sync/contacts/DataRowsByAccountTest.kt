package me.proton.sync.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * For an app that targets Android 17, Google removes the account columns from the contacts' data table (2.3.0). A selection or a list of columns that names
 * one may then fail, and most of the places that read these rows take a failure as "nothing there". So a query of the app's own data
 * rows names the account in its address (SyncUtils.dataOf). RawContacts, Groups and Settings keep their account columns.
 */
class DataRowsByAccountTest {

    private val sources = File("src").listFiles().orEmpty().filter { !it.name.startsWith("test") }
        .flatMap { set -> set.walkTopDown().filter { it.extension == "kt" }.toList() }

    /** The arguments of each query of the data table: from its address to the end of the call. */
    private fun dataQueries(text: String): List<String> = Regex("(query|rows)\\(\\s*(android\\.provider\\.)?(ContactsContract\\.)?Data\\.CONTENT_URI").findAll(text).map { m ->
        var depth = 0
        val open = text.indexOf('(', m.range.first)
        val end = (open until text.length).first { i -> when (text[i]) { '(' -> depth++; ')' -> depth-- }; depth == 0 }
        text.substring(open, end)
    }.toList()

    @Test
    fun `no query of the data table names an account column`() {
        assertTrue(sources.size > 100)
        val seen = sources.sumOf { dataQueries(it.readText()).size }
        assertTrue("queries found: $seen", seen > 5)
        val named = sources.flatMap { file -> dataQueries(file.readText()).filter { Regex("ACCOUNT_NAME|ACCOUNT_TYPE|DATA_SET|OURS|account_name|account_type").containsMatchIn(it) }.map { "${file.name}: ${it.take(120)}" } }
        assertEquals(emptyList<String>(), named)
    }

    @Test
    fun `the check sees one`() {
        val old = "x.query(\n  Data.CONTENT_URI, arrayOf(Data._ID),\n  \"\${RawContacts.ACCOUNT_NAME} = ?\", a(b), null)"
        assertEquals(1, dataQueries(old).count { "ACCOUNT_NAME" in it })
    }
}
