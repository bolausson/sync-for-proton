package me.proton.sync.backup

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Where a backup lies while it is made, and an archive while it is opened (2.3.2, B-047): in files of the app's cache, never in memory. What a backup may
 * be called is known only at its end (whole, incomplete, or none at all), so nothing goes to the user's folder before, and until 2.3.2 everything waited in
 * memory: 300 contacts with the photos this app uploads took more than the 256 MB an app gets on many phones, and the backup failed each time.
 *
 * So the rule for everything that makes or opens a backup: hold one item, one page of the server's answers or one buffer, and hand the rest on as a stream.
 *
 * None of the files has a name for longer than it takes to open it ([BackupPart]): Android empties every app's cache, again each minute, while the phone is
 * short of space (DeviceStorageMonitorService, below about 1 GB free), and a run takes longer than that. What has no name nothing deletes, and it is gone
 * with [close] or with the app, however that ends.
 *
 * One spool per run, one [part] for each file. Each holds a descriptor open, of which an app has thousands.
 */
internal class BackupSpool(private val root: File) : Closeable {

    constructor(context: Context) : this(context.cacheDir)

    private val parts = ArrayList<BackupPart>()

    fun part(): BackupPart = BackupPart(File(root, "backup-${UUID.randomUUID()}")).also { parts += it }

    override fun close() = parts.forEach { it.delete() }

    /** The app's own storage did not take or give back a part, mostly because the phone is full. */
    class Failed(cause: IOException) : IOException(cause.message, cause)
}

/**
 * One file on its way into or out of a backup: [write] once, then [open] or [copyTo] as often as needed. On disk it is encrypted under a key that only this
 * object holds, so a backup the user wants encrypted leaves nothing readable behind. [head] and [tail] go before and after what was written: a calendar's
 * time zones stand before its events and are known after them. Every failure of the file is a [BackupSpool.Failed]; a part whose writing did not end well
 * cannot be opened, and one that is shorter than what was written is no part.
 */
internal class BackupPart(private val file: File) {
    private val key = SecretKeySpec(random(32), "AES")
    private val counter = IvParameterSpec(random(16))
    private var disk: RandomAccessFile? = null

    /** How much was written, once all of it was. */
    private var size = -1L
    var head = ""
    var tail = ""

    /** The stream that fills the part; closing it ends the part. */
    fun write(): OutputStream = failing {
        check(disk == null) { "written before" }
        file.parentFile?.mkdirs()
        val opened = RandomAccessFile(file, "rw")
        disk = opened
        // Gone already where Android emptied the cache in between; one that stays would have nobody to remove it.
        if (!file.delete() && file.exists()) throw IOException("a file of the cache keeps its name")
        Filling(opened)
    }

    fun copyTo(out: OutputStream) {
        open().use { it.copyTo(out, BUFFER) }
    }

    /** What was written, from its start, between [head] and [tail]. */
    fun open(): InputStream {
        val body = failing { Reading(disk?.takeIf { size >= 0 } ?: throw IOException("a part of the backup is not there")) }
        return if (head.isEmpty() && tail.isEmpty()) body
        else SequenceInputStream(SequenceInputStream(head.byteInputStream(), body), tail.byteInputStream())
    }

    /** Gives the space back, before the run ends or with it. */
    fun delete() {
        size = -1
        try { disk?.close() } catch (_: IOException) {}
    }

    private fun cipher(mode: Int) = Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, key, counter) }

    /** Not a CipherOutputStream, whose close() keeps to itself that the last bytes were not written. */
    private inner class Filling(private val to: RandomAccessFile) : OutputStream() {
        private val cipher = cipher(Cipher.ENCRYPT_MODE)
        private val buffer = ByteArray(BUFFER)
        private var waiting = 0
        private var taken = 0L
        private var ended = false

        override fun write(b: Int) = write(byteArrayOf(b.toByte()))

        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            while (at < off + len) {
                val n = minOf(off + len - at, buffer.size - waiting)
                b.copyInto(buffer, waiting, at, at + n)
                waiting += n
                at += n
                if (waiting == buffer.size) drain()
            }
            taken += len
        }

        private fun drain() = failing {
            cipher.update(buffer, 0, waiting)?.let(to::write)
            waiting = 0
        }

        override fun close() {
            if (ended) return
            ended = true
            drain()
            failing {
                cipher.doFinal()?.let(to::write)
                if (to.length() != taken) throw IOException("${to.length()} of $taken bytes were stored")
            }
            size = taken
        }
    }

    /** Reads at a place of its own, so that a part can be read more than once at a time. Never through a channel, which an interrupted thread closes. */
    private inner class Reading(private val from: RandomAccessFile) : InputStream() {
        private val cipher = cipher(Cipher.DECRYPT_MODE)
        private val raw = ByteArray(BUFFER)
        private var clear = ByteArray(0)
        private var at = 0
        private var place = 0L

        override fun read(): Int = if (more()) clear[at++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!more()) return -1
            val n = minOf(len, clear.size - at)
            clear.copyInto(b, off, at, at + n)
            at += n
            return n
        }

        private fun more(): Boolean {
            while (at == clear.size) {
                if (place == size) return false
                failing {
                    val n = synchronized(from) {
                        from.seek(place)
                        from.read(raw, 0, minOf(raw.size.toLong(), size - place).toInt())
                    }
                    if (n < 0) throw IOException("$place of $size bytes were stored")
                    place += n
                    clear = (cipher.update(raw, 0, n) ?: ByteArray(0)) + (if (place == size) cipher.doFinal() ?: ByteArray(0) else ByteArray(0))
                    at = 0
                }
            }
            return true
        }
    }

    companion object {
        const val BUFFER = 64 * 1024

        private fun random(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }

        private inline fun <T> failing(work: () -> T): T = try {
            work()
        } catch (e: BackupSpool.Failed) {
            throw e
        } catch (e: IOException) {
            throw BackupSpool.Failed(e)
        }
    }
}
