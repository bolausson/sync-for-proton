package me.proton.sync.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Recipient key lookup: who counts as a Proton user, and which failures are worth a warning.
 *
 * Both matter for the same reason. Misreading an external address as Proton sends it the wrong kind
 * of message; misreading a Proton user as external quietly drops end-to-end encryption to them.
 */
class PublicKeyLookupTest {

    private fun keysResponse(recipientType: Int?, vararg keys: String): Map<String, Any> {
        val body = HashMap<String, Any>()
        body["Code"] = 1000.0
        body["Keys"] = keys.map { mapOf("Flags" to 3.0, "PublicKey" to it) }
        // Gson decodes JSON numbers into Double inside a Map<String, Any>.
        if (recipientType != null) body["RecipientType"] = recipientType.toDouble()
        return body
    }

    @Test
    fun `the older route's answer gives its type and its keys with their flags`() {
        val answer = readOlderAnswer(keysResponse(1, "PROTON-KEY", "SECOND"))
        assertEquals(RECIPIENT_TYPE_INTERNAL, answer.recipientType)
        assertEquals(listOf("PROTON-KEY", "SECOND"), answer.keys.map { it.armored })
        assertEquals(listOf(3, 3), answer.keys.map { it.flags })
        // An external domain that publishes WKD keys returns RecipientType 2 WITH keys: the type decides, never the keys.
        assertEquals(RECIPIENT_TYPE_EXTERNAL, readOlderAnswer(keysResponse(2, "WKD-KEY")).recipientType)
        assertNull(readOlderAnswer(keysResponse(null, "SOME-KEY")).recipientType)
    }

    @Test
    fun `a key counts by its flags, and one without flags as good`() {
        assertTrue(OlderKey("K", 3).usable && OlderKey("K", null).usable && OlderKey("K", 7).usable)
        assertFalse(OlderKey("K", 0).usable || OlderKey("K", 1).usable || OlderKey("K", 2).usable)
        assertTrue(OlderKey("K", 3).takesEmail && OlderKey("K", null).takesEmail)
        assertFalse(OlderKey("K", 7).takesEmail)
    }

    @Test
    fun `a missing or unreadable body yields nothing`() {
        for (body in listOf(null, mapOf("Keys" to "not a list"), mapOf("Keys" to listOf(null, "x", mapOf("PublicKey" to " "))))) {
            assertTrue(readOlderAnswer(body).keys.isEmpty())
            assertNull(readOlderAnswer(body).recipientType)
        }
    }

    /** Proton's web reads only 33103 as outside; 33102 is an address Proton does not have, at a domain whose mail it gets. */
    @Test
    fun `one code alone means outside Proton`() {
        assertEquals(33103, OUTSIDE_PROTON_CODE)
        assertEquals(setOf(33101, 33102, 33104), ADDRESS_ERROR_CODES)
    }

    @Test
    fun `a failure is described with Proton's code where there is one`() {
        assertEquals("HTTP 422, Proton code 33102", keyLookupFailure(422, "{\"Code\" : 33102,\"Error\":\"Address does not exist\"}"))
        assertEquals("HTTP 422, Proton code 331020", keyLookupFailure(422, "{\"Code\":331020}"))
        assertEquals("HTTP 503", keyLookupFailure(503, null))
        assertEquals("HTTP 502", keyLookupFailure(502, "<html>Bad gateway</html>"))
    }
}
