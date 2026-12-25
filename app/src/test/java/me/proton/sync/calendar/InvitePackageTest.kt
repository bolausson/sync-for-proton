package me.proton.sync.calendar

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/** B-048 (2.3.2): what an email to guests is sent with, in the shape Proton's own clients send. */
class InvitePackageTest {
    private val anna = InvitePackage.ProtonGuest("anna@example.test", byteArrayOf(1, 1), byteArrayOf(1, 2))
    private val ben = InvitePackage.ProtonGuest("ben@example.test", byteArrayOf(2, 1), byteArrayOf(2, 2))
    private val body = "encrypted text".toByteArray()
    private val bodyKey = ByteArray(32) { 7 }
    private val fileKey = ByteArray(32) { 9 }

    private fun of(proton: List<InvitePackage.ProtonGuest>, outside: List<String>) = InvitePackage.of(proton, outside, body, bodyKey, "file-1", fileKey)
    private fun base64(vararg bytes: Byte) = Base64.getEncoder().encodeToString(bytes)

    @Test
    fun `a mixed list is one package with one body and both types`() {
        val all = of(listOf(anna, ben), listOf("carl@example.test"))
        assertEquals(5, all["Type"])
        assertEquals("text/plain", all["MIMEType"])
        assertEquals(base64(*body), all["Body"])
        val addresses = all["Addresses"] as Map<*, *>
        assertEquals(listOf("anna@example.test", "ben@example.test", "carl@example.test"), addresses.keys.toList())
        assertEquals(mapOf("Type" to 1, "BodyKeyPacket" to base64(1, 1), "Signature" to 1, "AttachmentKeyPackets" to mapOf("file-1" to base64(1, 2))), addresses["anna@example.test"])
        assertEquals(mapOf("Type" to 1, "BodyKeyPacket" to base64(2, 1), "Signature" to 1, "AttachmentKeyPackets" to mapOf("file-1" to base64(2, 2))), addresses["ben@example.test"])
        assertEquals(mapOf("Type" to 4, "Signature" to 0), addresses["carl@example.test"])
        assertEquals(mapOf("Key" to base64(*bodyKey), "Algorithm" to "aes256"), all["BodyKey"])
        assertEquals(mapOf("file-1" to mapOf("Key" to base64(*fileKey), "Algorithm" to "aes256")), all["AttachmentKeys"])
    }

    @Test
    fun `among Proton guests alone no key leaves the phone in clear`() {
        val all = of(listOf(anna, ben), emptyList())
        assertEquals(1, all["Type"])
        assertNull(all["BodyKey"])
        assertNull(all["AttachmentKeys"])
        val json = Gson().toJson(all)
        // Gson writes "=" as an escape: compared without the padding.
        for (key in listOf(bodyKey, fileKey)) {
            assertFalse(json, json.contains(base64(*key).trimEnd('=')))
            assertTrue(Gson().toJson(of(listOf(anna), listOf("carl@example.test"))).contains(base64(*key).trimEnd('=')))
        }
    }

    @Test
    fun `outside guests alone are the clear type`() {
        val all = of(emptyList(), listOf("carl@example.test", "dora@example.test"))
        assertEquals(4, all["Type"])
        assertEquals(mapOf("Key" to base64(*bodyKey), "Algorithm" to "aes256"), all["BodyKey"])
        assertEquals(setOf(mapOf("Type" to 4, "Signature" to 0)), (all["Addresses"] as Map<*, *>).values.toSet())
    }

    @Test
    fun `an address in both lists stays the Proton guest it is, and the type is that of the addresses`() {
        val all = of(listOf(anna), listOf("anna@example.test"))
        assertEquals(1, all["Type"])
        assertNull(all["BodyKey"])
        assertEquals(1, ((all["Addresses"] as Map<*, *>)["anna@example.test"] as Map<*, *>)["Type"])
    }

    @Test
    fun `an email whose encryption fails does not go, instead of going unencrypted, and its draft goes`() {
        val sender = File("src/main/java/me/proton/sync/calendar/CalendarInviteSender.kt").readText().replace(Regex("\\s+"), " ")
        assertFalse(sender.contains("falling back"))
        assertFalse("types and keys are InvitePackage's alone", sender.contains("\"Type\" to") || sender.contains("\"BodyKey\""))
        assertTrue(sender.contains("fileKey = icsMessage.sessionKey ) } catch (e: Exception) { deleteDraft(apiClient, accountName, draftId) throw e }"))
        assertTrue(sender.contains("\"Packages\" to listOf(sendPackage)"))
        // The file's name is its Filename's; the type is the one Proton web's file has.
        assertTrue(sender.contains("\"text/calendar; method=${'$'}{method.lowercase()}\".toRequestBody(TEXT_MEDIA)"))
        // Without its calendar file an email is none.
        assertTrue(sender.contains("calendar file could not be attached: HTTP"))
    }
}
