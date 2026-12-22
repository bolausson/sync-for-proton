package me.proton.sync.backup

import java.io.IOException
import java.io.OutputStream

/**
 * How large a file of the phone's copy may get for Proton to take it (PhoneCopyFile, 2.2.10). Proton web refuses a file of
 * contacts or of events over 10 MB whole, and one of more than 15,000 events (WebClients shared/lib/contacts/constants.ts
 * and shared/lib/calendar/constants.ts, read 2026-12-21), and nobody splits a file of vCards by hand. Some dozens of contacts
 * with photos as the phone has them already make 10 MB, so the photos give way: they are on Proton in full. Pure.
 */
internal object PhoneCopySize {

    const val PROTON_MAX_BYTES = 10L * 1024 * 1024
    const val PROTON_MAX_EVENTS = 15_000

    /**
     * How the contacts' photos go into the file: [AS_THEY_ARE], or no longer than [longestSide] pixels, and without the
     * portrait Samsung keeps beside the contact photo.
     */
    enum class Photos(val longestSide: Int?) { AS_THEY_ARE(null), LARGE(512), MEDIUM(256), SMALL(128) }

    /** The file is larger than it may be. No failure of the phone's: it is written again ([fitting]). */
    class TooLarge : IOException("the file is too large")

    /** Writes to [out] and stops with [TooLarge] before it holds more than [limit] bytes. */
    class Limited(private val out: OutputStream, private val limit: Long) : OutputStream() {
        private var written = 0L

        private fun room(more: Int) {
            written += more
            if (written > limit) throw TooLarge()
        }

        override fun write(b: Int) {
            room(1)
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            room(len)
            out.write(b, off, len)
        }

        override fun flush() = out.flush()

        override fun close() = out.close()
    }

    /**
     * Has [write] write a whole file, with the largest photos that keep it small enough for Proton; with the smallest ones
     * it may get as large as it does.
     */
    suspend fun <T> fitting(write: suspend (photos: Photos, limit: Long) -> T): T {
        for (photos in Photos.values().dropLast(1)) {
            try {
                return write(photos, PROTON_MAX_BYTES)
            } catch (_: TooLarge) {
                // Once more, with smaller photos.
            }
        }
        return write(Photos.values().last(), Long.MAX_VALUE)
    }

    /** Whether a file of [bytes] with [items] in it is more than Proton takes at once; [events]: of events, not of contacts. */
    fun tooLargeForProton(bytes: Long, items: Int, events: Boolean): Boolean =
        bytes > PROTON_MAX_BYTES || (events && items > PROTON_MAX_EVENTS)
}
