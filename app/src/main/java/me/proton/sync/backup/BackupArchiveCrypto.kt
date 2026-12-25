package me.proton.sync.backup

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Passphrase-based, **gpg-compatible** encryption for a whole backup run.
 *
 * The run's files (per-calendar `.ics` + `contacts.vcf`) go through one ZIP stream (a JDK built-in, so no new
 * dependency, and it preserves the individual filenames) into a single symmetric (password-based) OpenPGP
 * message of the GopenPGP bridge (`PasswordWriter`, native/gopenpgp-bridge).
 * The packets are what GopenPGP's default profile picks (ProtonV1 in the pinned v3.4.1-proton):
 * AES-256 + SEIPD/MDC integrity packet + salted-iterated SHA-256 S2K (its count raised in 2.3.2 to
 * the most there is, for a passphrase a person chose), so the output
 * decrypts on any computer with `gpg --decrypt backup.gpg`, with no dependence on this
 * app surviving. The bridge's password_stream_test.go holds the interoperability checks against gpg and against
 * the archives of earlier versions.
 *
 * As a stream, both ways, since 2.3.2 (B-047): until then the archive lay in memory four times at once.
 *
 * Deliberately: no OpenPGP compression layer (the ZIP already deflates) and no
 * AEAD/OCB (which gpg < 2.4 cannot read) — classic AES-256/CFB+MDC is the most
 * portable choice.
 */
internal object BackupArchiveCrypto {

    /** File extension for an encrypted backup run. */
    const val EXTENSION = "gpg"

    /**
     * Thrown when the archive will not decrypt: a wrong passphrase, or a damaged or altered file that
     * fails OpenPGP's MDC integrity check. The bridge does not tell the two apart.
     */
    class WrongPassphraseException : Exception("Wrong passphrase or corrupt backup file")

    /** The OpenPGP message as streams. The app's is [GopenPgp]; a JVM test, which cannot load it, has its own. */
    interface Password {
        /** Encrypts what is written to it into [out], which stays open. The message is whole once the stream is closed. */
        fun encrypting(out: OutputStream, passphrase: String): OutputStream

        /** Decrypts [input]. Only its end says that the message was whole and unaltered: it fails there otherwise. */
        fun decrypting(input: InputStream, passphrase: String): InputStream
    }

    /**
     * Encrypts [files] (name → content) into [archive], as the ASCII-armored OpenPGP message a `.gpg` file holds. Each part is
     * deleted once it is in, so that a phone short of space holds them once. After an exception [archive] holds no backup.
     */
    fun encrypt(files: Map<String, BackupPart>, passphrase: CharArray, archive: BackupPart, password: Password = GopenPgp) {
        archive.write().use { out ->
            ZipOutputStream(password.encrypting(out, String(passphrase)).buffered(BackupPart.BUFFER)).use { zip ->
                for ((name, part) in files) {
                    zip.putNextEntry(ZipEntry(name))
                    part.copyTo(zip)
                    zip.closeEntry()
                    part.delete()
                }
            }
        }
    }

    /**
     * Reverse of [encrypt] — used by the in-app "Decrypt backup" action. Equivalent to `gpg --decrypt`: the ZIP goes into
     * [zip], for [unzip]. Returns only once the whole archive passed the integrity check, so nothing of an altered one is used.
     *
     * Accepts archives written by every earlier version and by gpg: all produce a
     * standard SKESK message, and the reader takes armored or binary input.
     *
     * @throws WrongPassphraseException on auth failure / corrupt input.
     * @throws IOException where [input] cannot be read to its end, or the phone is full.
     */
    fun decrypt(input: InputStream, passphrase: CharArray, zip: BackupPart, password: Password = GopenPgp) {
        val source = Source(input)
        zip.write().use { out ->
            try {
                password.decrypting(source, String(passphrase)).copyTo(out, BackupPart.BUFFER)
            } catch (e: Exception) {
                throw source.failure ?: e as? BackupSpool.Failed ?: WrongPassphraseException()
            }
        }
    }

    /** Hands each file bundled in [zip] to [each], name and content, in its order; the content is read before [each] returns. */
    fun unzip(zip: BackupPart, each: (String, InputStream) -> Unit) {
        ZipInputStream(zip.open()).use { zin ->
            var entry = zin.nextEntry
            while (entry != null) {
                each(entry.name, zin)
                zin.closeEntry()
                entry = zin.nextEntry
            }
        }
    }

    /** The file being opened, and what kept it from being read, which is no wrong passphrase. */
    private class Source(private val from: InputStream) : InputStream() {
        var failure: IOException? = null

        override fun read(): Int = keeping { from.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = keeping { from.read(b, off, len) }

        private inline fun <T> keeping(read: () -> T): T = try {
            read()
        } catch (e: IOException) {
            failure = e
            throw e
        }
    }

    /**
     * The bridge's streams as Java's. What Go calls back ([Sink], [From]) is an object of its own that knows nothing of the stream
     * that holds the Go object: with a way back from one to the other neither side's garbage collector ever lets go of them,
     * and every archive stayed in memory, its key included, until the app ended (x/mobile's gobind, "Avoid reference cycles").
     */
    object GopenPgp : Password {
        override fun encrypting(out: OutputStream, passphrase: String): OutputStream = Out(Sink(out), passphrase)

        override fun decrypting(input: InputStream, passphrase: String): InputStream = In(From(input), passphrase)

        /** gomobile hands an exception of the Java side back as another one, with its text only, so this keeps the one it got. */
        private class Sink(private val to: OutputStream) : bridge.ByteSink {
            var failure: IOException? = null

            override fun write(data: ByteArray) = try {
                to.write(data)
            } catch (e: IOException) {
                failure = e
                throw e
            }
        }

        private class From(private val from: InputStream) : bridge.ByteSource {
            override fun read(max: Long): ByteArray {
                val buffer = ByteArray(max.toInt())
                val n = from.read(buffer)
                return if (n == buffer.size) buffer else buffer.copyOf(maxOf(n, 0))
            }
        }

        private class Out(private val sink: Sink, passphrase: String) : OutputStream() {
            private var closed = false
            private val message = keeping { bridge.Bridge.newPasswordWriter(sink, passphrase) }

            override fun write(b: Int) = write(byteArrayOf(b.toByte()))

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len > 0) keeping { message.write(if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)) }
            }

            override fun close() {
                if (closed) return
                closed = true
                keeping { message.close() }
            }

            private inline fun <T> keeping(call: () -> T): T = try {
                call()
            } catch (e: Exception) {
                throw sink.failure ?: e
            }
        }

        private class In(from: From, passphrase: String) : InputStream() {
            private val message = bridge.Bridge.newPasswordReader(from, passphrase)
            private var chunk = ByteArray(0)
            private var at = 0
            private var ended = false

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (at == chunk.size && !ended) {
                    chunk = message.read(BackupPart.BUFFER.toLong()) ?: ByteArray(0)
                    at = 0
                    ended = chunk.isEmpty()
                }
                if (ended) return -1
                val n = minOf(len, chunk.size - at)
                chunk.copyInto(b, off, at, at + n)
                at += n
                return n
            }
        }
    }
}
