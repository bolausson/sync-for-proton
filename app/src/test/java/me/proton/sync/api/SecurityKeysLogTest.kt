package me.proton.sync.api

import me.proton.sync.SyncLog
import me.proton.sync.api.models.Fido2Info
import me.proton.sync.api.models.RegisteredKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The sign-in's line about the account's security keys (SrpAuthHandler.describeFido2Keys, 2.2.10): the names people gave
 * their keys in Proton's settings appear only while Verbose logging is on (LogNames), as every name people chose does;
 * without it each key is "named" or "unnamed", and the count and the attestation formats stay. Until 2.2.10 the names
 * were logged at INFO on every sign-in of an account with security keys. Made-up key names only.
 */
class SecurityKeysLogTest {

    @After
    fun verboseOff() = SyncLog.setVerboseEnabled(false)

    private val keys = Fido2Info(
        listOf(
            RegisteredKey("Made-up hardware key", "packed"),
            RegisteredKey("Made-up passkey", "none"),
            RegisteredKey(null, "packed"),
            RegisteredKey(" ", null),
            RegisteredKey("Made-up key without a format", ""),
        )
    )

    @Test
    fun `without Verbose logging no key's name reaches the line`() {
        val line = SrpAuthHandler.describeFido2Keys(keys, named = false)
        assertEquals("Security keys registered: 5 (named [packed], named [none], unnamed [packed], unnamed, named)", line)
        assertFalse(line, line!!.contains("Made-up"))
    }

    @Test
    fun `with Verbose logging the names are shown as before`() {
        assertEquals(
            "Security keys registered: 5 (Made-up hardware key [packed], Made-up passkey [none], unnamed [packed], unnamed, " +
                "Made-up key without a format)",
            SrpAuthHandler.describeFido2Keys(keys, named = true)
        )
    }

    @Test
    fun `the names follow the Verbose logging switch`() {
        SyncLog.setVerboseEnabled(false)
        assertFalse(SrpAuthHandler.describeFido2Keys(keys)!!.contains("Made-up"))
        SyncLog.setVerboseEnabled(true)
        assertTrue(SrpAuthHandler.describeFido2Keys(keys)!!.contains("Made-up hardware key [packed]"))
    }

    @Test
    fun `no keys, no line`() {
        assertNull(SrpAuthHandler.describeFido2Keys(null))
        assertNull(SrpAuthHandler.describeFido2Keys(Fido2Info(null)))
        assertNull(SrpAuthHandler.describeFido2Keys(Fido2Info(emptyList())))
    }

    @Test
    fun `the sign-in logs the line as the switch says`() {
        val srp = File("src/main/java/me/proton/sync/api/SrpAuthHandler.kt").readText().replace("\r\n", "\n")
        // The sign-in's call leaves the choice to LogNames, never names the keys on its own.
        assertTrue(srp.contains("describeFido2Keys(auth.twoFactor?.fido2)?.let { SyncLog.i(TAG, it) }"))
        assertEquals(1, Regex("""describeFido2Keys\(""").findAll(srp.substringBefore("companion object {")).count())
        assertTrue(srp.contains("internal fun describeFido2Keys(info: Fido2Info?, named: Boolean = LogNames.shown()): String? {"))
    }
}
