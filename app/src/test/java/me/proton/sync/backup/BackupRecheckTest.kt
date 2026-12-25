package me.proton.sync.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.SessionRefusals
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.KeyManager
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Three rules of the patient backup (2.2.12, B-139) no other test notices when they go: the unlock's patience, a stop during the unlock, and whose 401 it is. */
class BackupRecheckTest {

    @get:Rule val folder = TemporaryFolder()

    private val account = "recheck@example.test"
    private var clock = 0L

    @After fun forget() = SessionRefusals.clear(account)

    @Test
    fun `an outage of a minute and a half at the start costs the account no calendar`() = runBlocking {
        val p = BackupPatience(now = { clock }, pause = { clock += it })
        var addressesRead = false
        p.untilItWorks(passing = { !addressesRead }) { if (clock >= 90_000) addressesRead = true }
        assertTrue(addressesRead)
        assertFalse(p.leftSomething)
    }

    @Test
    fun `a run Android stopped does not unlock again`() = runBlocking {
        var stopped = false
        var unlocks = 0
        val p = BackupPatience(now = { clock }, pause = { clock += it }, stopped = { stopped })
        try {
            p.untilItWorks(passing = { true }) { unlocks++; stopped = true }
            throw AssertionError("it went on")
        } catch (e: CancellationException) { }
        assertEquals(1, unlocks)
    }

    /** The real builder with the real rule (SessionRefusals): the refresh of the page's 401 gets no answer twice, as TokenRefreshAuthenticator notes it. */
    @Test
    fun `a page of events whose 401 comes of a refresh without an answer is asked for again`() = runBlocking {
        val refused = AtomicInteger()
        val r = builder { path, after ->
            if (path.endsWith("/events/ids") && after == "ev100" && refused.incrementAndGet() < 3) SessionRefusals.markUnanswered(account, "Session refresh failed: HTTP 503").let { 401 } else null
        }.buildAll(account, BackupSpool(folder.root))
        assertEquals(3, refused.get())
        assertEquals(listOf(150, 0, false), listOf(r.calendars.sumOf { it.eventCount }, r.failedEvents, r.fetchFailed))
    }

    /** A run stopped while its events come: nothing is swallowed on the way out, and next to nothing is asked any more. */
    @Test
    fun `a run stopped among its events ends with the stop`() {
        val stopped = AtomicBoolean(false)
        val asked = AtomicInteger()
        val run = builder({ stopped.get() }) { path, _ -> if (path.contains("/events/ev") && asked.incrementAndGet() == 40) stopped.set(true); null }
        try {
            runBlocking { run.buildAll(account, BackupSpool(folder.root)) }
            throw AssertionError("it went on")
        } catch (e: CancellationException) { }
        assertTrue("$asked", asked.get() < 60)
    }

    private fun builder(stopped: () -> Boolean = { false }, status: (String, String?) -> Int?): CalendarBackupBuilder {
        val ids = (1..150).map { "ev%03d".format(it) }
        val wire = Interceptor { chain ->
            val path = chain.request().url.encodedPath
            val after = chain.request().url.queryParameter("AfterID")
            val code = status(path, after)
            val body = if (code != null) "{\"Code\":$code}" else when {
                path.endsWith("/calendar/v1") -> """{"Code":1000,"Calendars":[{"ID":"cal","Name":"Private","Type":0,"Display":1,"Flags":0,"Members":[]}]}"""
                path.endsWith("/keys") -> """{"Code":1000,"Keys":[{"ID":"k","CalendarID":"cal","PrivateKey":"made-up","PassphraseID":"p","Flags":3}]}"""
                path.endsWith("/passphrase") -> """{"Code":1000,"Passphrase":{"ID":"p","Flags":1,"MemberPassphrases":[]}}"""
                path.endsWith("/events/ids") -> """{"Code":1000,"IDs":[${ids.drop(after?.let { ids.indexOf(it) + 1 } ?: 0).take(100).joinToString(",") { "\"$it\"" }}]}"""
                else -> path.substringAfterLast('/').let { id ->
                    """{"Code":1000,"Event":{"ID":"$id","CalendarID":"cal","CreateTime":1,"LastEditTime":1,"StartTime":1767225600,"EndTime":1767229200,"FullDay":0,"UID":"$id@example.test","IsOrganizer":1,
                    "SharedEvents":[{"Type":0,"Data":"BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:$id@example.test\r\nDTSTAMP:20260101T000000Z\r\nDTSTART:20260101T000000Z\r\nEND:VEVENT\r\nEND:VCALENDAR"}],"CalendarEvents":[]}}"""
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code ?: 200).message("m").body(body.toResponseBody("application/json".toMediaType())).build()
        }
        val api = Retrofit.Builder().baseUrl("https://mail-api.proton.me/").client(OkHttpClient.Builder().addInterceptor(wire).build())
            .addConverterFactory(GsonConverterFactory.create()).build().create(ProtonApiClient::class.java)
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val keys = KeyManager(AccountSessionManager(type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, android.accounts.AccountManager::class.java) as android.accounts.AccountManager))
        return CalendarBackupBuilder(api, CalendarDecryptor(keys), { true }, patience = BackupPatience(now = { clock }, pause = { clock += it }, stopped = stopped))
    }
}
