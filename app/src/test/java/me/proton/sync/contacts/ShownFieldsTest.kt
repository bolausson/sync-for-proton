package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import ezvcard.VCard
import ezvcard.parameter.ImageType
import ezvcard.property.Photo
import android.provider.ContactsContract.CommonDataKinds.Photo as PhotoData
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.ShownFields.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * The record of which of Proton's listed fields and photos the phone showed (2.2.10, the eighth review of 2.2.10,
 * ShownFields, RawContacts.SYNC3), as text and in its decisions, and the two it makes besides ListedFieldsTest's: Proton's
 * photos the phone never had stay through a phone edit (R8C-REV-5), and the display name the Nickname name mode put into the
 * nickname row goes to Proton as no nickname (R8C-REV-11). Made-up values only.
 */
class ShownFieldsTest {

    private val proton = ProtonCopy.of("TITLE:Engineer", "TITLE:Manager", "TITLE:Manager", "ORG:Acme Samples", "NICKNAME:Al,Bert", "NICKNAME:Cee")

    private fun missing(vararg fields: Pair<Int, String>) = fields.map { (place, text) -> ShownFields.Field(place, ShownFields.digestOf(listOf(text))) }

    @Test
    fun `the record reads back as it was written, and one it cannot read is none`() {
        val record = ShownFields.ofDownload(proton.card, borrowedNickname = null, avatar = false, portrait = false)
        val text = record.text()
        assertTrue(text, text.startsWith("1 t1,"))
        // Of each kind the count and a digest of each field not shown; nothing of the contact itself.
        assertTrue(text, Regex("1 t1,[0-9a-f]{10},[0-9a-f]{10} r0 o1 n1,[0-9a-f]{10} a0 p0 b").matches(text))
        assertEquals(text, ShownFields.read(text)!!.text())
        assertEquals("ShownFields($text)", record.toString())
        val sent = ShownFields.ofCreate(proton.card, sentRows = "00ff")
        assertEquals("00ff", ShownFields.read(sent.text())!!.sentRows)
        assertEquals("1 t3 r0 o1 n2 a0 p0 b s00ff", sent.text())
        for (none in listOf(null, "", "2 t1", "1 t", "1 q1", "1 t1  o1", "sfp-partial-download")) assertNull("$none", ShownFields.read(none))
        assertNotNull(ShownFields.read("1"))
    }

    @Test
    fun `what the phone never showed is told by its digest, and what the record does not know by its place`() {
        val record = ShownFields.ofDownload(proton.card, null, avatar = false, portrait = false)
        // The first title was shown, the two others not, however alike they are.
        assertEquals(setOf(1, 2), ShownFields.neverShown(record, Kind.TITLE, missing(0 to "Engineer", 1 to "Manager", 2 to "Manager")))
        // Proton's web deleted the first since: what is first now is known.
        assertEquals(setOf(0, 1), ShownFields.neverShown(record, Kind.TITLE, missing(0 to "Manager", 1 to "Manager")))
        // Changed there since: the first by its place, a later one never shown.
        assertEquals(setOf(1), ShownFields.neverShown(record, Kind.TITLE, missing(0 to "Lead Engineer", 1 to "Chair")))
        // Without a record, or of a kind it says nothing of, the first was shown.
        assertEquals(setOf(1), ShownFields.neverShown(null, Kind.TITLE, missing(0 to "Engineer", 1 to "Manager")))
        assertEquals(setOf(1), ShownFields.neverShown(ShownFields.read("1 o1"), Kind.TITLE, missing(0 to "Engineer", 1 to "Manager")))
        // None shown: every one stays.
        assertEquals(setOf(0, 1), ShownFields.neverShown(ShownFields.read("1 t0"), Kind.TITLE, missing(0 to "Engineer", 1 to "Manager")))
        // Two alike, both shown (typed on the phone): neither stays.
        assertEquals(emptySet<Int>(), ShownFields.neverShown(ShownFields.read("1 t2"), Kind.TITLE, missing(0 to "Manager", 1 to "Manager")))
        // One of a pair alike of which the phone showed one: the other is the one that stays.
        val alike = ShownFields.ofDownload(ProtonCopy.of("TITLE:Sampler", "TITLE:Sampler").card, null, false, false)
        assertEquals(setOf(1), ShownFields.neverShown(alike, Kind.TITLE, missing(0 to "Sampler", 1 to "Sampler")))
    }

    // ---- Photos (R8C-REV-5) -----------------------------------------------------------------------------------------

    private fun image(n: Int) = byteArrayOf(-1, -40, n.toByte(), -1, -39)

    private fun inline(n: Int, params: String = "") = "PHOTO$params:data:image/jpeg;base64,${Base64.getEncoder().encodeToString(image(n))}"

    private val link = "PHOTO:https://example.test/photo.jpg"

    /** The photos of a copy: an image by its number, with a star the phone's own encoding of it, a link as "link". */
    private fun ProtonCopy.photos(): List<String> = card.photos.map { photo -> photo.data?.let { "${it[2]}" + "*".repeat(it.size - 5) } ?: "link" }

    @Test
    fun `Proton's photos the phone never showed stay through its edits`() {
        val three = ProtonCopy.of(inline(1), inline(2), link)
        val phone = FakePhone().apply { download(three); addNote() }
        var copy = phone.upload(three)
        assertEquals(listOf("1", "2", "link"), copy.photos())
        // A new contact photo stands for the one it replaced, web's others behind it.
        phone.photo = image(9)
        phone.addNote()
        copy = phone.upload(copy)
        assertEquals(listOf("9*", "2", "link"), copy.photos())
        // Deleted on the phone: web shows the next one then, and no later edit deletes that too.
        phone.photo = null
        repeat(3) {
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals(listOf("2", "link"), copy.photos())
        }
        // As a download does then, too.
        phone.download(copy)
        assertEquals(2.toByte(), phone.photo!![2])
        // A contacts app that empties the photo's row rather than delete it: the row stands for no photo then.
        phone.photo = null
        phone.photoRow = DataRow(1L, PhotoData.CONTENT_ITEM_TYPE, emptyMap(), 77)
        repeat(3) {
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals(listOf("link"), copy.photos())
        }
        // And with a third image behind it.
        val more = ProtonCopy.of(inline(4), inline(5), inline(6))
        phone.download(more)
        phone.photo = null
        phone.photoRow = DataRow(1L, PhotoData.CONTENT_ITEM_TYPE, emptyMap(), 78)
        copy = more
        repeat(3) {
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals(listOf("5", "6"), copy.photos())
        }
    }

    @Test
    fun `a photo the phone left goes up as Proton has it, not as the phone's smaller copy of it`() {
        val two = ProtonCopy.of(inline(1, ";PREF=1;X-NOTE=a"), inline(2, ";PREF=2"))
        val phone = FakePhone().apply { download(two) }
        var copy = two
        repeat(3) {
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals(two.lines("PHOTO"), copy.lines("PHOTO"))
        }
        // One set there goes up once, and stays as it went.
        phone.photo = image(9)
        phone.addNote()
        copy = phone.upload(copy)
        assertEquals(listOf("9*", "2"), copy.photos())
        phone.addNote()
        copy = phone.upload(copy)
        assertEquals(listOf("9*", "2"), copy.photos())
        // Changed while an upload ran: that one goes up with the next.
        phone.addNote()
        copy = phone.upload(copy) { photo = image(8) }
        assertEquals(listOf("9*", "2"), copy.photos())
        assertTrue(phone.dirty)
        copy = phone.upload(copy)
        assertEquals(listOf("8*", "2"), copy.photos())
        // Changed in web and on the phone, the phone's kept ("Keep mine"): what the phone shows, though it did not change it.
        val web = ProtonCopy.of(inline(7), inline(2))
        phone.addNote()
        assertEquals(listOf("8*", "2"), phone.upload(web).photos())
        // Rows of an older version say nothing of it, but the pictures do (2.2.11, B-125): until then the phone's copy went up once.
        val old = FakePhone().apply { downloadBy229(two); addNote() }
        copy = old.upload(two)
        assertEquals(listOf("1", "2"), copy.photos())
        old.addNote()
        assertEquals(listOf("1", "2"), old.upload(copy).photos())
        // Another photo set on the phone over such rows goes up.
        val replaced = FakePhone().apply { downloadBy229(two); photo = image(9); addNote() }
        assertEquals("9*", replaced.upload(two).photos().first())
        // A contact made on the phone: its photo as it went up.
        val made = FakePhone().apply { photo = image(3); addNote() }
        copy = made.create()
        assertEquals(listOf("3*"), copy.photos())
        made.addNote()
        assertEquals(listOf("3*"), made.upload(copy).photos())
    }

    @Test
    fun `the contact photo and the portrait are each known by their row, and one that could not be read is not lost`() {
        val portrait = ";${ContactsMapper.PORTRAIT_PARAM_NAME}=${ContactsMapper.PORTRAIT_PARAM_VALUE}"
        val card = ProtonCopy.of(inline(1), inline(2, portrait)).card
        val rows = listOf(DataRow(7, PhotoData.CONTENT_ITEM_TYPE, emptyMap(), 2), DataRow(8, ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE, emptyMap(), 1))
        val shown = mapOf(Kind.AVATAR to rows[0], Kind.PORTRAIT to rows[1])
        val record = ShownFields.ofDownload(card, null, avatar = true, portrait = true, shown)
        val (one, two) = card.photos.map { ShownFields.digestOf(it) }
        assertEquals("1 t0 r0 o0 n0 a1 p1 A7,2,$one P8,1,$two b", record.text())
        assertEquals(record.text(), ShownFields.read(record.text())!!.text())
        fun upload(rows: List<DataRow>, vararg own: Int) = VCard().apply {
            own.forEach { n -> addPhoto(Photo(image(n) + 0, ImageType.JPEG).also { if (n == 2) it.parameters.put(ContactsMapper.PORTRAIT_PARAM_NAME, "1") }) }
            ProtonFieldForms.keepPhotos(this, card, PhoneCopy(rows, current = true, record = ShownFields.read(record.text()))) { _, _ -> false }
        }.photos.map { it.data.size to it.data[2].toInt() }
        assertEquals(listOf(5 to 1, 5 to 2), upload(rows, 1, 2))
        // The phone's copy unreadable: Proton's photo all the same. Its row gone: deleted there.
        assertEquals(listOf(5 to 2, 5 to 1), upload(rows, 2))
        assertEquals(listOf(5 to 2), upload(rows.drop(1), 2))
        // Another version of the row, or another row, is another photo.
        assertEquals(listOf(6 to 1, 5 to 2), upload(listOf(DataRow(7, rows[0].mimeType, emptyMap(), 3), rows[1]), 1, 2))
        assertEquals(listOf(6 to 1, 5 to 2), upload(listOf(DataRow(9, rows[0].mimeType, emptyMap(), 2), rows[1]), 1, 2))
        // Proton has a portrait only, which the phone shows as the contact photo too: that stands for no photo of Proton's.
        val lone = ShownFields.ofDownload(ProtonCopy.of(inline(2, portrait)).card, null, avatar = true, portrait = true, shown)
        assertEquals("1 t0 r0 o0 n0 a1 p1 P8,1,$two b", lone.text())
        for (none in listOf("1 A7,2", "1 Ax,2,$one", "1 A7,y,$one")) assertNull(none, ShownFields.read(none))
    }

    /** The photos an upload sends, each by its number and whether it is the phone's own copy, for a phone with [own] (2 is the portrait). */
    private fun sentPhotos(card: VCard, record: ShownFields?, rows: List<DataRow>, vararg own: Int): List<Pair<Int, Boolean>> = VCard().apply {
        own.forEach { n -> addPhoto(Photo(image(n) + 0, ImageType.JPEG).also { if (n == 2) it.parameters.put(ContactsMapper.PORTRAIT_PARAM_NAME, "1") }) }
        ProtonFieldForms.keepPhotos(this, card, PhoneCopy(rows, current = true, record)) { mine, proton -> mine.data[2] == proton.data[2] }
    }.photos.map { it.data[2].toInt() to (it.data.size == 6) }

    @Test
    fun `a photo the phone stored late, and one made of the portrait, do not go up (B-125)`() {
        val portrait = ";${ContactsMapper.PORTRAIT_PARAM_NAME}=${ContactsMapper.PORTRAIT_PARAM_VALUE}"
        fun row(version: Long) = DataRow(7, PhotoData.CONTENT_ITEM_TYPE, emptyMap(), version)
        val card = ProtonCopy.of(inline(1)).card
        val record = ShownFields.ofDownload(card, null, avatar = true, portrait = false, mapOf(Kind.AVATAR to row(2)))
        assertEquals(listOf(1 to false), sentPhotos(card, record, listOf(row(3)), 1))
        // Another one the user set, and one changed twice.
        assertEquals(listOf(3 to true), sentPhotos(card, record, listOf(row(3)), 3))
        assertEquals(listOf(1 to true), sentPhotos(card, record, listOf(row(4)), 1))
        // Proton has the portrait alone: the contact photo the download made of it stays the phone's.
        val lone = ProtonCopy.of(inline(2, portrait)).card
        val same = VCard().apply { addPhoto(Photo(image(2) + 0, ImageType.JPEG)); addPhoto(Photo(image(2) + 0, ImageType.JPEG).also { it.parameters.put(ContactsMapper.PORTRAIT_PARAM_NAME, "1") }) }
        ProtonFieldForms.keepPhotos(same, lone, PhoneCopy(emptyList(), current = true, null)) { mine, proton -> mine.data[2] == proton.data[2] }
        assertEquals(1, same.photos.size)
        assertTrue(ContactsMapper.isPortraitPhoto(same.photos.single()))
        // A contact photo of the user's own goes up beside it, and so does the made one once the portrait is deleted on the phone.
        assertEquals(setOf(1 to true, 2 to false), sentPhotos(lone, null, emptyList(), 1, 2).toSet())
        val deleted = VCard().apply { addPhoto(Photo(image(2) + 0, ImageType.JPEG)) }
        ProtonFieldForms.keepPhotos(deleted, lone, PhoneCopy(emptyList(), current = true, null)) { _, _ -> true }
        assertTrue(deleted.photos.isNotEmpty())
    }

    @Test
    fun `a portrait not stored yet when the app ended stays on Proton (review of B-125)`() {
        val portrait = ";${ContactsMapper.PORTRAIT_PARAM_NAME}=${ContactsMapper.PORTRAIT_PARAM_VALUE}"
        val card = ProtonCopy.of(inline(1), inline(2, portrait)).card
        fun left(shown: Boolean): Int = VCard().apply {
            addPhoto(Photo(image(1), ImageType.JPEG))
            ProtonFieldForms.carryPhotos(this, card, ShownFields.ofDownload(card, null, avatar = true, portrait = shown)) { true }
        }.photos.size
        assertEquals(2, left(shown = false))
        assertEquals("deleted on the phone", 1, left(shown = true))
        val mapper = File("src/main/java/me/proton/sync/contacts/ContactsMapper.kt").readText()
        assertEquals("both batches", 2, mapper.split("SYNC3, shownBy(vCard, nameMode, portrait = false).text())").size - 1)
    }

    @Test
    fun `a contact is recorded before its photo is stored, and a portrait gone from Proton goes from the phone (B-125)`() {
        val record = ShownFields.read("1 p1 P8,1,abc")!!
        fun row(id: Long, version: Long) = DataRow(id, ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE, emptyMap(), version)
        assertTrue(record.isRow(Kind.PORTRAIT, row(8, 1)))
        for (other in listOf(row(8, 2), row(9, 1), null)) assertFalse("$other", record.isRow(Kind.PORTRAIT, other))
        // Named by a download and by an upload that sent it; never without Proton's having had it, nor for rows of an older version (B-133).
        val portrait = ";${ContactsMapper.PORTRAIT_PARAM_NAME}=${ContactsMapper.PORTRAIT_PARAM_VALUE}"
        val card = ProtonCopy.of(inline(1), inline(2, portrait)).card
        val rows = mapOf(Kind.PORTRAIT to row(8, 1))
        assertTrue(ShownFields.ofDownload(card, null, avatar = true, portrait = true, photoRows = rows).isRow(Kind.PORTRAIT, row(8, 1)))
        assertTrue(ShownFields.ofUpload(card, ShownFields.Own(card), null, null, rows).isRow(Kind.PORTRAIT, row(8, 1)))
        assertFalse(ShownFields.ofDownload(ProtonCopy.of(inline(1)).card, null, avatar = true, portrait = false, photoRows = rows).isRow(Kind.PORTRAIT, row(8, 1)))
        assertFalse(ShownFields.ofLegacyRows(card, emptyMap()).isRow(Kind.PORTRAIT, row(8, 1)))
        val write = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
            .substringAfter("private suspend fun writeFetchedContact(").substringBefore("\n    }\n")
        val steps = listOf(
            "phoneCopies.protonsPortrait(target)", "ContactsMapper.writeContact(", "phoneCopies.written(rawContactId)", "phoneCopies.removePortrait(rawContactId, oldPortrait)",
            "contactSyncDao.upsert(", "ContactsMapper.writePhotos(", "settleDownload(provider, account, rawContactId, writtenCopy, photoStored)",
        ).map { write.indexOf(it) }
        assertTrue("$steps", steps.none { it < 0 } && steps == steps.sorted())
    }

    @Test
    fun `a photo kept as a link never reaches the phone, and no phone edit deletes it`() {
        val linked = ProtonCopy.of(link)
        // Rows of an older download, too: the phone cannot have had it.
        for (old in listOf(false, true)) {
            val phone = FakePhone().apply { if (old) downloadBy229(linked) else download(linked) }
            assertNull(phone.photo)
            phone.addNote()
            var copy = phone.upload(linked)
            assertEquals(listOf("link"), copy.photos())
            // Beside one the user sets on the phone it stays, behind it, as every photo the phone never showed.
            phone.photo = image(9)
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals(listOf("9*", "link"), copy.photos())
        }
        // Of an older download's rows, the photo the phone could show and holds no more was deleted there.
        val gone = FakePhone().apply { downloadBy229(ProtonCopy.of(inline(1), inline(2))); photo = null; addNote() }
        assertEquals(listOf("2"), gone.upload(ProtonCopy.of(inline(1), inline(2))).photos())
    }

    @Test
    fun `the contact photo and the portrait are told apart, and an image that did not reach the phone stays Proton's`() {
        val portrait = ";${ContactsMapper.PORTRAIT_PARAM_NAME}=${ContactsMapper.PORTRAIT_PARAM_VALUE}"
        val card = ProtonCopy.of(inline(1, portrait), inline(2), inline(3), inline(4, portrait)).card
        val (first, avatar, second, other) = card.photos
        fun kept(record: ShownFields?, readable: (Photo) -> Boolean = { true }) = ShownFields.photosNeverShown(
            record, card.photos, ContactsMapper.primaryPhoto(card), ContactsMapper.portraitPhoto(card), readable
        )
        assertEquals(listOf(second, other), kept(ShownFields.ofDownload(card, null, avatar = true, portrait = true)))
        // An image this phone could not decode, or store (ContactsMapper.writePhotos reads what is there): Proton's stays.
        assertEquals(listOf(avatar, second, other), kept(ShownFields.ofDownload(card, null, avatar = false, portrait = true)))
        assertEquals(listOf(first, second, other), kept(ShownFields.ofDownload(card, null, avatar = true, portrait = false)))
        // Without a record, by whether the phone can show it.
        assertEquals(listOf(second, other), kept(null))
        assertEquals(listOf(avatar, second, other), kept(null) { it !== avatar })
        // The upload's own photos first, then Proton's, and the record that says so.
        val upload = VCard().apply { addPhoto(Photo(image(9), ImageType.JPEG)) }
        val own = ShownFields.Own(upload)
        assertEquals(2, ProtonFieldForms.carryPhotos(upload, card, null) { true })
        assertEquals(listOf(9, 3, 4), upload.photos.map { it.data[2].toInt() })
        assertEquals("1 t0 r0 o0 n0 a1,${ShownFields.digestOf(second)},${ShownFields.digestOf(other)} p0", ShownFields.ofUpload(upload, own, before = null, borrowedNickname = null).text())
    }

    // ---- The Nickname name mode (R8C-REV-11) --------------------------------------------------------------------------

    @Test
    fun `the display name in the nickname row goes to Proton as no nickname, whatever is beside it`() {
        // Proton has a display name and phonetic names only, so the download writes a name row beside the nickname one.
        val phonetic = ProtonCopy.of("X-PHONETIC-FIRST-NAME:Sam-pel", "TEL:+12025550100", fn = "app@example.test")
        for (old in listOf(false, true)) {
            val phone = FakePhone(ContactNameMode.NICKNAME).apply { if (old) downloadBy229(phonetic) else download(phonetic) }
            assertEquals(listOf("app@example.test"), phone.column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME))
            assertEquals(1, phone.rows.count { it.mimeType == StructuredName.CONTENT_ITEM_TYPE })
            var copy = phonetic
            repeat(3) {
                phone.addNote()
                copy = phone.upload(copy)
                // The provider's own split of the name is stripInventedName's to leave out, not here.
                assertEquals("old rows $old, edit ${it + 1}", emptyList<String>(), copy.lines("NICKNAME"))
            }
            // A nickname the user types there is a nickname, beside it or in its place.
            phone.add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Appy")
            copy = phone.upload(copy)
            assertEquals(listOf("NICKNAME:Appy"), copy.lines("NICKNAME"))
            phone.delete(Nickname.CONTENT_ITEM_TYPE) { it[Nickname.NAME] == "Appy" }
            phone.edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Appie")
            assertEquals(listOf("NICKNAME:Appie"), phone.upload(copy).lines("NICKNAME"))
        }
    }

    @Test
    fun `a name typed beside it sends the name, and Proton gets no nickname with this edit nor the next`() {
        val plain = ProtonCopy.of("TEL:+12025550100", fn = "app@example.test")
        for (old in listOf(false, true)) {
            val phone = FakePhone(ContactNameMode.NICKNAME).apply { if (old) downloadBy229(plain) else download(plain) }
            assertTrue(phone.rows.none { it.mimeType == StructuredName.CONTENT_ITEM_TYPE })
            phone.add(
                StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME to "Sample", StructuredName.FAMILY_NAME to "App",
                StructuredName.DISPLAY_NAME to "Sample App"
            )
            var copy = phone.upload(plain)
            assertEquals(listOf("FN:Sample App"), copy.lines("FN"))
            assertEquals(emptyList<String>(), copy.lines("NICKNAME"))
            // Proton has a structured name now, so only the record tells the row is still the borrowed one.
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals("old rows $old", emptyList<String>(), copy.lines("NICKNAME"))
        }
        // Under another mode nothing is borrowed, and a nickname is one, equal to the display name or not.
        val phone = FakePhone().apply { downloadBy229(plain); add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "app@example.test") }
        assertEquals(listOf("NICKNAME:app@example.test"), phone.upload(plain).lines("NICKNAME"))
        // Nor is one Proton holds, which someone entered there.
        val named = ProtonCopy.of("NICKNAME:app@example.test", fn = "app@example.test")
        val other = FakePhone(ContactNameMode.NICKNAME).apply { download(named); addNote() }
        assertFalse(ShownFields.ofDownload(named.card, null, false, false).isBorrowed("app@example.test")!!)
        assertEquals(listOf("NICKNAME:app@example.test"), other.upload(named).lines("NICKNAME"))
    }
}
