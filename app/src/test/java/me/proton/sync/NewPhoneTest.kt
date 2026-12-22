package me.proton.sync

import me.proton.sync.db.DatabaseEncryption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.xml.parsers.DocumentBuilderFactory

/**
 * A new phone set up from the old one gets the app without its files (2.2.10, found with B-002). allowBackup="false" alone
 * stops only the cloud backup there. Up to 2.2.9 Android copied everything, the encrypted sync database and its sealed
 * passphrase too, but no Keystore key, and the app stopped at every start on the new phone. Read from the manifests, the
 * rules and the database code, which needs Android and SQLCipher to run; the rule for another phone's database runs here,
 * and on a stand-in Keystore in SecureStorageKeyTest. So does what a start makes of a database of this phone's own that
 * does not open (2.2.10, the recovery state: recovery.DataRecoveryTest has the rest of it).
 */
class NewPhoneTest {

    private fun xml(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(path)).documentElement

    private fun children(e: Element): List<Element> =
        (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<Element>()

    /** Every place of an app's files that Android goes through, by the name it has in the rules (Android 16). */
    private val places = setOf(
        "root", "file", "database", "sharedpref", "external",
        "device_root", "device_file", "device_database", "device_sharedpref",
    )

    @Test
    fun `no file of the app goes to a new phone or into a cloud backup`() {
        val application = children(xml("src/main/AndroidManifest.xml")).single { it.tagName == "application" }
        assertEquals("false", application.getAttribute("android:allowBackup"))
        assertEquals("@xml/data_extraction_rules", application.getAttribute("android:dataExtractionRules"))
        val rules = xml("src/main/res/xml/data_extraction_rules.xml")
        assertEquals("data-extraction-rules", rules.tagName)
        // Both sections: a missing one is taken as "copy everything".
        val sections = children(rules)
        assertEquals(listOf("cloud-backup", "device-transfer"), sections.map { it.tagName })
        for (section in sections) {
            val lines = children(section)
            // Excludes only. Android leaves out a place only when that place itself is named, "root" included.
            assertEquals(section.tagName, setOf("exclude"), lines.map { it.tagName }.toSet())
            assertEquals(section.tagName, places, lines.map { it.getAttribute("domain") }.toSet())
            assertEquals(section.tagName, places.size, lines.size)
            // The place itself with all below it, and nothing Android would not read (it takes two attributes at most).
            for (line in lines) {
                assertEquals("${section.tagName} ${line.getAttribute("domain")}", ".", line.getAttribute("path"))
                assertEquals(2, line.attributes.length)
            }
        }
    }

    @Test
    fun `no version or build type has rules of its own`() {
        val others = File("src").listFiles().orEmpty().filter { it.name != "main" }.map { File(it, "AndroidManifest.xml") }
            .filter { it.isFile }
        assertTrue("the manifests are where the test runs", others.any { it.parentFile.name == "play" })
        for (manifest in others) {
            val text = manifest.readText()
            for (rule in listOf("allowBackup", "dataExtractionRules", "fullBackupContent", "backupAgent")) {
                assertFalse("${manifest.path}: $rule", rule in text)
            }
        }
    }

    /**
     * What a start does with an encrypted database whose reads of the passphrase end in [reads] (null: it opens), with
     * [accounts] of the app here. Counted as DatabaseEncryption does it: only when the rule asks.
     */
    private fun start(vararg reads: Exception?, accounts: Int?): String {
        val left = ArrayDeque(reads.toList())
        val waits = ArrayList<Long>()
        var counted: Int? = null
        val result = try {
            val passphrase = DatabaseEncryption.ownPassphrase(
                read = { left.removeFirst()?.let { throw it } ?: ByteArray(32) },
                accounts = { accounts.also { counted = it } },
                sleep = { waits.add(it) },
            )
            if (passphrase != null) "opens" else "starts over"
        } catch (e: Exception) {
            "stays closed: ${DatabaseEncryption.reasonOf(e, counted)}"
        }
        assertEquals("a pause before the second read, and no third", if (reads.size == 1) listOf() else listOf(250L), waits)
        assertTrue(left.isEmpty())
        return result
    }

    @Test
    fun `only another phone's passphrase is given up, on the word of a second read`() {
        val notHere = AEADBadTagException()
        val noAnswer = UnrecoverableKeyException()
        for (accounts in listOf(0, 1, 2, null)) {
            assertEquals("opens", start(null, accounts = accounts))
            // The Keystore had failed for a moment: the passphrase is used, with or without an account.
            assertEquals("opens", start(noAnswer, null, accounts = accounts))
            assertEquals("opens", start(notHere, null, accounts = accounts))
            // It may answer at the next start. An empty list of accounts proves nothing then: Android gives one too when it
            // cannot read its accounts.
            assertEquals("stays closed: NOT_ANSWERING", start(noAnswer, noAnswer, accounts = accounts))
            assertEquals("stays closed: NOT_ANSWERING", start(notHere, noAnswer, accounts = accounts))
            assertEquals("stays closed: NOT_ANSWERING", start(notHere, BadPaddingException(), accounts = accounts))
            // The key is not here. With an account its ledger is what stops a sync from deleting and recreating the
            // address book, so the user is asked; and where Android cannot tell there may be one, and a later start knows.
            val given = when (accounts) {
                0 -> "starts over"
                null -> "stays closed: NOT_ANSWERING"
                else -> "stays closed: LOST"
            }
            assertEquals("$accounts accounts", given, start(notHere, notHere, accounts = accounts))
            assertEquals("$accounts accounts", given, start(noAnswer, notHere, accounts = accounts))
        }
    }

    /** The body of the function [signature] opens in [path], without comments, every run of white space as one space. */
    private fun body(path: String, signature: String): String {
        val text = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
        assertEquals("$path: $signature", 2, text.split(signature).size)
        return text.substringAfter(signature).substringBefore("\n    }\n")
            .replace(Regex("//[^\n]*"), " ").replace(Regex("\\s+"), " ").trim()
    }

    private val database = "db/DatabaseEncryption.kt"

    @Test
    fun `the app starts over by itself only when that rule says so, and leaves alone what it cannot open`() {
        val prepare = body(database, "fun prepare(context: Context): Prepared {")
        assertTrue(prepare, prepare.contains(
            "val accounts = AccountsHere(context, alreadyEncrypted) val passphrase = try { " +
                "ownPassphrase(read = { getOrCreatePassphrase(context, alreadyEncrypted) }, accounts = accounts::count) " +
                "?: startOver(context, alreadyEncrypted, \"another phone's (its key is not here, nor is an account)\") " +
                "} catch (e: Exception) { " +
                "if (alreadyEncrypted) return staysClosed(reason(context, e, accounts.counted, atStart = true), \"its passphrase could not be read (\${e.javaClass.simpleName})\")",
        ))
        // Without SQLCipher too, and never as an exception, which stopped the app at every start (through 2.2.9).
        assertTrue(prepare, prepare.contains(
            "if (!loadNativeLibrary(context)) { if (alreadyEncrypted) return staysClosed(DataRecovery.Reason.INCOMPLETE, \"SQLCipher is unavailable on this device\")"
        ))
        assertFalse(prepare, Regex("\\b(check|require|error|throw)\\b").containsMatchIn(prepare))
        val closed = body(database, "private fun staysClosed(reason: DataRecovery.Reason, why: String): Prepared {")
        assertTrue(closed, closed.endsWith("return Prepared(null, reason)") && !closed.contains("context"))
        val source = File("src/main/java/me/proton/sync/$database").readText()
        assertEquals("one place starts over, by itself or on the user's word", 3, Regex("(?m)^(?! *\\*).*\\bstartOver\\(").findAll(source).count())
        assertEquals(
            "startOver(context, alreadyEncrypted = true, whose = \"one whose key this phone has lost, and the user starts over\")",
            body(database, "fun startOverForUser(context: Context) {")
        )
        assertEquals("one place deletes the database", 1, Regex("deleteDatabase\\(").findAll(source).count())
        // The reader that tells a key that is not here from a Keystore that fails; the lenient one would hand back garbage.
        val read = body(database, "private fun getOrCreatePassphrase(context: Context, alreadyEncrypted: Boolean): ByteArray {")
        assertTrue(read, read.contains("val recovered = try { SecureStorage.decryptOrThrow(stored) } catch (e: Exception) {"))
        assertEquals(1, Regex("SecureStorage\\.decrypt\\w*\\(").findAll(source).count())
        // An encrypted database whose passphrase is not stored any more never gets a new one, which would open nothing: it is
        // one whose key is gone, for the rule above.
        val none = read.indexOf("if (alreadyEncrypted) throw AEADBadTagException(\"no database passphrase is stored\")")
        assertTrue(read, none in read.indexOf("prefs.getString(KEY_PASSPHRASE, null)?.let { stored ->") until read.indexOf("val raw = ByteArray(32)"))
        // A new one that could not be stored (a full storage) is not handed out: the database made with it could never be
        // opened again. prepare then goes on without one, and the next start encrypts what this one wrote.
        assertTrue(read, read.contains(
            "check(prefs.edit().putString(KEY_PASSPHRASE, SecureStorage.encrypt(generated)).commit()) { \"The database passphrase could not be stored\" }"
        ))
        assertTrue(prepare, prepare.contains("SyncLog.e(TAG, \"Could not obtain a database passphrase; continuing unencrypted\", e) return Prepared(null) }"))
    }

    @Test
    fun `a look at the data reads it as a start does and changes nothing`() {
        val look = body(database, "fun lookAgain(context: Context): DataRecovery.Reason? {")
        assertTrue(look, look.startsWith("val dbFile = context.getDatabasePath(DB_NAME) if (!dbFile.exists() || isPlaintext(dbFile)) return null"))
        assertTrue(look, look.contains("ownPassphrase(read = { getOrCreatePassphrase(context, alreadyEncrypted = true) }, accounts = accounts::count) null"))
        assertTrue(look, look.endsWith("} catch (e: Exception) { reason(context, e, accounts.counted, atStart = false) }"))
        // An app without its library asks for no restart of the phone, which cannot help.
        assertTrue(look, look.contains("if (!loadNativeLibrary(context)) return DataRecovery.Reason.INCOMPLETE"))
        for (change in listOf("startOver", "delete", "edit()", "encrypt(", "keystoreSeals")) assertFalse(change, look.contains(change))
    }

    @Test
    fun `it counts the accounts of both types, and none counts only while Android knows them`() {
        assertEquals(
            "val manager = AccountManager.get(context) " +
                "val types = listOf(ProtonSyncApp.ACCOUNT_TYPE, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK) " +
                "if (manager.authenticatorTypes.map { it.type }.containsAll(types)) " +
                "types.sumOf { manager.getAccountsByType(it).size } else null } catch (e: Exception) { " +
                "SyncLog.w(TAG, \"Could not count the app's accounts: \${e.javaClass.simpleName}\") null",
            body(database, "fun accountsHere(context: Context): Int? = try {"),
        )
        // The types Android knows once the app is installed are the ones counted.
        val registered = listOf("authenticator", "authenticator_address_book").map {
            xml("src/main/res/xml/$it.xml").getAttribute("android:accountType")
        }
        assertEquals(listOf(ProtonSyncApp.ACCOUNT_TYPE, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK), registered)
    }

    @Test
    fun `the file goes before its passphrase, and only one that nothing opens any more`() {
        // A process that ends in between finds no file at the next start, and a passphrase that opens nothing, which that start
        // replaces, whoever is signed in. The other way round, it would find a file whose passphrase is gone, and ask the
        // user again. A plaintext file can be read, so it stays: prepare goes on with the new passphrase and encrypts it.
        val startOver = body(database, "private fun startOver(context: Context, alreadyEncrypted: Boolean, whose: String): ByteArray {")
        val steps = listOf(
            "if (alreadyEncrypted) {",
            "check(keystoreSeals(context) || failsForGood(context)) {",
            "context.deleteDatabase(DB_NAME)",
            "check(!context.getDatabasePath(DB_NAME).exists())",
            "} context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit() " +
                ".remove(KEY_PASSPHRASE).remove(KEY_DEBUG_FAULT).remove(KEY_FAILS_SINCE_BOOT).commit()",
            "return getOrCreatePassphrase(context, alreadyEncrypted = false)",
        )
        val at = steps.map { startOver.indexOf(it) }
        assertTrue(startOver, at.first() == 0 && at.all { it >= 0 } && at == at.sorted())
        val source = File("src/main/java/me/proton/sync/$database").readText()
        // Before Android 12 a Keystore that does not answer can look like one without the key: one that seals a value works.
        assertTrue(source.replace(Regex("\\s+"), " ").contains(
            "fun keystoreSeals(context: Context): Boolean = !debugFaultIs(context, \"dead\") && SecureStorage.isHardwareEncrypted(SecureStorage.encrypt(DB_NAME))"
        ))
        val prepare = body(database, "fun prepare(context: Context): Prepared {")
        assertTrue(prepare, prepare.contains("val alreadyEncrypted = dbFile.exists() && !isPlaintext(dbFile)"))
        assertTrue(source.contains("fun count(): Int? = (if (alreadyEncrypted) accountsHere(context) else 0).also { counted = it }\n"))
        // And that start: no file, a passphrase that opens nothing any more, and accounts that stay.
        assertEquals("starts over", start(AEADBadTagException(), AEADBadTagException(), accounts = 0))
    }

    @Test
    fun `a Keystore that fails through a restart of the phone is a lost key`() {
        // A system update can leave a key the Keystore lists and never uses again: the screen says to restart the phone, and
        // when that did not help, the user gets to decide. -1: nothing noted yet, or Android does not say.
        assertTrue(DatabaseEncryption.failedThroughRestart(first = 7, boot = 8))
        for ((first, boot) in listOf(7 to 7, -1 to 8, 7 to -1, -1 to -1, 8 to 7)) {
            assertFalse("$first, $boot", DatabaseEncryption.failedThroughRestart(first, boot))
        }
        val reason = body(database, "private fun reason(context: Context, e: Exception, accounts: Int?, atStart: Boolean): DataRecovery.Reason {")
        val steps = listOf(
            "if (e is AEADBadTagException) return reasonOf(e, accounts)",
            "if (failsForGood(context)) return DataRecovery.Reason.LOST",
            "if (atStart) noteFailure(context) return reasonOf(e, accounts)",
        )
        val at = steps.map { reason.indexOf(it) }
        assertTrue(reason, at.all { it >= 0 } && at == at.sorted())
        // Noted by a start of the app, and by a start-over whose Keystore seals nothing (StartOver.run): with the key gone for
        // good no read fails for the Keystore's sake, and the restart would not count. At the first one that fails.
        val note = body(database, "fun noteFailure(context: Context) {")
        assertTrue(note, note.endsWith("if (boot >= 0 && !prefs.contains(KEY_FAILS_SINCE_BOOT)) prefs.edit().putInt(KEY_FAILS_SINCE_BOOT, boot).commit()"))
        // A start that opens the passphrase forgets it.
        val prepare = body(database, "fun prepare(context: Context): Prepared {")
        assertTrue(prepare, prepare.contains("if (it.contains(KEY_FAILS_SINCE_BOOT)) it.edit().remove(KEY_FAILS_SINCE_BOOT).apply()"))
    }

    @Test
    fun `only a debug build can be told that the passphrase does not read`() {
        val fault = body(database, "private fun debugFault(prefs: SharedPreferences): Exception? = if (!BuildConfig.DEBUG) null else {")
        assertTrue(fault, fault.contains("\"lost\" -> AEADBadTagException(") && fault.contains("\"silent\", \"dead\" -> UnrecoverableKeyException("))
        val code = File("src/main/java/me/proton/sync/$database").readText().replace(Regex("\\s+"), " ")
        assertTrue(code.contains("private fun debugFaultIs(context: Context, fault: String): Boolean = BuildConfig.DEBUG && "))
        assertTrue(code.contains("private fun loadNativeLibrary(context: Context): Boolean = !debugFaultIs(context, \"incomplete\") && loadNativeLibrary()"))
        val callers = listOf("main", "play", "direct", "debug").flatMap { root -> File("src/$root/java").walkTopDown().filter { it.extension == "kt" } }
            .filter { "setDebugFault(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("DatabaseEncryption.kt", "DebugCommandActivity.kt"), callers)
    }
}
