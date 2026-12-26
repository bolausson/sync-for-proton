package me.proton.sync

import me.proton.sync.calendar.BulkDeletionGuard
import me.proton.sync.calendar.EventConflictGuard
import me.proton.sync.calendar.PendingCancellationStore
import me.proton.sync.contacts.ContactNameMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Every per-account preference key goes with its account (2.2.10). ProtonSyncApp.forgetRemovedAccounts drops the keys of
 * an account that is gone by the prefixes in SyncPreferences.ACCOUNT_SCOPED_PREFIXES, so a builder whose prefix is not
 * listed leaves its key behind, and an account added again under the same name takes it over. The own-rows fixture's
 * key (B-102), the re-time pass's, the failure notification switches and the last failure's reason were such keys until
 * 2.2.10, and so were the keys whose account name comes before a calendar's or a contact's id, which no prefix can take
 * (SyncPreferences.idKeysOfRemovedAccounts drops those now). These tests find the builders themselves, so the next one
 * cannot be missed: its prefix is listed, or the builder is named here with the reason its key is not removed by prefix.
 */
class AccountKeyPrefixesTest {

    private val account = "me@example.test"
    private val other = "other@example.test"
    private val types = listOf("contacts", "calendar")

    /** Single-argument builders whose key is not an account's own, each with the reason. */
    private val notAccountKeys = mapOf(
        "eventAttendeesKey" to "keyed by a Proton event id, not by an account",
        "legacySyncIntervalKey" to "no longer read or written, and its bare sync_interval_ also begins the typed keys",
    )

    /** The two-argument builders whose keys go with their account, listed by sync type, each given the type. */
    private val typedAccountKeys: Map<String, (String) -> String> = mapOf(
        "lastSyncKey" to { t -> SyncPreferences.lastSyncKey(account, t) },
        // The full re-sync's record per type (B-092, 2.2.10): full_resync_<type>_<account>.
        "fullResyncKey" to { t -> SyncPreferences.fullResyncKey(t, account) },
        "lastSyncFailedKey" to { t -> SyncPreferences.lastSyncFailedKey(account, t) },
        "verificationFailedKey" to { t -> SyncPreferences.verificationFailedKey(t, account) },
        "notifySyncFailureKey" to { t -> SyncPreferences.notifySyncFailureKey(t, account) },
        "lastSyncErrorMsgKey" to { t -> SyncPreferences.lastSyncErrorMsgKey(t, account) },
    )

    /** The two-argument builders whose keys are not removed by prefix, each with the reason. */
    private val typedNotByPrefix = mapOf(
        "syncIntervalKey" to "no longer read or written",
        "lastSyncRangeKey" to "the account name comes before a calendar id: idKeysOfRemovedAccounts",
        "lastSweepDayKey" to "built on lastSyncRangeKey",
        "replacementTrustedKey" to "built on lastSyncRangeKey",
        "serverTotalKey" to "built on lastSyncRangeKey",
        "shortListKey" to "built on lastSyncRangeKey",
        "fetchedWholeKey" to "built on lastSyncRangeKey",
        "fetchAgainKey" to "built on lastSyncRangeKey",
        "feedUnansweredKey" to "built on lastSyncRangeKey",
        "feedUnansweredKeptKey" to "built on lastSyncRangeKey",
        "calendarExternalKey" to "built on lastSyncRangeKey",
    )

    private fun builders(arity: Int): List<Method> = SyncPreferences::class.java.declaredMethods.filter {
        it.name.endsWith("Key") && Modifier.isPublic(it.modifiers) && it.returnType == String::class.java &&
            it.parameterTypes.size == arity && it.parameterTypes.all { p -> p == String::class.java }
    }

    /** [key] goes with [account] when it is removed, and stays while it exists. */
    private fun assertGoesWithItsAccount(what: String, key: String) {
        assertEquals("$what: $key", account, SyncPreferences.accountNamesOfKey(key).firstOrNull())
        assertEquals("$what: $key", emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf(account)))
        assertEquals("$what: $key", mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf(other)))
    }

    @Test
    fun `every single-argument builder's key goes with its account`() {
        val found = builders(1)
        assertTrue("only ${found.size} builders found", found.size >= 50)
        for (name in notAccountKeys.keys) assertTrue(name, found.any { it.name == name })
        for (builder in found.filter { it.name !in notAccountKeys }) {
            assertGoesWithItsAccount(builder.name, builder.invoke(SyncPreferences, account) as String)
        }
    }

    @Test
    fun `every two-argument builder is listed by sync type or named with its reason`() {
        val found = builders(2).map { it.name }.toSet()
        assertEquals(typedAccountKeys.keys + typedNotByPrefix.keys, found)
        for ((name, build) in typedAccountKeys) {
            for (type in types) assertGoesWithItsAccount("$name($type)", build(type))
        }
        // Read by a bare prefix, the rest of these keys would be "contacts_<account>": never an account that exists.
        for (type in types) {
            assertTrue(SyncPreferences.accountNamesOfKey(SyncPreferences.syncIntervalKey(account, type)).isEmpty())
            assertTrue(SyncPreferences.accountNamesOfKey(SyncPreferences.lastSyncRangeKey(account, "cal1")).isEmpty())
        }
    }

    @Test
    fun `the keys found missing in 2_2_10 go with a removed account and move with a rename`() {
        val keys = listOf(
            SyncPreferences.debugOwnRowsFixtureKey(account),
            SyncPreferences.timeZoneRetimeKey(account),
            SyncPreferences.notifySyncFailureKey("contacts", account),
            SyncPreferences.notifySyncFailureKey("calendar", account),
            SyncPreferences.lastSyncErrorMsgKey("contacts", account),
            SyncPreferences.lastSyncErrorMsgKey("calendar", account),
        )
        assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(keys, setOf(account)))
        assertEquals(keys.associateWith { account }, SyncPreferences.keysOfRemovedAccounts(keys, setOf(other)))
        assertEquals(
            SyncPreferences.debugOwnRowsFixtureKey("renamed"),
            SyncPreferences.renamedAccountKey(SyncPreferences.debugOwnRowsFixtureKey(account), account, "renamed"),
        )
        assertEquals(
            SyncPreferences.notifySyncFailureKey("calendar", "renamed"),
            SyncPreferences.renamedAccountKey(SyncPreferences.notifySyncFailureKey("calendar", account), account, "renamed"),
        )
    }

    @Test
    fun `no device-wide key is ever read as an account's`() {
        // tz_retime_requested_identity begins with the re-time pass's tz_retime_: read as the key of an account called
        // "requested_identity" it would go at every start, and every start would ask for the re-time syncs again.
        assertTrue(SyncPreferences.KEY_TZ_RETIME_REQUESTED_IDENTITY.startsWith(SyncPreferences.timeZoneRetimeKey("")))
        for (key in SyncPreferences.DEVICE_WIDE_KEYS) {
            assertTrue(key, SyncPreferences.accountNamesOfKey(key).isEmpty())
        }
        assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(SyncPreferences.DEVICE_WIDE_KEYS, emptySet()))
        // An account's own re-time key still goes with it.
        assertGoesWithItsAccount("timeZoneRetimeKey", SyncPreferences.timeZoneRetimeKey(account))
    }

    @Test
    fun `the per-account keys of other objects are listed`() {
        assertGoesWithItsAccount("ContactNameMode.key", ContactNameMode.key(account))
        assertGoesWithItsAccount("ContactNameMode.reapplyKey", ContactNameMode.reapplyKey(account))
        assertGoesWithItsAccount("PendingCancellationStore.key", PendingCancellationStore.key(account))
        assertGoesWithItsAccount("UnsureEmailStore.key", me.proton.sync.calendar.UnsureEmailStore.key(account))
        for (prefix in BulkDeletionGuard.ACCOUNT_KEY_PREFIXES) assertGoesWithItsAccount(prefix, prefix + account)
        for (name in listOf("heldKey", "localWinsKey")) {
            val builder = EventConflictGuard::class.java.getDeclaredMethod(name, String::class.java).apply { isAccessible = true }
            assertGoesWithItsAccount("EventConflictGuard.$name", builder.invoke(EventConflictGuard, account) as String)
        }
    }

    @Test
    fun `a removed account's calendar and contact keys go, an existing account's stay`() {
        val keys = listOf(
            SyncPreferences.lastSyncRangeKey(account, "cal_1"),
            SyncPreferences.lastSweepDayKey(account, "cal_1"),
            SyncPreferences.replacementTrustedKey(account, "cal_1"),
            SyncPreferences.serverTotalKey(account, "cal_1"),
            SyncPreferences.shortListKey(account, "cal_1"),
            SyncPreferences.fetchedWholeKey(account, "cal_1"),
            SyncPreferences.calendarExternalKey(account, "cal_1"),
            "conflict_${account}_contact_1",
        )
        assertEquals(keys.toSet(), SyncPreferences.idKeysOfRemovedAccounts(keys, setOf(other)))
        assertEquals(keys.toSet(), SyncPreferences.idKeysOfRemovedAccounts(keys, emptySet()))
        assertEquals(emptySet<String>(), SyncPreferences.idKeysOfRemovedAccounts(keys, setOf(account, other)))
        // The calendar's collision guard keys begin with conflict_ too: they are its prefixes' (above), never this rule's.
        val guard = listOf("conflict_held_$account", "conflict_local_wins_$account")
        assertEquals(emptySet<String>(), SyncPreferences.idKeysOfRemovedAccounts(guard, emptySet()))
        // A key an existing account could own stays: with "a" here and "a_b" removed, a_b_x may be a's calendar b_x.
        val ambiguous = SyncPreferences.lastSyncRangeKey("a_b", "x")
        assertEquals(emptySet<String>(), SyncPreferences.idKeysOfRemovedAccounts(listOf(ambiguous), setOf("a")))
        assertEquals(setOf(ambiguous), SyncPreferences.idKeysOfRemovedAccounts(listOf(ambiguous), setOf("b")))
        // Keys of any other shape are not this rule's.
        val others = listOf(
            SyncPreferences.KEY_TZ_RETIME_REQUESTED_IDENTITY, SyncPreferences.eventAttendeesKey("e1"),
            SyncPreferences.notifySyncFailureKey("contacts", account), SyncPreferences.timeZoneRetimeKey(account),
        )
        assertEquals(emptySet<String>(), SyncPreferences.idKeysOfRemovedAccounts(others, emptySet()))
    }

    @Test
    fun `an account's range keys are its own, not those of an account whose name starts with its own and an underscore`() {
        // Found with review finding ACC-3 (2.2.10): a restore over "work", its Remote to Local re-sync and the removal of
        // its synced data dropped the range keys of an account called "work_personal" too, whose next calendar sync then
        // fetched every calendar whole again and was cautious once more about an external calendar's deletions.
        val own = listOf(
            SyncPreferences.lastSyncRangeKey("work", "cal_1"), SyncPreferences.lastSweepDayKey("work", "cal_1"),
            SyncPreferences.replacementTrustedKey("work", "cal_1"), SyncPreferences.serverTotalKey("work", "cal_1"),
            SyncPreferences.fetchedWholeKey("work", "cal_1"), SyncPreferences.fetchAgainKey("work", "cal_1"),
            SyncPreferences.calendarExternalKey("work", "cal_1"), SyncPreferences.feedUnansweredKey("work", "cal_1"), SyncPreferences.feedUnansweredKeptKey("work", "cal_1"),
        )
        val nested = listOf(SyncPreferences.lastSyncRangeKey("work_personal", "cal_2"), SyncPreferences.fetchedWholeKey("work_personal", "cal_2"))
        val unrelated = listOf(SyncPreferences.lastSyncRangeKey("workshop", "cal_3"), SyncPreferences.lastSyncKey("work", "calendar"))
        val all = own + nested + unrelated
        assertEquals(own, SyncPreferences.rangeKeysOf(all, "work", listOf("work", "work_personal", "workshop")))
        // Without that account (removed), what it left goes with the name that begins it, as before.
        assertEquals(own + nested, SyncPreferences.rangeKeysOf(all, "work", listOf("work")))
        // And that account's own clean-up takes only its own.
        assertEquals(nested, SyncPreferences.rangeKeysOf(all, "work_personal", listOf("work", "work_personal")))
        // The three clean-ups go by it, with this app's accounts on the phone now.
        fun squashed(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace(Regex("\\s+"), " ")
        val import = squashed("backup/ImportManager.kt")
        assertTrue(import, import.contains(
            "val rangeKeys = SyncPreferences.rangeKeysOf( prefs.all.keys, displayName, " +
                "AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name } ) " +
                "prefs.edit().apply { rangeKeys.forEach { remove(it) }"
        ))
        assertTrue(import, !import.contains("lastSyncRangeKey(displayName, \"\")"))
        val remover = squashed("SyncedDataRemover.kt")
        assertTrue(remover, remover.contains(
            "val names = android.accounts.AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name } " +
                "val stale = SyncPreferences.rangeKeysOf(prefs.all.keys, accountName, names)"
        ))
        assertTrue(remover, !remover.contains("lastSyncRangeKey(accountName, \"\")"))
        val resync = squashed("settings/SyncSettingsActivity.kt").substringAfter("private fun performFullResyncRemoteToLocal(")
            .substringBefore("private fun ")
        assertTrue(resync, resync.contains(
            "val names = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name } prefs.edit().apply { " +
                "SyncPreferences.rangeKeysOf(prefs.all.keys, account.name, names).forEach { remove(it) } apply() }"
        ))
        assertTrue(resync, !resync.contains("startsWith(SyncPreferences.lastSyncRangeKey("))
        // And the debug verb that forgets the daily sweep marks, and the card's redraw on a calendar's type (the first
        // round 7 report): no other range-key prefix is matched anywhere but in rangeKeysOf itself.
        val activity = squashed("settings/SyncSettingsActivity.kt")
        val sweep = activity.substringAfter("private fun debugSweepReset(").substringBefore("private fun ")
        assertTrue(sweep, sweep.contains(
            "val names = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name } " +
                "val marks = SyncPreferences.rangeKeysOf(prefs.all.keys, account.name, names).filter { it.endsWith(\"_swept_day\") }"
        ))
        val prefixUses = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { Regex("lastSyncRangeKey\\([^()]*, \"\"\\)").containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals(listOf("SyncPreferences.kt"), prefixUses)
    }

    @Test
    fun `the calendar and contact keys are written in the shape the rule reads, and the removal drops them`() {
        fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText()
        val receiver = source("contacts/ConflictResolutionReceiver.kt")
        // One builder since 2.2.10 (the answer's read, write and clears all go through it), in the shape the rule reads.
        assertEquals(1, Regex(Regex.escape("\"conflict_\${accountName}_\${protonContactId}\"")).findAll(receiver).count())
        assertTrue(receiver.contains(
            "private fun decisionKey(accountName: String, protonContactId: String) = \"conflict_\${accountName}_\${protonContactId}\""
        ))
        // No other key of that shape is spelled out: the only other "conflict_" text is the prefix of an account's answers.
        assertEquals(2, Regex(Regex.escape("\"conflict_")).findAll(receiver).count())
        assertTrue(receiver.contains("val prefix = \"conflict_\${accountName}_\""))
        assertTrue(SyncPreferences.lastSyncRangeKey(account, "c").startsWith(SyncPreferences.ACCOUNT_THEN_ID_PREFIXES[0] + account + "_"))
        val forget = source("ProtonSyncApp.kt").replace(Regex("\\s+"), " ").substringAfter("private fun forgetRemovedAccounts(")
        assertTrue(forget, forget.contains("val idKeys = SyncPreferences.idKeysOfRemovedAccounts(prefs.all.keys, activeNames)"))
        assertTrue(forget, forget.contains("if (removed.isEmpty() && idKeys.isEmpty()) return"))
        assertTrue(forget, forget.indexOf("for (key in idKeys) edit.remove(key)") in 0 until forget.indexOf("edit.apply()"))
    }

    /**
     * Every builder of an account's keys, by what it is: the single-argument ones, those by sync type, those on a calendar
     * or a contact id, and the guards' (the remote deletion guard's private builders themselves, so its prefix list is
     * held to them).
     */
    private fun accountKeyBuilders(): Map<String, (String) -> String> = buildMap<String, (String) -> String> {
        for (builder in builders(1).filter { it.name !in notAccountKeys }) {
            put(builder.name) { a: String -> builder.invoke(SyncPreferences, a) as String }
        }
        for (type in types) {
            put("lastSyncKey($type)") { a: String -> SyncPreferences.lastSyncKey(a, type) }
            put("lastSyncFailedKey($type)") { a: String -> SyncPreferences.lastSyncFailedKey(a, type) }
            put("fullResyncKey($type)") { a: String -> SyncPreferences.fullResyncKey(type, a) }
            put("verificationFailedKey($type)") { a: String -> SyncPreferences.verificationFailedKey(type, a) }
            put("notifySyncFailureKey($type)") { a: String -> SyncPreferences.notifySyncFailureKey(type, a) }
            put("lastSyncErrorMsgKey($type)") { a: String -> SyncPreferences.lastSyncErrorMsgKey(type, a) }
        }
        for (cal in listOf("cal_1", "madeUpCalendarId-_==")) {
            put("lastSyncRangeKey($cal)") { a: String -> SyncPreferences.lastSyncRangeKey(a, cal) }
            put("lastSweepDayKey($cal)") { a: String -> SyncPreferences.lastSweepDayKey(a, cal) }
            put("replacementTrustedKey($cal)") { a: String -> SyncPreferences.replacementTrustedKey(a, cal) }
            put("serverTotalKey($cal)") { a: String -> SyncPreferences.serverTotalKey(a, cal) }
            put("shortListKey($cal)") { a: String -> SyncPreferences.shortListKey(a, cal) }
            put("fetchedWholeKey($cal)") { a: String -> SyncPreferences.fetchedWholeKey(a, cal) }
            put("calendarExternalKey($cal)") { a: String -> SyncPreferences.calendarExternalKey(a, cal) }
        }
        put("conflict_(contact)") { a: String -> "conflict_${a}_madeUpContact_1" }
        put("ContactNameMode.key") { a: String -> ContactNameMode.key(a) }
        put("ContactNameMode.reapplyKey") { a: String -> ContactNameMode.reapplyKey(a) }
        put("PendingCancellationStore.key") { a: String -> PendingCancellationStore.key(a) }
        put("UnsureEmailStore.key") { a: String -> me.proton.sync.calendar.UnsureEmailStore.key(a) }
        for (prefix in BulkDeletionGuard.ACCOUNT_KEY_PREFIXES) put(prefix) { a: String -> prefix + a }
        for (name in listOf("heldKey", "localWinsKey")) {
            val builder = EventConflictGuard::class.java.getDeclaredMethod(name, String::class.java).apply { isAccessible = true }
            put("EventConflictGuard.$name") { a: String -> builder.invoke(EventConflictGuard, a) as String }
        }
        val guard = RemoteDeletionGuard::class.java
        for (name in listOf("countKey", "pendingKey", "approvedKey", "keptKey", "confirmedKey")) {
            val builder = guard.getDeclaredMethod(name, String::class.java, String::class.java).apply { isAccessible = true }
            for (type in listOf(RemoteDeletionGuard.TYPE_CONTACTS, RemoteDeletionGuard.TYPE_CALENDAR, RemoteDeletionGuard.TYPE_CONTACTS_FILTER)) {
                put("RemoteDeletionGuard.$name($type)") { a: String -> builder.invoke(RemoteDeletionGuard, type, a) as String }
            }
        }
        val rekeyed = guard.getDeclaredMethod("rekeyedKey", String::class.java).apply { isAccessible = true }
        put("RemoteDeletionGuard.rekeyedKey") { a: String -> rekeyed.invoke(RemoteDeletionGuard, a) as String }
    }

    @Test
    fun `an account rename moves the account's own keys, never another account's nor a key of no account`() {
        // Review finding R7-ACC-REV-1 (2.2.10): every key with an "_<old name>" token followed by "_" or the end moved until
        // then. Renaming "work" took the keys of "work_personal" and "my_work" too (their contact filter rules, calendar
        // range, full re-sync record, ...) to names no account has, which the next start deleted for good; renaming an
        // account called "contacts" took last_contacts_sync_<x> of every account x, and one called "sent" the invitation
        // records of every event.
        val accounts = listOf(
            "work", "work_personal", "my_work", "workshop", "contacts", "calendar", "sync", "sent", "enabled", account,
        )
        val noAccount = SyncPreferences.DEVICE_WIDE_KEYS + listOf(
            "invite_sent_madeUpEventId", "invite_pending_madeUpEventId", "invite_retry_count_madeUpEventId",
            "invite_owed_madeUpEventId", "invite_removed_madeUpEventId",
            "upload_reject_count_41", SyncPreferences.eventAttendeesKey("madeUpEventId"),
            "signinAttemptEnd:1b4e28ba-2fa1-11d2-883f-0016d3cca427",
        )
        val builders = accountKeyBuilders()
        assertTrue(builders.size.toString(), builders.size >= 100)
        for (old in accounts) {
            for ((name, build) in builders) {
                assertEquals("$name of $old", build("renamed"), SyncPreferences.renamedAccountKey(build(old), old, "renamed", accounts))
                for (other in accounts - old) {
                    assertNull("$name of $other, renaming $old", SyncPreferences.renamedAccountKey(build(other), old, "renamed", accounts))
                }
            }
            for (key in noAccount) assertNull("$key, renaming $old", SyncPreferences.renamedAccountKey(key, old, "renamed", accounts))
        }
        // The new name is never an owner (its account was added for the rename and holds no key of its own yet), and a
        // removed account's leftovers stay for the start to drop.
        val leftover = SyncPreferences.contactFilterRulesKey("gone")
        assertNull(SyncPreferences.renamedAccountKey(leftover, "work", "renamed", accounts))
        assertEquals(
            SyncPreferences.lastSyncRangeKey("work_personal", "x_cal"),
            SyncPreferences.renamedAccountKey(SyncPreferences.lastSyncRangeKey("work", "x_cal"), "work", "work_personal", listOf("work", "work_personal")),
        )
    }

    @Test
    fun `a key two accounts' builders both make moves with the reading its removal takes first`() {
        // "remote_del_pending_contacts_filter_work" is the contact filter question of "work" and the contacts question of
        // an account called "filter_work": the longer prefix first, as SyncPreferences.accountNamesOfKey reads them.
        val key = "remote_del_pending_contacts_filter_work"
        val both = listOf("work", "filter_work")
        assertEquals("remote_del_pending_contacts_filter_renamed", SyncPreferences.renamedAccountKey(key, "work", "renamed", both))
        assertNull(SyncPreferences.renamedAccountKey(key, "filter_work", "renamed", both))
        assertEquals("remote_del_pending_contacts_renamed", SyncPreferences.renamedAccountKey(key, "filter_work", "renamed", listOf("filter_work")))
        // The same for the name mode's re-apply flag and an account called "reapply_work".
        val flag = ContactNameMode.reapplyKey("work")
        assertEquals(ContactNameMode.reapplyKey("renamed"), SyncPreferences.renamedAccountKey(flag, "work", "renamed", listOf("work", "reapply_work")))
        assertNull(SyncPreferences.renamedAccountKey(flag, "reapply_work", "renamed", listOf("work", "reapply_work")))
        assertEquals(ContactNameMode.key("renamed"), SyncPreferences.renamedAccountKey(flag, "reapply_work", "renamed", listOf("reapply_work")))
        // The guard's prefixes are its builders' (accountKeyBuilders above), one per kind and type, and the re-keyed marks'.
        assertEquals(16, RemoteDeletionGuard.ACCOUNT_KEY_PREFIXES.toSet().size)
    }

    @Test
    fun `the rename reads this app's accounts on the phone`() {
        val rename = File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText().replace(Regex("\\s+"), " ")
            .substringAfter("private fun renameAccountInPrefs(").substringBefore("private fun ")
        assertTrue(rename, rename.contains("val names = AccountManager.get(this).getAccountsByType(ACCOUNT_TYPE).map { it.name }"))
        assertTrue(rename, rename.contains("SyncPreferences.renamedAccountKey(key, oldName, newName, names)?.let { Triple(key, it, value) }"))
        // Every old key is removed before any moved one is written: in one edit the last change of a key wins.
        val removes = rename.indexOf("for ((key, _, _) in moves) edit.remove(key)")
        val puts = rename.indexOf("for ((_, newKey, value) in moves) {")
        assertTrue(rename, removes >= 0 && puts > removes && rename.indexOf("edit.putBoolean(SyncPreferences.KEY_RENAME_SETTINGS_MOVED, moved).commit()") > puts)
    }

    /** Every `fun <x>Key(<name>: String) = "<prefix>$<name>"` (or `key`) in the app's sources: file, builder and prefix. */
    private fun sourceBuilders(): List<Triple<String, String, String>> {
        val builder = Regex(
            """fun\s+(\w*[kK]ey)\(\s*(\w+)\s*:\s*String\s*\)\s*(?::\s*String\s*)?=\s*"([a-z0-9_]+)\${'$'}\{?(\w+)\}?""""
        )
        return listOf("src/main/java", "src/debug/java", "src/direct/java", "src/play/java").map(::File)
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .flatMap { file ->
                builder.findAll(file.readText()).filter { it.groupValues[2] == it.groupValues[4] }
                    .map { Triple(file.name, it.groupValues[1], it.groupValues[3]) }.toList()
            }
    }

    @Test
    fun `every key builder written in any source file has its prefix listed`() {
        // The scan's own check: it finds the builders in SyncPreferences and in the guards beside it, private ones too.
        val found = sourceBuilders()
        assertTrue(found.toString(), found.count { it.first == "SyncPreferences.kt" } >= 50)
        assertTrue(found.toString(), found.count { it.first == "BulkDeletionGuard.kt" } == BulkDeletionGuard.ACCOUNT_KEY_PREFIXES.size)
        assertTrue(found.toString(), found.any { it.first == "EventConflictGuard.kt" && it.third == "conflict_held_" })
        assertTrue(found.toString(), found.any { it.first == "PendingCancellations.kt" && it.second == "key" })
        for ((file, name, prefix) in found) {
            if (name in notAccountKeys) continue
            assertTrue("$file: $name builds $prefix<account>, which no account removal drops", prefix in SyncPreferences.ACCOUNT_SCOPED_PREFIXES)
        }
    }
}
