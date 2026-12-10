package me.proton.sync.contacts

import ezvcard.Ezvcard
import ezvcard.property.Telephone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** B-100: a number written as a tel: URI (vCard 4) came down as a phone row without a number. */
class TelUriNumberTest {

    private fun tel(line: String): Telephone =
        Ezvcard.parse(listOf("BEGIN:VCARD", "VERSION:4.0", "FN:Fixture", line, "END:VCARD").joinToString("\r\n"))
            .first().telephoneNumbers.single()

    @Test
    fun `a number written as a tel URI is read from the URI`() {
        val t = tel("TEL;VALUE=uri;TYPE=cell:tel:+1-555-0100")
        assertNull(t.text)
        assertEquals("+1-555-0100", ContactsMapper.phoneNumberOf(t))
    }

    @Test
    fun `ez-vcard reads tel colon as a URI without VALUE too`() {
        assertEquals("+15550101", ContactsMapper.phoneNumberOf(tel("TEL:tel:+15550101")))
    }

    @Test
    fun `an extension follows a pause, as Android dials it`() {
        assertEquals("+1-555-0102,7", ContactsMapper.phoneNumberOf(tel("TEL;VALUE=uri:tel:+1-555-0102;ext=7")))
    }

    @Test
    fun `a number written as text is taken as it is`() {
        assertEquals("+1 555 0103", ContactsMapper.phoneNumberOf(tel("TEL;TYPE=home:+1 555 0103")))
    }
}
