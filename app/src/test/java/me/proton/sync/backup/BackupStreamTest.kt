package me.proton.sync.backup

import androidx.documentfile.provider.DocumentFile
import androidx.documentfile.provider.FileDocument
import kotlinx.coroutines.runBlocking
import me.proton.sync.calendar.ICalUtils
import me.proton.sync.contacts.VCardText
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.ContactDecryptor
import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.data.CalendarOutputter
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.ComponentList
import net.fortuna.ical4j.model.PropertyList
import net.fortuna.ical4j.model.component.CalendarComponent
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.property.ProdId
import net.fortuna.ical4j.model.property.XProperty
import net.fortuna.ical4j.model.property.immutable.ImmutableVersion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.io.StringWriter
import java.security.MessageDigest

/**
 * A stand-in for the bridge, which a JVM test cannot load: the passphrase's hash, the bytes turned over, and at the end a hash of them all, which is
 * checked where the stream ends, as OpenPGP's integrity packet is. The real one: native/gopenpgp-bridge/password_stream_test.go.
 */
internal object MadeUpPassword : BackupArchiveCrypto.Password {
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

    override fun encrypting(out: OutputStream, passphrase: String): OutputStream {
        out.write(hash(passphrase))
        val sum = MessageDigest.getInstance("SHA-256")
        return object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) {
                sum.update(b, off, len)
                out.write(ByteArray(len) { (b[off + it].toInt() xor 0x5A).toByte() })
            }
            override fun close() = out.write(sum.digest())
        }
    }

    override fun decrypting(input: InputStream, passphrase: String): InputStream {
        if (!input.readNBytes(32).contentEquals(hash(passphrase))) throw Exception("wrong")
        val sum = MessageDigest.getInstance("SHA-256")
        var held = input.readNBytes(32)
        return object : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val more = input.readNBytes(len)
                val all = held + more
                val n = all.size - 32
                if (n <= 0) {
                    if (!all.contentEquals(sum.digest())) throw Exception("altered")
                    return -1
                }
                for (i in 0 until n) b[off + i] = (all[i].toInt() xor 0x5A).toByte()
                sum.update(b, off, n)
                held = all.copyOfRange(n, all.size)
                return n
            }
        }
    }
}

/** What a backup writes since it no longer waits in memory (2.3.2, B-047): the same files as before, and none that is not whole. Made-up data only. */
class BackupStreamTest {

    @get:Rule val folder = TemporaryFolder()
    private val spool by lazy { BackupSpool(folder.newFolder("spool")) }
    private val passphrase = "made-up".toCharArray()

    private fun BackupPart.bytes() = ByteArrayOutputStream().also { copyTo(it) }.toByteArray()
    private fun part(text: String) = spool.part().also { p -> p.write().use { it.write(text.toByteArray()) } }

    // ---- The app's own files ----

    @Test
    fun `a part gives back what was written, and its file on disk tells nothing`() {
        val part = part("BEGIN:VEVENT Made-up event " + "x".repeat(200_000))
        part.head = "HEAD "
        part.tail = " TAIL"
        val text = String(part.bytes())
        assertTrue(text.startsWith("HEAD BEGIN:VEVENT") && text.endsWith("x TAIL") && text.length == 200_037)
        assertArrayEquals(part.bytes(), part.bytes())
        // No name leads to it; Linux still shows it as open.
        assertEquals(0, folder.root.walk().count { it.isFile })
        val onDisk = File("/proc/self/fd").listFiles().orEmpty().single { runCatching { java.nio.file.Files.readSymbolicLink(it.toPath()).toString().startsWith(folder.root.path) }.getOrDefault(false) }.readBytes()
        assertEquals(200_027, onDisk.size)
        assertFalse(String(onDisk, Charsets.ISO_8859_1).contains("VEVENT"))
        assertTrue(onDisk.toSet().size > 200)
    }

    @Test
    fun `many parts are open at once, each read from its start as often as needed, and gone with the spool`() {
        val parts = (0 until 400).map { n -> part("part $n " + "x".repeat(n * 300)) }
        for (n in parts.indices.reversed()) assertEquals("part $n " + "x".repeat(n * 300), String(parts[n].bytes()))
        val (one, other) = parts[399].open() to parts[399].open()
        repeat(100_000) { assertEquals(one.read(), other.read()) }
        spool.close()
        for (p in parts) assertThrows(BackupSpool.Failed::class.java) { p.open() }
    }

    @Test
    fun `a part whose writing has not ended is none yet`() {
        val part = spool.part()
        val out = part.write()
        out.write(ByteArray(200_000))
        assertThrows(BackupSpool.Failed::class.java) { part.open() }
        out.close()
        assertEquals(200_000, part.bytes().size)
        assertThrows("once only", IllegalStateException::class.java) { part.write() }
        assertEquals(200_000, part.bytes().size)
    }

    /** Android empties the caches of all apps, again each minute, while the phone is short of space: every name in them goes, whoever has the file open. */
    private fun emptyCache() = folder.root.walkBottomUp().filter { it != folder.root }.forEach { it.delete() }

    @Test
    fun `a cache that Android empties during a run takes nothing from it`() = runBlocking {
        val patience = BackupPatience(now = { 0 }, pause = { })
        val whole = CalendarBackupBuilder(BackupHeapProbe.api(0, 0, 250), CalendarDecryptor(BackupHeapProbe.keys()), { true }, patience = patience).buildAll("user@example.test", spool).calendars.single().ics.bytes()
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val api = BackupHeapProbe.api(120, 300, 250) { path -> if (path.contains("/events/ev") && asked.incrementAndGet() == 180 || path.endsWith("/export")) emptyCache() }
        val calendar = CalendarBackupBuilder(api, CalendarDecryptor(BackupHeapProbe.keys()), { true }, patience = patience).buildAll("user@example.test", spool).calendars.single()
        val contacts = spool.part()
        assertEquals(120, ContactsBackupBuilder(api, ContactDecryptor(BackupHeapProbe.keys()), patience).buildVcf("user@example.test", contacts).count)
        assertArrayEquals(whole, calendar.ics.bytes())
        val archive = spool.part()
        emptyCache()
        BackupArchiveCrypto.encrypt(linkedMapOf("a/Private.ics" to calendar.ics, "a/contacts.vcf" to contacts), passphrase, archive, MadeUpPassword)
        emptyCache()
        val zip = spool.part()
        BackupArchiveCrypto.decrypt(archive.open(), passphrase, zip, MadeUpPassword)
        emptyCache()
        val back = unzipped(zip)
        assertEquals(String(whole), back["a/Private.ics"])
        assertEquals(120, Regex("BEGIN:VCARD").findAll(back["a/contacts.vcf"]!!).count())
    }

    @Test
    fun `a part whose file keeps its name fails the run, one Android was quicker to delete does not`() {
        class Named(private val goes: Boolean) : File(folder.root, "named-$goes") {
            override fun delete(): Boolean { if (goes) super.delete(); return false }
        }
        assertThrows(BackupSpool.Failed::class.java) { BackupPart(Named(goes = false)).write() }
        val part = BackupPart(Named(goes = true))
        part.write().use { it.write(ByteArray(100)) }
        assertEquals(100, part.bytes().size)
    }

    @Test
    fun `a backup folder that is not there is named, a zip with nothing in it is not the folder's fault`() {
        val screen = File("src/main/java/me/proton/sync/settings/BackupSettingsActivity.kt").readText().replace(Regex("\\s+"), " ")
        val order = listOf("var empty = false", "SafBackupStorage.writeRun(", "empty = true", "BackupArchiveCrypto.unzip(zip) { path, content -> empty = false;", "written -> Result.success(runName) empty -> ", "else -> Result.failure(NotSaved())")
        assertEquals(order, order.sortedBy { screen.indexOf(it).also { at -> assertTrue(it, at >= 0) } })
        // And each file of a run that is not encrypted leaves the cache once it is in the folder.
        val exporter = File("src/main/java/me/proton/sync/backup/BackupDataExporter.kt").readText()
        assertTrue(exporter.substringAfter("put(path, part::copyTo)").trimStart().startsWith("part.delete()"))
    }

    @Test
    fun `a part whose last bytes find no room is no part`() {
        val full = File("/dev/full")
        org.junit.Assume.assumeTrue(full.exists())
        val link = File(folder.root, "full")
        java.nio.file.Files.createSymbolicLink(link.toPath(), full.toPath())
        // Few enough to reach the disk only as the part is closed.
        val part = BackupPart(link)
        assertThrows(BackupSpool.Failed::class.java) { part.write().use { it.write(ByteArray(100)) } }
        assertThrows(BackupSpool.Failed::class.java) { part.open() }
    }

    @Test
    fun `a phone without room is said as that`() {
        val part = BackupSpool(folder.newFile("no-folder")).part()
        assertThrows(BackupSpool.Failed::class.java) { part.write() }
        assertThrows(BackupSpool.Failed::class.java) { part.open() }
        // The run ends with the sentence of a backup that could not be saved, and no account's backup counts as merely incomplete.
        val exporter = File("src/main/java/me/proton/sync/backup/BackupDataExporter.kt").readText().replace(Regex("\\s+"), " ")
        // The schedule tries again before it says so, as after a failure of the network.
        assertTrue(exporter.contains("if (attempt >= QUIET_TRIES) Result.Failure(BackupFailure.PHONE_FULL) else Result.TryAgain }"))
        assertEquals(2, Regex("catch \\(e: BackupSpool\\.Failed\\) \\{ throw e }").findAll(exporter).count())
    }

    // ---- The archive ----

    private val files = linkedMapOf("a@example.test/Private.ics" to "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", "a@example.test/contacts.vcf" to "BEGIN:VCARD" + "y".repeat(300_000), "b@example.test/Empty.ics" to "")

    private fun archive(): ByteArray {
        val archive = spool.part()
        val parts = files.mapValues { part(it.value) }
        BackupArchiveCrypto.encrypt(parts, passphrase, archive, MadeUpPassword)
        parts.values.forEach { p -> assertThrows(BackupSpool.Failed::class.java) { p.open() } } // no second copy on the phone
        return archive.bytes()
    }

    private fun unzipped(zip: BackupPart) = LinkedHashMap<String, String>().also { all -> BackupArchiveCrypto.unzip(zip) { name, content -> all[name] = String(content.readBytes()) } }

    @Test
    fun `an archive gives back its files, and is a zip inside`() {
        val zip = spool.part()
        BackupArchiveCrypto.decrypt(archive().inputStream(), passphrase, zip, MadeUpPassword)
        assertEquals(files.toList(), unzipped(zip).toList())
        assertEquals("PK", String(zip.bytes(), 0, 2))
    }

    @Test
    fun `an archive that is altered, cut short or has another passphrase is refused before anything of it is used`() {
        val whole = archive()
        val altered = whole.clone().also { it[whole.size / 2] = (it[whole.size / 2] + 1).toByte() }
        for ((what, bytes, word) in listOf(Triple("altered", altered, "made-up"), Triple("cut", whole.copyOf(whole.size - 1), "made-up"), Triple("empty", ByteArray(0), "made-up"), Triple("other", whole, "wrong"))) {
            assertThrows(what, BackupArchiveCrypto.WrongPassphraseException::class.java) {
                BackupArchiveCrypto.decrypt(bytes.inputStream(), word.toCharArray(), spool.part(), MadeUpPassword)
            }
        }
        // And the screen takes the files out only after decrypt has returned.
        val screen = File("src/main/java/me/proton/sync/settings/BackupSettingsActivity.kt").readText()
        for (said in listOf("is BackupSpool.Failed -> BackupFailure.PHONE_FULL.text", "is NotSaved -> BackupFailure.WRITE_FAILED.text")) assertTrue(said, screen.contains(said))
        assertTrue(screen.indexOf("BackupArchiveCrypto.decrypt(input, pass, zip)") in 1 until screen.indexOf("BackupArchiveCrypto.unzip(zip)"))
    }

    @Test
    fun `a file that cannot be read to its end is no wrong passphrase`() {
        val whole = archive()
        val broken = object : InputStream() {
            val from = ByteArrayInputStream(whole, 0, whole.size / 2)
            override fun read(): Int = from.read().also { if (it < 0) throw IOException("the document is gone") }
        }
        val e = assertThrows(IOException::class.java) { BackupArchiveCrypto.decrypt(broken, passphrase, spool.part(), MadeUpPassword) }
        assertEquals("the document is gone", e.message)
    }

    // ---- The user's folder ----

    private val open: (DocumentFile) -> OutputStream? = { (it as FileDocument).file.outputStream() }

    @Test
    fun `a file that fails halfway never stays, whatever ended it`() {
        val root = FileDocument(null, folder.newFolder("backups"))
        val half: (OutputStream) -> Unit = { it.write(ByteArray(100_000)) }
        // A part that cannot be read is not the folder's fault, and is not said to be.
        assertThrows(BackupSpool.Failed::class.java) { SafBackupStorage.writeFile(root, "run.gpg", SafBackupStorage.GPG_MIME, open) { half(it); throw BackupSpool.Failed(IOException("gone")) } }
        assertEquals(0, root.file.list()!!.size)
        for (end in listOf(IOException("full"), SecurityException("revoked"), IllegalStateException())) {
            assertFalse(SafBackupStorage.writeFile(root, "run.gpg", SafBackupStorage.GPG_MIME, open) { half(it); throw end })
            assertEquals(0, root.file.list()!!.size)
        }
        assertThrows(OutOfMemoryError::class.java) { SafBackupStorage.writeFile(root, "run.gpg", SafBackupStorage.GPG_MIME, open) { half(it); throw OutOfMemoryError() } }
        assertEquals(0, root.file.list()!!.size)
        // One whose last bytes do not go out as it is closed is not whole either.
        assertFalse(SafBackupStorage.writeFile(root, "run.gpg", SafBackupStorage.GPG_MIME, { doc -> object : FilterOutputStream(open(doc)!!) { override fun close() { super.close(); throw IOException("full") } } }, half))
        assertFalse(SafBackupStorage.writeFile(root, "run.gpg", SafBackupStorage.GPG_MIME, { null }, half))
        assertEquals(0, root.file.list()!!.size)
        assertTrue(SafBackupStorage.writeFile(root, "run.gpg", SafBackupStorage.GPG_MIME, open, half))
        assertEquals(100_000L, root.file.listFiles()!!.single().length())
    }

    @Test
    fun `a run is written whole or not at all`() {
        val root = FileDocument(null, folder.newFolder("runs"))
        fun run(files: (put: (String, (OutputStream) -> Unit) -> Unit) -> Unit) = SafBackupStorage.writeInto(root.createDirectory("run"), open, files)
        assertTrue(run { put -> put("a/one.ics") { it.write(1) }; put("a/two.ics") { it.write(1) }; put("b/one.ics") { it.write(1) } })
        assertEquals(3, root.file.walk().count { it.isFile })
        root.file.resolve("run").deleteRecursively()
        assertFalse(run { put -> put("a/one.ics") { it.write(1) }; put("a/two.ics") { throw IOException("full") }; put("b/one.ics") { it.write(1) } })
        assertThrows(IOException::class.java) { run { put -> put("a/one.ics") { it.write(1) }; throw IOException("a damaged zip") } }
        // What gpg encrypted that is no backup: there is nothing to save, and it is not said to be done.
        val zip = part("no zip at all")
        assertFalse(run { put -> BackupArchiveCrypto.unzip(zip) { path, content -> put(path) { content.copyTo(it) } } })
        assertEquals(0, root.file.list()!!.size)
    }

    // ---- The same files as before ----

    /** IcsSerializer.serialize of 2.2.13 to 2.3.1 from where the events were cleaned up. */
    private fun asBefore(name: String, vevents: List<VEvent>, zones: Map<String, net.fortuna.ical4j.model.component.VTimeZone>): String {
        val properties = listOfNotNull(ProdId(CalendarBackupBuilder.PRODID), ImmutableVersion.VERSION_2_0, if (name.isNotBlank()) XProperty("X-WR-CALNAME", name) else null)
        val components: List<CalendarComponent> = IcsSerializer.referencedZoneIds(vevents).mapNotNull { zones[it] } + vevents
        val out = StringWriter()
        CalendarOutputter(false).output(Calendar(PropertyList(properties), ComponentList(components)), out)
        return out.toString().replace("\r\n ", "").split("\r\n").joinToString("\r\n") { ICalUtils.foldLine(it) }
    }

    @Test
    fun `a calendar's file is byte for byte the one 2_3_1 wrote`() {
        fun zone(id: String) = "BEGIN:VTIMEZONE\r\nTZID:$id\r\nBEGIN:STANDARD\r\nDTSTART:19701025T030000\r\nTZOFFSETFROM:+0200\r\nTZOFFSETTO:+0100\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\n"
        fun event(n: Int, zone: String, lines: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:x\r\n" + zone(zone) + (if (n == 2) zone("Never/Used") else "") +
            "BEGIN:VEVENT\r\nUID:e$n@example.test\r\nUID:e$n@example.test\r\nDTSTAMP:20260101T000000Z\r\nDTSTART;TZID=$zone:20260102T100000\r\nDTEND;TZID=$zone:20260102T110000\r\n${lines}END:VEVENT\r\nEND:VCALENDAR\r\n"
        val sources = listOf(
            event(1, "Europe/Berlin", "SUMMARY:Jubil\u00E4um \uD83C\uDF84 " + "\uD83C\uDF84".repeat(60) + "\r\nDESCRIPTION:one\\ntwo\\, three\\; " + "long ".repeat(60) + "\r\n"),
            event(2, "Europe/Amsterdam", "RRULE:FREQ=WEEKLY;COUNT=5\r\nEXDATE;TZID=Europe/Amsterdam:20260109T100000\r\nATTENDEE;CN=\"Guest, One\";PARTSTAT=ACCEPTED:mailto:guest@example.test\r\nORGANIZER;CN=Host:mailto:host@example.test\r\nX-MADE-UP;X-P=1:value\r\n"),
            event(3, "Europe/Berlin", "SUMMARY:Third\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nDESCRIPTION:x\r\nEND:VALARM\r\n"),
        )
        for (name in listOf("Kalender \uD83C\uDF84, privat", "")) for (some in listOf(sources, sources.take(1), emptyList())) {
            val zones = LinkedHashMap<String, net.fortuna.ical4j.model.component.VTimeZone>()
            val events = some.flatMap { ics -> 
                IcsSerializer.zonesOf(CalendarBuilder().build(StringReader(ics))).forEach(zones::putIfAbsent)
                IcsSerializer.parseFaithfully(ics.replace(Regex("BEGIN:VTIMEZONE.*END:VTIMEZONE\r\n", RegexOption.DOT_MATCHES_ALL), "")).getComponents<VEvent>("VEVENT")
            }
            val now = IcsSerializer.serialize(CalendarBackupBuilder.PRODID, name, events, zones)
            assertEquals(asBefore(name, events, zones), now) // the events are cleaned up in place by the line above
            assertFalse(now.contains("Never/Used"))
            assertEquals(some.size, Regex("BEGIN:VEVENT").findAll(now).count())
            assertEquals(some.size.coerceAtMost(2), Regex("BEGIN:VTIMEZONE").findAll(now).count())
        }
    }

    @Test
    fun `the builders write the files the same way`() = runBlocking {
        val patience = BackupPatience(now = { 0 }, pause = { })
        val calendar = CalendarBackupBuilder(BackupHeapProbe.api(0, 0, 250), CalendarDecryptor(BackupHeapProbe.keys()), { true }, patience = patience).buildAll("user@example.test", spool).calendars.single()
        val text = String(calendar.ics.bytes())
        val events = IcsSerializer.parseFaithfully(text)
        assertEquals(250, calendar.eventCount)
        assertEquals((1..250).map { "ev%06d@example.test".format(it) }, events.getComponents<VEvent>("VEVENT").map { it.uid.get().value })
        assertEquals(asBefore("Private", events.getComponents("VEVENT"), IcsSerializer.zonesOf(events)), text)

        val file = spool.part()
        assertEquals(ContactsBackupBuilder.VcfResult(120, 120, false), ContactsBackupBuilder(BackupHeapProbe.api(120, 300, 0), ContactDecryptor(BackupHeapProbe.keys()), patience).buildVcf("user@example.test", file))
        val vcf = String(file.bytes())
        val cards = ezvcard.Ezvcard.parse(vcf).all()
        assertEquals((1..120).map { "Person co%06d".format(it) }, cards.map { it.formattedName.value })
        assertTrue(cards.all { it.photos.single().data.size == 300 })
        assertEquals("one text for all of them, as before", VCardText.of(cards), vcf)
    }
}
