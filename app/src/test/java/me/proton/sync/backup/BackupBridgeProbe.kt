package me.proton.sync.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Random

/** The app's archives over the real bridge, in a JVM of its own that can load it ([BackupBridgeTest]). Made-up data only. */
object BackupBridgeProbe {
    private const val PASSPHRASE = "p\u00E4ssword \uD83D\uDD11 made-up"

    private fun madeUp(size: Int) = ByteArray(size).also { Random(size.toLong()).nextBytes(it) }

    private fun archiveOf(spool: BackupSpool, content: ByteArray): ByteArray {
        val part = spool.part().also { p -> p.write().use { it.write(content) } }
        val archive = spool.part()
        BackupArchiveCrypto.encrypt(linkedMapOf("user@example.test/contacts.vcf" to part), PASSPHRASE.toCharArray(), archive)
        return ByteArrayOutputStream().also(archive::copyTo).toByteArray().also { archive.delete() }
    }

    private fun opened(spool: BackupSpool, file: InputStream, passphrase: String = PASSPHRASE): Map<String, ByteArray> {
        val zip = spool.part()
        BackupArchiveCrypto.decrypt(file, passphrase.toCharArray(), zip)
        return LinkedHashMap<String, ByteArray>().also { all -> BackupArchiveCrypto.unzip(zip) { name, content -> all[name] = content.readBytes() } }.also { zip.delete() }
    }

    /** What [work] ended with. */
    private fun said(work: () -> Unit): String = try { work(); "nothing" } catch (e: Exception) { "${e.javaClass.simpleName}: ${e.message}" }

    /** How many of Go's objects this side still holds, once all that can go has gone. */
    private fun held(): Int {
        val queue = Class.forName("go.Seq").getDeclaredField("goRefQueue").apply { isAccessible = true }.get(null)
        val refs = queue.javaClass.getDeclaredField("refs").apply { isAccessible = true }.get(queue) as Collection<*>
        repeat(8) { System.gc(); Thread.sleep(100) }
        return refs.size
    }

    /** Always ends the JVM: Go's threads would keep it. */
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            run(args)
        } catch (e: Throwable) {
            println("failed: " + e.stackTraceToString())
            System.out.flush()
            Runtime.getRuntime().halt(1)
        }
        System.exit(0)
    }

    private fun run(args: Array<String>) {
        BackupSpool(File(args[1])).use { spool ->
            for (size in listOf(0, 1, 65_535, 65_536, 65_537, 3_000_001)) {
                val back = opened(spool, archiveOf(spool, madeUp(size)).inputStream())
                println("trip $size ${back.keys} ${back.values.single().contentEquals(madeUp(size))}")
            }
            val old = File(args[0]).readBytes()
            println("1.5.8 " + opened(spool, old.inputStream(), "backup passphrase").map { "${it.key} ${it.value.size}" })
            println("wrong " + said { opened(spool, old.inputStream(), "another") })
            println("cut " + said { opened(spool, old.copyOf(old.size - 80).inputStream(), "backup passphrase") })
            val whole = archiveOf(spool, madeUp(300_000))
            println("source " + said {
                opened(spool, object : InputStream() {
                    val from = whole.inputStream(0, 200_000)
                    override fun read(): Int = throw UnsupportedOperationException()
                    override fun read(b: ByteArray, off: Int, len: Int) = from.read(b, off, len).also { if (it < 0) throw IOException("the document is gone") }
                })
            })
            println("sink " + said {
                BackupArchiveCrypto.GopenPgp.encrypting(object : OutputStream() {
                    var n = 0
                    override fun write(b: Int) = throw UnsupportedOperationException()
                    override fun write(b: ByteArray, off: Int, len: Int) { n += len; if (n > 100_000) throw BackupSpool.Failed(IOException("full")) }
                }, PASSPHRASE).use { it.write(madeUp(300_000)) }
            })
            println("ended " + said {
                val out = BackupArchiveCrypto.GopenPgp.encrypting(ByteArrayOutputStream(), PASSPHRASE)
                out.close()
                out.close()
                out.write(1)
            }.substringAfter(": "))
            repeat(30) { opened(spool, archiveOf(spool, madeUp(1000)).inputStream()) }
            println("held " + held())
        }
    }
}
