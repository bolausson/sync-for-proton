package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.FakePhone.Companion.name
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A postal address's post office box shows on the phone (2.2.10, the eighth review of 2.2.10, R7C-PO-BOX), and so does its
 * extended address, as the neighbourhood. No download up to 2.2.9 wrote either column, so they never showed, one typed on
 * the phone never went up, and round 7 kept Proton's on an upload as parts the phone has no column for. Now the download
 * writes them and marks the contact's raw contact (RawContacts.SYNC2, ContactsMapper.ROWS_VERSION), the upload reads them
 * back, and the mark tells a row a download up to 2.2.9 wrote (neither, whatever Proton has: Proton's is kept, as before)
 * from one the user cleared on the phone (it goes up cleared). Further street lines have no column and stay Proton's as
 * round 7 keeps them. Made-up values only.
 */
class PoBoxTest {

    private val proton = ProtonCopy.of("ADR;TYPE=home:PO Box 7;Building B;Main Street 1,Second line;Sampletown;;12345;Sampleland")

    private val address = StructuredPostal.CONTENT_ITEM_TYPE

    private fun FakePhone.boxes() = column(address, StructuredPostal.POBOX)

    /** The address lines without the PREF an upload numbers. */
    private fun ProtonCopy.addresses(): List<String> = lines("ADR").map { it.replace(Regex(";PREF=\\d"), "") }

    @Test
    fun `a box shows on the phone, and goes up as Proton has it with the parts the phone has no column for`() {
        val phone = FakePhone().apply { download(proton) }
        assertEquals(listOf("PO Box 7"), phone.boxes())
        phone.addNote()
        assertEquals(proton.addresses(), phone.upload(proton).addresses())
        // Proton's two boxes: the phone shows the first, and both go up.
        val two = ProtonCopy.of("ADR:PO Box 7,PO Box 8;;Main Street 1;Sampletown;;12345;Sampleland")
        val other = FakePhone().apply { download(two); addNote() }
        assertEquals(two.addresses(), other.upload(two).addresses())
    }

    @Test
    fun `a box cleared on the phone goes up cleared, the address keeping the rest of Proton's form`() {
        val phone = FakePhone().apply { download(proton); edit(address, StructuredPostal.POBOX to null) }
        val after = phone.upload(proton)
        assertEquals(listOf("ADR;TYPE=home:;Building B;Main Street 1,Second line;Sampletown;;12345;Sampleland"), after.addresses())
        phone.addNote()
        assertEquals(after.addresses(), phone.upload(after).addresses())
        // A box changed on the phone goes up as the phone has it, the rest as Proton has it.
        val changed = FakePhone().apply { download(proton); edit(address, StructuredPostal.POBOX to "PO Box 9") }
        assertEquals(listOf("ADR;TYPE=home:PO Box 9;Building B;Main Street 1,Second line;Sampletown;;12345;Sampleland"), changed.upload(proton).addresses())
        // An address moved on the phone is the phone's as it is, its box and extended address included (round 7's rule).
        val moved = FakePhone().apply { download(proton); edit(address, StructuredPostal.STREET to "Other Street 2") }
        assertEquals(listOf("ADR;TYPE=home:PO Box 7;Building B;Other Street 2;Sampletown;;12345;Sampleland"), moved.upload(proton).addresses())
    }

    @Test
    fun `an extended address shows as the neighbourhood, and one typed there goes up`() {
        val phone = FakePhone().apply { download(proton) }
        assertEquals(listOf("Building B"), phone.column(address, StructuredPostal.NEIGHBORHOOD))
        phone.edit(address, StructuredPostal.NEIGHBORHOOD to "Building C")
        val changed = phone.upload(proton)
        assertEquals(listOf("ADR;TYPE=home:PO Box 7;Building C;Main Street 1,Second line;Sampletown;;12345;Sampleland"), changed.addresses())
        // Cleared, by a contacts app that leaves an empty text.
        phone.edit(address, StructuredPostal.NEIGHBORHOOD to "")
        val cleared = phone.upload(changed)
        assertEquals(listOf("ADR;TYPE=home:PO Box 7;;Main Street 1,Second line;Sampletown;;12345;Sampleland"), cleared.addresses())
        phone.addNote()
        assertEquals(cleared.addresses(), phone.upload(cleared).addresses())
        // Rows a download up to 2.2.9 wrote keep Proton's, and show it once their edit is up; one typed into them goes up.
        val old = FakePhone().apply { downloadBy229(proton); addNote() }
        assertEquals(proton.addresses(), old.upload(proton).addresses())
        assertEquals(listOf("Building B"), old.column(address, StructuredPostal.NEIGHBORHOOD))
        val plain = ProtonCopy.of("ADR;TYPE=home:;;Main Street 1;Sampletown;;12345;Sampleland")
        val typed = FakePhone().apply { downloadBy229(plain); edit(address, StructuredPostal.NEIGHBORHOOD to "Sample Quarter") }
        assertEquals(listOf("ADR;TYPE=home:;Sample Quarter;Main Street 1;Sampletown;;12345;Sampleland"), typed.upload(plain).addresses())
    }

    @Test
    fun `the extended address tells two in one place apart as the box does`() {
        val two = ProtonCopy.of(
            "ADR;X-UNIT=1;TYPE=home:;Apt 4;Main Street 1;Sampletown;;12345;Sampleland",
            "ADR;X-UNIT=2;TYPE=home:;Apt 5;Main Street 1;Sampletown;;12345;Sampleland",
        )
        val (four, five) = two.addresses()
        val deleted = FakePhone().apply { download(two); delete(address) { it[StructuredPostal.NEIGHBORHOOD] == "Apt 4" } }
        assertEquals(listOf(five), deleted.upload(two).addresses())
        val turned = FakePhone().apply { download(two); rows.reverse(); dirty = true }
        assertEquals(listOf(five, four), turned.upload(two).addresses())
        // Its type changed there, beside the deletion of the other: the phone's type, everything else its own.
        deleted.download(two)
        deleted.delete(address) { it[StructuredPostal.NEIGHBORHOOD] == "Apt 4" }
        deleted.edit(address, StructuredPostal.TYPE to StructuredPostal.TYPE_WORK)
        assertEquals(listOf(five.replace("home", "work")), deleted.upload(two).addresses())
        // A box typed into one of them: it stays that one.
        val boxed = FakePhone().apply { download(two); edit(address, StructuredPostal.POBOX to "PO Box 9") { it[StructuredPostal.NEIGHBORHOOD] == "Apt 5" } }
        boxed.delete(address) { it[StructuredPostal.NEIGHBORHOOD] == "Apt 4" }
        assertEquals(listOf(five.replace(":;", ":PO Box 9;")), boxed.upload(two).addresses())
    }

    @Test
    fun `rows a download up to 2_2_9 wrote keep Proton's box, and show it once their edit is up`() {
        val phone = FakePhone().apply { downloadBy229(proton); addNote() }
        assertEquals(listOf<String?>(null), phone.boxes())
        val after = phone.upload(proton)
        assertEquals(proton.addresses(), after.addresses())
        assertEquals(listOf("PO Box 7"), phone.boxes())
        // From then on a box cleared there goes up cleared.
        phone.edit(address, StructuredPostal.POBOX to null)
        assertEquals(listOf("ADR;TYPE=home:;Building B;Main Street 1,Second line;Sampletown;;12345;Sampleland"), phone.upload(after).addresses())
    }

    @Test
    fun `a box typed into such rows and cleared with the next edit is cleared (R8C-REV-7)`() {
        val plain = ProtonCopy.of("ADR;TYPE=home:;Building B;Main Street 1;Sampletown;;12345;Sampleland")
        val phone = FakePhone().apply { downloadBy229(plain); edit(address, StructuredPostal.POBOX to "PO Box 5") }
        val typed = phone.upload(plain)
        assertEquals(listOf("ADR;TYPE=home:PO Box 5;Building B;Main Street 1;Sampletown;;12345;Sampleland"), typed.addresses())
        // The rows were marked by a download only at first, one that upload asked for: a box cleared before it had come came
        // back from Proton.
        assertTrue(ContactsMapper.rowsCurrent(phone.mark))
        phone.edit(address, StructuredPostal.POBOX to null)
        val cleared = phone.upload(typed)
        assertEquals(plain.addresses(), cleared.addresses())
        // The same for a contact made on the phone whose create Proton took but whose answer was lost: its marks went onto it
        // before it was sent, and the next sync links it (adoptPendingCreates).
        val made = FakePhone().apply {
            name("Sample", "Person")
            add(address, StructuredPostal.POBOX to "PO Box 5", StructuredPostal.STREET to "Main Street 1", StructuredPostal.TYPE to StructuredPostal.TYPE_HOME)
        }
        val created = made.create()
        assertEquals(listOf("ADR;TYPE=home:PO Box 5;;Main Street 1;;;;"), created.addresses())
        made.edit(address, StructuredPostal.POBOX to null)
        assertEquals(listOf("ADR;TYPE=home:;;Main Street 1;;;;"), made.upload(created).addresses())
    }

    @Test
    fun `the box tells two addresses in one place apart (R8C-REV-8)`() {
        val two = ProtonCopy.of(
            "ADR;TYPE=work:PO Box 7;Building A;Main Street 1;Sampletown;;12345;Sampleland",
            "ADR;TYPE=work:PO Box 8;Building B;Main Street 1;Sampletown;;12345;Sampleland",
        )
        val (seven, eight) = two.addresses()
        // The first deleted on the phone: the one left keeps its own building.
        val deleted = FakePhone().apply { download(two); delete(address) { it[StructuredPostal.POBOX] == "PO Box 7" } }
        assertEquals(listOf(eight), deleted.upload(two).addresses())
        // A contacts app wrote the rows back in the other order: each keeps its own.
        val turned = FakePhone().apply { download(two); rows.reverse(); dirty = true }
        assertEquals(listOf(eight, seven), turned.upload(two).addresses())
        // Its type changed there beside the deletion: the phone's type, its own building.
        deleted.download(two)
        deleted.delete(address) { it[StructuredPostal.POBOX] == "PO Box 7" }
        deleted.edit(address, StructuredPostal.TYPE to StructuredPostal.TYPE_HOME)
        assertEquals(listOf(eight.replace("work", "home")), deleted.upload(two).addresses())
        // A box cleared, or changed: the other keeps its own, and this one takes what is left.
        val cleared = FakePhone().apply { download(two); edit(address, StructuredPostal.POBOX to null) { it[StructuredPostal.POBOX] == "PO Box 8" } }
        assertEquals(listOf(seven, eight.replace("PO Box 8", "")), cleared.upload(two).addresses())
        // One without a box beside one with it, the first deleted, or the second.
        val one = ProtonCopy.of("ADR;TYPE=work:;Building A;Main Street 1;Sampletown;;12345;Sampleland", two.lines("ADR")[1])
        for (left in one.addresses()) {
            val gone = one.addresses().single { it != left }.substringAfter(":").substringBefore(";").ifEmpty { null }
            val phone = FakePhone().apply { download(one); delete(address) { it[StructuredPostal.POBOX] == gone } }
            assertEquals(listOf(left), phone.upload(one).addresses())
        }
    }

    @Test
    fun `the rows mark says whether a download of this version wrote them`() {
        assertTrue(ContactsMapper.rowsCurrent(ContactsMapper.ROWS_VERSION))
        assertTrue(ContactsMapper.rowsCurrent("5"))
        // 2 is what test builds of 2.2.10 wrote beside rows with the box and no extended address, 3 beside an empty row for an
        // address web keeps as a list (WebAddress).
        for (old in listOf(null, "", "2", "3", "not a number")) assertFalse("$old", ContactsMapper.rowsCurrent(old))
        // It goes with the rows in their one batch: a new contact's insert, and an existing one's update.
        val mapper = File("src/main/java/me/proton/sync/contacts/ContactsMapper.kt").readText().replace("\r\n", "\n")
            .lines().filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
        val ops = mapper.substringAfter("fun mapToAndroidOps(").substringBefore(" private fun addDataOps(")
        assertEquals(2, Regex("\\.withValue\\(RawContacts\\.SYNC2, ROWS_VERSION\\)").findAll(ops).count())
        assertTrue(ops, ops.indexOf(".withValue(RawContacts.SYNC2, ROWS_VERSION)") < ops.indexOf("addDataOps(ops, vCard, dataUri, rawContactId = existingRawContactId"))
    }
}
