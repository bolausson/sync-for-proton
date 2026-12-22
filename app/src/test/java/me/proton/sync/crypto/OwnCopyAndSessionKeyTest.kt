package me.proton.sync.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-113 (2.2.10), what the post-quantum review left for later. Bullet three: an invitation's own copy (its draft, the key
 * packet of its calendar file) goes to the address's v6 key on a post-quantum address, as Proton's web encrypts it, and
 * is still signed with the v4 key. Bullet four: an event whose key packet is a v6 one can be edited from the phone
 * (its key is AEAD, written under as SEIPDv2). The crypto itself is checked in the bridge's Go tests
 * (session_v6_test.go); these check the choice and the wiring. Made-up ids and addresses only.
 */
class OwnCopyAndSessionKeyTest {

    private companion object {
        const val ADDRESS = "someone@example.test"
        const val OTHER = "other@example.test"
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun body(src: String, signature: String): String {
        assertTrue("$signature not found", src.contains(signature))
        return src.substringAfter(signature).substringBefore("\n    }\n")
    }

    private fun key(id: String, email: String? = ADDRESS, active: Boolean = true, primary: Boolean = true, version: Int = 4) =
        AddressSigningKeyChoice.Candidate(id, email, active, primary, version)

    @Test
    fun `a post-quantum address encrypts its own copies to its v6 primary key and still signs with the v4 one`() {
        // The opt-in's shape: both keys primary, the v4 one listed first. Proton's web: encryption v6, signing v4.
        for (keys in listOf(listOf(key("v4"), key("v6", version = 6)), listOf(key("v6", version = 6), key("v4")))) {
            assertEquals(setOf("v6"), AddressSigningKeyChoice.forOwnCopies(keys))
            assertEquals(setOf("v4"), AddressSigningKeyChoice.preferred(keys))
        }
    }

    @Test
    fun `without an active primary v6 key the own copies go to the key the address signs with`() {
        // A v6 key that is not primary, or not active, is not Proton's encryption key (getPrimaryActiveAddressKeyForEncryption).
        assertEquals(setOf("v4"), AddressSigningKeyChoice.forOwnCopies(listOf(key("v4"), key("v6", primary = false, version = 6))))
        assertEquals(setOf("v4"), AddressSigningKeyChoice.forOwnCopies(listOf(key("v4"), key("v6", active = false, version = 6))))
        // A classic address: unchanged, its primary key both ways.
        val classic = listOf(key("old", primary = false), key("main"))
        assertEquals(AddressSigningKeyChoice.preferred(classic), AddressSigningKeyChoice.forOwnCopies(classic))
        assertEquals(setOf("main"), AddressSigningKeyChoice.forOwnCopies(classic))
        assertEquals(emptySet<String>(), AddressSigningKeyChoice.forOwnCopies(listOf(key("gone", active = false))))
    }

    @Test
    fun `every address gets its own encryption key, its email read without case`() {
        val keys = listOf(
            key("a4", email = ADDRESS), key("a6", email = ADDRESS.uppercase(), version = 6),
            key("b4", email = OTHER)
        )
        assertEquals(setOf("a6", "b4"), AddressSigningKeyChoice.forOwnCopies(keys))
    }

    @Test
    fun `the own copy goes to the own-copy ring and every signature still comes from the signing ring`() {
        val keys = source("crypto/KeyManager.kt")
        val draft = body(keys, "fun encryptAndSignForAddress(")
        assertTrue(draft, draft.contains("val signer = addressSigningRing(accountName, senderEmail)"))
        assertTrue(draft, draft.contains("return toOwnCopy(accountName, senderEmail) { recipient -> encryptPgpMessage(plaintext, recipient, signer) }"))
        val shared = body(keys, "fun encryptForAddressAndRecipients(")
        assertTrue(shared, shared.contains("val senderPkesk = toOwnCopy(accountName, senderEmail) { it.encryptSessionKey(sessionKey) }"))
        // A v6 key that refuses (made minutes ago, a phone clock behind) gives way to the signing key, as before 2.2.10.
        val fallback = body(keys, "private fun <T> toOwnCopy(")
        assertTrue(fallback, fallback.contains("val ownCopy = ownCopyRing(accountName, senderEmail)"))
        assertTrue(fallback, fallback.contains("if (signer === ownCopy) throw e"))
        assertTrue(fallback, fallback.contains("encrypt(signer)"))
        assertTrue(shared, shared.contains("bridge.Bridge.encryptDataWithSessionKeyAndSign(sessionKey, plaintext, addressSigningRing(accountName, senderEmail))"))
        assertTrue(shared, shared.contains("return SharedMessage(senderPkesk, recipientPkesks, seipd, sessionKey.bytes())"))
        // The fallback order: the v6 ring, then the ring the address signs with, then the account's default.
        val ring = body(keys, "private fun ownCopyRing(")
        assertTrue(ring, ring.contains("return goAddressEncryptionRings[emailKey]\n            ?: goAddressRings[emailKey]\n            ?: goAddressRings[accountSlot(accountName)]"))
        // Signing never reads the own-copy slot. (Up to the next blank line: two of these are expression bodies.)
        for (signer in listOf("private fun addressSigningRing(", "fun signWithAddressKey(accountName: String, addressEmail: String?, data: String)",
            "fun encryptAndSignWithSessionKey(", "fun createBinaryDetachedSignature(")) {
            assertTrue(signer, keys.contains(signer))
            assertFalse(signer, keys.substringAfter(signer).substringBefore("\n\n").contains("goAddressEncryptionRings"))
        }
        assertTrue(keys.substringAfter("private fun addressSigningRing(").substringBefore("\n\n")
            .contains("goAddressRings[\"\$accountName:\${senderEmail.lowercase()}\"]"))
        // The slot is set on every pass from a ring already built (no ring of its own), and cleared with the account.
        val unlock = body(keys, "fun unlockAddressKeysWithMailboxPassword(")
        assertTrue(unlock, unlock.contains("if (addressKey.id in ownCopyKeys && goAddressEncryptionRings[slot] !== signingRing) {"))
        assertTrue(body(keys, "fun clearKeyRing(").contains(
            "goAddressEncryptionRings.keys.filter { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.ADDRESS, others) }"
        ))
        assertTrue(body(keys, "fun clearAll(").contains("goAddressEncryptionRings.clear()"))
    }

    @Test
    fun `the invitation takes its calendar file's key from the message instead of opening its own key packet again`() {
        val sender = source("calendar/CalendarInviteSender.kt")
        assertFalse(sender.contains("decryptSessionKeyWithAddressKey"))
        assertFalse(sender.contains("keyManager.encryptForAddress("))
        assertTrue(sender.contains("val icsMessage = keyManager.encryptForAddressAndRecipients(accountName, event.organizer, ics, internalPubKeys)"))
        assertTrue(sender.contains("if (externalRecipients.isNotEmpty()) attachmentSessionKeyBytes = icsMessage.sessionKey"))
        // That key is the AES-256 one the outside guests' package names.
        assertTrue(sender.contains("pkg[\"AttachmentKeys\"] = mapOf(attachmentId to mapOf(\"Key\" to attKeyB64, \"Algorithm\" to \"aes256\"))"))
        assertTrue(source("crypto/KeyManager.kt").contains("val sessionKey = bridge.Bridge.generateSessionKey()\n        val seipd = if (signed) {"))
        // The Proton guests' body is signed now, as Proton's web signs every package body.
        assertTrue(sender.contains("accountName, event.organizer, plainBody, internalPubKeys, signed = true"))
    }

    @Test
    fun `a v6 key packet's session key keeps the bridge's handle, and every write under it uses that handle`() {
        val keys = source("crypto/KeyManager.kt")
        val recover = body(keys, "fun recoverSessionKey(")
        assertTrue(recover, recover.contains("val version = KeyPacketVersion.of(keyPacketBytes)"))
        val aead = recover.substringAfter("if (version == 6) {").substringBefore("} else {")
        assertTrue(aead, aead.contains("if (!KeyPacketVersion.aeadKeyUsable(keyBytes.size)) {"))
        assertTrue(aead, aead.contains("EventSessionKey(0, keyBytes, sessionKey)"))
        // Only a v3 key packet's key is asked for its cipher: a v6 one's has none, which is what kept the edit dirty.
        assertFalse(aead, aead.contains("algorithmID()"))
        assertTrue(recover.substringAfter("} else {").contains("val algorithmId = sessionKey.algorithmID().toInt()"))
        assertTrue(keys.contains("sessionKey.aeadHandle ?: bridge.Bridge.newSessionKeyFromBytes(sessionKey.bytes, sessionKey.algorithmId.toLong())"))
        assertTrue(body(keys, "fun encryptWithSessionKey(").contains("bridge.Bridge.encryptDataWithSessionKey(bridgeSessionKey(sessionKey), plaintext)"))
        assertTrue(body(keys, "fun wrapSessionKeyForRecipients(").contains("val sk = bridgeSessionKey(sessionKey)"))
        // The update hands the key itself on, never its bytes and a cipher.
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        assertTrue(adapter.contains("val sessionKey = keyManager.recoverSessionKey(keyPacketBytesForUpdate, account.name)"))
        assertTrue(adapter.contains("keyManager.encryptWithSessionKey(updateType3ICal, sessionKey)"))
        assertTrue(adapter.contains("addedProtonAttendees = protonGuestKeyPackets(account, guestPlan, sessionKey),"))
        assertFalse(adapter.contains("Pair<Int, ByteArray>"))
    }
}
