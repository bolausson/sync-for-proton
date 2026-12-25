package me.proton.sync.contacts

import android.content.SharedPreferences
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.ContactConflictPrompts.Shown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The contacts' collision prompts go with their account (2.2.10, review finding SH-1 on the removed accounts' keys). An
 * ongoing prompt outlived its account's removal, and once the account was signed in again under the same name, its
 * "Use Proton's" (pressed only to clear it) dropped that contact's next edit on the phone. Now each prompt carries a tag
 * naming its account: a removal and a rename take it down, a sync posts none for an account that is gone, and an answer
 * for an account that is gone is not stored. The answers and prompts also go when the account's contacts are taken off
 * the phone (contacts sync switched off with them removed, a forced Remote-to-Local re-sync), whose later copies they
 * reached the same way.
 *
 * And a prompt goes with its contact (2.2.10, found on the Note 10+: two prompts stayed up about contacts deleted days
 * before): where a sync removes the contact, and, for whatever else left one behind, in every sync once its header pass is
 * through, which keeps only the prompts and answers of the contacts it found changed on both sides.
 */
class ContactConflictPromptsTest {

    private val account = "me@example.test"
    private val removed = "gone@example.test"

    @Test
    fun `a prompt's tag names its account, and no other notification reads as a prompt`() {
        for (name in listOf(account, "Work", "a_b", "a:b", "contact_conflict:x", "")) {
            assertEquals(name, ContactConflictPrompts.accountOf(ContactConflictPrompts.tagOf(name)))
        }
        // Untagged (every other notification of the app, and a prompt 2.2.9 posted) or tagged otherwise: not a prompt.
        assertNull(ContactConflictPrompts.accountOf(null))
        assertNull(ContactConflictPrompts.accountOf(account))
        assertNull(ContactConflictPrompts.accountOf("event_conflict_${account}_e1"))
        assertNull(ContactConflictPrompts.accountOf("contact_conflict_$account"))
    }

    @Test
    fun `a removal takes down only the prompts of the accounts that are gone`() {
        val live1 = Shown(ContactConflictPrompts.tagOf(account), 20_001)
        val live2 = Shown(ContactConflictPrompts.tagOf(account), 20_002)
        val gone1 = Shown(ContactConflictPrompts.tagOf(removed), 20_001)
        val gone2 = Shown(ContactConflictPrompts.tagOf(removed), 20_003)
        // Untagged notifications, one with a prompt's very id, and an untagged prompt of 2.2.9: never taken for one.
        val untagged = Shown(null, 20_001)
        val progress = Shown(null, 1)
        val shown = listOf(live1, gone1, untagged, live2, progress, gone2)

        assertEquals(listOf(gone1, gone2), ContactConflictPrompts.ofRemovedAccounts(shown, setOf(account)))
        assertEquals(listOf(live1, gone1, live2, gone2), ContactConflictPrompts.ofRemovedAccounts(shown, emptySet()))
        assertEquals(emptyList<Shown>(), ContactConflictPrompts.ofRemovedAccounts(shown, setOf(account, removed)))
    }

    @Test
    fun `a rename takes down the old name's prompts only`() {
        val old = Shown(ContactConflictPrompts.tagOf(account), 20_001)
        // A name that begins with the old one is another account.
        val longer = Shown(ContactConflictPrompts.tagOf("${account}x"), 20_002)
        val other = Shown(ContactConflictPrompts.tagOf("other@example.test"), 20_001)
        val shown = listOf(old, longer, other, Shown(null, 20_001))

        assertEquals(listOf(old), ContactConflictPrompts.ofAccount(shown, account))
        assertEquals(emptyList<Shown>(), ContactConflictPrompts.ofAccount(shown, "new@example.test"))
    }

    @Test
    fun `an answer stored while its account was gone does not reach an account signed in again under that name`() {
        // The answer of a prompt pressed after the removal, had it been stored: dropped while the account is gone.
        val answer = "conflict_${removed}_contact_1"
        assertEquals(setOf(answer), SyncPreferences.idKeysOfRemovedAccounts(listOf(answer), setOf(account)))
        // Once the account is back, the rule keeps it: so the prompt has to be gone by then, and its answer never stored.
        assertEquals(emptySet<String>(), SyncPreferences.idKeysOfRemovedAccounts(listOf(answer), setOf(account, removed)))
        assertEquals(
            listOf(Shown(ContactConflictPrompts.tagOf(removed), 7)),
            ContactConflictPrompts.ofRemovedAccounts(listOf(Shown(ContactConflictPrompts.tagOf(removed), 7)), setOf(account)),
        )
    }

    // ---- A prompt goes with its contact ---------------------------------------------------------------------------------

    private fun prompt(contact: String, of: String = account) =
        Shown(ContactConflictPrompts.tagOf(of), ContactConflictPrompts.idOf(contact), ProtonSyncApp.CHANNEL_CONFLICT)

    @Test
    fun `a prompt's id is its contact's, as every version posted it`() {
        // As ContactsSyncAdapter.showConflictNotification built it through 2.2.9: a prompt still up is found by it.
        for (contact in listOf("c1", "Zm9vYmFyMDEyMzQ1Njc4OQ==", "")) {
            assertEquals(20_000 + contact.hashCode(), ContactConflictPrompts.idOf(contact))
        }
    }

    @Test
    fun `the prompts of the contacts a sync removed go, and no other contact's`() {
        val shown = listOf(prompt("c1"), prompt("c2"), prompt("c3"), prompt("c1", removed), Shown(null, ContactConflictPrompts.idOf("c1")))
        // c2's was posted by this very sync, a moment before it removed c1 and c3.
        assertEquals(listOf(prompt("c1"), prompt("c3")), ContactConflictPrompts.ofContacts(shown, account, listOf("c1", "c3", "c9")))
        assertEquals(emptyList<Shown>(), ContactConflictPrompts.ofContacts(shown, account, emptyList()))
    }

    @Test
    fun `only the prompts of the contacts a sync still finds changed on both sides stay`() {
        val stuck = prompt("deleted-long-ago")
        val standing = prompt("c1")
        val other = prompt("c1", removed)
        // One 2.2.9 posted had no tag; nothing else is posted in the contacts' own channel. Any other notification stays.
        val untagged = Shown(null, ContactConflictPrompts.idOf("deleted-long-ago"), ProtonSyncApp.CHANNEL_CONFLICT)
        val calendars = Shown(null, ContactConflictPrompts.idOf("deleted-long-ago"), "sync_status")
        val shown = listOf(stuck, standing, other, untagged, calendars)
        assertEquals(listOf(stuck, untagged), ContactConflictPrompts.overtaken(shown, account, setOf("c1", "c2")))
        assertEquals(listOf(stuck, standing, untagged), ContactConflictPrompts.overtaken(shown, account, emptySet()))
    }

    @Test
    fun `the answers about any other contact go with them, and no other account's`() {
        val prefs = CastingPrefs(FakePrefs())
        val stay = mapOf(
            // Still changed on both sides: a Skip that holds, and an answer given while the sync ran.
            "conflict_work_c1" to ConflictResolutionReceiver.DECISION_SKIP,
            "conflict_work_c2" to ConflictResolutionReceiver.DECISION_REMOTE,
            // Another account's, one whose name begins with this one's and an underscore included.
            "conflict_work_personal_c3" to ConflictResolutionReceiver.DECISION_SKIP,
            "conflict_${account}_c3" to ConflictResolutionReceiver.DECISION_LOCAL,
            // The calendar's holds, and a key of the shape that holds no answer.
            "conflict_held_work" to setOf("event-1"),
            "conflict_work_c9" to "something else",
        )
        prefs.inner.values.putAll(stay)
        for ((contact, answer) in listOf("c3" to "skip", "c4" to "local", "c5" to "remote")) prefs.inner.values["conflict_work_$contact"] = answer
        val accounts = listOf("work", "work_personal", account)
        assertEquals(3, ConflictResolutionReceiver.clearDecisionsExcept(prefs, "work", setOf("c1", "c2"), accounts))
        assertEquals(stay, prefs.inner.values.toMap())
        assertEquals(0, ConflictResolutionReceiver.clearDecisionsExcept(prefs, "work", setOf("c1", "c2"), accounts))
        // A "Keep mine" with its version is an answer like the others.
        prefs.inner.values["conflict_work_c6"] = ConflictResolutionReceiver.keepMine(1_789_996_039L)
        assertEquals(1, ConflictResolutionReceiver.clearDecisionsExcept(prefs, "work", setOf("c1", "c2"), accounts))
        // And "Use Proton's" with the phone's version it was given about.
        prefs.inner.values["conflict_work_c7"] = ConflictResolutionReceiver.useProtons("0011223344556677")
        assertEquals(1, ConflictResolutionReceiver.clearDecisionsExcept(prefs, "work", setOf("c1", "c2"), accounts))
    }

    @Test
    fun `Keep mine stands for the version of Proton's it was given about, Skip for any (R10-REV-8)`() {
        val mine = ConflictResolutionReceiver.keepMine(1_789_996_039L)
        assertEquals("local:1789996039", mine)
        assertEquals(ConflictResolutionReceiver.DECISION_LOCAL, ConflictResolutionReceiver.answerAbout(mine, 1_789_996_039L))
        // Changed on Proton again before the phone's version got there: asked again.
        assertNull(ConflictResolutionReceiver.answerAbout(mine, 1_789_996_040L))
        // A prompt that named no version (one an older version posted): any, as through 2.2.9.
        assertEquals("local", ConflictResolutionReceiver.keepMine(0L))
        assertEquals("local", ConflictResolutionReceiver.answerAbout("local", 1_789_996_040L))
        for (other in listOf(ConflictResolutionReceiver.DECISION_REMOTE, ConflictResolutionReceiver.DECISION_SKIP, null)) {
            assertEquals(other, ConflictResolutionReceiver.answerAbout(other, 1_789_996_040L) { error("read for a Use Proton's with its version alone") })
        }
    }

    @Test
    fun `Use Proton's stands for the phone's version it was given about (R10B-REV-6)`() {
        val theirs = ConflictResolutionReceiver.useProtons("0011223344556677")
        assertEquals("remote:0011223344556677", theirs)
        assertEquals("remote", ConflictResolutionReceiver.answerAbout(theirs, 1L) { "0011223344556677" })
        // Whatever version Proton lists by now: its latest replaces the phone's.
        assertEquals("remote", ConflictResolutionReceiver.answerAbout(theirs, 2L) { "0011223344556677" })
        // Edited on the phone since: asked again.
        assertNull(ConflictResolutionReceiver.answerAbout(theirs, 1L) { "7766554433221100" })
        // Rows that cannot be read, and a prompt that carried no version (one an older version posted): as through 2.2.9.
        assertEquals("remote", ConflictResolutionReceiver.answerAbout(theirs, 1L) { null })
        assertEquals("remote", ConflictResolutionReceiver.useProtons(null))
        assertEquals("remote", ConflictResolutionReceiver.answerAbout("remote", 1L) { "7766554433221100" })
    }

    @Test
    fun `a manual sync clears the Skip answers of its own account only`() {
        // "conflict_work_" also begins every answer of an account called "work_personal".
        val prefs = FakePrefs()
        prefs.values["conflict_work_c1"] = ConflictResolutionReceiver.DECISION_SKIP
        prefs.values["conflict_work_personal_c1"] = ConflictResolutionReceiver.DECISION_SKIP
        assertEquals(1, ConflictResolutionReceiver.clearAllSkipDecisions(prefs, "work", listOf("work", "work_personal")))
        assertEquals(setOf("conflict_work_personal_c1"), prefs.values.keys)
    }

    /**
     * One account's contacts on a phone and on Proton, sync after sync, as the adapter runs them: the header pass posts or
     * keeps each open collision's prompt and sweeps the others, then the removals and the uploads.
     */
    private inner class Phone {
        val prefs = FakePrefs()
        val onProton = LinkedHashSet<String>()
        val onPhone = LinkedHashSet<String>()
        val changedOnBoth = LinkedHashSet<String>()
        val deletedOnPhone = LinkedHashSet<String>()

        /** Contacts with an edit on the phone to send, and those whose edit reached Proton. */
        val edited = LinkedHashSet<String>()
        val sent = LinkedHashSet<String>()
        var screen = listOf<Shown>()

        /** Proton's modify time of each contact's version, what the phone's holds, and whether an upload gets through. */
        val version = HashMap<String, Long>().withDefault { 100L }
        val copy = HashMap<String, String>().withDefault { "first" }
        var online = true

        /** The phone's version each prompt on screen carries, and the contacts whose phone version "Use Proton's" dropped. */
        private val asked = HashMap<String, String>()
        val dropped = LinkedHashSet<String>()

        fun answer(contact: String): String? = prefs.getString("conflict_${account}_$contact", null)

        fun press(contact: String, answer: String) {
            val stored = when (answer) {
                ConflictResolutionReceiver.DECISION_LOCAL -> ConflictResolutionReceiver.keepMine(version.getValue(contact))
                ConflictResolutionReceiver.DECISION_REMOTE -> ConflictResolutionReceiver.useProtons(asked[contact])
                else -> answer
            }
            prefs.values["conflict_${account}_$contact"] = stored
            screen = screen - prompt(contact)
        }

        private fun forget(gone: List<String>) {
            ConflictResolutionReceiver.clearDecisions(prefs, account, gone)
            screen = screen - ContactConflictPrompts.ofContacts(screen, account, gone).toSet()
        }

        /** [during]: what the user does once this run's header pass is through. */
        fun sync(during: () -> Unit = {}) {
            // Applied, "Keep mine" by the upload, which keeps the answer until it went through, and "Use Proton's" by the
            // download: one version on both sides again.
            val mine = LinkedHashSet<String>()
            for (contact in changedOnBoth.toList()) {
                when (ConflictResolutionReceiver.answerAbout(answer(contact), version.getValue(contact)) { copy.getValue(contact) }) {
                    ConflictResolutionReceiver.DECISION_LOCAL -> mine += contact
                    ConflictResolutionReceiver.DECISION_REMOTE -> {
                        prefs.values.remove("conflict_${account}_$contact")
                        changedOnBoth -= contact
                        dropped += contact
                    }
                    null -> prefs.values.remove("conflict_${account}_$contact")
                }
            }
            val open = changedOnBoth.filterTo(LinkedHashSet()) { it in onProton && it in onPhone && it !in mine }
            for (contact in open.filter { answer(it) == null }) {
                screen = screen - prompt(contact) + prompt(contact)
                asked[contact] = copy.getValue(contact)
            }
            ConflictResolutionReceiver.clearDecisionsExcept(prefs, account, open + mine, listOf(account))
            screen = screen - ContactConflictPrompts.overtaken(screen, account, open).toSet()
            during()
            if (online) {
                changedOnBoth -= mine
                ConflictResolutionReceiver.clearDecisions(prefs, account, mine)
                // The upload's gate (passesConflictGate): held while the contact is changed on both sides, whatever is stored.
                sent += edited - open + mine
                edited -= edited - open
            }
            val gone = onPhone.filter { it !in onProton }
            onPhone -= gone.toSet()
            forget(gone)
            val deletions = deletedOnPhone.filter { it !in open }
            deletedOnPhone -= deletions.toSet()
            onProton -= deletions.toSet()
            forget(deletions)
        }
    }

    @Test
    fun `the prompts follow their contacts, sync after sync`() {
        val phone = Phone()
        listOf("web-deleted", "phone-deleted", "settled", "open", "skipped").forEach { phone.onProton += it; phone.onPhone += it }
        phone.changedOnBoth += phone.onPhone
        // Two prompts an earlier version left about contacts gone long ago, and the answer given to one of them.
        phone.screen = listOf(prompt("old-1"), prompt("old-2"))
        phone.press("old-3", ConflictResolutionReceiver.DECISION_REMOTE)
        phone.sync()
        assertEquals(phone.onPhone.map { prompt(it) }, phone.screen)
        assertNull(phone.answer("old-3"))

        phone.press("skipped", ConflictResolutionReceiver.DECISION_SKIP)
        // Deleted in Proton web while its prompt is up; settled as the phone took Proton's copy; one deleted on the phone.
        phone.onProton -= "web-deleted"
        phone.changedOnBoth -= setOf("settled", "phone-deleted")
        phone.deletedOnPhone += "phone-deleted"
        phone.onPhone -= "phone-deleted"
        phone.sync()
        assertEquals(setOf("settled", "open", "skipped"), phone.onProton)
        // Only the open one's prompt is up, and the Skip holds until the next manual sync.
        assertEquals(listOf(prompt("open")), phone.screen)
        assertEquals(ConflictResolutionReceiver.DECISION_SKIP, phone.answer("skipped"))

        // Its question outlives any number of syncs, and an answer given while one runs waits for the next, which applies it.
        phone.sync()
        assertEquals(listOf(prompt("open")), phone.screen)
        phone.sync { phone.press("open", ConflictResolutionReceiver.DECISION_LOCAL) }
        assertEquals(emptyList<Shown>(), phone.screen)
        assertEquals(ConflictResolutionReceiver.keepMine(100L), phone.answer("open"))
        phone.sync()
        assertEquals(emptyList<Shown>(), phone.screen)
        assertNull(phone.answer("open"))
        assertEquals(setOf("settled", "open", "skipped"), phone.onProton)
    }

    @Test
    fun `Keep mine waits until its upload went through, and is asked about again only for a later version (R10-REV-8)`() {
        val phone = Phone()
        phone.onProton += "c1"
        phone.onPhone += "c1"
        phone.changedOnBoth += "c1"
        phone.sync()
        phone.press("c1", ConflictResolutionReceiver.DECISION_LOCAL)
        // Proton answers HTTP 503, sync after sync: through 2.2.9 the answer was gone with the first, and the prompt back.
        phone.online = false
        repeat(3) { phone.sync(); assertEquals(emptyList<Shown>(), phone.screen) }
        assertEquals(emptySet<String>(), phone.sent)
        phone.online = true
        phone.sync()
        assertEquals(setOf("c1"), phone.sent)
        assertNull(phone.answer("c1"))
        // Changed in Proton web while the answered version still waits to go up: that change was never asked about.
        phone.sent.clear()
        phone.changedOnBoth += "c1"
        phone.press("c1", ConflictResolutionReceiver.DECISION_LOCAL)
        phone.online = false
        phone.sync()
        phone.version["c1"] = 200L
        phone.online = true
        phone.sync()
        assertEquals(emptySet<String>(), phone.sent)
        assertEquals(listOf(prompt("c1")), phone.screen)
        assertNull(phone.answer("c1"))
    }

    @Test
    fun `an edit made after Use Proton's is asked about, not dropped with the one before (R10B-REV-6)`() {
        val phone = Phone()
        phone.onProton += "c1"
        phone.onPhone += "c1"
        phone.changedOnBoth += "c1"
        phone.sync()
        phone.press("c1", ConflictResolutionReceiver.DECISION_REMOTE)
        // On Manual only the next sync can be hours away. Through 2.2.9 this edit went with the one the prompt asked about.
        phone.copy["c1"] = "second"
        phone.sync()
        assertEquals(emptySet<String>(), phone.dropped)
        assertEquals(listOf(prompt("c1")), phone.screen)
        assertNull(phone.answer("c1"))
        // Pressed again, about what the phone holds now.
        phone.press("c1", ConflictResolutionReceiver.DECISION_REMOTE)
        phone.sync()
        assertEquals(setOf("c1"), phone.dropped)
        assertEquals(emptyList<Shown>(), phone.screen)
        assertNull(phone.answer("c1"))
    }

    @Test
    fun `an answer to a prompt whose collision is over never reaches the contact's next edit`() {
        // Through 2.2.9: the prompt stayed up after the collision was over, and "Use Proton's", pressed to be rid of it, was
        // applied to the contact's next edit on the phone, which it dropped (ContactsSyncAdapter.passesConflictGate).
        val phone = Phone()
        phone.onProton += "c1"
        phone.onPhone += "c1"
        // The prompt of a collision that is over, as 2.2.9 left it on screen, and pressed before the first sync.
        phone.press("c1", ConflictResolutionReceiver.DECISION_REMOTE)
        phone.edited += "c1"
        phone.sync()
        assertEquals("the edit goes up", setOf("c1"), phone.sent)
        assertNull(phone.answer("c1"))
        // Not pressed: gone from the screen before this run's upload.
        phone.screen = listOf(prompt("c1"))
        phone.sync { assertEquals(emptyList<Shown>(), phone.screen) }
        // Pressed as this run took it down: the upload asks no stored answer, and the next run drops it.
        phone.sent.clear()
        phone.edited += "c1"
        phone.sync { phone.press("c1", ConflictResolutionReceiver.DECISION_REMOTE) }
        assertEquals(setOf("c1"), phone.sent)
        phone.sync()
        assertNull(phone.answer("c1"))
    }

    // ---- The answers about contacts taken off the phone ---------------------------------------------------------------

    @Test
    fun `the answers about removed copies go, and nothing else`() {
        val prefs = FakePrefs()
        prefs.values["conflict_${account}_c1"] = ConflictResolutionReceiver.DECISION_REMOTE
        prefs.values["conflict_${account}_c2"] = ConflictResolutionReceiver.DECISION_SKIP
        prefs.values["conflict_${account}_c3"] = ConflictResolutionReceiver.DECISION_LOCAL
        prefs.values["conflict_other@example.test_c1"] = ConflictResolutionReceiver.DECISION_REMOTE
        prefs.values["conflict_held_$account"] = setOf("event-1")
        // c1 and c2 were on the phone and are gone; c4 had no answer; c3 was not among them.
        assertEquals(2, ConflictResolutionReceiver.clearDecisions(prefs, account, listOf("c1", "c2", "c4")))
        assertEquals(
            setOf("conflict_${account}_c3", "conflict_other@example.test_c1", "conflict_held_$account"),
            prefs.values.keys,
        )
        assertEquals(0, ConflictResolutionReceiver.clearDecisions(prefs, account, emptyList()))
    }

    /** Android's own reading of a stored value: getString casts, and throws on a string set. */
    private class CastingPrefs(val inner: FakePrefs) : SharedPreferences by inner {
        override fun getString(key: String, defValue: String?): String? = (inner.values[key] as String?) ?: defValue
    }

    @Test
    fun `a manual sync's clear of the Skip answers reads no collision hold as an answer`() {
        // The calendar's collision holds are string sets under conflict_held_<account> and conflict_local_wins_<account>:
        // an account called "held" or "local" read them as its own answers, and getString threw on the button's tap.
        for (name in listOf("held", "local")) {
            val prefs = CastingPrefs(FakePrefs())
            prefs.inner.values["conflict_held_$account"] = setOf("event-1")
            prefs.inner.values["conflict_local_wins_$account"] = setOf("event-2")
            prefs.inner.values["conflict_${name}_c1"] = ConflictResolutionReceiver.DECISION_SKIP
            prefs.inner.values["conflict_${name}_c2"] = ConflictResolutionReceiver.DECISION_REMOTE
            assertEquals(name, 1, ConflictResolutionReceiver.clearAllSkipDecisions(prefs, name))
            assertEquals(
                name,
                setOf("conflict_held_$account", "conflict_local_wins_$account", "conflict_${name}_c2"),
                prefs.inner.values.keys,
            )
        }
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun source(path: String) = squash(code(File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")))

    private fun count(text: String, what: String): Int = Regex(Regex.escape(what)).findAll(text).count()

    @Test
    fun `the sync posts each prompt under its account's tag, and none for an account that is gone`() {
        val post = source("contacts/ContactsSyncAdapter.kt")
            .substringAfter("private fun showConflictNotification(").substringBefore("SyncLog.i(TAG, \"Conflict notification shown for")
        val check = "if (!ContactConflictPrompts.accountExists(context, accountName)) {"
        assertTrue(post, post.indexOf(check) in 0 until post.indexOf("val contactName ="))
        assertTrue(post, post.contains("val notificationTag = ContactConflictPrompts.tagOf(accountName)"))
        assertTrue(post, post.contains("putExtra(ConflictResolutionReceiver.EXTRA_NOTIFICATION_TAG, notificationTag)"))
        assertTrue(post, post.contains("putExtra(ConflictResolutionReceiver.EXTRA_MODIFY_TIME, contactMeta.modifyTime)"))
        assertTrue(post, post.contains("val phoneCopy = phoneCopyOf(accountName, provider, rawContactId)"))
        assertTrue(post, post.contains("putExtra(ConflictResolutionReceiver.EXTRA_PHONE_COPY, phoneCopy)"))
        assertTrue(post, post.contains("nm?.notify(notificationTag, notificationId, notification)"))
        // No untagged post is left, which nothing but its own buttons could take down.
        assertEquals(post, 1, count(post, ".notify("))
        // Posted again by every sync while the collision stands: one still on screen makes no sound again.
        assertTrue(post, post.contains(".setOngoing(true) .setOnlyAlertOnce(true)"))
    }

    @Test
    fun `an answer is stored only while its account exists, and the prompt goes under its tag either way`() {
        val receive = source("contacts/ConflictResolutionReceiver.kt")
            .substringAfter("override fun onReceive(").substringBefore("companion object")
        val check = "if (ContactConflictPrompts.accountExists(context, accountName)) {"
        assertEquals(receive, 1, count(receive, check))
        val stored = receive.substringAfter(check).substringBefore("} else {")
        // Nothing is stored before the check or in its else.
        assertEquals(receive, 0, count(receive.substringBefore(check), "putString("))
        assertEquals(receive, 0, count(receive.substringAfter(check).substringAfter("} else {"), "putString("))
        for (decision in listOf("keepMine(intent.getLongExtra(EXTRA_MODIFY_TIME, 0L))", "useProtons(intent.getStringExtra(EXTRA_PHONE_COPY))", "DECISION_SKIP")) {
            assertTrue(stored, stored.contains("prefs.edit().putString(key, $decision).apply()"))
            assertEquals(receive, 1, count(receive, "putString(key, $decision)"))
        }
        assertEquals(receive, 3, count(receive, "putString("))
        assertTrue(receive, receive.contains("val notificationTag = intent.getStringExtra(EXTRA_NOTIFICATION_TAG)"))
        // A null tag (a prompt 2.2.9 posted) cancels by the id alone, as NotificationManager.cancel(id) does.
        assertTrue(receive, receive.trimEnd().endsWith("nm?.cancel(notificationTag, notificationId) }"))
    }

    @Test
    fun `a removal and a rename take the prompts down`() {
        val app = source("ProtonSyncApp.kt")
        val forget = app.substringAfter("private fun forgetRemovedAccounts(").substringBefore("private fun renameAccountInPrefs(")
        val cancel = "me.proton.sync.contacts.ContactConflictPrompts.cancelForRemovedAccounts(this, activeNames)"
        // Before anything returns early: an account that left no keys behind still had its prompts taken down.
        assertTrue(forget, forget.indexOf(cancel) in 0 until forget.indexOf("if (removed.isEmpty() && idKeys.isEmpty()) return"))
        val rename = app.substringAfter("fun renameParentAccount(").substringBefore("renameAccountInPrefs(oldParent.name, desired)")
        val renamed = "me.proton.sync.contacts.ContactConflictPrompts.cancelForAccount(this, oldParent.name)"
        // Before the rename's own work, under the old name.
        assertTrue(rename, rename.indexOf(renamed) in 0 until rename.indexOf("return try {"))
        assertEquals(app, 1, count(app, "ContactConflictPrompts.cancelForRemovedAccounts("))
        assertEquals(app, 1, count(app, "ContactConflictPrompts.cancelForAccount("))
        // The listener runs it at every start and on every account change.
        val listener = app.substringAfter("accountManager.addOnAccountsUpdatedListener(").substringBefore("}, null, true)")
        assertTrue(listener, listener.contains("forgetRemovedAccounts(activeNames)"))
    }

    @Test
    fun `taking the account's contacts off the phone drops their answers and the prompts`() {
        val forget = "me.proton.sync.contacts.ContactConflictPrompts.forgetRemovedCopies("
        // Contacts sync switched off with its contacts removed: every mapped contact's, once the mappings went.
        val remover = source("SyncedDataRemover.kt").substringAfter("suspend fun removeContacts(")
            .substringBefore("private fun countLocalOnly(")
        assertTrue(remover, remover.contains("val mappings = db.contactSyncDao().getAllByAccount(parentAccountName) " +
            "val fromProton = me.proton.sync.contacts.VanishedRows.rowsFromProton(context, addressBookAccount, parentAccountName, mappings)"))
        assertTrue(remover, remover.contains("$forget context, parentAccountName, mappings.map { it.protonContactId } )"))
        assertTrue(remover, remover.indexOf(forget) > remover.indexOf("db.contactSyncDao().deleteAllByAccount(parentAccountName)"))
        // A forced Remote-to-Local re-sync of the contacts: the same, before their rows are wiped.
        val resync = source("settings/SyncSettingsActivity.kt").substringAfter("private fun performFullResyncRemoteToLocal(")
            .substringBefore("if (section == \"calendar\" || section == \"all\")")
        assertTrue(resync, resync.contains("val mappings = syncDatabase.contactSyncDao().getAllByAccount(account.name) " +
            "val fromProton = me.proton.sync.contacts.VanishedRows.rowsFromProton(this@SyncSettingsActivity, abAccount, account.name, mappings) " +
            "syncDatabase.contactSyncDao().deleteAllByAccount(account.name) " +
            "$forget this@SyncSettingsActivity, account.name, mappings.map { it.protonContactId } )"))
        // A backup restored over the account of its name (its wipe, review finding R2-CNP-2 of the round-2 merge): the
        // same, by the Proton ids read before the mappings go (its own list of raw contact ids is no Proton id).
        val restore = source("backup/ImportManager.kt").substringAfter("private suspend fun wipeLocalAccountData(")
            .substringBefore("private fun writeSettings(")
        assertTrue(restore, restore.contains("val contactMappings = db.contactSyncDao().getAllByAccount(displayName) " +
            "val rawContactIds = me.proton.sync.contacts.VanishedRows.rowsFromProton(context, addressBookOf(context, displayName), displayName, contactMappings)"))
        assertTrue(restore, restore.contains("$forget context, displayName, contactMappings.map { it.protonContactId } )"))
        assertTrue(restore, restore.indexOf(forget) > restore.indexOf("db.contactSyncDao().deleteAllByAccount(displayName)"))
        assertTrue(restore, restore.contains("for (chunk in rawContactIds.chunked(400)) {"))
        // Every flow that wipes the account's contacts and downloads them again: these three.
        val callers = File("src/main/java").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { squash(code(it.readText())).contains(forget) }.map { it.name }.sorted().toList()
        assertEquals(listOf("ImportManager.kt", "SyncSettingsActivity.kt", "SyncedDataRemover.kt"), callers)
        // It drops the answers and takes the account's prompts down, every one: each of its contacts goes.
        val prompts = File("src/main/java/me/proton/sync/contacts/ContactConflictPrompts.kt").readText().replace("\r\n", "\n")
        fun body(signature: String) = squash(code(prompts.substringAfter(signature).substringBefore("\n    }\n")))
        assertEquals(
            "context: Context, accountName: String, protonContactIds: Collection<String>) { " +
                "dropAnswers(context, accountName, protonContactIds) cancelForAccount(context, accountName)",
            body("fun forgetRemovedCopies("),
        )
        assertTrue(body("private fun dropAnswers(").contains("ConflictResolutionReceiver.clearDecisions(prefs, accountName, protonContactIds)"))
    }

    @Test
    fun `a sync drops the prompt and the answer where it removes a contact or sent its deletion, that contact's only`() {
        val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun body(signature: String): String {
            assertTrue("$signature not found", adapter.contains(signature))
            return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
        }
        // Deleted on Proton: those removed, never one held for the question or one a failed removal left on the phone.
        val server = body("private suspend fun applyServerDeletions(")
        assertTrue(server, server.trimEnd().endsWith(
            "ContactConflictPrompts.forgetContacts(context, parentAccountName, plan.remove - failed)"
        ))
        // Deleted on the phone: only once Proton took the deletion, or had lost the contact already.
        val deletion = body("private suspend fun uploadLocalDeletion(")
        val forgotten = deletion.indexOf("ContactConflictPrompts.forgetContacts(context, parentAccountName, listOf(mapping.protonContactId))")
        assertTrue(deletion, forgotten > deletion.indexOf("contactSyncDao.deleteByProtonId(parentAccountName, mapping.protonContactId)"))
        assertTrue(deletion, forgotten < deletion.indexOf("deletionNotTaken("))
        // A filter rule's confirmed removal: those that went, not one left for its unsent edit.
        val filter = body("private suspend fun removeApprovedFilterContacts(")
        assertTrue(filter, filter.contains("if (current != null) contactSyncDao.upsert(current.copy(androidRawContactId = null)) removed += protonId }"))
        assertTrue(filter, filter.trimEnd().endsWith("ContactConflictPrompts.forgetContacts(context, parentAccountName, removed) return failed"))
        // Never the account-wide one in a sync: it took down the prompts this run had just posted.
        assertEquals(adapter, 0, count(squash(code(adapter)), "forgetRemovedCopies("))
        // The debug fixture's clear removes contacts everywhere, and the sync then finds nothing of them to remove.
        val fixture = source("contacts/ContactCardFixture.kt").substringAfter("private suspend fun clear(")
        assertTrue(fixture, fixture.contains("ContactConflictPrompts.forgetContacts(context, account.name, gone)"))
        val helper = source("contacts/ContactConflictPrompts.kt").substringAfter("fun forgetContacts(").substringBefore("fun sweep(")
        assertTrue(helper, helper.contains("dropAnswers(context, accountName, protonContactIds)"))
        assertTrue(helper, helper.contains("cancel(context) { ofContacts(it, accountName, protonContactIds) }"))
    }

    @Test
    fun `every run sweeps by what its own header pass found, which alone reads the answers`() {
        val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun body(signature: String) = squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
        val plan = body("private suspend fun planHeaders(")
        val sweep = plan.indexOf("ContactConflictPrompts.sweep(context, parentAccountName, tally.inConflict, tally.answered)")
        // After every header was routed (and so every open collision's prompt posted), and once in the whole sync.
        assertTrue(plan, sweep > plan.indexOf("conflictUseRemote = conflictUseRemote, activeConflictIds = activeConflictIds, tally = tally ) }"))
        assertTrue(plan, sweep < plan.indexOf("return HeaderPlan("))
        assertEquals(1, count(squash(code(adapter)), "ContactConflictPrompts.sweep("))
        // Every contact on Proton is routed by then, and the upload comes after.
        val perform = body("private suspend fun performContactsSync(")
        assertTrue(perform, perform.indexOf("planHeaders(") in 0 until perform.indexOf("uploadDirtyContacts("))
        assertTrue(plan, plan.contains("for (contactMeta in allContacts) {"))
        // The upload holds a contact changed on both sides and asks no stored answer: "Use Proton's" drops the phone's
        // version only in the header pass, where the contact is known to be changed on both sides.
        assertEquals(1, count(squash(code(adapter)), "ConflictResolutionReceiver.getDecision("))
        val gate = body("private fun passesConflictGate(")
        assertTrue(gate, gate.contains("if (mapping == null || mapping.protonContactId !in activeConflictIds) return true"))
        assertFalse(gate, gate.contains("ConflictResolutionReceiver"))
        // In conflict: the two branches that leave the contact as it is on both sides, a Skip and a prompt just posted. An
        // answer this run applies ("Keep mine", "Use Proton's") ends the collision.
        val route = body("internal fun routeHeader(")
        assertTrue(route, route.contains("when (answerTo(parentAccountName, contactMeta, existing.androidRawContactId, provider)) {"))
        // "Keep mine" stays stored here, spared by the sweep, until Proton took the phone's version (R10-REV-8).
        val mine = route.substringAfter("ConflictResolutionReceiver.DECISION_LOCAL -> {").substringBefore("ConflictResolutionReceiver.DECISION_REMOTE -> {")
        assertTrue(mine, mine.contains("tally.answered += contactMeta.id"))
        assertFalse(mine, mine.contains("clearDecision"))
        assertTrue(body("private fun editReachedProton(").contains(
            "ConflictResolutionReceiver.clearDecisions(prefs, parentAccountName, listOf(protonContactId))"
        ))
        val answer = body("private fun answerTo(")
        assertTrue(answer, answer.contains(
            "ConflictResolutionReceiver.answerAbout(stored, contactMeta.modifyTime) { phoneCopyOf(parentAccountName, provider, rawContactId) }"
        ))
        assertTrue(answer, answer.contains("if (answer == null) {"))
        assertTrue(answer, answer.contains("ConflictResolutionReceiver.clearDecision(context, parentAccountName, contactMeta.id)"))
        // What the prompt carries and what it is compared with are the same digest, the one an upload tells later edits by.
        assertTrue(squash(code(adapter)).contains("rawContactId: Long): String? = PhoneCopy.digestOf(PhoneCopyStore(provider, Account(parentAccountName, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)).rows(rawContactId))"))
        assertEquals(route, 2, count(route, "tally.inConflict += contactMeta.id"))
        for (branch in listOf("ConflictResolutionReceiver.DECISION_SKIP -> {", "else -> { activeConflictIds.add(")) {
            assertTrue(branch, route.substringAfter(branch).substringBefore(" } ").contains("tally.inConflict += contactMeta.id"))
        }
        val posted = route.indexOf("showConflictNotification(")
        assertTrue(route, route.lastIndexOf("tally.inConflict += contactMeta.id") in 0 until posted)
        assertTrue(squash(code(adapter)).contains("val notificationId = ContactConflictPrompts.idOf(contactMeta.id)"))
        val prompts = source("contacts/ContactConflictPrompts.kt").substringAfter("fun sweep(").substringBefore("fun shownIds(")
        assertTrue(prompts, prompts.contains("cancel(context) { overtaken(it, accountName, inConflict) }"))
        assertTrue(prompts, prompts.contains("AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }"))
    }
}
