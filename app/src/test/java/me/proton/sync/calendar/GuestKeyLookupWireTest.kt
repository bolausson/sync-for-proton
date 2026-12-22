package me.proton.sync.calendar

import kotlinx.coroutines.runBlocking
import me.proton.sync.api.ProtonApiClient
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 2.2.10, review finding INV-6: a guest's key for an invitation and for their copy of a shared event, asked of
 * `GET core/v4/keys/all` through the real ProtonApiClient, Retrofit with its Gson converter, and OkHttp, with an
 * interceptor standing in for the network. The bridge and android.util.Log do not run on the JVM, so the key versions,
 * the encryption check and the log are stand-ins: a "key" is a made-up string whose first letters give its version.
 * Made-up addresses only.
 */
class GuestKeyLookupWireTest {

    private companion object {
        const val ACCOUNT = "user@example.test"
        const val GUEST = "guest@example.test"
        const val FIRST = "first@example.test"
        const val ALL = "/core/v4/keys/all"
        const val OLDER = "/keys"

        /** A post-quantum guest as Proton lists them since the opt-in: the v4 key first, both primary. */
        const val POST_QUANTUM = """{"Code":1000,"Address":{"Keys":[
            {"PublicKey":"V4-GUEST","Flags":3,"Source":0,"Primary":1},
            {"PublicKey":"V6-GUEST","Flags":3,"Source":0,"Primary":1}],"SignedKeyList":null},
            "CatchAll":null,"Unverified":null,"ProtonMX":true,"Warnings":[]}"""

        /** A Proton address with end-to-end encryption off for mail (forwarding to an outside address): Flags 7. */
        const val MAIL_ENCRYPTION_OFF = """{"Code":1000,"Address":{"Keys":[
            {"PublicKey":"V4-FWD","Flags":7,"Source":0,"Primary":1},
            {"PublicKey":"V6-FWD","Flags":7,"Source":0,"Primary":1}],"SignedKeyList":null},"ProtonMX":true}"""

        /** The older route's answer for a Proton guest, as up to 2.2.9 read it. */
        const val OLDER_PROTON = """{"Code":1000,"RecipientType":1,"Keys":[{"Flags":3,"PublicKey":"V4-OLDER"}]}"""
    }

    /** Every request that would have gone out. */
    private val sent: MutableList<Request> = Collections.synchronizedList(mutableListOf())

    /** Every line the lookup logged, "W " for a warning and "I " otherwise. */
    private val lines: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Every key the stand-in for KeyManager.keyVersion was asked to read. */
    private val read: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Keys the stand-in for KeyManager.canEncryptTo refuses, as go-crypto refuses a v6 key made after the phone's clock. */
    private val refusing = mutableSetOf<String>()

    /** Keys the stand-in for KeyManager.keyVersion throws for, which the real one never does: any exception in a lookup. */
    private val throwing = mutableSetOf<String>()

    private fun api(answer: (Request) -> Response): ProtonApiClient {
        val wire = Interceptor { chain ->
            sent += chain.request()
            answer(chain.request())
        }
        return Retrofit.Builder()
            .baseUrl("https://mail-api.proton.me/")
            .client(OkHttpClient.Builder().addInterceptor(wire).build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ProtonApiClient::class.java)
    }

    private fun lookup(answer: (Request) -> Response): GuestKeyLookup = lookupOf(api(answer))

    private fun lookupOf(api: ProtonApiClient): GuestKeyLookup {
        return GuestKeyLookup(
            api, ACCOUNT,
            versionOf = { armored ->
                read += armored
                if (armored in throwing) throw IllegalStateException("made-up bridge failure")
                when {
                    armored.startsWith("V6") -> 6
                    armored.startsWith("V4") -> 4
                    else -> 0
                }
            },
            encrypts = { it !in refusing },
            log = { warning, line -> lines += (if (warning) "W " else "I ") + line }
        )
    }

    private fun reply(request: Request, code: Int, json: String?): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("answer")
        .body((json ?: "").toResponseBody("application/json".toMediaType()))
        .build()

    /** keys/all answers [all] (by InternalOnly when [internalOnly] is given), the older route [older]. */
    private fun answers(all: Pair<Int, String?>, older: Pair<Int, String?> = 500 to null, internalOnly: Pair<Int, String?>? = null) =
        lookup { r ->
            when {
                r.url.encodedPath == ALL && r.url.queryParameter("InternalOnly") == "1" && internalOnly != null ->
                    reply(r, internalOnly.first, internalOnly.second)
                r.url.encodedPath == ALL -> reply(r, all.first, all.second)
                else -> reply(r, older.first, older.second)
            }
        }

    private fun paths() = sent.map { it.url.encodedPath + (it.url.queryParameter("InternalOnly")?.let { v -> "?InternalOnly=$v" } ?: "") }

    @Test
    fun `a post-quantum guest's invitation goes to their v6 key, asked as Proton's web asks`() {
        val key = runBlocking { answers(200 to POST_QUANTUM).forMail(GUEST) }
        assertEquals("V6-GUEST", key)
        val request = sent.single()
        assertEquals("GET", request.method)
        assertEquals(ALL, request.url.encodedPath)
        assertEquals(GUEST, request.url.queryParameter("Email"))
        assertEquals("0", request.url.queryParameter("InternalOnly"))
        assertTrue(request.url.encodedQuery, request.url.encodedQuery!!.contains("Email=guest%40example.test"))
        assertEquals(listOf("I The invitation for guest $GUEST goes to their v6 key (keys/all)"), lines)
    }

    @Test
    fun `a post-quantum guest's copy of a shared event is wrapped to the same v6 key`() {
        assertEquals("V6-GUEST", runBlocking { answers(200 to POST_QUANTUM).forSharedEvent(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0"), paths())
        assertEquals(listOf("I The event copy for guest $GUEST goes to their v6 key (keys/all)"), lines)
    }

    @Test
    fun `when this phone cannot encrypt to the v6 key, the v4 key is used and the step is logged`() {
        refusing += "V6-GUEST"
        assertEquals("V4-GUEST", runBlocking { answers(200 to POST_QUANTUM).forMail(GUEST) })
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("W The invitation for guest $GUEST goes to their v4 key: this phone cannot encrypt to their v6 key"))
        // Neither key: no key, as up to 2.2.9 for a guest whose lookup failed, and never the older route.
        refusing += "V4-GUEST"
        sent.clear()
        lines.clear()
        assertNull(runBlocking { answers(200 to POST_QUANTUM).forMail(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0"), paths())
        assertTrue(lines.single(), lines.single().startsWith("W No key of Proton guest $GUEST can be used for the invitation (2 key(s), 2 "))
    }

    @Test
    fun `a classic guest gets their primary key, and never a compromised or obsolete one`() {
        val rotated = """{"Address":{"Keys":[
            {"PublicKey":"V4-OLD","Flags":3,"Source":0,"Primary":0},
            {"PublicKey":"V4-MAIN","Flags":3,"Source":0,"Primary":1}]},"ProtonMX":true}"""
        assertEquals("V4-MAIN", runBlocking { answers(200 to rotated).forMail(GUEST) })
        // Up to 2.2.9 the older route's first key was taken whatever its flags.
        val unusable = """{"Address":{"Keys":[
            {"PublicKey":"V4-COMPROMISED","Flags":2,"Source":0,"Primary":1},
            {"PublicKey":"V4-OBSOLETE","Flags":1,"Source":0,"Primary":0}]},"ProtonMX":true}"""
        sent.clear()
        assertNull(runBlocking { answers(200 to unusable, older = 200 to OLDER_PROTON).forMail(GUEST) })
        assertNull(runBlocking { answers(200 to unusable, older = 200 to OLDER_PROTON).forSharedEvent(GUEST) })
        assertFalse("the older route is not asked when keys/all answered", paths().any { it.startsWith(OLDER) })
    }

    @Test
    fun `with end-to-end encryption off for mail the invitation goes unencrypted and the event copy to the v4 key of a second question`() {
        val lookup = answers(200 to MAIL_ENCRYPTION_OFF, internalOnly = 200 to MAIL_ENCRYPTION_OFF)
        assertNull(runBlocking { lookup.forMail(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0"), paths())
        assertTrue(lines.single(), lines.single().startsWith("I Guest $GUEST is a Proton address with end-to-end encryption off for mail"))
        sent.clear()
        lines.clear()
        // The web's second question (intendedForEmail false): InternalOnly=1, every key of the address, v4 first.
        assertEquals("V4-FWD", runBlocking { lookup.forSharedEvent(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=1"), paths())
        assertEquals(listOf("I The event copy for guest $GUEST goes to their v4 key (keys/all)"), lines)
        // A failed second question gives no copy, and does not ask the older route, which cannot tell such an address apart.
        sent.clear()
        lines.clear()
        assertNull(runBlocking { answers(200 to MAIL_ENCRYPTION_OFF, older = 200 to OLDER_PROTON, internalOnly = 503 to null).forSharedEvent(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=1"), paths())
        assertTrue(lines.single(), lines.single().startsWith("W Key lookup for guest $GUEST, a Proton address with end-to-end encryption off for mail, failed (HTTP 503)"))
    }

    @Test
    fun `an outside guest gets nothing, and a key they publish outside Proton is never read`() {
        val wkd = """{"Code":1000,"Address":{"Keys":[],"SignedKeyList":null},
            "Unverified":{"Keys":[{"PublicKey":"V4-WKD","Flags":3,"Source":1,"Primary":0}]},"ProtonMX":false}"""
        assertNull(runBlocking { answers(200 to wkd, older = 200 to OLDER_PROTON).forMail(GUEST) })
        assertNull(runBlocking { answers(200 to wkd, older = 200 to OLDER_PROTON).forSharedEvent(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=0"), paths())
        assertTrue(read.toString(), read.isEmpty())
        assertTrue(lines.toString(), lines.isEmpty())
    }

    @Test
    fun `an answer about the address is final, never a reason for the older route, and only the unexpected ones warn`() {
        for (code in listOf(33102, 33103, 33101, 33104)) {
            sent.clear()
            lines.clear()
            val lookup = answers(422 to """{"Code":$code,"Error":"made up"}""", older = 200 to OLDER_PROTON)
            assertNull("$code", runBlocking { lookup.forMail(GUEST) })
            assertNull("$code", runBlocking { lookup.forSharedEvent(GUEST) })
            assertEquals("$code", listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=0"), paths())
            if (code == 33102 || code == 33103) {
                assertTrue("$code: $lines", lines.isEmpty())
            } else {
                assertEquals("$code: $lines", 2, lines.size)
                assertTrue(lines[0], lines[0].startsWith("W Key lookup for $GUEST refused (HTTP 422, Proton code $code)"))
            }
        }
    }

    @Test
    fun `when the new route fails, the older route answers as up to 2_2_9`() {
        val failures = listOf(
            404 to """{"Code":404,"Error":"Not found"}""",
            422 to """{"Code":2001,"Error":"Invalid input"}""",
            500 to null,
            200 to """{"Code":1000,"Keys":[]}""",
            200 to "<html>not json</html>",
            // Review finding CG-2: key entries that carry no PublicKey, as a renamed field would give. Before, they were
            // dropped, and every Proton guest became an outside one without a word and without the older route.
            200 to """{"Code":1000,"Address":{"Keys":[{"Key":"V6-RENAMED","Flags":3,"Primary":1}]},"ProtonMX":true}"""
        )
        for (failure in failures) {
            sent.clear()
            lines.clear()
            assertEquals("$failure", "V4-OLDER", runBlocking { answers(failure, older = 200 to OLDER_PROTON).forMail(GUEST) })
            assertEquals("$failure", listOf("$ALL?InternalOnly=0", OLDER), paths())
            assertEquals("$failure", GUEST, sent.last().url.queryParameter("Email"))
            assertTrue("$failure: $lines", lines.single().startsWith("W keys/all for $GUEST failed ("))
            assertTrue("$failure: $lines", lines.single().endsWith("; asking the older key route instead"))
        }
        // The shared event's copy as well.
        sent.clear()
        assertEquals("V4-OLDER", runBlocking { answers(404 to null, older = 200 to OLDER_PROTON).forSharedEvent(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0", OLDER), paths())
        // The older route's own rules still hold: an outside address there is no Proton guest.
        assertNull(runBlocking { answers(404 to null, older = 200 to """{"Code":1000,"RecipientType":2,"Keys":[]}""").forMail(GUEST) })
    }

    @Test
    fun `no connection to the new route gets one try of the older route, and both failing means no key`() {
        var calls = 0
        val offline = lookup { r ->
            calls++
            if (r.url.encodedPath == ALL) throw IOException("made-up network failure")
            reply(r, 200, OLDER_PROTON)
        }
        assertEquals("V4-OLDER", runBlocking { offline.forMail(GUEST) })
        assertEquals(2, calls)
        assertTrue(lines.toString(), lines.single().startsWith("W keys/all for $GUEST failed (made-up network failure)"))
        lines.clear()
        val bothDown = answers(503 to null, older = 503 to null)
        assertNull(runBlocking { bothDown.forMail(GUEST) })
        assertEquals(2, lines.size)
        assertTrue(lines[1], lines[1].startsWith("W Key lookup for $GUEST failed (HTTP 503); treating it as a non-Proton address"))
    }

    @Test
    fun `the older route's key is used only when this phone can encrypt to it`() {
        // Review finding CG-2: as a key of keys/all. One key the bridge refuses would fail the invitation for every guest
        // (its calendar file is encrypted to all of them at once), and on a create every guest's copy of the event.
        refusing += "V4-OLDER"
        val lookup = answers(503 to null, older = 200 to OLDER_PROTON)
        assertNull(runBlocking { lookup.forMail(GUEST) })
        assertNull(runBlocking { lookup.forSharedEvent(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0", OLDER, "$ALL?InternalOnly=0", OLDER), paths())
        val refused = "W This phone cannot encrypt to the key the older key route gives for $GUEST; " +
            "treating it as a non-Proton address, so nothing is end-to-end encrypted to it"
        assertEquals(4, lines.size)
        assertEquals(refused, lines[1])
        assertEquals(refused, lines[3])
    }

    @Test
    fun `a Proton address whose keys this phone cannot read is handled as an outside one, with a warning`() {
        // Review finding CG-2: say a key of a kind the bridge cannot parse yet. Proton's web leaves out a key it cannot
        // import too; the app now says so, where before the guest's invitation went unencrypted without a word.
        val unreadable = """{"Code":1000,"Address":{"Keys":[
            {"PublicKey":"V7-FUTURE","Flags":3,"Source":0,"Primary":1}]},"ProtonMX":true}"""
        val warning = "W 1 key(s) Proton lists for guest $GUEST cannot be read on this phone and were left out; " +
            "without them it is handled as a non-Proton address, so nothing is end-to-end encrypted to it"
        val lookup = answers(200 to unreadable, older = 200 to OLDER_PROTON)
        assertNull(runBlocking { lookup.forMail(GUEST) })
        assertNull(runBlocking { lookup.forSharedEvent(GUEST) })
        assertEquals(listOf(warning, warning), lines)
        // Proton answered with the address's keys, and the older route would list the same ones: it is not asked.
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=0"), paths())
        // End-to-end encryption off for mail, with a key besides that this phone cannot read: the invitation goes
        // unencrypted as before, now with the warning, since the web might have encrypted to that key.
        sent.clear()
        lines.clear()
        val offAndUnreadable = """{"Code":1000,"Address":{"Keys":[
            {"PublicKey":"V4-FWD","Flags":7,"Source":0,"Primary":1},
            {"PublicKey":"V7-FUTURE","Flags":3,"Source":0,"Primary":1}]},"ProtonMX":true}"""
        assertNull(runBlocking { answers(200 to offAndUnreadable).forMail(GUEST) })
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].startsWith("I Guest $GUEST is a Proton address with end-to-end encryption off for mail"))
        assertEquals(warning, lines[1])
        // The event copy's second question (InternalOnly=1) whose keys this phone cannot read: no copy, and the warning.
        sent.clear()
        lines.clear()
        assertNull(runBlocking { answers(200 to MAIL_ENCRYPTION_OFF, internalOnly = 200 to unreadable).forSharedEvent(GUEST) })
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=1"), paths())
        assertEquals(listOf(warning), lines)
    }

    @Test
    fun `a guest whose lookup is interrupted is left out alone, and the next guest still gets their copy`() {
        // Review finding CG-1: runBlocking throws InterruptedException when its thread is interrupted while a request is
        // out, and clears the interrupt. Up to 2.2.9 that left out the one guest; the first rewrite let it take every
        // guest's copy with it.
        val caller = Thread.currentThread()
        val interrupted = AtomicBoolean(false)
        val lookup = lookup { r ->
            if (r.url.queryParameter("Email") == FIRST && interrupted.compareAndSet(false, true)) {
                caller.interrupt()
                // The answer waits until runBlocking has seen the interrupt, which clears it, so the outcome does not
                // depend on which thread gets there first.
                val until = System.nanoTime() + 10_000_000_000L
                while (caller.isInterrupted && System.nanoTime() < until) Thread.sleep(1)
            }
            reply(r, 200, POST_QUANTUM)
        }
        var leftSet = false
        val keys = try {
            lookup.forSharedEvents(listOf(FIRST, GUEST))
        } finally {
            // Never left to the next test.
            leftSet = Thread.interrupted()
        }
        assertTrue(interrupted.get())
        assertFalse("runBlocking clears the interrupt it throws for", leftSet)
        assertEquals(listOf(GUEST to "V6-GUEST"), keys)
        assertEquals(listOf(FIRST, GUEST), sent.map { it.url.queryParameter("Email") })
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=0"), paths())
        assertEquals(listOf(
            "W Key lookup for guest $FIRST stopped (InterruptedException); no copy of the event is made for it",
            "I The event copy for guest $GUEST goes to their v6 key (keys/all)"
        ), lines)
    }

    @Test
    fun `any exception out of one guest's lookup leaves out that guest alone, and the guests keep their order`() {
        throwing += "V6-BROKEN"
        val broken = POST_QUANTUM.replace("V6-GUEST", "V6-BROKEN")
        val third = "third@example.test"
        val lookup = lookup { r -> reply(r, 200, if (r.url.queryParameter("Email") == FIRST) broken else POST_QUANTUM) }
        assertEquals(listOf(GUEST to "V6-GUEST", third to "V6-GUEST"), lookup.forSharedEvents(listOf(GUEST, FIRST, third)))
        assertEquals(listOf(GUEST, FIRST, third), sent.map { it.url.queryParameter("Email") })
        assertEquals(3, lines.size)
        assertEquals("W Key lookup for guest $FIRST stopped (IllegalStateException: made-up bridge failure); " +
            "no copy of the event is made for it", lines[1])
        // Nobody to look up: nothing asked.
        sent.clear()
        assertTrue(lookup.forSharedEvents(emptyList()).isEmpty())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `the debug report's older option fails keys-all alone and passes every other call on`() {
        val real = api { r -> if (r.url.encodedPath == ALL) reply(r, 200, POST_QUANTUM) else reply(r, 200, OLDER_PROTON) }
        val lookup = lookupOf(GuestKeyDebug.withoutKeysAll(real))
        assertEquals("V4-OLDER", runBlocking { lookup.forMail(GUEST) })
        assertEquals("V4-OLDER", runBlocking { lookup.forSharedEvent(GUEST) })
        // keys/all never reached the network; the older route went out through the real client, suspend call and all.
        assertEquals(listOf(OLDER, OLDER), paths())
        assertEquals(GUEST, sent.last().url.queryParameter("Email"))
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].startsWith("W keys/all for $GUEST failed (keys/all made to fail by the guest-keys verb)"))
    }

    // ---- the wiring, which needs a device to run ----

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    @Test
    fun `the invitation and both AddressKeyPacket paths take their guests' keys from GuestKeyLookup`() {
        val sender = source("calendar/CalendarInviteSender.kt")
        assertTrue(sender.contains("private val guestKeys = GuestKeyLookup(apiClient, keyManager, accountName, TAG)"))
        assertTrue(sender.contains("private suspend fun getRecipientPublicKey(email: String): String? = guestKeys.forMail(email)"))
        assertTrue(sender.contains("ResolvedRecipient(att, getRecipientPublicKey(att.email))"))
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        val lookup = adapter.substringAfter("private fun lookupProtonRecipientKeys(").substringBefore("\n\n")
        // Every guest's lookup on its own (review finding CG-1): the loop is GuestKeyLookup.forSharedEvents, tested above,
        // and the adapter keeps no loop of its own that one guest's failure could leave.
        assertTrue(lookup, lookup.contains("GuestKeyLookup(apiClient, keyManager, account.name, TAG).forSharedEvents(emails)"))
        assertFalse(lookup, lookup.contains("runBlocking"))
        // The create (a new event's guests) and the update (the guests it adds) both wrap to those keys.
        assertTrue(adapter.contains("val keys = lookupProtonRecipientKeys(account, plan.addedToProton.sorted())"))
        assertTrue(adapter.contains("val protonAttendeeEmails = lookupProtonRecipientKeys(\n"))
        // Nobody asks the older route but the fallback.
        for ((name, text) in listOf("CalendarInviteSender" to sender, "CalendarSyncAdapter" to adapter)) {
            assertFalse(name, text.contains("getPublicKeys("))
            assertFalse(name, text.contains("getAllPublicKeys("))
        }
        // The app's lookup reads versions and the encryption check from KeyManager, and logs through SyncLog.
        val guestKeys = source("calendar/GuestKeyLookup.kt")
        assertTrue(guestKeys.contains("apiClient, accountName, keyManager::keyVersion, keyManager::canEncryptTo,\n" +
            "        { warning, line -> if (warning) SyncLog.w(tag, line) else SyncLog.i(tag, line) }"))
    }

    @Test
    fun `the encryption check makes one key packet for a throwaway key, closes the ring, and never throws`() {
        val keys = source("crypto/KeyManager.kt")
        val check = keys.substringAfter("fun canEncryptTo(armoredPublicKey: String): Boolean = try {").substringBefore("\n    }\n")
        assertTrue(check, check.contains("val ring = bridge.Bridge.newPublicKeyRing(armoredPublicKey)"))
        assertTrue(check, check.contains("ring.encryptSessionKey(bridge.Bridge.generateSessionKey())"))
        assertTrue(check, check.contains("} finally {\n            ring.close()\n        }"))
        assertTrue(check, check.contains("} catch (_: Throwable) {\n        false"))
    }
}
