package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Photo as PhotoData
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import ezvcard.parameter.ImageType
import ezvcard.property.Photo
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.ShownFields.Kind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * The photo of a vCard 3 file (iCloud, macOS), which Proton web keeps as its Base64 text alone and shows by putting
 * "data:image/png;base64," before it (2.2.10, ContactsMapper.isPlainImage): ez-vcard takes the text for a link, so the phone
 * never showed such a photo, and through 2.2.9 the contact's next phone edit deleted it on Proton. The line is what web's own
 * import code stores of `PHOTO;ENCODING=b;TYPE=JPEG:...`. The contacts a version up to 2.2.9 downloaded get theirs from the
 * one-time look, which reads every card anyway. Made-up images only.
 */
class PlainPhotoTest {

    private fun image(n: Int) = byteArrayOf(-1, -40, -1, n.toByte(), -39)

    private fun text(n: Int): String = Base64.getEncoder().encodeToString(image(n))

    /** Photo [n] as web keeps one of a vCard 3 file, and as web and this app write one. */
    private fun plain(n: Int) = "PHOTO;ENCODING=b;TYPE=JPEG;VALUE=binary;PREF=1:${text(n)}"
    private fun uri(n: Int) = "PHOTO;PREF=2:data:image/jpeg;base64,${text(n)}"

    private val link = "PHOTO;PREF=1:https://example.test/photo.jpg"

    /** Proton's photos by their values: a plain image by its number, "uri" one as web writes them, a star the phone's own copy of it. */
    private fun ProtonCopy.photos(): List<String> = card.photos.map { photo ->
        val image = ContactsMapper.imageOf(photo) ?: return@map "link"
        "${if (photo.data == null) "" else "uri "}${image[3]}" + "*".repeat(image.size - 5)
    }

    @Test
    fun `it shows on the phone, and an edit leaves Proton's own text of it`() {
        val proton = ProtonCopy.of(plain(1), uri(2))
        val phone = FakePhone().apply { download(proton) }
        assertArrayEquals(image(1), phone.photo)
        var copy = proton
        repeat(3) {
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals(listOf("1", "uri 2"), copy.photos())
            assertTrue(copy.lines("PHOTO").first().endsWith(":" + text(1)))
        }
        // Another one set on the phone takes its place; deleted there, web's next one moves up.
        phone.photo = image(9)
        phone.addNote()
        assertEquals(listOf("uri 9*", "uri 2"), phone.upload(copy).photos())
        val other = FakePhone().apply { download(proton); photo = null; addNote() }
        assertEquals(listOf("uri 2"), other.upload(proton).photos())
        // A download writes the row of whatever imageOf reads.
        assertArrayEquals(image(1), ContactsMapper.photoRow(proton.card.photos.first())!!.columns[PhotoData.PHOTO] as ByteArray)
    }

    @Test
    fun `the phone's photo that Proton took without an answer goes up once, not beside itself (R13-CON-5)`() {
        val proton = ProtonCopy.of("NOTE:Hello")
        fun withPhoto() = FakePhone().apply { download(proton); photo = image(9); addNote() }
        // The upload reached Proton and its answer did not: the record still says the phone showed no photo.
        val lost = withPhoto()
        val (taken, _) = lost.send(proton)
        assertEquals(listOf("uri 9*"), taken.photos())
        // Way 1: changed in web meanwhile, and the user keeps the phone's version.
        val changed = ProtonCopy.of(*(taken.lines() + "TEL:+12025550111").toTypedArray())
        var copy = lost.upload(changed)
        assertEquals(listOf("uri 9*"), copy.photos())
        // Deleted on the phone then, it is gone from Proton (it stayed there, the second of the two).
        lost.photo = null
        lost.addNote()
        assertEquals(emptyList<String>(), lost.upload(copy).photos())
        // Way 2: the app ended between the record's write and the step after it, and the same edit goes up again.
        val ended = withPhoto()
        copy = ended.send(proton).first
        assertEquals(listOf("uri 9*"), ended.upload(copy).photos())
        // A photo of Proton's the phone never showed still goes up beside the phone's own, and two of Proton's alike stay two.
        val other = withPhoto()
        assertEquals(listOf("uri 9*", "uri 2"), other.upload(ProtonCopy.of("NOTE:Hello", uri(2))).photos())
        val twice = FakePhone().apply { download(proton); addNote() }
        assertEquals(listOf("uri 2", "uri 2"), twice.upload(ProtonCopy.of("NOTE:Hello", uri(2), uri(2))).photos())
    }

    @Test
    fun `only the text of an image is taken for one, whatever kind`() {
        fun url(text: String) = Photo(text, ImageType.JPEG)
        val starts = mapOf(
            "PNG" to byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10), "GIF" to "GIF89a....".toByteArray(), "WebP" to "RIFF\n\r..WEBPVP8 ".toByteArray(),
            "HEIF" to byteArrayOf(0, 0, 0, 24) + "ftypheic....".toByteArray(), "BMP" to "BM......".toByteArray(), "JPEG" to image(1),
        )
        for ((kind, bytes) in starts) {
            val photo = url(Base64.getEncoder().encodeToString(bytes))
            assertTrue(kind, ContactsMapper.isPlainImage(photo))
            assertArrayEquals(kind, bytes, ContactsMapper.imageOf(photo))
        }
        // Without its padding, or with the space a file folded with two of them leaves.
        for (written in listOf(text(1).trimEnd('='), text(1).chunked(4).joinToString(" "), text(1).chunked(4).joinToString("\n")))
            assertArrayEquals(written, image(1), ContactsMapper.imageOf(url(written)))
        for (other in listOf(
            "https://example.test/photo.jpg", "http://example.test/9j/", "example.test/photo", "photo", "", "content://com.android.contacts/9j/4AAQ",
            "file:///9j/4AAQ", Base64.getEncoder().encodeToString("no image at all".toByteArray()), "data:image/jpeg;base64," + text(1),
        )) assertFalse(other, ContactsMapper.isPlainImage(url(other)))
        assertNull(ContactsMapper.imageOf(url("https://example.test/photo.jpg")))
        // One that holds its image already is read as it always was.
        assertFalse(ContactsMapper.isPlainImage(Photo(image(1), ImageType.JPEG)))
    }

    @Test
    fun `an edit of a contact an older version downloaded deletes no such photo on Proton`() {
        val proton = ProtonCopy.of(plain(1), uri(2))
        val phone = FakePhone().apply { downloadBy229(proton) }
        assertNull(phone.photo)
        var copy = proton
        repeat(3) {
            phone.addNote()
            copy = phone.upload(copy)
            // Taken for a photo deleted on the phone, now that it can be read, it went with this edit.
            assertEquals(listOf("1", "uri 2"), copy.photos())
        }
        // One the user set on the phone meanwhile goes before it.
        val set = FakePhone().apply { downloadBy229(proton); photo = image(9); addNote() }
        copy = set.upload(proton)
        assertEquals(listOf("uri 9*", "1", "uri 2"), copy.photos())
        assertNull("and the look leaves that contact its own", set.look(copy))
        // One recorded ahead of Proton: the phone lacks nothing a download would have brought it then.
        assertTrue(FakePhone().apply { downloadBy229(proton) }.holdsAll(proton))
        assertArrayEquals(image(9), set.photo)
    }

    @Test
    fun `the look puts it onto the phone, before the contact's next edit or after it`() {
        val proton = ProtonCopy.of(plain(1), uri(2), "TITLE:One", "TITLE:Two")
        for (edited in listOf(false, true)) {
            val phone = FakePhone().apply { downloadBy229(proton) }
            var copy = proton
            if (edited) {
                // Its upload marks the rows as whole, and the look comes after it in the same sync.
                phone.addNote()
                copy = phone.upload(proton)
            }
            phone.look(copy)
            assertArrayEquals("edited $edited", image(1), phone.photo)
            assertFalse(phone.dirty)
            val row = phone.photoRow
            phone.look(copy)
            assertSame("once", row, phone.photoRow)
            // The phone's own copy of it, smaller and encoded anew, never goes up; the rest of the record stays too.
            repeat(2) {
                phone.addNote()
                copy = phone.upload(copy)
                assertEquals("edited $edited", listOf("1", "uri 2"), copy.photos())
                assertEquals(listOf("TITLE:One", "TITLE:Two"), copy.lines("TITLE"))
            }
            // Deleted there it goes, and the look does not bring it back.
            phone.photo = null
            phone.dirty = false
            phone.look(copy)
            assertNull(phone.photo)
            phone.addNote()
            assertEquals(listOf("uri 2"), phone.upload(copy).photos())
        }
    }

    @Test
    fun `the look puts it onto a phone that lacks nothing else of the contact`() {
        // What most contacts of an iCloud file are: with this alone the look asks the phone about them.
        val proton = ProtonCopy.of("N:Person;Sample;;;", "TEL;TYPE=cell:+12025550100", plain(1))
        assertFalse(LegacyPhoneCopies.mayBeShort(proton.card, proton.trimmed))
        val phone = FakePhone().apply { downloadBy229(proton) }
        assertNull("its rows are whole", phone.look(proton))
        assertArrayEquals(image(1), phone.photo)
        assertFalse(phone.dirty)
        phone.addNote()
        assertEquals(listOf("1"), phone.upload(proton).photos())
        // Without such a photo it asks about none of these.
        val other = ProtonCopy.of("N:Person;Sample;;;", "TEL;TYPE=cell:+12025550100", uri(1))
        assertFalse(LegacyPhoneCopies.asksPhone(other.card, other.trimmed, null))
        assertTrue(LegacyPhoneCopies.asksPhone(other.card, other.card, null))
    }

    @Test
    fun `a contact whose edit waited as the look came by gets it with that edit's upload`() {
        val proton = ProtonCopy.of(plain(1), uri(2))
        fun waiting() = FakePhone().apply { downloadBy229(proton); addNote(); look(proton) }
        val phone = waiting()
        assertNull("left to the edit", phone.photo)
        var copy = phone.upload(proton)
        assertArrayEquals(image(1), phone.photo)
        assertFalse(phone.dirty)
        // On record with its row, so that no edit sends the phone's own copy of it.
        repeat(2) {
            assertEquals(listOf("1", "uri 2"), copy.photos())
            phone.addNote()
            copy = phone.upload(copy)
        }
        // Deleted on the phone it goes, and the upload that says so does not bring it back.
        phone.photo = null
        phone.addNote()
        assertEquals(listOf("uri 2"), phone.upload(copy).photos())
        assertNull(phone.photo)
        // Edited again while the upload ran: with the next one. And another photo set on the phone stays.
        val again = waiting()
        copy = again.upload(proton) { addNote() }
        assertNull(again.photo)
        again.upload(copy)
        assertArrayEquals(image(1), again.photo)
        val set = waiting().apply { photo = image(9) }
        assertEquals(listOf("uri 9*", "1", "uri 2"), set.upload(proton).photos())
        assertArrayEquals(image(9), set.photo)
        assertTrue(code("contacts/PhoneCopy.kt").substringAfter("fun settle(").substringBefore(" fun settleCreate(").contains(
            "clearOwnMark(rawContactId, settled.completion) if (settled.unchanged && done) phone.server?.takeIf { LegacyPhoneCopies.plainPhoto(it) != null }" +
                "?.let { showPhoto(rawContactId, it, write = true) } return settled.unchanged"
        ))
    }

    @Test
    fun `the look leaves every other contact as it is`() {
        fun after(proton: ProtonCopy, meanwhile: FakePhone.() -> Unit = {}) = FakePhone().apply { downloadBy229(proton); meanwhile(); look(proton) }
        val proton = ProtonCopy.of(plain(1))
        assertNull("an edit waits, which its upload settles", after(proton) { addNote() }.photo)
        // A contacts app can leave the row of a photo it deleted, empty.
        val emptied = after(proton) { photoRow = DataRow(1L, PhotoData.CONTENT_ITEM_TYPE, emptyMap(), 3) }
        assertNull(emptied.photo)
        // Web shows the first one, a link here, which the phone cannot show.
        assertNull(after(ProtonCopy.of(link, plain(1))).photo)
        // A photo the phone showed since 2.2.9, and one deleted there, are the phone's.
        val shown = after(ProtonCopy.of(uri(1)))
        assertArrayEquals(image(1), shown.photo)
        assertNull(after(ProtonCopy.of(uri(1))) { photo = null }.photo)
        // The debug verb's show writes nothing.
        val phone = FakePhone().apply { downloadBy229(proton) }
        assertTrue(phone.showPhoto(1L, proton.photos!!, write = false))
        assertNull(phone.photo)
        assertNull(phone.record)
    }

    @Test
    fun `the record takes the photo beside what it says already, and the portrait stays the phone's`() {
        val portrait = uri(3).replace("PREF=2", "PREF=3;${ContactsMapper.PORTRAIT_PARAM_NAME}=${ContactsMapper.PORTRAIT_PARAM_VALUE}")
        val card = ProtonCopy.of(plain(1), uri(2), portrait).card
        val (one, two, three) = card.photos.map { ShownFields.digestOf(it) }
        val row = DataRow(12, PhotoData.CONTENT_ITEM_TYPE, emptyMap(), 4)
        val photo = LegacyPhoneCopies.unshownPhoto(card, emptyList(), ShownFields.NONE)!!
        assertEquals("1 a1,$two A12,4,$one", ShownFields.NONE.withPhoto(card, photo, row).text())
        // An upload before the look recorded what the phone had not shown, a portrait among it or not.
        assertEquals("1 t2 a1,$two p1 A12,4,$one bff", ShownFields.read("1 t2 a0,$one,$two p1 bff")!!.withPhoto(card, photo, row).text())
        assertEquals("1 a1,$two,$three p0 A12,4,$one", ShownFields.read("1 a0,$one,$two,$three p0")!!.withPhoto(card, photo, row).text())
        // Rows made whole after that keep it.
        val rows = ShownFields.read("1 t2 r0 o1,aa n0")!!
        assertEquals("1 t2 r0 o1,aa n0 a1,$two A12,4,$one", ShownFields.NONE.withPhoto(card, photo, row).orElse(rows).text())
        assertEquals("1 t1 r0 o1,aa n0 bff", ShownFields.read("1 t1 bff")!!.orElse(rows).text())
        // Shown, and deleted since; or never shown.
        assertFalse(ShownFields.read("1 a1 p0")!!.neverShowed(photo))
        assertTrue(ShownFields.read("1 a0,$one p0")!!.neverShowed(photo))
        assertTrue(ShownFields.read("1 t1")!!.neverShowed(photo))
        assertFalse("of a photo web got since the record says nothing: the next download brings it", ShownFields.read("1 a0,$two p0")!!.neverShowed(photo))
        // An app that ended between the photo and its record leaves one by which an edit takes nothing off Proton.
        assertEquals(3, ShownFields.photosNeverShown(null, card.photos, ContactsMapper.primaryPhoto(card), null) { true }.size)
    }

    @Test
    fun `rows a first build of 2_2_10 wrote are made whole with what their record says kept`() {
        val proton = ProtonCopy.of(uri(1), uri(2), "ITEM1.ADR;TYPE=HOME:,,Street 1,Town,,1,Land", "TITLE:One", "TITLE:Two")
        val phone = FakePhone().apply {
            download(proton)
            // As that build read such an address, under its own mark.
            edit(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to null, StructuredPostal.CITY to null, StructuredPostal.POSTCODE to null, StructuredPostal.COUNTRY to null)
            mark = "3"
            dirty = false
        }
        val record = phone.record!!.text()
        assertTrue(phone.look(proton)!!.short)
        assertEquals(listOf("Street 1"), phone.column(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET))
        assertEquals(record, phone.record!!.text())
        phone.addNote()
        assertEquals("not the phone's own copy of the first", listOf("uri 1", "uri 2"), phone.upload(proton).photos())
        assertTrue(code("contacts/PhoneCopy.kt").contains("val shown = ShownFields.read(marks(rawContactId)?.shown)?.orElse(completion.shown) ?: completion.shown write("))
    }

    private fun code(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
        .lines().filterNot { it.trim().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }.joinToString(" ").replace(Regex("\\s+"), " ")

    @Test
    fun `the look writes the photo in one call a download's batch can carry, its record after it, and downloads nothing`() {
        val mapper = code("contacts/ContactsMapper.kt")
        // The same row as a download's batch: at most 128 KB, or 512 pixels.
        assertTrue(mapper.contains("imageOf(photo)?.let { photoForBatch(it) }?.let { PhoneFields.NewRow(Photo.CONTENT_ITEM_TYPE, mapOf(Photo.PHOTO to it)) }"))
        assertTrue(mapper.contains("photoRow(primaryPhoto(vCard))?.let { insert(it.mimeType, it.columns) }"))
        assertTrue(128_000 + 10_000 < ContactWriteBudget.CALL_BYTES)
        val store = code("contacts/PhoneCopy.kt")
        val show = store.substringAfter("override fun showPhoto(").substringBefore(" private fun clearOwnMark(")
        val steps = listOf(
            "marks(rawContactId)?.takeIf { it.clean } ?: return false", "LegacyPhoneCopies.unshownPhoto(card, before, record) ?: return false",
            "ContactsMapper.photoRow(photo) ?: return false", "if (!write) return true",
            "val clean = ContentValues().apply { put(RawContacts.DIRTY, 0) } write(rawContactId, listOf(ContactsMapper.stillClean(rawContactId, account)), completion, clean)",
            "showing(rawContactId, record.withPhoto(card, photo, added).text())",
            "settleDownload(rawContactId, PhoneCopy.digestWithoutPhotos(before), photoStored = true)",
        ).map { show.indexOf(it) }
        assertTrue("$steps in $show", steps.none { it < 0 } && steps == steps.sorted())
        val pass = code("contacts/ContactCardResignPass.kt").substringAfter("private suspend fun completeCopy(").substringBefore(" private suspend fun ")
        assertTrue(pass, pass.contains("val photos = read.photos?.let(VCardText::read)?.takeIf { LegacyPhoneCopies.plainPhoto(it) != null }"))
        assertFalse(pass, pass.contains("apiClient") || pass.contains("lastModified"))
        // Its photos come with the texts it decrypted for its verdict.
        assertEquals(1, ProtonCopy.of(plain(1), "NOTE:Kept").photos!!.photos.size)
        assertTrue(ProtonCopy.of(plain(1), "NOTE:Kept").photos!!.notes.isEmpty())
        // Not for the others, whose images would be read for nothing.
        for (line in listOf("NOTE:Kept", uri(1), link)) assertNull(line, ProtonCopy.of(line).photos)
        assertEquals(2, ProtonCopy.of(uri(1), plain(2)).photos!!.photos.size)
    }
}
