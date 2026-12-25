package me.proton.sync.backup

import kotlinx.coroutines.runBlocking
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.KeyManager
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/** Whether a backup says that something is missing (2.2.12): the real builder over the real API client, with made-up answers and no key that opens the event asked about. */
class BackupCompletenessTest {

    @get:Rule val folder = TemporaryFolder()

    private val account = "user@example.test"

    /** How often the readable event's request fails for want of a network. */
    private var ownFails = 0

    /** How often the list's second page times out, as on the owner's S23: 335 events were left out for one. */
    private var listFails = 0

    private fun api(members: String, invitation: String): ProtonApiClient {
        val readable = """{"ID":"ev-own","CalendarID":"cal","CreateTime":1,"LastEditTime":1,"StartTime":1767225600,"EndTime":1767229200,"FullDay":0,"UID":"own@example.test","IsOrganizer":1,
            "SharedEvents":[{"Type":0,"Data":"BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:own@example.test\r\nDTSTAMP:20260101T000000Z\r\nDTSTART:20260101T000000Z\r\nDTEND:20260101T010000Z\r\nSUMMARY:mine\r\nEND:VEVENT\r\nEND:VCALENDAR"}],"CalendarEvents":[]}"""
        val wire = Interceptor { chain ->
            val path = chain.request().url.encodedPath
            val json = when {
                path.endsWith("/calendar/v1") -> """{"Code":1000,"Calendars":[{"ID":"cal","Name":"Private","Type":0,"Display":1,"Flags":0,"Members":$members}]}"""
                path.endsWith("/keys") -> """{"Code":1000,"Keys":[{"ID":"k","CalendarID":"cal","PrivateKey":"made-up","PassphraseID":"p","Flags":3}]}"""
                path.endsWith("/passphrase") -> """{"Code":1000,"Passphrase":{"ID":"p","Flags":1,"MemberPassphrases":[]}}"""
                path.endsWith("/events/ids") && chain.request().url.queryParameter("AfterID") != null && listFails-- > 0 -> throw java.net.SocketTimeoutException("timeout")
                path.endsWith("/events/ids") -> if (chain.request().url.queryParameter("AfterID") == null) """{"Code":1000,"IDs":["ev-own","ev-inv"]}""" else """{"Code":1000,"IDs":[]}"""
                path.endsWith("/events/ev-own") && ownFails-- > 0 -> throw java.io.IOException("no network")
                path.endsWith("/events/ev-inv") && invitation.isEmpty() -> return@Interceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(422).message("gone")
                    .body("""{"Code":2501,"Error":"Event does not exist"}""".toResponseBody("application/json".toMediaType())).build()
                path.endsWith("/events/ev-own") -> """{"Code":1000,"Event":$readable}"""
                path.endsWith("/events/ev-inv") -> """{"Code":1000,"Event":$invitation}"""
                else -> throw IllegalStateException(path)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok").body(json.toResponseBody("application/json".toMediaType())).build()
        }
        return Retrofit.Builder().baseUrl("https://mail-api.proton.me/").client(OkHttpClient.Builder().addInterceptor(wire).build())
            .addConverterFactory(GsonConverterFactory.create()).build().create(ProtonApiClient::class.java)
    }

    private fun decryptor(): CalendarDecryptor {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val accounts = type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, android.accounts.AccountManager::class.java) as android.accounts.AccountManager
        return CalendarDecryptor(KeyManager(AccountSessionManager(accounts)))
    }

    private fun invitation(fields: String) = """{"ID":"ev-inv","CalendarID":"cal","CreateTime":1,"LastEditTime":1,"StartTime":1767225600,"EndTime":1767229200,"FullDay":0,"UID":"inv@example.test",$fields,
        "SharedEvents":[{"Type":2,"Data":"BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:inv@example.test\r\nEND:VEVENT\r\nEND:VCALENDAR"},{"Type":3,"Data":"AAAA"}],"CalendarEvents":[]}"""

    private fun member(permissions: Int, addressId: String?) =
        """{"ID":"m","Email":"user@example.test","Permissions":$permissions,${if (addressId == null) "" else "\"AddressID\":\"$addressId\","}"CalendarID":"cal","Display":1}"""

    private var clock = 0L

    /** How many events the real builder counts as not read: 0 is a backup that calls itself complete. */
    private fun failed(members: String, event: String, keysIncomplete: Boolean = false): Int = runBlocking {
        val result = CalendarBackupBuilder(api(members, event), decryptor(), { true }, { setOf(account) }, { _, _ -> false }, { keysIncomplete }, BackupPatience(now = { clock }, pause = { clock += it })).buildAll(account, BackupSpool(folder.root))
        assertEquals("the event that opens is in the file", 1, result.calendars.sumOf { it.eventCount })
        assertEquals(0, result.skippedCalendars)
        assertFalse(result.fetchFailed)
        result.failedEvents
    }

    @Test
    fun `an event that does not open makes the backup incomplete, but for another member's unanswered invitation`() {
        val shared = "[${member(96, "own-1")}]"
        val own = "[${member(127, "own-1")}]"
        fun invite(id: String?) = invitation("\"IsOrganizer\":0,\"AddressKeyPacket\":\"AAAA\"" + if (id == null) "" else ",\"AddressID\":\"$id\"")
        assertEquals(0, failed(shared, invite("theirs")))
        assertEquals(0, failed("[${member(112, "own-1")}]", invite("theirs")))
        // A key of the account is missing here: it may be this one.
        assertEquals(1, failed(shared, invite("theirs"), keysIncomplete = true))
        // One's own, also to a second address of the account, whose invitations lie in the same calendar.
        assertEquals(1, failed(own, invite("own-1")))
        assertEquals(1, failed(own, invite("own-2")))
        assertEquals(1, failed("[${member(127, "own-1")},${member(127, "own-2")}]", invite("own-2")))
        // Not known whose.
        for (members in listOf("[]", "[${member(96, null)}]")) assertEquals(members, 1, failed(members, invite("theirs")))
        assertEquals(1, failed(shared, invite(null)))
        // Any other event that does not open.
        assertEquals(1, failed(shared, invitation("\"IsOrganizer\":1,\"SharedKeyPacket\":\"AAAA\"")))
        assertEquals(1, failed(shared, invitation("\"IsOrganizer\":0,\"AddressKeyPacket\":\"AAAA\",\"SharedKeyPacket\":\"AAAA\",\"AddressID\":\"theirs\"")))
    }

    @Test
    fun `a list whose next page times out once is read on, not taken for the whole`() {
        listFails = 2
        assertEquals(0, failed("[${member(127, "own-1")}]", ""))
        assertEquals(0, listFails.coerceAtLeast(0))
    }

    @Test
    fun `a lost connection costs no event, and one deleted meanwhile is not missing`() {
        ownFails = 3
        assertEquals(0, failed("[${member(96, "own-1")}]", invitation("\"IsOrganizer\":0,\"AddressKeyPacket\":\"AAAA\",\"AddressID\":\"theirs\"")))
        assertEquals(0, failed("[${member(127, "own-1")}]", ""))
    }
}
