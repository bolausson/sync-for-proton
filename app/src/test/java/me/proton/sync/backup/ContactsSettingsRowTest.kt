package me.proton.sync.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-108: the address book's "All other contacts" row is written where it is new or missing, never over the user's choice. */
class ContactsSettingsRowTest {

    @Test
    fun `a new address book is written without reading the provider`() {
        var read = false
        assertTrue(AccountProvisioner.shouldWriteContactsSettings(created = true) { read = true; true })
        assertFalse(read)
    }

    @Test
    fun `an address book the provider holds no row for is written`() =
        assertTrue(AccountProvisioner.shouldWriteContactsSettings(created = false) { false })

    @Test
    fun `a row that exists is left as the user set it`() =
        assertFalse(AccountProvisioner.shouldWriteContactsSettings(created = false) { true })

    @Test
    fun `a new address book starts with its ungrouped contacts shown and synced`() =
        assertEquals(AccountProvisioner.ContactsSettingsRow(ungroupedVisible = 1, shouldSync = 1), AccountProvisioner.ContactsSettingsRow.DEFAULT)

    @Test
    fun `provisioning and the rename write the row only through the shared helper`() {
        val provisioner = File("src/main/java/me/proton/sync/backup/AccountProvisioner.kt").readText()
        val provision = provisioner.substringAfter("fun provision(").substringBefore("fun ensureContactsSettings(")
            .lines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("//") || it.trim().startsWith("/**") }
            .joinToString("\n")
        assertFalse(provision, provision.contains("ContactsContract.Settings.UNGROUPED_VISIBLE, 1"))
        assertTrue(provision, provision.contains("ensureContactsSettings(context, addressBookAccount, created = abCreated"))
        val app = File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText()
        assertFalse(app.contains("Settings.UNGROUPED_VISIBLE, 1)"))
        assertTrue(app.contains("AccountProvisioner.writeContactsSettings("))
    }
}
