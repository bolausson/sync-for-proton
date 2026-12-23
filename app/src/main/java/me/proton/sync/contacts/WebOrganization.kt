package me.proton.sync.contacts

import ezvcard.VCard
import ezvcard.property.Organization

/**
 * A company with a group, as Proton web stores one of an import (2.2.12): `item1.ORG:Acme;Sales` becomes `ITEM1.ORG:Acme,Sales`,
 * the company and its departments as one list, as it does with a grouped address ([WebAddress]). The phone showed that text as
 * the company. The property itself stays as it was read, so it goes back as Proton has it, and what the app has on record of it
 * (ShownFields) still fits. Pure.
 */
internal object WebOrganization {

    /**
     * The company of [org] and its departments. In such a list a comma with a space after it, or between two digits, is the
     * company's own ("Acme, Inc.", "1,000 Lamps"); one without cannot be told from web's. Without a group web keeps the parts
     * apart, and a comma is one.
     */
    fun partsOf(org: Organization): List<String> {
        val text = org.values.singleOrNull()
        if (text == null || org.group.isNullOrEmpty() || ',' !in text) return org.values.toList()
        return text.split(',').fold(mutableListOf()) { parts, part ->
            val before = parts.lastOrNull()
            val own = before != null && (part.startsWith(" ") || before.lastOrNull()?.isDigit() == true && part.firstOrNull()?.isDigit() == true)
            if (own) parts[parts.lastIndex] = "$before,$part" else parts += part
            parts
        }
    }

    /** Whether [org] is such a list, of which the phone shows the parts. */
    fun isSplit(org: Organization): Boolean = partsOf(org).size != org.values.size

    /**
     * [org] as the one text a contact rule finds beside its parts: what the phone showed of web's list up to 2.2.11, an empty part
     * too ("Acme,"), and what a rule made then names. Null for a company alone.
     */
    fun asOneText(org: Organization): String? = if (isSplit(org)) org.values.single().trim() else asOneText(org.values.filter { it.isNotBlank() })

    /** The same of the phone's [company] and [department], where an empty department stands for such an empty part. */
    fun asOneText(company: String?, department: String?): String? =
        if (department == null) null else asOneText(listOf(company.orEmpty()) + department.split(';'))

    private fun asOneText(parts: List<String>): String? = if (parts.size < 2) null else parts.joinToString(",") { it.trim() }

    /**
     * On [card], an upload's, a company the phone still shows as such a list of [proton]'s, from a download up to 2.2.11, made
     * its parts. As it stood it was a company the user had typed, which went to Proton over the one there. Such it is where the
     * download did make parts of it ([split], ShownFields.companySplit): the user put together a company really written so. It
     * goes up without the group, where a comma is the company's own, so it stays together.
     */
    fun readAsNow(card: VCard, proton: VCard, split: Boolean) {
        if (split) {
            // Put together where the editor shows no department (AOSP's): what it left in the row is in the text already.
            card.organizations.filter { it.values.size > 1 && it.values.first().endsWith(it.values.drop(1).joinToString(",", ",")) }.forEach { put(it, it.values.take(1)) }
            return
        }
        for (theirs in proton.organizations) {
            val parts = partsOf(theirs)
            if (!isSplit(theirs) || card.organizations.any { it.values == parts }) continue
            card.organizations.firstOrNull { it.values == theirs.values }?.let { put(it, parts) }
        }
    }

    /** [card]'s companies in vCard's own form, for a program that is not Proton's: a backup. */
    fun inVCardsForm(card: VCard): VCard = card.apply { organizations.forEach { put(it, partsOf(it)) } }

    private fun put(org: Organization, parts: List<String>) {
        org.values.clear()
        org.values.addAll(parts)
    }
}
