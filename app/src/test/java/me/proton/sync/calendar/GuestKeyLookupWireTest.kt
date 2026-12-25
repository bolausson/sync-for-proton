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
        assertEquals("V6-GUEST", key.key)
        val request = sent.single()
        assertEquals("GET", request.method)
        assertEquals(ALL, request.url.encodedPath)
        assertEquals(GUEST, request.url.queryParameter("Email"))
        assertEquals("0", request.url.queryParameter("InternalOnly"))
        assertTrue(request.url.encodedQuery, request.url.encodedQuery!!.contains("Email=guest%40example.test"))
        assertEquals(listOf("I The invitation for a guest goes to their v6 key (keys/all)"), lines)
    }

    @Test
    fun `a post-quantum guest's copy of a shared event is wrapped to the same v6 key`() {
        assertEquals("V6-GUEST", runBlocking { answers(200 to POST_QUANTUM).forSharedEvent(GUEST).key })
        assertEquals(listOf("$ALL?InternalOnly=0"), paths())
        assertEquals(listOf("I The event copy for a guest goes to their v6 key (keys/all)"), lines)
    }

    @Test
    fun `when this phone cannot encrypt to the v6 key, the v4 key is used and the step is logged`() {
        refusing += "V6-GUEST"
        assertEquals("V4-GUEST", runBlocking { answers(200 to POST_QUANTUM).forMail(GUEST).key })
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("W The invitation for a guest goes to their v4 key: this phone cannot encrypt to their v6 key"))
        // Neither key: no key, as up to 2.2.9 for a guest whose lookup failed, and never the older route.
        refusing += "V4-GUEST"
        sent.clear()
        lines.clear()
        assertTrue(runBlocking { answers(200 to POST_QUANTUM).forMail(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        assertEquals(listOf("$ALL?InternalOnly=0"), paths())
        assertTrue(lines.toString(), lines.isEmpty()) // Whoever asked says what becomes of the guest.
    }

    @Test
    fun `a classic guest gets their primary key, and never a compromised or obsolete one`() {
        val rotated = """{"Address":{"Keys":[
            {"PublicKey":"V4-OLD","Flags":3,"Source":0,"Primary":0},
            {"PublicKey":"V4-MAIN","Flags":3,"Source":0,"Primary":1}]},"ProtonMX":true}"""
        assertEquals("V4-MAIN", runBlocking { answers(200 to rotated).forMail(GUEST).key })
        // Up to 2.2.9 the older route's first key was taken whatever its flags.
        val unusable = """{"Address":{"Keys":[
            {"PublicKey":"V4-COMPROMISED","Flags":2,"Source":0,"Primary":1},
            {"PublicKey":"V4-OBSOLETE","Flags":1,"Source":0,"Primary":0}]},"ProtonMX":true}"""
        sent.clear()
        assertTrue(runBlocking { answers(200 to unusable, older = 200 to OLDER_PROTON).forMail(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        assertTrue(runBlocking { answers(200 to unusable, older = 200 to OLDER_PROTON).forSharedEvent(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        assertFalse("the older route is not asked when keys/all answered", paths().any { it.startsWith(OLDER) })
    }

    @Test
    fun `with end-to-end encryption off for mail the invitation goes unencrypted and the event copy to the v4 key of a second question`() {
        val lookup = answers(200 to MAIL_ENCRYPTION_OFF, internalOnly = 200 to MAIL_ENCRYPTION_OFF)
        assertTrue(runBlocking { lookup.forMail(GUEST) } is GuestKeyLookup.Guest.Outside)
        assertEquals(listOf("$ALL?InternalOnly=0"), paths())
        assertTrue(lines.single(), lines.single().startsWith("I A guest is a Proton address with end-to-end encryption off for mail"))
        sent.clear()
        lines.clear()
        // The web's second question (intendedForEmail false): InternalOnly=1, every key of the address, v4 first.
        assertEquals("V4-FWD", runBlocking { lookup.forSharedEvent(GUEST).key })
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=1"), paths())
        assertEquals(listOf("I The event copy for a guest goes to their v4 key (keys/all)"), lines)
        // A failed second question gives no copy, and does not ask the older route, which cannot tell such an address apart.
        sent.clear()
        lines.clear()
        assertTrue(runBlocking { answers(200 to MAIL_ENCRYPTION_OFF, older = 200 to OLDER_PROTON, internalOnly = 503 to null).forSharedEvent(GUEST) } is GuestKeyLookup.Guest.Unknown)
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=1"), paths())
        assertTrue(answers(200 to MAIL_ENCRYPTION_OFF, internalOnly = 503 to null).forSharedEvents(listOf(GUEST)).isEmpty())
        assertTrue(lines.single(), lines.single().startsWith("W No copy of the event is made for a guest: Unknown(a Proton address with end-to-end encryption off for mail"))
    }

    @Test
    fun `an outside guest gets nothing, and a key they publish outside Proton is never read`() {
        val wkd = """{"Code":1000,"Address":{"Keys":[],"SignedKeyList":null},
            "Unverified":{"Keys":[{"PublicKey":"V4-WKD","Flags":3,"Source":1,"Primary":0}]},"ProtonMX":false}"""
        assertTrue(runBlocking { answers(200 to wkd, older = 200 to OLDER_PROTON).forMail(GUEST) } is GuestKeyLookup.Guest.Outside)
        assertTrue(runBlocking { answers(200 to wkd, older = 200 to OLDER_PROTON).forSharedEvent(GUEST) } is GuestKeyLookup.Guest.Outside)
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=0"), paths())
        assertTrue(read.toString(), read.isEmpty())
        assertTrue(lines.toString(), lines.isEmpty())
    }

    @Test
    fun `an answer about the address is final, never a reason for the older route, and only 33103 makes an outside guest`() {
        for (code in listOf(33102, 33103, 33101, 33104)) {
            sent.clear()
            lines.clear()
            val lookup = answers(422 to """{"Code":$code,"Error":"made up"}""", older = 200 to OLDER_PROTON)
            assertEquals("$code", code == 33103, runBlocking { lookup.forMail(GUEST) } is GuestKeyLookup.Guest.Outside)
            assertEquals("$code", code == 33103, runBlocking { lookup.forSharedEvent(GUEST) } is GuestKeyLookup.Guest.Outside)
            assertEquals("$code", listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=0"), paths())
            assertTrue("$code: $lines", lines.isEmpty())
            // Nobody else gets less for it; the log says whom the event has no copy for, and an outside guest is none to say it of.
            assertTrue(lookup.forSharedEvents(listOf(GUEST)).isEmpty())
            assertEquals("$code", if (code == 33103) emptyList() else listOf("W No copy of the event is made for a guest: Unreachable(HTTP 422, Proton code $code)"), lines)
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
            assertEquals("$failure", "V4-OLDER", runBlocking { answers(failure, older = 200 to OLDER_PROTON).forMail(GUEST).key })
            assertEquals("$failure", listOf("$ALL?InternalOnly=0", OLDER), paths())
            assertEquals("$failure", GUEST, sent.last().url.queryParameter("Email"))
            assertTrue("$failure: $lines", lines.single().startsWith("W keys/all for a guest failed ("))
            assertTrue("$failure: $lines", lines.single().endsWith("; asking the older key route instead"))
        }
        // The shared event's copy as well.
        sent.clear()
        assertEquals("V4-OLDER", runBlocking { answers(404 to null, older = 200 to OLDER_PROTON).forSharedEvent(GUEST).key })
        assertEquals(listOf("$ALL?InternalOnly=0", OLDER), paths())
        // The older route's own rules still hold: an outside address there is no Proton guest.
        assertTrue(runBlocking { answers(404 to null, older = 200 to """{"Code":1000,"RecipientType":2,"Keys":[]}""").forMail(GUEST) } is GuestKeyLookup.Guest.Outside)
    }

    @Test
    fun `no connection to the new route gets one try of the older route, and both failing leaves open who the guest is`() {
        var calls = 0
        val offline = lookup { r ->
            calls++
            if (r.url.encodedPath == ALL) throw IOException("made-up network failure")
            reply(r, 200, OLDER_PROTON)
        }
        assertEquals("V4-OLDER", runBlocking { offline.forMail(GUEST).key })
        assertEquals(2, calls)
        assertTrue(lines.toString(), lines.single().startsWith("W keys/all for a guest failed (made-up network failure)"))
        lines.clear()
        val bothDown = answers(503 to null, older = 503 to null)
        assertTrue(runBlocking { bothDown.forMail(GUEST) } is GuestKeyLookup.Guest.Unknown)
        assertEquals(1, lines.size)
    }

    @Test
    fun `the older route's key is used only when this phone can encrypt to it`() {
        // Review finding CG-2: as a key of keys/all. One key the bridge refuses would fail the invitation for every guest
        // (its calendar file is encrypted to all of them at once), and on a create every guest's copy of the event.
        refusing += "V4-OLDER"
        val lookup = answers(503 to null, older = 200 to OLDER_PROTON)
        assertTrue(runBlocking { lookup.forMail(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        assertTrue(runBlocking { lookup.forSharedEvent(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        assertEquals(listOf("$ALL?InternalOnly=0", OLDER, "$ALL?InternalOnly=0", OLDER), paths())
    }

    @Test
    fun `a Proton address whose keys this phone cannot read cannot be reached, and is no outside one`() {
        // Say a key of a kind the bridge cannot parse yet (review finding CG-2). Through 2.3.1 the guest's invitation went unencrypted.
        val unreadable = """{"Code":1000,"Address":{"Keys":[
            {"PublicKey":"V7-FUTURE","Flags":3,"Source":0,"Primary":1}]},"ProtonMX":true}"""
        val lookup = answers(200 to unreadable, older = 200 to OLDER_PROTON)
        assertTrue(runBlocking { lookup.forMail(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        assertTrue(runBlocking { lookup.forSharedEvent(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        // Proton answered with the address's keys, and the older route would list the same ones: it is not asked.
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=0"), paths())
        // End-to-end encryption off for mail, with a key besides that this phone cannot read: the web might encrypt to that one.
        val offAndUnreadable = """{"Code":1000,"Address":{"Keys":[
            {"PublicKey":"V4-FWD","Flags":7,"Source":0,"Primary":1},
            {"PublicKey":"V7-FUTURE","Flags":3,"Source":0,"Primary":1}]},"ProtonMX":true}"""
        assertTrue(runBlocking { answers(200 to offAndUnreadable).forMail(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        // The event copy's second question (InternalOnly=1) whose keys this phone cannot read: no copy.
        sent.clear()
        assertTrue(runBlocking { answers(200 to MAIL_ENCRYPTION_OFF, internalOnly = 200 to unreadable).forSharedEvent(GUEST) } is GuestKeyLookup.Guest.Unreachable)
        assertEquals(listOf("$ALL?InternalOnly=0", "$ALL?InternalOnly=1"), paths())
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
            "W Key lookup for a guest stopped (InterruptedException); no copy of the event is made for it",
            "I The event copy for a guest goes to their v6 key (keys/all)"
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
        assertEquals("W Key lookup for a guest stopped (IllegalStateException: made-up bridge failure); " +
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
        assertEquals("V4-OLDER", runBlocking { lookup.forMail(GUEST).key })
        assertEquals("V4-OLDER", runBlocking { lookup.forSharedEvent(GUEST).key })
        // keys/all never reached the network; the older route went out through the real client, suspend call and all.
        assertEquals(listOf(OLDER, OLDER), paths())
        assertEquals(GUEST, sent.last().url.queryParameter("Email"))
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].startsWith("W keys/all for a guest failed (keys/all made to fail by the guest-keys verb)"))
    }


    // ---- one guest without a key among Proton guests (2.3.2, B-048) ----

    /** What Proton is handed for an email to a Proton guest and to [FIRST], about whom it answers [second]; null where the email does not go. */
    private fun packageWith(second: (Request) -> Response): Map<String, Any>? = runBlocking {
        val lookup = lookup { r -> if (r.url.queryParameter("Email") == GUEST) reply(r, 200, POST_QUANTUM) else second(r) }
        val guests = listOf(GUEST, FIRST).associateWith { lookup.forMail(it) }
        if (guests.values.any { it is GuestKeyLookup.Guest.Unknown }) return@runBlocking null
        InvitePackage.of(
            guests.filterValues { it.key != null }.keys.map { InvitePackage.ProtonGuest(it, byteArrayOf(1), byteArrayOf(2)) },
            guests.filterValues { it is GuestKeyLookup.Guest.Outside }.keys.toList(), byteArrayOf(3), ByteArray(32), "file", ByteArray(32)
        )
    }

    @Test
    fun `only a guest Proton says is outside has the email's keys handed over in clear`() {
        val badKey = """{"Address":{"Keys":[{"PublicKey":"V4-OLD","Flags":1,"Source":0,"Primary":1}]},"ProtonMX":true}"""
        val left = mapOf<String, (Request) -> Response>(
            "a mistyped or deleted Proton address" to { reply(it, 422, """{"Code":33102}""") },
            "an address Proton does not take" to { reply(it, 422, """{"Code":33101}""") },
            "key transparency" to { reply(it, 422, """{"Code":33104}""") },
            "no usable key" to { reply(it, 200, badKey) },
            "a key this phone cannot read" to { reply(it, 200, badKey.replace("V4-OLD", "V7-FUTURE")) },
        )
        for ((name, answer) in left) {
            val all = packageWith(answer)!!
            assertFalse(name, all.containsKey("BodyKey") || all.containsKey("AttachmentKeys"))
            assertEquals(name, setOf(GUEST), (all["Addresses"] as Map<*, *>).keys)
        }
        assertNull("both routes answer 503", packageWith { reply(it, 503, null) })
        assertNull("no connection", packageWith { throw IOException("made up") })
        assertNull("an answer of another shape from both", packageWith { reply(it, 200, "{}") })
        for ((name, answer) in mapOf<String, (Request) -> Response>(
            "33103" to { reply(it, 422, """{"Code":33103}""") },
            "no keys and no mail at Proton" to { reply(it, 200, """{"Address":{"Keys":[]},"ProtonMX":false}""") },
            // A catch-all address with encryption off for mail; a missing address says 33102 (WebClients getPublicKeysEmailHelperWithKT).
            "mail at Proton, no key listed" to { reply(it, 200, """{"Address":{"Keys":[]},"ProtonMX":true}""") },
            "a catch-all whose keys refuse email" to { reply(it, 200, """{"Address":{"Keys":[]},"CatchAll":{"Keys":[{"PublicKey":"V4-ALL","Flags":7,"Source":0,"Primary":1}]},"ProtonMX":true}""") },
            "encryption off for mail" to { reply(it, 200, MAIL_ENCRYPTION_OFF) },
        )) {
            val all = packageWith(answer)!!
            assertTrue(name, all.containsKey("BodyKey") && all.containsKey("AttachmentKeys"))
            assertEquals(name, setOf(GUEST, FIRST), (all["Addresses"] as Map<*, *>).keys)
        }
    }

    @Test
    fun `the older route's keys are read by their flags`() {
        fun older(json: String, mail: Boolean = true) = runBlocking { answers(503 to null, older = 200 to json).let { if (mail) it.forMail(GUEST) else it.forSharedEvent(GUEST) } }
        assertTrue(older("""{"RecipientType":1,"Keys":[{"Flags":2,"PublicKey":"V4-BAD"},{"Flags":1,"PublicKey":"V4-OLD"}]}""") is GuestKeyLookup.Guest.Unreachable)
        assertEquals("V4-GOOD", older("""{"RecipientType":1,"Keys":[{"Flags":2,"PublicKey":"V4-BAD"},{"Flags":3,"PublicKey":"V4-GOOD"}]}""").key)
        // Without flags as before; keys that refuse email say nothing certain here, but wrap a copy of the event.
        assertEquals("V4-PLAIN", older("""{"RecipientType":1,"Keys":[{"PublicKey":"V4-PLAIN"}]}""").key)
        val off = """{"RecipientType":1,"Keys":[{"Flags":7,"PublicKey":"V4-FWD"}]}"""
        assertTrue(older(off) is GuestKeyLookup.Guest.Unknown)
        assertEquals("V4-FWD", older(off, mail = false).key)
        assertTrue(older("""{"RecipientType":1,"Keys":[]}""") is GuestKeyLookup.Guest.Unreachable)
        assertTrue(older("""{"RecipientType":3,"Keys":[{"Flags":3,"PublicKey":"V4-X"}]}""") is GuestKeyLookup.Guest.Unknown)
    }

    @Test
    fun `an email waits for an address Proton could not be asked about, and leaves out one nothing can go to`() {
        val sender = source("calendar/CalendarInviteSender.kt").replace(Regex("\\s+"), " ")
        val send = sender.substringAfter("private suspend fun sendToAllRecipients(")
        val ask = send.indexOf("val asked = recipients.distinctBy { normalizeGuestEmail(it.email) }.map { it to guestKeys.forMail(it.email) }")
        val waits = send.indexOf("if (!isLastTry(event, kind, cancellation)) throw RuntimeException(why)")
        val nobody = send.indexOf("if (resolved.isEmpty()) return SendResult(emptySet(), failed, unreachable)")
        assertTrue(ask >= 0 && waits > ask && nobody > waits && send.indexOf("apiClient.createDraft(") > nobody)
        assertFalse("nobody below counts the guests it was asked for", send.substring(nobody).contains("recipients."))
        val adapter = source("calendar/CalendarSyncAdapter.kt").replace(Regex("\\s+"), " ")
        // The event waits for another try only for a failure that may pass, and each address is named once.
        assertTrue(adapter.contains("hasFailedInvites = result.failed.isNotEmpty()"))
        assertTrue(adapter.contains("val newFailed = result.failed // Not") || adapter.contains("val newFailed = result.failed tellUnreachable("))
        assertTrue(adapter.contains(".putStringSet(failedKey, result.notReached)"))
        val tell = adapter.substringAfter("private fun tellUnreachable(").substringBefore("/**")
        assertTrue(tell, tell.contains("val tell = result.unreachable - prefs.getStringSet(toldKey, null).orEmpty()") && tell.contains("nameUnreachable(account, title, tell) { change(toldKey) { it + tell } }"))
        assertEquals("an update and a create", 2, adapter.split("tellUnreachable(account, prefs, ").size - 1)
        assertEquals("a cancellation and its later tries, always", 2, adapter.split("nameUnreachable(account, event.summary, it.unreachable)").size - 1)
        assertTrue(adapter.contains("(prevFailed - prefs.getStringSet(\"invite_unreachable_\$protonEventId\", null).orEmpty()).isNotEmpty()"))
        for (name in listOf("calendar/GuestKeyLookup.kt", "calendar/CalendarInviteSender.kt")) for (line in source(name).lines().filter { "log(" in it || "SyncLog.w(" in it })
            assertFalse(line, "\$email" in line || ".email}" in line)
        assertTrue(adapter.contains("val next = if (outcome.sent || outcome.unreachable) null else InviteReply.afterFailure("))
    }

    // ---- the wiring, which needs a device to run ----

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    @Test
    fun `the invitation and both AddressKeyPacket paths take their guests' keys from GuestKeyLookup`() {
        val sender = source("calendar/CalendarInviteSender.kt")
        assertTrue(sender.contains("private val guestKeys = GuestKeyLookup(apiClient, keyManager, accountName, TAG)"))
        assertTrue(sender.contains("val asked = recipients.distinctBy { normalizeGuestEmail(it.email) }.map { it to guestKeys.forMail(it.email) }"))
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
