package me.proton.sync.backup

import kotlinx.coroutines.runBlocking
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.crypto.KeyManager
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException

/** What a backup could not read, it says (2.2.12, B-139): the real builders over the real API client, with made-up answers and no key. */
class BackupSaysSoTest {

    @get:Rule val folder = TemporaryFolder()
    private val spool by lazy { BackupSpool(folder.root) }

    private val account = "user@example.test"
    private var clock = 0L
    private fun patience() = BackupPatience(now = { clock }, pause = { clock += it })

    private val events = (1..250).map { "ev%03d".format(it) }
    private val people = (1..120).map { "co%03d".format(it) }

    /** HTTP status and body for a request that fails for good, by path and query; null: the ordinary answer. */
    private var broken: (String, Map<String, String?>) -> Pair<Int, String>? = { _, _ -> null }

    private fun api(): ProtonApiClient {
        fun event(id: String) = """{"Code":1000,"Event":{"ID":"$id","CalendarID":"cal","CreateTime":1,"LastEditTime":1,"StartTime":1767225600,"EndTime":1767229200,"FullDay":0,"UID":"$id@example.test","IsOrganizer":1,
            "SharedEvents":[{"Type":0,"Data":"BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:$id@example.test\r\nDTSTAMP:20260101T000000Z\r\nDTSTART:20260101T000000Z\r\nEND:VEVENT\r\nEND:VCALENDAR"}],"CalendarEvents":[]}}"""
        fun contact(id: String) = """{"ID":"$id","Name":"n","UID":"u","Cards":[{"Type":0,"Data":"BEGIN:VCARD\r\nVERSION:4.0\r\nFN:$id\r\nEND:VCARD"}]}"""
        val wire = Interceptor { chain ->
            val url = chain.request().url
            val path = url.encodedPath
            val q = url.queryParameterNames.associateWith { url.queryParameter(it) }
            val page = q["Page"]?.toInt() ?: 0
            val (code, body) = broken(path, q) ?: (200 to when {
                path.endsWith("/calendar/v1") -> """{"Code":1000,"Calendars":[{"ID":"cal","Name":"Private","Type":0,"Display":1,"Flags":0,"Members":[]}]}"""
                path.endsWith("/keys") -> """{"Code":1000,"Keys":[{"ID":"k","CalendarID":"cal","PrivateKey":"made-up","PassphraseID":"p","Flags":3}]}"""
                path.endsWith("/passphrase") -> """{"Code":1000,"Passphrase":{"ID":"p","Flags":1,"MemberPassphrases":[]}}"""
                path.endsWith("/events/ids") -> """{"Code":1000,"IDs":[${events.drop(q["AfterID"]?.let { events.indexOf(it) + 1 } ?: 0).take(100).joinToString(",") { "\"$it\"" }}]}"""
                path.contains("/events/") -> event(path.substringAfterLast('/'))
                path.endsWith("/contacts/v4") -> """{"Code":1000,"Total":${people.size},"Contacts":[${people.drop(page * 100).take(100).joinToString(",") { """{"ID":"$it","Name":"n","UID":"u"}""" }}]}"""
                path.endsWith("/export") -> """{"Code":1000,"Contacts":[${people.drop(page * 50).take(50).joinToString(",") { contact(it) }}]}"""
                else -> """{"Code":1000,"Contact":${contact(path.substringAfterLast('/'))}}"""
            })
            okhttp3.Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("m").body(body.toResponseBody("application/json".toMediaType())).build()
        }
        return Retrofit.Builder().baseUrl("https://mail-api.proton.me/").client(OkHttpClient.Builder().addInterceptor(wire).build())
            .addConverterFactory(GsonConverterFactory.create()).build().create(ProtonApiClient::class.java)
    }

    private fun keys(): KeyManager {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return KeyManager(AccountSessionManager(type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, android.accounts.AccountManager::class.java) as android.accounts.AccountManager))
    }

    /** Events in the file, events counted as missing, calendars counted as missing, whether a list was not read. */
    private fun calendars(): List<Any> = runBlocking {
        val r = CalendarBackupBuilder(api(), CalendarDecryptor(keys()), { true }, patience = patience()).buildAll(account, spool)
        listOf(r.calendars.sumOf { it.eventCount }, r.failedEvents, r.skippedCalendars, r.fetchFailed)
    }

    /** Contacts in the file, contacts there should be, whether a list was not read. */
    private fun contacts(): List<Any> = runBlocking {
        val r = ContactsBackupBuilder(api(), ContactDecryptor(keys()), patience()).buildVcf(account, spool.part())
        listOf(r.count, r.attempted, r.fetchFailed)
    }

    @Test
    fun `everything read is whole`() {
        assertEquals(listOf<Any>(250, 0, 0, false), calendars())
        assertEquals(listOf<Any>(120, 120, false), contacts())
    }

    @Test
    fun `a list of events that fails for good is said, on whichever page`() {
        for (code in listOf(500, 403, 401)) {
            broken = { path, q -> if (path.endsWith("/events/ids") && q["AfterID"] == "ev100") code to "" else null }
            assertEquals("$code", listOf<Any>(100, 0, 0, true), calendars())
        }
        broken = { path, _ -> if (path.endsWith("/calendar/v1")) 500 to "" else null }
        assertEquals(listOf<Any>(0, 0, 0, true), calendars())
    }

    @Test
    fun `a calendar whose name is not read is named as the list's own member names it`() = runBlocking {
        broken = { path, _ -> when {
            path.endsWith("/calendar/v1") -> 200 to """{"Code":1000,"Calendars":[{"ID":"cal","Type":0,"Display":1,"Flags":0,"Members":[{"ID":"m","Email":"$account","Name":"Family"}]}]}"""
            path.endsWith("/bootstrap") -> 500 to ""
            else -> null
        } }
        assertEquals(listOf("Family"), CalendarBackupBuilder(api(), CalendarDecryptor(keys()), { true }, patience = patience()).buildAll(account, spool).calendars.map { it.displayName })
    }

    @Test
    fun `an answer without its list is no empty list`() {
        broken = { path, q -> if (path.endsWith("/events/ids") && q["AfterID"] == "ev100") 200 to "{\"Code\":1000}" else null }
        assertEquals(listOf<Any>(100, 0, 0, true), calendars())
        broken = { path, _ -> if (path.endsWith("/calendar/v1")) 200 to "{\"Code\":1000}" else null }
        assertEquals(listOf<Any>(0, 0, 0, true), calendars())
    }

    @Test
    fun `an event that fails for good is counted, and a calendar without its keys`() {
        for (code in listOf(500, 422, 403)) {
            broken = { path, _ -> if (path.endsWith("/events/ev007")) code to "{\"Code\":$code}" else null }
            assertEquals("$code", listOf<Any>(249, 1, 0, false), calendars())
        }
        broken = { path, _ -> if (path.endsWith("/keys")) 500 to "" else null }
        assertEquals(listOf<Any>(0, 0, 1, false), calendars())
    }

    @Test
    fun `only what Proton itself calls gone is left out without a word`() {
        broken = { path, _ -> if (path.endsWith("/events/ev007")) 422 to "{\"Code\":2501,\"Error\":\"Event does not exist\"}" else null }
        assertEquals(listOf<Any>(249, 0, 0, false), calendars())
        // A route or a gateway that knows nothing of the event says 404 too, and then for every one of them.
        broken = { path, _ -> if (path.contains("/events/ev")) 404 to "" else null }
        assertEquals(listOf<Any>(0, 250, 0, false), calendars())
    }

    @Test
    fun `contacts not read are counted, or the list is said to be unread`() {
        // The list broke off, and the export has the rest of it.
        for (answer in listOf(500 to "", 200 to "{\"Code\":1000}")) {
            broken = { path, q -> if (path.endsWith("/contacts/v4") && q["Page"] == "1") answer else null }
            assertEquals(listOf<Any>(120, 120, true), contacts())
        }
        // Without the export each contact comes one by one, and the one that does not is counted.
        broken = { path, _ -> if (path.endsWith("/export")) 500 to "" else null }
        assertEquals(listOf<Any>(120, 120, false), contacts())
        broken = { path, _ -> if (path.endsWith("/export") || path.endsWith("/co007")) 500 to "" else null }
        assertEquals(listOf<Any>(119, 120, false), contacts())
        broken = { path, _ -> if (path.endsWith("/export")) 500 to "" else if (path.endsWith("/co007")) 422 to "{\"Code\":2501}" else null }
        assertEquals(listOf<Any>(119, 119, false), contacts())
        // Neither the list nor the export.
        broken = { path, _ -> if (path.endsWith("/export") || path.endsWith("/contacts/v4") ) 500 to "" else null }
        assertEquals(listOf<Any>(0, 0, true), contacts())
        // The list is empty, and the export, which alone could say so, is not read.
        broken = { path, _ -> if (path.endsWith("/export")) 500 to "" else if (path.endsWith("/contacts/v4")) 200 to "{\"Code\":1000,\"Contacts\":[]}" else null }
        assertEquals(listOf<Any>(0, 0, true), contacts())
    }

    @Test
    fun `too many requests are asked again, and a request that works ends an outage`() = runBlocking {
        val p = patience()
        var asked = 0
        assertTrue(p.ask { if (++asked < 3) Response.error(429, "".toResponseBody(null)) else Response.success("ok") }.isSuccessful)
        // Two outages of a minute with an hour between them are not one of two minutes.
        for (round in 1..2) {
            val until = clock + 60_000
            assertTrue(p.ask { if (clock < until) throw IOException("no network") else Response.success("ok") }.isSuccessful)
            clock += 3_600_000
        }
        assertFalse(p.leftSomething)
    }

    @Test
    fun `an unlock whose read fails without a word is tried again, and in the end left`() = runBlocking {
        val p = patience()
        var tries = 0
        var read = false
        p.untilItWorks(passing = { !read }) { read = ++tries == 3 }
        assertEquals(3, tries)
        assertFalse(p.leftSomething)
        p.untilItWorks(passing = { true }) { }
        assertTrue(p.leftSomething)
    }
}
