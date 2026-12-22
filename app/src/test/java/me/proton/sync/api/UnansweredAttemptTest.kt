package me.proton.sync.api

import kotlinx.coroutines.runBlocking
import me.proton.sync.account.AccountSession
import me.proton.sync.api.models.CalendarEventSyncData
import me.proton.sync.api.models.CalendarEventSyncOperation
import me.proton.sync.api.models.CalendarEventSyncRequest
import me.proton.sync.calendar.DefaultCalendarChoices
import me.proton.sync.calendar.DeleteOpVerdict
import me.proton.sync.calendar.SentUpdate
import me.proton.sync.calendar.deleteOpVerdict
import me.proton.sync.calendar.firstSyncOpResult
import me.proton.sync.di.NetworkModule
import okhttp3.Authenticator
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The deletion of an event whose connection broke after Proton took it (2.2.10, review finding R11-REV-1): OkHttp repeats the
 * request by itself, Proton answers the second one "not found", and the guests heard from nobody, as that read as deleted
 * elsewhere. Runs the app's own client (NetworkModule.clientOf) and API interface against a loopback server that breaks a
 * connection the way a phone leaving the Wi-Fi does. Made-up ids only.
 */
class UnansweredAttemptTest {

    private companion object {
        const val GONE = """{"Code":1001,"Responses":[{"Index":0,"Response":{"Code":2501,"Error":"Event does not exist"}}]}"""
        const val TAKEN = """{"Code":1001,"Responses":[{"Index":0,"Response":{"Code":1000}}]}"""
    }

    /** What the server does with one request, in the order they come. */
    private sealed interface Step {
        class Answer(val status: String, val body: String, val header: String = "") : Step

        /** Takes the whole request and resets the connection; [last]: and listens no more, so no other one opens. */
        class Break(val last: Boolean = false) : Step
    }

    /** A loopback HTTP/1.1 server that keeps its connections open, as Proton's does, and follows a script. */
    private class Server(vararg steps: Step) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val script = ArrayDeque(steps.toList())
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int = server.localPort
        private val thread = Thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                try { serve(socket) } catch (_: IOException) { }
            }
        }.apply { isDaemon = true; start() }

        private fun serve(socket: Socket) = socket.use { s ->
            s.soTimeout = 5_000
            while (true) {
                requests += readRequest(s) ?: return@use
                when (val step = script.removeFirst()) {
                    is Step.Answer -> s.getOutputStream().apply {
                        write(
                            ("HTTP/1.1 ${step.status}\r\nContent-Type: application/json\r\n${step.header}" +
                                "Content-Length: ${step.body.length}\r\n\r\n${step.body}").toByteArray(Charsets.ISO_8859_1)
                        )
                        flush()
                    }
                    is Step.Break -> {
                        if (step.last) server.close()
                        s.setSoLinger(true, 0)
                        return@use
                    }
                }
            }
        }

        /** The request's first line, its body read too; null once the client closed the connection. */
        private fun readRequest(s: Socket): String? {
            val input = s.getInputStream()
            val head = ByteArrayOutputStream()
            while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0) return null
                head.write(b)
            }
            val text = head.toString("ISO-8859-1")
            val length = Regex("(?i)\r\ncontent-length: *(\\d+)").find(text)?.groupValues?.get(1)?.toInt() ?: 0
            repeat(length) { if (input.read() < 0) return null }
            return text.lineSequence().first()
        }

        override fun close() {
            server.close()
            thread.join(2_000)
        }
    }

    private fun api(server: Server, authenticator: Authenticator = Authenticator.NONE): ProtonApiClient = Retrofit.Builder()
        .baseUrl("http://127.0.0.1:${server.port}/")
        .client(NetworkModule.clientOf(AuthInterceptor(warn = {}) { AccountSession(it, accessToken = "token", refreshToken = "refresh", uid = "uid") }, authenticator))
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(ProtonApiClient::class.java)

    /** The deletion of one event, sent as the upload sends it, on a connection that was in use before (the calendars' read). */
    private fun ProtonApiClient.delete(): Response<Map<String, Any>> = runBlocking {
        assertEquals(200, getCalendars("Work").code())
        syncCalendarEvents(
            "Work", "made-up-calendar",
            CalendarEventSyncRequest(memberId = "made-up-member", events = listOf(CalendarEventSyncOperation(id = "made-up-event", deletionReason = 0)))
        )
    }

    /** The creation of one event on such a connection, as the upload sends it ([once]), or as it did through round 11. */
    private fun ProtonApiClient.create(once: Boolean = true): Response<Map<String, Any>> = runBlocking {
        assertEquals(200, getCalendars("Work").code())
        val request = CalendarEventSyncRequest(memberId = "made-up-member", events = listOf(CalendarEventSyncOperation(overwrite = 0, event = CalendarEventSyncData())))
        if (once) createCalendarEvent("Work", "made-up-calendar", request, SendOnce) else syncCalendarEvents("Work", "made-up-calendar", request)
    }

    private fun verdict(response: Response<Map<String, Any>>): DeleteOpVerdict = firstSyncOpResult(response.body()).let { deleteOpVerdict(it.code, it.error) }

    /** Whether the upload tells the guests, as settleDeleteResponse decides it for an event without an earlier deletion. */
    private fun tellsGuests(response: Response<Map<String, Any>>): Boolean =
        SentUpdate.deletedHere(verdict(response), sent = null, repeated = UnansweredAttempt.before(response.raw()))

    private val calendars = Step.Answer("200 OK", """{"Code":1000,"Calendars":[]}""")
    private fun Server.puts() = requests.count { it.startsWith("PUT ") }

    @Test
    fun `a deletion Proton took before the connection broke is this phone's, though its repeat finds the event gone`() {
        Server(calendars, Step.Break(), Step.Answer("200 OK", GONE)).use { server ->
            val response = api(server).delete()
            // One call of the app's, two requests: the answer of the second is all the app gets.
            assertEquals(2, server.puts())
            assertEquals(200, response.code())
            assertEquals(DeleteOpVerdict.ALREADY_GONE, verdict(response))
            assertTrue("the guests hear of it from here", tellsGuests(response))
        }
    }

    @Test
    fun `an event gone at the first attempt was deleted elsewhere, whose client told the guests`() {
        Server(calendars, Step.Answer("200 OK", GONE)).use { server ->
            val response = api(server).delete()
            assertEquals(1, server.puts())
            assertEquals(DeleteOpVerdict.ALREADY_GONE, verdict(response))
            assertFalse(tellsGuests(response))
        }
        // A repeat Proton takes was the first one to get there.
        Server(calendars, Step.Break(), Step.Answer("200 OK", TAKEN)).use { server ->
            val response = api(server).delete()
            assertEquals(2, server.puts())
            assertEquals(DeleteOpVerdict.DELETED, verdict(response))
            assertTrue(tellsGuests(response))
        }
    }

    @Test
    fun `a deletion that met an expired access token goes again at once, and is no unanswered one`() {
        val refresh = Authenticator { _, response -> response.request.newBuilder().header("Authorization", "Bearer refreshed").build() }
        Server(calendars, Step.Answer("401 Unauthorized", """{"Code":401}"""), Step.Answer("200 OK", GONE)).use { server ->
            val response = api(server, refresh).delete()
            assertEquals("a body OkHttp may write once only would have left the app with the 401", 2, server.puts())
            assertEquals(200, response.code())
            assertFalse("answered, though not carried out", tellsGuests(response))
        }
    }

    @Test
    fun `a create whose connection broke is not sent a second time`() {
        // Proton took it. Sent again by OkHttp in the same call, it was refused for its UID, or made the event twice.
        Server(calendars, Step.Break(), Step.Answer("200 OK", TAKEN)).use { server ->
            val e = try { api(server).create(); null } catch (e: IOException) { e }
            assertTrue("the app hears that no answer came", e != null)
            assertEquals(1, server.puts())
            assertFalse("and that Proton may have it: $e", DefaultCalendarChoices.nothingSent(e!!))
        }
        // As OkHttp does it on its own.
        Server(calendars, Step.Break(), Step.Answer("200 OK", TAKEN)).use { server ->
            assertEquals(200, api(server).create(once = false).code())
            assertEquals(2, server.puts())
        }
    }

    @Test
    fun `a create that was turned away unread goes again at once`() {
        val refresh = Authenticator { _, response -> response.request.newBuilder().header("Authorization", "Bearer refreshed").build() }
        Server(calendars, Step.Answer("401 Unauthorized", """{"Code":401}"""), Step.Answer("200 OK", TAKEN)).use { server ->
            assertEquals("with the refreshed token", 200, api(server, refresh).create().code())
            assertEquals(2, server.puts())
        }
        val busy = Step.Answer("429 Too Many Requests", """{"Code":2028}""", header = "Retry-After: 0\r\n")
        Server(calendars, busy, Step.Answer("200 OK", TAKEN)).use { server ->
            assertEquals(200, api(server).create().code())
            assertEquals(2, server.puts())
        }
        // Not once an attempt of the call went out without an answer, whatever the one after it was told.
        Server(calendars, Step.Answer("401 Unauthorized", """{"Code":401}"""), Step.Break(), Step.Answer("200 OK", TAKEN)).use { server ->
            val e = try { api(server, refresh).create(); null } catch (e: IOException) { e }
            assertTrue(e != null)
            assertEquals(2, server.puts())
        }
    }

    @Test
    fun `the mark stays through the repeats that follow it`() {
        // Broken off, then turned away with too many requests, which AuthInterceptor waits out and sends again.
        val busy = Step.Answer("429 Too Many Requests", """{"Code":2028}""", header = "Retry-After: 0\r\n")
        Server(calendars, Step.Break(), busy, Step.Answer("200 OK", GONE)).use { server ->
            val response = api(server).delete()
            assertEquals(3, server.puts())
            assertTrue(tellsGuests(response))
        }
    }

    @Test
    fun `a call that ends without an answer says whether anything went out`() {
        // Proton took it, and no other connection opens: OkHttp throws the second failure with the first one attached.
        Server(calendars, Step.Break(last = true)).use { server ->
            val e = try { api(server).delete(); null } catch (e: IOException) { e }
            assertTrue("$e", e != null)
            assertFalse("$e", DefaultCalendarChoices.nothingSent(e!!))
        }
        // Never connected: nothing of the deletion is waited for.
        val closed = Server().also { it.close() }
        val e = try {
            runBlocking { api(closed).getCalendars("Work") }
            null
        } catch (e: ConnectException) {
            e
        }
        assertTrue(DefaultCalendarChoices.nothingSent(e!!))
    }

    @Test
    fun `an attempt the server never looked at sets no mark`() {
        assertFalse(UnansweredAttempt.mayHaveArrived(ConnectionShutdownException()))
        assertFalse(UnansweredAttempt.mayHaveArrived(StreamResetException(ErrorCode.REFUSED_STREAM)))
        assertTrue(UnansweredAttempt.mayHaveArrived(StreamResetException(ErrorCode.CANCEL)))
        assertTrue(UnansweredAttempt.mayHaveArrived(IOException("unexpected end of stream")))
        assertTrue(UnansweredAttempt.mayHaveArrived(java.net.SocketTimeoutException("timeout")))
    }
}
