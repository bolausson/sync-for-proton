package me.proton.sync

import me.proton.sync.account.AccountSession
import me.proton.sync.api.SessionRevoker
import me.proton.sync.api.SrpAuthHandler
import me.proton.sync.api.TokenRefresher
import me.proton.sync.api.models.AddressInfo
import me.proton.sync.api.models.AddressesResponse
import me.proton.sync.api.models.AuthResponse
import me.proton.sync.api.models.CalendarKey
import me.proton.sync.api.models.CalendarKeyResponse
import me.proton.sync.api.models.KeySaltInfo
import me.proton.sync.api.models.KeySaltsResponse
import me.proton.sync.api.models.RefreshTokenRequest
import me.proton.sync.api.models.RefreshTokenResponse
import me.proton.sync.api.models.TwoFactorRequest
import me.proton.sync.api.models.UserInfo
import me.proton.sync.api.models.UserKey
import me.proton.sync.api.models.UserResponse
import me.proton.sync.backup.BackupAccount
import me.proton.sync.backup.BackupPayload
import me.proton.sync.billing.ManageLinks
import me.proton.sync.calendar.CalendarInviteSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No object that carries a credential prints it (2.2.10, found with B-023). A data class's generated toString printed
 * the session's tokens and mailbox password, the sign-in's password, a backup's refresh token and an invitation's session
 * key, so one of them in a log line, an exception's message or a crash report gave them away. Every secret below is a
 * made-up marker containing "SECRET"; the names and addresses are at example.test.
 */
class SecretFieldsTest {

    private val account = "me@example.test"

    private fun assertNoSecret(text: String) {
        assertFalse(text, text.contains("SECRET"))
    }

    private fun session(mailboxPassword: String? = "mailbox-SECRET-6") = AccountSession(
        accountName = account,
        accessToken = "access-SECRET-1",
        refreshToken = "refresh-SECRET-2",
        uid = "uid-SECRET-3",
        keySalt = "salt-SECRET-4",
        encPrivateKey = "key-SECRET-5",
        mailboxPassword = mailboxPassword,
        passwordMode = 2,
    )

    @Test
    fun `a secret shows only whether it is set`() {
        assertEquals("null", SecretFields.shown(null))
        assertEquals("", SecretFields.shown(""))
        assertEquals("<redacted>", SecretFields.shown("x"))
        assertEquals("<redacted>", SecretFields.shown("access-SECRET-1"))
    }

    @Test
    fun `the session shows its name and password mode, never a credential`() {
        val text = session().toString()
        assertNoSecret(text)
        assertEquals(
            "AccountSession(accountName=$account, accessToken=<redacted>, refreshToken=<redacted>, uid=<redacted>, " +
                "keySalt=<redacted>, encPrivateKey=<redacted>, mailboxPassword=<redacted>, passwordMode=2)",
            text,
        )
        // Whether a secret is there at all still shows, as a data class would.
        assertTrue(session(mailboxPassword = null).toString().contains("mailboxPassword=null"))
        // Equality and copies are the data class's own: only the text changed.
        assertEquals(session(), session().copy())
        assertNoSecret(session().copy(accessToken = "access-SECRET-7").toString())
    }

    @Test
    fun `the sign-in's result, a refresh's tokens and a revocation's tokens hide theirs`() {
        val login = SrpAuthHandler.LoginResult(session(), requires2FA = true, password = "password-SECRET-8")
        assertNoSecret(login.toString())
        assertTrue(login.toString(), login.toString().contains("requires2FA=true"))
        assertTrue(login.toString(), login.toString().contains("accountName=$account"))
        assertNoSecret(TokenRefresher.Tokens("access-SECRET-1", "refresh-SECRET-2", "uid-SECRET-3").toString())
        assertNoSecret(SessionRevoker.Tokens("access-SECRET-1", "refresh-SECRET-2").toString())
    }

    @Test
    fun `the sign-in and refresh models hide the tokens, the session id, the key salt and the code`() {
        val auth = AuthResponse(
            code = 1000, accessToken = "access-SECRET-1", refreshToken = "refresh-SECRET-2", tokenType = "Bearer",
            uid = "uid-SECRET-3", scope = "full", serverProof = "proof-SECRET-9", passwordMode = 1,
            keySalt = "salt-SECRET-4", twoFactor = null,
        )
        assertNoSecret(auth.toString())
        assertTrue(auth.toString(), auth.toString().contains("code=1000") && auth.toString().contains("scope=full"))
        assertNoSecret(RefreshTokenRequest(refreshToken = "refresh-SECRET-2", uid = "uid-SECRET-3").toString())
        val refreshed = RefreshTokenResponse(1000, "access-SECRET-1", "refresh-SECRET-2", "Bearer", "uid-SECRET-3", "full")
        assertNoSecret(refreshed.toString())
        assertNoSecret(TwoFactorRequest("123-SECRET-456").toString())
    }

    @Test
    fun `a backup's account and payload hide the credentials and the subscription id`() {
        val backupAccount = BackupAccount(
            displayName = "Work", protonUsername = account, uid = "uid-SECRET-3", refreshToken = "refresh-SECRET-2",
            keySalt = "salt-SECRET-4", encPrivateKey = "key-SECRET-5", mailboxPassword = "mailbox-SECRET-6",
            passwordMode = 1, addressBookName = account, syncContacts = true, syncCalendar = false,
        )
        assertNoSecret(backupAccount.toString())
        assertTrue(backupAccount.toString(), backupAccount.toString().contains("protonUsername=$account"))
        val payload = BackupPayload(mapOf("verbose_logging_enabled" to true), listOf(backupAccount), "sub-SECRET-10")
        assertNoSecret(payload.toString())
        assertTrue(payload.toString(), payload.toString().contains("settings=1 entries"))
    }

    @Test
    fun `an invitation's event hides its session key and what the logs never carry`() {
        val event = CalendarInviteSender.EventInfo(
            uid = "uid-1@example.test", summary = "Title-SECRET", description = "Notes-SECRET", location = "Place-SECRET",
            dtStart = 0L, dtEnd = 3_600_000L, timezone = "Europe/Berlin", allDay = false,
            organizer = "organiser-SECRET@example.test",
            attendees = listOf(CalendarInviteSender.AttendeeInfo("guest-SECRET@example.test", "Guest-SECRET", "token")),
            sharedEventId = "shared-1", sessionKey = "session-key-SECRET", extraLines = "X-PM-CONFERENCE-URL:SECRET\r\n",
        )
        assertNoSecret(event.toString())
        assertTrue(event.toString(), event.toString().contains("sharedEventId=shared-1") && event.toString().contains("attendees=1"))
    }

    @Test
    fun `the user, address and key models hide the keys, the salts, the name and the addresses`() {
        // The encrypted user key and its salt are what a password is guessed from offline (review finding SH-3), the very
        // pair the session hides; an address key of the older kind opens with the password too.
        val userKey = UserKey(id = "key-1", privateKey = "armored-SECRET-11", active = 1, primary = 1, token = "token-SECRET-12", signature = "signature-SECRET-13")
            .apply { addressEmail = "address-SECRET@example.test" }
        assertNoSecret(userKey.toString())
        assertEquals(
            "UserKey(id=key-1, privateKey=<redacted>, active=1, primary=1, token=<redacted>, signature=<redacted>, addressEmail=<redacted>)",
            userKey.toString(),
        )
        assertTrue(UserKey("key-2", "armored-SECRET-11", 1, null, null).toString().contains("token=null, signature=null, addressEmail=null"))
        val user = UserInfo(
            id = "user-1", name = "Name-SECRET", email = "user-SECRET@example.test", displayName = "Display-SECRET",
            keys = listOf(userKey),
        )
        assertNoSecret(user.toString())
        assertEquals(
            "UserInfo(id=user-1, name=<redacted>, email=<redacted>, displayName=<redacted>, keys=1)",
            user.toString(),
        )
        assertNoSecret(UserResponse(1000, user).toString())
        val address = AddressInfo(id = "address-1", email = "address-SECRET@example.test", keys = listOf(userKey, userKey))
        assertEquals("AddressInfo(id=address-1, email=<redacted>, keys=2)", address.toString())
        assertNoSecret(AddressesResponse(1000, listOf(address)).toString())
        val salt = KeySaltInfo(id = "key-1", keySalt = "salt-SECRET-4")
        assertEquals("KeySaltInfo(id=key-1, keySalt=<redacted>)", salt.toString())
        assertNoSecret(KeySaltsResponse(1000, listOf(salt, KeySaltInfo("key-2", null))).toString())
        assertTrue(KeySaltInfo("key-2", null).toString().contains("keySalt=null"))
        val calendarKey = CalendarKey("ck-1", "cal-1", "armored-SECRET-13", "pass-1", 3)
        assertEquals(
            "CalendarKey(id=ck-1, calendarId=cal-1, privateKey=<redacted>, passphraseId=pass-1, flags=3)",
            calendarKey.toString(),
        )
        assertNoSecret(CalendarKeyResponse(1000, listOf(calendarKey)).toString())
        // Equality is the data class's own: only the text changed.
        assertEquals(user, user.copy())
        assertEquals(salt, KeySaltInfo("key-1", "salt-SECRET-4"))
    }

    /**
     * Properties that hold a credential or key material as it is, whatever their type: since review finding SH-3, a
     * private key and a key salt too.
     */
    private val secretProperties = setOf(
        "accessToken", "refreshToken", "password", "mailboxPassword", "twoFactorCode", "sessionKey", "encPrivateKey",
        "subId", "txnId", "subscriptionId", "purchaseToken", "privateKey", "keySalt",
    )

    /**
     * Properties that hold one only as text (since B-117): the Paddle links of Manage subscription, whose query carries
     * the subscription id. Of another type the name means something else (a `cancel` flag), so only a text one counts
     * (review finding F7 of B-117).
     */
    private val secretLinkProperties = setOf("updatePaymentMethod", "cancel")

    /** Whether [property] holds a secret by the two lists above. */
    private fun secret(property: DataClassSources.Property): Boolean =
        property.name in secretProperties ||
            property.name in secretLinkProperties && property.type.removeSuffix("?") in setOf("String", "CharSequence")

    @Test
    fun `a link's name is a secret only on a text property`() {
        assertTrue(secret(DataClassSources.Property("cancel", "String?")))
        assertTrue(secret(DataClassSources.Property("updatePaymentMethod", "String")))
        assertFalse(secret(DataClassSources.Property("cancel", "Boolean")))
        assertFalse(secret(DataClassSources.Property("updatePaymentMethod", "Int?")))
        assertTrue(secret(DataClassSources.Property("refreshToken", "CharArray")))
    }

    @Test
    fun `the Manage subscription links hide the subscription id their query carries`() {
        val offered = ManageLinks.Offered(
            updatePaymentMethod = "https://customer-portal.paddle.com/cpl_1?action=update&subscription_id=sub_SECRET",
            cancel = null,
            refused = listOf("https://example.test"),
        )
        assertNoSecret(offered.toString())
        assertEquals("Offered(updatePaymentMethod=<redacted>, cancel=null, refused=[https://example.test])", offered.toString())
        // Equality is the data class's own: only the text changed.
        assertEquals(offered, offered.copy())
    }

    @Test
    fun `every data class holding a secret overrides toString and prints none of them`() {
        assertTrue("${DataClassSources.files.size} Kotlin files", DataClassSources.files.size > 100)
        val holders = ArrayList<String>()
        val missing = ArrayList<String>()
        for (dc in DataClassSources.dataClasses) {
            val secrets = dc.properties.filter { secret(it) }.map { it.name }
            if (secrets.isEmpty()) continue
            holders += dc.label
            val text = dc.toStringText
            val printed = if (text == null) secrets else secrets.filter { DataClassSources.printsRaw(text, it) }
            if (printed.isNotEmpty()) missing += "${dc.label} $printed"
        }
        // The scan's own check: it finds the classes whose text the tests above read.
        for (expected in listOf(
            "AccountSession", "Tokens", "LoginResult", "AuthResponse", "RefreshTokenRequest", "RefreshTokenResponse",
            "TwoFactorRequest", "BackupAccount", "BackupPayload", "EventInfo", "Valid", "ValidTransaction", "Resolved",
            "UserKey", "KeySaltInfo", "CalendarKey", "Offered",
        )) {
            assertTrue("$expected not found among $holders", holders.any { it.endsWith(": $expected") })
        }
        assertEquals("Override toString, each secret as SecretFields.shown gives it", "", missing.joinToString("\n"))
    }
}
