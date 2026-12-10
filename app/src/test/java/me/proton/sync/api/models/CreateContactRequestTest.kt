package me.proton.sync.api.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B-100: a new contact whose cards carry CATEGORIES is created with Labels=INCLUDE, as Proton web creates it. */
class CreateContactRequestTest {

    @Test
    fun `CATEGORIES in the cleartext card is what counts`() {
        val clear = ContactCard(type = ContactCard.TYPE_CLEARTEXT, data = "BEGIN:VCARD\nVERSION:4.0\nCATEGORIES:Fixture\nEND:VCARD", signature = null)
        val signed = ContactCard(type = ContactCard.TYPE_SIGNED, data = "BEGIN:VCARD\nFN:CATEGORIES\nEND:VCARD", signature = "sig")
        assertTrue(CreateContactRequest.carriesCategories(listOf(clear, signed)))
        assertFalse(CreateContactRequest.carriesCategories(listOf(signed)))
    }

    @Test
    fun `Proton's values`() {
        assertEquals(0, CreateContactRequest.LABELS_IGNORE)
        assertEquals(1, CreateContactRequest.LABELS_INCLUDE)
        assertEquals(CreateContactRequest.LABELS_IGNORE, CreateContactRequest(contacts = emptyList()).labels)
    }
}
