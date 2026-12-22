package me.proton.sync.recovery

import me.proton.sync.R
import me.proton.sync.backup.PhoneCopyWriter.Unsynced
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the recovery screen says of this phone and Proton (2.2.10): each sentence only where all of it is true. */
class OnlyOnPhoneTest {

    private fun says(contacts: Int?, events: Int?, onlyHere: Boolean, setUp: Boolean = false) =
        OnlyOnPhone.says(Unsynced(contacts, events, onlyHere), setUp)

    @Test
    fun `that nothing waits is said only when nothing is known to`() {
        assertEquals(listOf(R.string.recovery_nothing_waiting), says(0, 0, onlyHere = false))
        assertEquals(listOf(R.string.recovery_not_on_proton), says(1, 0, onlyHere = false))
        assertEquals(listOf(R.string.recovery_not_on_proton), says(0, 3, onlyHere = false))
        // What stays here is said by itself, with no count of changes.
        assertEquals(listOf(R.string.recovery_only_here), says(0, 0, onlyHere = true))
        assertEquals(listOf(R.string.recovery_not_on_proton, R.string.recovery_only_here), says(2, 3, onlyHere = true))
    }

    @Test
    fun `the question before the app starts over says what becomes of the changes`() {
        assertEquals(listOf(R.string.recovery_nothing_waiting), says(0, 0, onlyHere = false, setUp = true))
        assertEquals(
            listOf(R.string.recovery_not_on_proton, R.string.recovery_setup_uploaded_later, R.string.recovery_setup_contact_twice),
            says(1, 0, onlyHere = false, setUp = true),
        )
        // No contact among them: none is there twice, and none comes back.
        assertEquals(listOf(R.string.recovery_not_on_proton, R.string.recovery_setup_uploaded_later), says(0, 3, onlyHere = false, setUp = true))
    }

    @Test
    fun `what the app may not read hides nothing of the rest, and is said`() {
        // Contacts alone are synced and the calendar was declined, or the other way round.
        assertEquals(listOf(R.string.recovery_not_on_proton, R.string.recovery_cannot_tell), says(2, null, onlyHere = false))
        assertEquals(listOf(R.string.recovery_cannot_tell), says(null, 0, onlyHere = false))
        assertEquals("never that nothing waits", listOf(R.string.recovery_cannot_tell), says(null, null, onlyHere = false))
        // The question warns of what can become of a contact the app could not look at, and says "They" of the counted ones alone.
        assertEquals(listOf(R.string.recovery_cannot_tell, R.string.recovery_setup_contact_twice), says(null, 0, onlyHere = false, setUp = true))
        assertEquals(listOf(R.string.recovery_cannot_tell), says(0, null, onlyHere = false, setUp = true))
        assertEquals(
            listOf(
                R.string.recovery_not_on_proton, R.string.recovery_setup_uploaded_later, R.string.recovery_cannot_tell,
                R.string.recovery_setup_contact_twice, R.string.recovery_only_here,
            ),
            says(null, 2, onlyHere = true, setUp = true),
        )
    }

    @Test
    fun `nothing is said to be uploaded that the user's own rule keeps from Proton`() {
        assertEquals(listOf(R.string.recovery_only_here), says(0, 0, onlyHere = true, setUp = true))
        // "They are uploaded" is said of the counted ones alone, before the others are named.
        val both = says(1, 1, onlyHere = true, setUp = true)
        assertEquals(R.string.recovery_only_here, both.last())
        assertEquals(both.indexOf(R.string.recovery_not_on_proton) + 1, both.indexOf(R.string.recovery_setup_uploaded_later))
    }

    @Test
    fun `there is always something to say, and what becomes of it only in the question`() {
        for (contacts in listOf(null, 0, 1, 2)) for (events in listOf(null, 0, 1, 2)) for (onlyHere in listOf(false, true)) {
            val line = says(contacts, events, onlyHere)
            assertTrue(line.isNotEmpty())
            assertFalse(line.contains(R.string.recovery_setup_uploaded_later) || line.contains(R.string.recovery_setup_contact_twice))
            val question = says(contacts, events, onlyHere, setUp = true)
            assertEquals("the question repeats the line", line, question.filter { it in line })
            assertEquals("a contact can be there twice", contacts != 0, R.string.recovery_setup_contact_twice in question)
        }
    }
}
