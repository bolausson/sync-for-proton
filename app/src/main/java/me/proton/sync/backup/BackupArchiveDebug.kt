package me.proton.sync.backup

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import java.io.File
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Debug builds only: the backup-archive verb (SyncSettingsActivity.handleDebugCommand, debug_command backup_archive; 2.3.2, B-047). An encrypted backup of
 * made-up data ("mb" megabytes that do not get smaller in a zip) made and opened as the app does it, with the passphrase "made-up passphrase", or the archive
 * "file" in files/debug/ opened (one of gpg's or of another version's, under that passphrase). Logs under "DebugCommand" the time each way, the most of the Java
 * heap in use, and what is in it. The one made stays as files/debug/backup-archive.gpg, for gpg or another version to open. No account, no network, no folder of
 * the user's.
 */
internal object BackupArchiveDebug {
    private const val TAG = "DebugCommand"
    private const val PASSPHRASE = "made-up passphrase"

    fun start(context: Context, scope: CoroutineScope, intent: Intent) {
        val app = context.applicationContext
        val megabytes = intent.getStringExtra("mb")?.toIntOrNull() ?: 0
        val name = intent.getStringExtra("file")?.substringAfterLast('/')
        intent.removeExtra("mb")
        intent.removeExtra("file")
        scope.launch(Dispatchers.IO) {
            try {
                val folder = File(app.getExternalFilesDir(null), "debug").apply { mkdirs() }
                BackupSpool(app).use { spool ->
                    if (name.isNullOrBlank()) make(spool, megabytes, File(folder, "backup-archive.gpg"))
                    open(spool, File(folder, name ?: "backup-archive.gpg"))
                }
            } catch (e: Throwable) {
                SyncLog.w(TAG, "backup_archive failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun make(spool: BackupSpool, megabytes: Int, file: File) = measured("made") {
        val contacts = spool.part()
        val chunk = ByteArray(1 shl 20)
        val random = Random(megabytes.toLong())
        contacts.write().use { out -> repeat(megabytes) { random.nextBytes(chunk); out.write(chunk) } }
        val calendar = spool.part()
        calendar.write().use { it.write("BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n".toByteArray()) }
        val archive = spool.part()
        BackupArchiveCrypto.encrypt(linkedMapOf("user@example.test/Made-up.ics" to calendar, "user@example.test/contacts.vcf" to contacts), PASSPHRASE.toCharArray(), archive)
        file.outputStream().use(archive::copyTo)
        "${file.length()} bytes"
    }

    private fun open(spool: BackupSpool, file: File) {
        measured("opened") {
            val zip = spool.part()
            file.inputStream().use { BackupArchiveCrypto.decrypt(it, PASSPHRASE.toCharArray(), zip) }
            val names = ArrayList<String>()
            BackupArchiveCrypto.unzip(zip) { path, content ->
                val sum = java.util.zip.CRC32()
                val size = java.util.zip.CheckedInputStream(content, sum).let { checked ->
                    val buffer = ByteArray(BackupPart.BUFFER)
                    generateSequence { checked.read(buffer).takeIf { it >= 0 } }.sumOf { it.toLong() }
                }
                names += "$path $size bytes crc32 ${"%08x".format(sum.value)}"
            }
            names.toString()
        }
        val refused = try {
            file.inputStream().use { BackupArchiveCrypto.decrypt(it, "another one".toCharArray(), spool.part()) }
            "OPENED"
        } catch (e: BackupArchiveCrypto.WrongPassphraseException) {
            "refused"
        }
        SyncLog.i(TAG, "backup_archive: another passphrase is $refused")
    }

    /** [work], with its time and the most of the Java heap that was in use meanwhile, looked at every 50 ms. */
    private fun measured(what: String, work: () -> String) {
        val runtime = Runtime.getRuntime()
        val most = AtomicLong()
        val done = AtomicBoolean()
        val watch = thread {
            while (!done.get()) {
                most.set(maxOf(most.get(), runtime.totalMemory() - runtime.freeMemory()))
                Thread.sleep(50)
            }
        }
        val began = System.currentTimeMillis()
        try {
            val result = work()
            SyncLog.i(TAG, "backup_archive: $what in ${System.currentTimeMillis() - began} ms, at most ${most.get() shr 20} MB of ${runtime.maxMemory() shr 20} MB heap in use: $result")
        } finally {
            done.set(true)
            watch.join()
        }
    }
}
