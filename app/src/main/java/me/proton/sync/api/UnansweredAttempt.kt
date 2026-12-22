package me.proton.sync.api

import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import okio.BufferedSink
import java.io.IOException

/**
 * A Retrofit tag, never sent, for a call whose request Proton must not get twice: the create of an event (2.2.10, round 12;
 * calendar.SentCreate). Once an attempt of it went out without an answer OkHttp does not send it again, and the call ends with
 * that attempt's exception ([UnansweredAttempt.watch]). What a repeat does no harm to stays: after a 401, whose request Proton
 * did not carry out, after "too many requests", and of an attempt that cannot have arrived.
 */
object SendOnce

/**
 * Whether a call went out once without an answer before the attempt that got one (2.2.10, review finding R11-REV-1).
 *
 * When a connection breaks after a request went out on it, OkHttp sends the request again by itself, inside the same call
 * (retryOnConnectionFailure, on by default: a connection that was in use before qualifies, and Retrofit's bodies can be written
 * twice), and the caller sees the second answer alone. For a deletion that Proton took the first time, that answer is "not
 * found" (Code 2501), the same as for an event somebody else deleted, whose client tells its guests: with the phone leaving
 * the Wi-Fi right after Proton took the deletion, the guests heard from nobody. This tells the caller which it may be
 * ([before]; calendar.SentUpdate.deletedHere).
 *
 * The mark is a request tag of its own type, never sent. AuthInterceptor puts it on every call ([watch]), and the client's
 * network interceptor [NOTE], which sees each attempt on the wire, sets it. OkHttp's own repeats, after a 401 too, and
 * AuthInterceptor's after a 429 all carry the same one. An attempt that cannot have arrived does not set it: without a
 * connection it never gets to [NOTE], and for a stream the server refused or a connection that was closing [mayHaveArrived]
 * says so.
 *
 * The other way, a body OkHttp writes once only (RequestBody.isOneShot), would also end its repeat after a 401: a deletion
 * that met an expired access token would then have failed the sync, and the user would have read that the session is over.
 * So a request that must not go out twice ([SendOnce]) gets a body that is one only from the moment the mark is set
 * ([OnceAway]): OkHttp asks it when an attempt failed and when an answer asks for another request.
 */
internal class UnansweredAttempt private constructor() {

    @Volatile
    private var noted = false

    companion object {

        /** [builder], made of [request], with a mark of its own, for [before]; one tagged [SendOnce] goes out once ([OnceAway]). */
        fun watch(builder: Request.Builder, request: Request): Request.Builder {
            val attempt = UnansweredAttempt()
            val body = request.body
            if (body != null && request.tag(SendOnce::class.java) != null) builder.method(request.method, OnceAway(body, attempt))
            return builder.tag(UnansweredAttempt::class.java, attempt)
        }

        /** The client's network interceptor (di.NetworkModule): an attempt that ends in an exception after it went out sets the mark. */
        val NOTE = Interceptor { chain ->
            try {
                chain.proceed(chain.request())
            } catch (e: IOException) {
                if (mayHaveArrived(e)) chain.request().tag(UnansweredAttempt::class.java)?.noted = true
                throw e
            }
        }

        /** Whether an earlier attempt of the call that [response] answers went out and got no answer. False without a mark. */
        fun before(response: Response): Boolean = response.request.tag(UnansweredAttempt::class.java)?.noted == true

        /**
         * Whether the server may have had the request of an attempt that ended with [e]: not when the HTTP/2 connection was
         * shut down before a stream was opened, nor for a stream the server refused, which it did not look at (RFC 9113, 8.7).
         */
        fun mayHaveArrived(e: IOException): Boolean =
            e !is ConnectionShutdownException && !(e is StreamResetException && e.errorCode == ErrorCode.REFUSED_STREAM)
    }

    /** [body], which OkHttp may send again while [attempt] has no mark, and not once an attempt went out without an answer. */
    private class OnceAway(private val body: RequestBody, private val attempt: UnansweredAttempt) : RequestBody() {
        override fun contentType(): MediaType? = body.contentType()
        override fun contentLength(): Long = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        override fun isDuplex(): Boolean = body.isDuplex()
        override fun isOneShot(): Boolean = attempt.noted || body.isOneShot()
    }
}
