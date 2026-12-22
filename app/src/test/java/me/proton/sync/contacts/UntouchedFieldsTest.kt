package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.Website
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

/**
 * The rule of 2.2.10's phone edits over many made-up contacts: an edit changes the line of the field it is made on, and
 * leaves every other line of Proton's copy as it was, however many edits follow, for rows this version's download wrote and
 * for those of one up to 2.2.9, before and after the one-time look made these whole. The contacts hold what web, an import
 * and this app write: several of each kind, further parameters, groups, labels, links, values folded right after a space.
 * Random, but the same at every run. Run once with 60000 contacts (155605 uploads) when it was written.
 */
class UntouchedFieldsTest {

    /** One made-up contact as Proton has it, by its lines; shared with [HoldsAllTest]. */
    internal class MadeUp(private val random: Random) {
        private var number = 0

        private fun params(vararg each: String) = each.filter { random.nextInt(3) == 0 }.joinToString("") { ";$it" }

        private fun type(vararg types: String) = types.random(random).let { if (it.isEmpty()) "" else ";TYPE=$it" }

        private fun group() = if (random.nextInt(4) == 0) "item${10 + number}." else ""

        private fun one(vararg values: String) = values.random(random)

        /** Folded right after a space, as ez-vcard and web fold a long line: what the merge up to 2.2.9 cut. */
        private fun folded(line: String): String {
            val places = line.indices.filter { it > line.indexOf(':') + 1 && line[it - 1] == ' ' }
            if (places.isEmpty() || random.nextInt(3) > 0) return line
            return places.random(random).let { line.take(it) + "\r\n " + line.drop(it) }
        }

        fun lines(): List<String> {
            val lines = mutableListOf<String>()
            fun some(most: Int, line: (Int) -> String) = repeat(random.nextInt(0, most + 1)) { lines += folded(line(++number)) }
            some(3) { n ->
                val type = type("", "home", "work", "cell", "work,cell", "fax", "voice", "cell,voice", "car", "x-y", "Reception", "Text\u00A0", "Nanny\u201A weekdays")
                "${group()}TEL$type${params("X-NOTE=b", "LANGUAGE=en")}:+1202555${1000 + n}"
            }
            some(3) { n ->
                val params = type("", "home", "work", "other", "Workshop") + params("LANGUAGE=en", "X-NOTE=c")
                // As web keeps one of an iCloud file, or after another save there (WebAddress); of one with two semicolons in it
                // 2.2.9 wrote the piece after the second to the phone.
                if (random.nextInt(3) == 0) "ITEM${20 + n}.ADR$params:${one("", "PO Box $n")},${one("", "Apt $n")},Street $n${one("", ", Rear $n", "; Rear $n; Left by the garden $n")},Sampletown,,1234,Sampleland${one("", ",,,,,,")}"
                else "${group()}ADR$params:${one("", "PO Box $n")};${one("", "Apt $n")};Street $n${one("", ",Rear $n")};Sampletown;;1234;Sampleland"
            }
            some(2) { n -> "${group()}URL${type("", "work", "home")}${params("PREF=1")}:https://example.test/$n" }
            some(2) { n -> "NOTE${params("LANGUAGE=en")}:Note $n of some words here${one("", " ")}" }
            some(3) { n -> "TITLE${params("LANGUAGE=en")}:Title $n of words" }
            some(2) { n -> "ROLE${params("PREF=1")}:Role $n" }
            some(3) { n -> "ORG${params("SORT-AS=Z")}:Company $n${one("", ";Unit $n", ";Unit $n;Lab")}" }
            some(2) { n -> "NICKNAME${type("", "work")}:Nick$n${one("", ",Nack$n")}" }
            some(3) { n ->
                val type = type("", "spouse", "parent,father", "co-worker,emergency", "Mentor", "colleague,manager", "sibling")
                "${group()}RELATED$type${one("", ";VALUE=text")}:Relation $n"
            }
            some(3) { n -> "X-SIP${type("", "home")}:sample$n@example.test" }
            some(2) { n -> "${group()}X-ABDATE${one("", ";X-ABLABEL=Graduation", ";TYPE=pref")}:2001-06-${10 + n % 18}" }
            if (random.nextBoolean()) lines += one(
                "BDAY:19900215", "BDAY:--0215", "BDAY;VALUE=text:--02-15", "BDAY:19900215T000000Z", "BDAY;X-APPLE-OMIT-YEAR=1604:16040215",
                "BDAY;VALUE=text:circa 1800", "BDAY:T102200"
            )
            if (random.nextBoolean()) lines += "N${params("SORT-AS=P")}:Person;Sample;${one("", "Q.", "Q.,Public")};${one("", "Dr.,Prof.")};${one("", "Jr.")}"
            repeat(random.nextInt(0, 4)) { i ->
                val image = Base64.getEncoder().encodeToString(byteArrayOf(-1, -40, -1, i.toByte(), -39))
                // A link, an image web keeps as a vCard 3 file had it, or one as web and this app write it.
                lines += when (random.nextInt(5)) {
                    0 -> "PHOTO;PREF=${i + 1}:https://example.test/$i.jpg"
                    1 -> "PHOTO;ENCODING=b;TYPE=JPEG;VALUE=binary;PREF=${i + 1}:$image"
                    else -> "PHOTO;PREF=${i + 1}:data:image/jpeg;base64,$image"
                }
            }
            return lines.shuffled(random)
        }
    }

    /** The lines of a copy but the photos, and but an empty N: the upload leaves out the one the phone invents (stripInventedName). */
    private fun ProtonCopy.fields() = lines().filterNot { it.startsWith("PHOTO") || it == "N:;;;;" }

    private fun ProtonCopy.images() = lines("PHOTO").map { it.substringAfter(":").replace("base64\\,", "base64,") }

    @Test
    fun `an edit changes the line it is made on and no other`() {
        var uploads = 0
        for (seed in 0 until 800) {
            val random = Random(seed)
            var proton = ProtonCopy.of(*MadeUp(random).lines().toTypedArray())
            val old = random.nextBoolean()
            val phone = FakePhone().apply { if (old) downloadBy229(proton) else download(proton) }
            repeat(random.nextInt(2, 7)) { step ->
                if (random.nextInt(4) == 0) phone.look(proton)
                val expected = proton.fields().toMutableList()
                val rows = phone.rows.filter { it.mimeType in KNOWN_BY_VALUE }
                when (random.nextInt(4)) {
                    0 -> rows.randomOrNull(random)?.let { row ->
                        // The phone can still hold the text cut, so its line is known without its spaces.
                        fun squeezed(text: String?) = text.orEmpty().filterNot { it.isWhitespace() }
                        expected.remove(expected.first { squeezed(it).endsWith(":" + squeezed(row[Phone.NUMBER])) })
                        phone.rows.remove(row)
                        phone.dirty = true
                    }
                    1 -> {
                        phone.add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+999$step", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Best \"friend\"")
                        expected += "TEL;TYPE=Best ^'friend^':+999$step"
                    }
                    2 -> {
                        // A contacts app that writes a contact's rows back in another order.
                        phone.rows.shuffle(random)
                        phone.dirty = true
                    }
                }
                if (!phone.dirty) {
                    phone.add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Fixture edit $step")
                    expected += "NOTE:Fixture edit $step"
                }
                val images = proton.images()
                // Of old rows the phone's own copy of the contact photo goes up, as the record does not know it yet; none reached
                // the phone of one kept as plain Base64, but by the look, which records it.
                val own = old && proton.card.photos.firstOrNull()?.data != null
                proton = phone.upload(proton)
                uploads++
                assertEquals("contact $seed, edit $step", expected.sorted(), proton.fields().sorted())
                if (own) assertEquals("contact $seed, edit $step", images.size, proton.images().size)
                else assertEquals("contact $seed, edit $step", images, proton.images())
                assertFalse(phone.dirty)
            }
        }
        assertTrue("$uploads uploads", uploads > 2500)
    }

    private companion object {
        /** Kinds whose value alone tells one row from another in these contacts, all of it in one column (DATA1). */
        val KNOWN_BY_VALUE =
            setOf(Phone.CONTENT_ITEM_TYPE, Note.CONTENT_ITEM_TYPE, Website.CONTENT_ITEM_TYPE, Relation.CONTENT_ITEM_TYPE, PhoneFields.SIP_ROW)
    }
}
