package me.proton.sync.contacts.filter

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-107: a contact the rules keep off the phone is judged again once Proton's copy moves, not only when its size,
 * labels or display name change; and a rules edit alone records a verdict the header settles without a refetch.
 */
class CachedExclusionTest {

    @Test
    fun `an exclusion recorded at Proton's modify time stands`() =
        assertTrue(FilterTag.cachedExclusionStands(RuleAction.EXCLUDE, false, 1_700_000_000, 1_700_000_000))

    @Test
    fun `a modify time that moved has the contact judged again`() =
        assertFalse(FilterTag.cachedExclusionStands(RuleAction.EXCLUDE, false, 1_700_000_000, 1_700_000_001))

    @Test
    fun `a later recorded time still stands`() =
        assertTrue(FilterTag.cachedExclusionStands(RuleAction.EXCLUDE, false, 1_700_000_005, 1_700_000_000))

    @Test
    fun `a stale verdict never stands`() =
        assertFalse(FilterTag.cachedExclusionStands(RuleAction.EXCLUDE, true, 1_700_000_000, 1_700_000_000))

    @Test
    fun `only an exclusion is cached`() {
        assertFalse(FilterTag.cachedExclusionStands(RuleAction.SYNC, false, 1_700_000_000, 1_700_000_000))
        assertFalse(FilterTag.cachedExclusionStands(null, false, 1_700_000_000, 1_700_000_000))
    }

    @Test
    fun `no recorded time, or zero, means judged again`() {
        assertFalse(FilterTag.cachedExclusionStands(RuleAction.EXCLUDE, false, null, 1_700_000_000))
        assertFalse(FilterTag.cachedExclusionStands(RuleAction.EXCLUDE, false, 0, 1_700_000_000))
    }

    @Test
    fun `a contact never judged is stale only by the rules`() = assertTrue(FilterTag.staleOnlyByRules(null, "h"))

    @Test
    fun `a rules edit alone`() = assertTrue(FilterTag.staleOnlyByRules(FilterTag.encode(RuleAction.EXCLUDE, 3, "h"), "h"))

    @Test
    fun `a label, name or size change refetches`() =
        assertFalse(FilterTag.staleOnlyByRules(FilterTag.encode(RuleAction.SYNC, 3, "g"), "h"))

    @Test
    fun `a tag that is not a filter tag refetches`() = assertFalse(FilterTag.staleOnlyByRules("x|y", "h"))

    private fun ruleOn(field: RuleField, enabled: Boolean = true) = FilterRuleSet(
        rules = listOf(
            FilterRule(
                id = "r", name = "r", enabled = enabled, action = RuleAction.EXCLUDE, direction = RuleDirection.DOWNLOAD,
                conditions = listOf(Condition(field = field, op = RuleOp.EXISTS, negate = true)),
            )
        )
    )

    @Test
    fun `rules on phone numbers or on the fields with content read phone numbers`() {
        assertTrue(FilterTag.readsPhoneNumbers(ruleOn(RuleField.PHONE)))
        assertTrue(FilterTag.readsPhoneNumbers(ruleOn(RuleField.POPULATED_FIELDS)))
        assertFalse(FilterTag.readsPhoneNumbers(ruleOn(RuleField.GROUPS)))
        assertFalse(FilterTag.readsPhoneNumbers(ruleOn(RuleField.PHONE, enabled = false)))
        assertFalse(FilterTag.readsPhoneNumbers(FilterRuleSet.EMPTY))
        // And by its addresses, which an iCloud file's read as empty through 2.2.9 (B-125).
        for (field in listOf(RuleField.ADDRESS_STREET, RuleField.ADDRESS_TYPE, RuleField.POPULATED_FIELDS)) assertTrue("$field", FilterTag.readsAddresses(ruleOn(field)))
        assertFalse(FilterTag.readsAddresses(ruleOn(RuleField.PHONE)))
        assertFalse(FilterTag.readsAddresses(ruleOn(RuleField.ADDRESS_STREET, enabled = false)))
        // The same once for a company, whose departments web's list hid (2.2.12): "Acme" had left out "Acme,Sales" for good.
        assertTrue(FilterTag.readsCompanies(ruleOn(RuleField.ORGANIZATION)))
        assertFalse(FilterTag.readsCompanies(ruleOn(RuleField.ORGANIZATION, enabled = false)))
        assertFalse(FilterTag.readsCompanies(ruleOn(RuleField.TITLE)))
        val rejudge = java.io.File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
            .substringAfter("private suspend fun rejudgeExclusionsAfterAddressFix(").substringBefore("private ")
        val asked = rejudge.indexOf("FilterTag.readsCompanies(")
        assertTrue(rejudge, asked in 0 until rejudge.indexOf("prefs.edit().putBoolean(company, true).apply()"))
        assertTrue("the address question's early return comes after it", asked < rejudge.indexOf("if (prefs.getBoolean(key, false)) return"))
    }
}
