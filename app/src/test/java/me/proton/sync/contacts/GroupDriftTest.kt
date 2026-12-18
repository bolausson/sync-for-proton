package me.proton.sync.contacts

import me.proton.sync.contacts.ContactsSyncAdapter.Companion.GroupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.groupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.labelKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-110: Proton keeps a contact's ModifyTime when it joins or leaves a group (checked 2026-12-10). Each sync compares the
 * groups Proton lists with those recorded at the phone's last take of Proton's copy, never with the phone's rows.
 */
class GroupDriftTest {

    @Test
    fun `the key ignores order and tells no groups from no record`() {
        assertEquals(labelKey(listOf("b", "a")), labelKey(listOf("a", "b")))
        assertEquals("", labelKey(null))
        assertEquals("", labelKey(emptyList()))
    }

    @Test
    fun `no record yet is taken over without a fetch`() =
        assertEquals(GroupDrift.ADOPT, groupDrift(labelKey(listOf("a")), null, edited = false))

    @Test
    fun `the same groups as recorded change nothing`() =
        assertEquals(GroupDrift.NONE, groupDrift(labelKey(listOf("a", "b")), labelKey(listOf("b", "a")), edited = false))

    @Test
    fun `a group joined or left on Proton is fetched`() {
        assertEquals(GroupDrift.FETCH, groupDrift(labelKey(listOf("a", "b")), labelKey(listOf("a")), edited = false))
        assertEquals(GroupDrift.FETCH, groupDrift(labelKey(emptyList()), labelKey(listOf("a")), edited = false))
    }

    @Test
    fun `a contact with an unsent phone edit is left for its upload`() =
        assertEquals(GroupDrift.NONE, groupDrift(labelKey(listOf("a", "b")), labelKey(listOf("a")), edited = true))

    @Test
    fun `the check never reads the phone's group rows, and every handled contact records Proton's groups`() {
        val src = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
        val fn = src.substringAfter("private suspend fun contactsWithGroupDrift(").substringBefore("\n    }\n")
        assertTrue(fn, fn.contains("if (!labelsRead) return emptySet()"))
        assertTrue(fn, !fn.contains("GroupMembership"))
        // Except a card that did not decrypt for want of a key (2.2.9): the next sync, with the key back, fetches it again.
        assertTrue(src.contains("if (!stopped && !retryForKey) recordServerLabels(parentAccountName, contactMeta)"))
        assertTrue(src.contains("|| groupsDrifted"))
    }
}
