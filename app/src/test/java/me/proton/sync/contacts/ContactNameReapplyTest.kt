package me.proton.sync.contacts

import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-113 (2.2.10): a change of the name mode reaches every contact on the phone that Proton has no structured name for.
 * Through 2.2.9 the account's flag was cleared at the end of the pass whatever became of each contact, so one whose card
 * did not decrypt because a key was missing that run (a post-quantum account's key, say) kept the old layout until it
 * changed on Proton. Now the contacts the pass did not settle are kept by Proton id and fetched again by each later
 * sync. Made-up accounts and ids only.
 */
class ContactNameReapplyTest {

    private val account = "names-a@example.test"

    private val adapter: String by lazy {
        File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
    }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n")
    }

    @Test
    fun `what a pass did not settle is owed, and only that`() {
        assertEquals(setOf("c2", "c3"), ContactNameReapply.next(setOf("c1", "c2", "c3"), setOf("c1", "c9")))
        assertEquals(emptySet<String>(), ContactNameReapply.next(setOf("c1"), setOf("c1")))
        assertEquals(emptySet<String>(), ContactNameReapply.next(emptySet(), setOf("c1")))
    }

    @Test
    fun `the owed contacts are kept per account, written only when they change, and removed when none is left`() {
        val prefs = FakePrefs()
        val key = SyncPreferences.contactNameReapplyOwedKey(account)
        ContactNameReapply.store(prefs, account, emptySet())
        assertFalse(prefs.contains(key))
        ContactNameReapply.store(prefs, account, setOf("c1", "c2"))
        assertEquals(setOf("c1", "c2"), ContactNameReapply.owed(prefs, account))
        val stored = prefs.values[key]
        ContactNameReapply.store(prefs, account, setOf("c2", "c1"))
        assertTrue(prefs.values[key] === stored)
        assertEquals(emptySet<String>(), ContactNameReapply.owed(prefs, "names-b@example.test"))
        ContactNameReapply.store(prefs, account, emptySet())
        assertFalse(prefs.contains(key))
    }

    @Test
    fun `the owed list goes with its account, moves with a rename, never travels, and is no name mode`() {
        val key = SyncPreferences.contactNameReapplyOwedKey(account)
        assertEquals("contact_name_reapply_owed_$account", key)
        assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
        assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
        assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf(account)))
        assertEquals(SyncPreferences.contactNameReapplyOwedKey("renamed"), SyncPreferences.renamedAccountKey(key, account, "renamed"))
        // Proton ids: nothing for a backup restored on another phone, and outside the name mode's exportable prefix.
        assertFalse(BackupSettings.isExportable(key))
        assertFalse(key.startsWith(ContactNameMode.key("")))
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    @Test
    fun `the pass takes the flag's contacts and the owed ones, and settles only what it wrote or never can`() {
        val plan = squash(code(body("private suspend fun planHeaders(")))
        // One a contact rule holds for the user's answer among them while it is on the phone (R10-REV-5): handled at the
        // header, it left the owed list, and after "Keep on phone" it kept the old layout for good.
        assertTrue(plan, plan.contains(
            "val reapplyName = (nameModeReapply || contactMeta.id in nameModeOwed) && existing != null && existing.serverHasN != 1 " +
                "if (reapplyName && (step != HeaderFilterStep.CONSUMED || existing.androidRawContactId != null)) nameLayoutScope += contactMeta.id " +
                "if (step == HeaderFilterStep.CONSUMED) continue"
        ))
        assertTrue(plan, plan.contains("nameModeReapply = reapplyName,"))

        val apply = squash(code(body("private suspend fun applyFetchedContacts(")))
        assertTrue(apply, apply.contains("if (step.settlesNameLayout) nameLayoutSettled += contactMeta.id"))
        assertEquals(apply, 1, Regex(Regex.escape("nameLayoutSettled +=")).findAll(apply).count())
        // Written, or nothing to write for ever: settled. An unsent edit, a declined write, a failure, a card that did not
        // decrypt for want of a key and a stopped pass leave the contact owed.
        val steps = squash(adapter.substringAfter("private enum class ContactStep(").substringBefore("\n    }\n"))
        for (step in listOf(
            "WRITTEN(recordsGroups = false, settlesNameLayout = true)", "LEFT(recordsGroups = true, settlesNameLayout = true)",
            "HELD(recordsGroups = true, settlesNameLayout = false)", "RETRY_FOR_KEY(recordsGroups = false, settlesNameLayout = false)",
            "STOPPED(recordsGroups = false, settlesNameLayout = false)", "EDITED(recordsGroups = false, settlesNameLayout = false)",
            "HELD_FOR_ANSWER(recordsGroups = false, settlesNameLayout = false)",
        )) assertTrue(steps, steps.contains(step))
        val one = squash(code(body("private suspend fun applyFetchedContact(")))
        // Nothing readable came of its cards, for good (leaveUnread ends as LEFT).
        assertTrue(one, one.contains("val card = decodeFetchedCard(parentAccountName, contactDetail) ?: return leaveUnread(parentAccountName, contactMeta)"))
        assertTrue(squash(code(body("private suspend fun leaveUnread("))).trimEnd().endsWith("return ContactStep.LEFT"))
        val left = squash(code(body("private suspend fun recordWithoutWriting(")))
        assertTrue(left, left.substringAfter("if (contactMeta.id in rejudgeNoWrite) {").contains("return ContactStep.HELD }"))
        assertTrue(one, one.contains(
            "if (noteUndecryptableContact(parentAccountName, contactMeta.id, e, syncResult)) ContactStep.RETRY_FOR_KEY else leaveUnread(parentAccountName, contactMeta)"
        ))

        val perform = squash(code(body("private suspend fun performContactsSync(")))
        assertTrue(perform, perform.contains(
            "if (nameModeReapply || nameModeOwed.isNotEmpty()) { " +
                "settleNameModeReapply(parentAccountName, nameMode, nameModeReapply, plan.nameLayoutScope, nameLayoutSettled) }"
        ))
        // Settled after the whole download pass, as the flag was cleared through 2.2.9.
        assertTrue(perform, perform.indexOf("settleNameModeReapply(") > perform.indexOf("applyFetchedContacts("))
        assertFalse(perform, perform.contains("ContactNameMode.clearReapply("))
    }

    @Test
    fun `the flag goes only while the mode is still the one the pass applied`() {
        val settle = squash(code(body("private fun settleNameModeReapply(")))
        assertTrue(settle, settle.contains("val owed = ContactNameReapply.next(scope, settled)"))
        assertTrue(settle, settle.contains(
            "if (flagSet && ContactNameMode.of(context, parentAccountName) == mode) ContactNameMode.clearReapply(context, parentAccountName)"
        ))
        assertFalse(adapter.contains("suspend fun settleNameModeReapply("))
    }
}
