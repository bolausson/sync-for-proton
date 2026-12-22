package me.proton.sync.contacts

import me.proton.sync.SecretFields

/**
 * Which phone group stands for which Proton contact group (a label of Type 2), and what a sync does to keep the two
 * sides in step (B-111, 2.2.10). Pure, so it is tested without a device; ContactGroupRows reads and writes the rows and
 * ContactsSyncAdapter.syncContactLabels runs the plan.
 *
 * Through 2.2.9 the phone's groups were matched to Proton's labels by name alone (findOrCreateGroup), so nothing could
 * tell a group deleted on Proton from one made on the phone that had not reached Proton yet, and a group deleted in
 * Proton web stayed on the phone for good. The name alone also let a deletion on the phone delete a label of the same
 * name that Proton web made later, a label renamed in Proton web leave its old group behind and gain an empty new one,
 * and a group renamed on the phone gain an empty group of its old name.
 *
 * Since 2.2.10 each group the app creates or matches carries the label's id in Groups.SOURCE_ID and the label's name as
 * last synced in Groups.SYNC1 ([PhoneGroup.syncedName]), as a sync adapter keeps its server's ids:
 * - linked, the label still on Proton: its group; a name changed on one side only goes to the other side (the phone's
 *   new name with the label's own colour, as Proton web's group editor sends it, useUpdateGroup.ts), changed on both
 *   sides Proton's wins;
 * - linked, the label gone from Proton: the group goes from the phone, as the sync adapter, once the contact listing
 *   confirms it ([removableGone]);
 * - linked and deleted on the phone (a tombstone, DELETED=1): the label is deleted on Proton, then the tombstone goes;
 * - not linked and deleted on the phone: a tombstone an older version left ([LegacyTombstone]). Never sent to Proton; it
 *   goes after the contact listing, and the label of its name keeps or gets its phone group;
 * - not linked yet: a group of an older version, or one made on the phone. It is linked to a label of its exact name not
 *   linked to another group, or left alone: a group made on the phone reaches Proton with the first contact uploaded in
 *   it, which creates its label. Never removed for having no label, except a group this app made itself (not edited on
 *   the phone: DIRTY = 0) whose name no label has any more ([legacyStale]), which is what a group deleted in Proton
 *   web before 2.2.10 left behind.
 *
 * A Remote-to-Local full re-sync ([plan]'s takesProtons) takes Proton's side: a group deleted or renamed on the phone
 * before the press comes back as Proton has it. Since 2.2.10 (B-092) per group, from the re-sync's record
 * (FullResyncContacts.groupsTakingProtons): a group deleted or renamed after the press is the user's change.
 */
internal object ContactGroupLinks {

    /** A Proton contact group, as GET core/v4/labels?Type=2 lists it. */
    data class Label(val id: String, val name: String, val color: String?) {
        /** Never the group's name, which the user chose, only whether there is one (2.2.10, B-117). */
        override fun toString(): String = "Label(id=$id, name=${SecretFields.shown(name)}, color=$color)"
    }

    /**
     * A phone group of the address book account. [sourceId]: the Proton label id it stands for (Groups.SOURCE_ID), null
     * while not linked. [syncedName]: the label's name when the two were last in step (Groups.SYNC1). [dirty]: Groups.DIRTY,
     * set by Android when anyone but the sync adapter made or changed the group. [visible]: Groups.GROUP_VISIBLE, which
     * this app has always set on the groups it makes.
     */
    data class PhoneGroup(
        val rowId: Long,
        val title: String?,
        val sourceId: String?,
        val syncedName: String?,
        val deleted: Boolean,
        val dirty: Boolean,
        val visible: Boolean = true,
    ) {
        /**
         * Whether it is a live group made on this phone that Proton does not have: it reaches Proton with the first contact
         * uploaded in it, and stays here for good where Proton refuses it (Code 2027, a plan without contact groups).
         */
        val onlyOnPhone: Boolean get() = !deleted && sourceId == null && dirty

        /** Never the group's names, only whether they are there (2.2.10, B-117). */
        override fun toString(): String =
            "PhoneGroup(rowId=$rowId, title=${SecretFields.shown(title)}, sourceId=$sourceId, " +
                "syncedName=${SecretFields.shown(syncedName)}, deleted=$deleted, dirty=$dirty, visible=$visible)"
    }

    /** Write [labelId] and [name] to group [rowId] (SOURCE_ID, SYNC1, and TITLE when [retitle]), if its title is still [expectTitle]. */
    data class Record(val rowId: Long, val labelId: String, val name: String, val retitle: Boolean, val expectTitle: String?) {
        /** Never the group's names, only whether they are there (2.2.10, B-117). */
        override fun toString(): String =
            "Record(rowId=$rowId, labelId=$labelId, name=${SecretFields.shown(name)}, retitle=$retitle, " +
                "expectTitle=${SecretFields.shown(expectTitle)})"
    }

    /** The phone renamed group [rowId] to [newName]: send it to Proton as label [label]'s new name. */
    data class PushRename(val rowId: Long, val label: Label, val newName: String) {
        /** Never the group's new name (2.2.10, B-117); the label hides its own. */
        override fun toString(): String = "PushRename(rowId=$rowId, label=$label, newName=${SecretFields.shown(newName)})"
    }

    /** The phone deleted the group of label [labelId] (tombstone [rowId]): delete the label on Proton, then the tombstone. */
    data class ProtonDelete(val labelId: String, val rowId: Long, val name: String) {
        /** Never the group's name (2.2.10, B-117). */
        override fun toString(): String = "ProtonDelete(labelId=$labelId, rowId=$rowId, name=${SecretFields.shown(name)})"
    }

    /** A linked live group whose label Proton does not list: removed once [removableGone] agrees. */
    data class Gone(val rowId: Long, val labelId: String)

    /**
     * A group an older version left deleted on the phone (a tombstone, DELETED = 1, not linked; 2.2.10, B-111 review),
     * removed after the contact listing (ContactsSyncAdapter.removeGroupsGoneFromProton) and never sent to Proton: nothing
     * tells a deletion that reached Proton long ago from one 2.2.9 held back (it sent none while the account had no live
     * group left), so a label of the same name may be one the user kept using on Proton since, or made again. [labelId]:
     * the label Proton has under its exact name now, which keeps or gets its phone group in this sync and whose contacts
     * are brought into that group ([strays]); null when Proton has none. 2.2.9 also wrote downloaded contacts into such a
     * tombstone (findOrCreateGroup matched it by name), so its members are brought into Proton's groups before it goes.
     */
    data class LegacyTombstone(val rowId: Long, val labelId: String?)

    data class Plan(
        /** Label id to the live phone group its contacts' memberships are written to. */
        val links: Map<String, Long>,
        val records: List<Record>,
        val renames: List<PushRename>,
        val protonDeletes: List<ProtonDelete>,
        /** Tombstones (DELETED = 1) to remove as the sync adapter: nothing is left to send for them. */
        val purge: List<Long>,
        /** Labels with no phone group: a group is made for each. */
        val create: List<Label>,
        val gone: List<Gone>,
        /** Unlinked groups this app made whose name no label has any more ([legacyStale]). */
        val legacyStale: List<Long>,
        /** Tombstones an older version left, removed after the contact listing. */
        val legacyTombstones: List<LegacyTombstone> = emptyList(),
    )

    /**
     * Proton's system label names, which a contact group may not take (WebClients FORBIDDEN_LABEL_NAMES): no phone group
     * is made for such a label, and a phone name of one is never sent.
     */
    fun usableName(name: String?): Boolean =
        !name.isNullOrBlank() && name.lowercase() !in ContactsSyncAdapter.FORBIDDEN_GROUP_NAMES

    /** What a linked live group's names ask for. */
    enum class NameStep { IN_STEP, TAKE_PROTONS, SEND_PHONES }

    /**
     * [title]: the phone's name now; [synced]: the name both sides had at the last sync (null on a group linked before
     * the record existed: taken as the phone's); [protons]: the label's name now. A name changed on one side only goes to
     * the other; changed on both sides, Proton's wins; with [remoteWins], Proton's always. A phone name that is blank or a
     * system label's name is never sent: Proton's is taken instead.
     */
    fun nameStep(title: String?, synced: String?, protons: String, remoteWins: Boolean): NameStep {
        val phone = title.orEmpty()
        val last = synced ?: phone
        return when {
            phone == protons -> NameStep.IN_STEP
            phone == last -> NameStep.TAKE_PROTONS
            protons == last && !remoteWins && usableName(phone) -> NameStep.SEND_PHONES
            else -> NameStep.TAKE_PROTONS
        }
    }

    /**
     * The plan for [labels] (Proton's contact groups, read in full this sync) and [groups] (every group row of the
     * address book account, deleted ones included). [remoteWins]: every group takes Proton's side, as a Remote-to-Local
     * full re-sync's own groups do.
     */
    fun plan(labels: List<Label>, groups: List<PhoneGroup>, remoteWins: Boolean): Plan = plan(labels, groups) { remoteWins }

    /**
     * The plan for [labels] and [groups], where [takesProtons] says which phone groups take Proton's side whatever the
     * phone did to them: the linked groups a Remote-to-Local full re-sync's preparation saw as they still are (B-092,
     * FullResyncContacts.groupsTakingProtons).
     */
    fun plan(labels: List<Label>, groups: List<PhoneGroup>, takesProtons: (PhoneGroup) -> Boolean): Plan {
        val byId = labels.associateBy { it.id }
        val links = LinkedHashMap<String, Long>()
        val records = mutableListOf<Record>()
        val renames = mutableListOf<PushRename>()
        val protonDeletes = mutableListOf<ProtonDelete>()
        val purge = mutableListOf<Long>()
        val gone = mutableListOf<Gone>()
        val legacyStale = mutableListOf<Long>()
        val legacyTombstones = mutableListOf<LegacyTombstone>()
        val sorted = groups.sortedBy { it.rowId }

        // Linked groups first: their ids settle which labels are taken before any name is compared.
        for (g in sorted) {
            val labelId = g.sourceId ?: continue
            val label = byId[labelId]
            if (g.deleted) {
                when {
                    // Gone on both sides, or a Remote-to-Local re-sync's own deletion, which brings the group back from Proton.
                    label == null || takesProtons(g) -> purge += g.rowId
                    else -> protonDeletes += ProtonDelete(label.id, g.rowId, label.name)
                }
                continue
            }
            if (label == null) {
                gone += Gone(g.rowId, labelId)
                continue
            }
            // A second live group linked to the same label (should not happen) is left as it is.
            if (label.id in links) continue
            links[label.id] = g.rowId
            if (!usableName(label.name)) continue
            when (nameStep(g.title, g.syncedName, label.name, takesProtons(g))) {
                NameStep.IN_STEP ->
                    if (g.syncedName != label.name) records += Record(g.rowId, label.id, label.name, retitle = false, expectTitle = g.title)
                NameStep.TAKE_PROTONS -> records += Record(g.rowId, label.id, label.name, retitle = true, expectTitle = g.title)
                NameStep.SEND_PHONES -> renames += PushRename(g.rowId, label, g.title.orEmpty())
            }
        }

        // A label whose group the phone deleted is linked to nothing else: its deletion goes to Proton first.
        val deleting = protonDeletes.mapTo(HashSet()) { it.labelId }
        fun free(name: String?) = labels.firstOrNull { it.id !in links && it.id !in deleting && it.name == name && usableName(it.name) }

        // Live groups not linked yet: linked by their exact name.
        for (g in sorted) {
            if (g.sourceId != null || g.deleted) continue
            val label = free(g.title)
            if (label != null) {
                links[label.id] = g.rowId
                records += Record(g.rowId, label.id, label.name, retitle = false, expectTitle = g.title)
            } else if (legacyStale(g, labels)) {
                legacyStale += g.rowId
            }
        }
        // Tombstones an older version left: never sent (LegacyTombstone). Matching them to a label by name deleted, on
        // Proton and for good, a group 2.2.9 had held back from deleting and the user went on using, or one made again
        // under that name; the label of the name keeps its group, or gets one below, as Proton has it.
        for (g in sorted) {
            if (g.sourceId != null || !g.deleted) continue
            val label = labels.firstOrNull { it.id !in deleting && it.name == g.title && usableName(it.name) }
            legacyTombstones += LegacyTombstone(g.rowId, label?.id)
        }

        val create = labels.filter { it.id !in links && it.id !in deleting && usableName(it.name) }
        return Plan(links, records, renames, protonDeletes, purge, create, gone, legacyStale, legacyTombstones)
    }

    /**
     * Whether unlinked live group [g] is one this app made for a label Proton no longer has by that name: Android marks a
     * group made or changed by anyone but the sync adapter (DIRTY = 1), so a clean one came from this app's own insert
     * (which always set GROUP_VISIBLE), and no label of [labels] has its name. A group made on the phone is dirty, and
     * stays so: no write of the sync adapter clears the flag.
     */
    fun legacyStale(g: PhoneGroup, labels: List<Label>): Boolean =
        g.sourceId == null && !g.deleted && !g.dirty && g.visible && labels.none { it.name == g.title }

    /**
     * Whether a linked group whose label [labelId] Proton's label list left out may go now, asked once this sync read
     * the contact listing: only when no contact of it is still in that group ([listedLabelIds], every contact's
     * LabelIDs), and Proton does not look empty ([looksEmpty]: no contact listed while the phone has synced ones, the
     * shape RemoteDeletionGuard holds for the user's answer). One read that left labels out cannot take a group, and its
     * contacts' memberships, off the phone.
     */
    fun removableGone(labelId: String, listedLabelIds: Set<String>, looksEmpty: Boolean): Boolean =
        !looksEmpty && labelId !in listedLabelIds

    /**
     * Whether a group an older version left ([legacyStale], [LegacyTombstone]) may go now: not while Proton looks empty
     * ([looksEmpty], as for [removableGone]); only when the labels this sync read name every group the contact listing
     * names ([labelsAgree]): such a group is known by its name alone, so a label list that came back short must not take
     * it, and its contacts' memberships, off the phone; and only once each member holding an edit not sent yet has its
     * Proton groups on the phone ([editsCarried], [groupsToAdd]). Such a member does not hold the group (B-111 review,
     * 2.2.10): its upload would name the group, Proton would make a label of that old name again, the upload would link
     * the group to it, and the group would stay for good, while Proton keeps the other members in the group's new name.
     */
    fun removableLegacy(looksEmpty: Boolean, labelsAgree: Boolean, editsCarried: Boolean): Boolean =
        !looksEmpty && labelsAgree && editsCarried

    /**
     * The phone groups to add to a contact with an unsent edit before a group an older version left goes (B-111 review,
     * 2.2.10): the group this sync has ([links]) for each of its Proton groups [labelIds] (for [only] alone, when given)
     * that its row is not in ([memberOf]). Memberships are only added, never taken away, so its upload carries Proton's
     * groups as well as the edit. Fetching such a contact again instead would read as changed in both places. What is
     * lost is an unsent removal from one of those groups, the price of a one-time repair.
     */
    fun groupsToAdd(labelIds: List<String>?, links: Map<String, Long>, memberOf: Set<Long>, only: String? = null): List<Long> =
        labelIds.orEmpty().asSequence()
            .filter { only == null || it == only }
            .mapNotNull { links[it] }
            .filter { it !in memberOf }
            .distinct()
            .toList()

    /** What [websChange] writes: the phone groups a contact is to join and to leave. */
    data class WebsChange(val add: List<Long>, val remove: List<Long>)

    /**
     * The group change made on Proton since the phone last took a contact's groups ([recorded], ContactsSyncAdapter.labelKey;
     * [labelIds] now), as phone groups ([links]) the row is not in, or still in ([memberOf]). Only what differs from the record:
     * a group given or taken on the phone meanwhile is the edit's own and stays (2.2.11, B-125). Null while a label it joined has
     * no phone group this sync, unless it never gets one ([groupless]).
     */
    fun websChange(labelIds: List<String>?, recorded: String?, links: Map<String, Long>, groupless: Set<String>, memberOf: Set<Long>): WebsChange? {
        val now = labelIds.orEmpty().toSet()
        val before = recorded.orEmpty().split(',').filter { it.isNotEmpty() }.toSet()
        val joined = now - before - groupless
        if (joined.any { it !in links }) return null
        return WebsChange(
            add = joined.mapNotNull { links[it] }.filter { it !in memberOf },
            remove = (before - now).mapNotNull { links[it] }.filter { it in memberOf }
        )
    }

    /**
     * The raw contacts that belong in the phone group of label [labelId] and are not in it: those whose Proton groups
     * ([labelsOf], by raw contact) list it, less the members of its group ([inGroup]; empty while it has none). What a
     * group deleted on the phone under 2.2.9 whose label stayed on Proton left behind ([LegacyTombstone]): Android takes
     * the memberships with the group, and the records of those contacts still list the label, so nothing else fetches
     * them again.
     */
    fun strays(labelId: String, labelsOf: Map<Long, List<String>?>, inGroup: Set<Long>): Set<Long> =
        labelsOf.filterTo(LinkedHashMap()) { (raw, ids) -> raw !in inGroup && ids.orEmpty().contains(labelId) }.keys

    /** What [missingGroups] gives a contact back ([add]) and takes off with it ([remove]: groups that are gone); [whole]: nothing is missing yet. */
    class Restored(val add: Set<Long>, val remove: Set<Long>, val whole: Boolean)

    /**
     * What a contact lacks of its groups on the phone: those of its record ([recorded]), or without one (none was kept before 2.2.8)
     * those Proton lists for it now ([listed]), that have a group on the phone ([links]) it is not in ([memberOf]). In two ways:
     *  - Its account was renamed through 2.2.10 (ProtonSyncApp.moveGroups): the groups were made anew then, and its contacts named the
     *    old ones, which are none of [groupRows], every group there is. One that names such a group has lost them for certain.
     *  - It was put into a group in Proton web while the phone had 2.2.7 or older, which never heard of it; 2.2.8 and later wrote Proton's
     *    list down as the one the phone has (ContactsSyncAdapter.groupDrift), and the contact's next edit took it out on Proton. Such a
     *    group and one the user left on the phone in an edit that never got to Proton look the same: the owner chose to give it back
     *    (2026-12-22). Not with an unsent edit ([edited]), or while a contact rule keeps edits off Proton ([mayDiffer]).
     * Only ever added to. [unmade]: labels of Proton's whose group could not be made on the phone in this sync. Null where nothing is
     * missing. Pure.
     */
    fun missingGroups(
        recorded: String?, listed: String?, links: Map<String, Long>, unmade: Set<String>, memberOf: Set<Long>, groupRows: Set<Long>,
        edited: Boolean, mayDiffer: Boolean
    ): Restored? {
        val gone = memberOf - groupRows
        if (gone.isEmpty() && (edited || mayDiffer)) return null
        // A mark (STALE_GROUPS, ContactNameRepair.STALE_NAME) names no label: no record either.
        val record = recorded?.takeIf { it != STALE_GROUPS && it != ContactNameRepair.STALE_NAME }
        val labels = (record ?: listed).orEmpty().split(',').filter { it.isNotEmpty() }
        val add = labels.mapNotNullTo(LinkedHashSet()) { links[it] }.apply { removeAll(memberOf) }
        val whole = labels.none { it in unmade }
        return if (add.isEmpty() && whole) null else Restored(add, gone, whole)
    }

    /**
     * What ContactSyncEntity.serverLabels records for a contact whose phone groups a removal of an older version's group
     * left out of step (2.2.10, B-111 review): never a list of label ids, which hold letters, digits, '-', '_' and '=' only.
     * So the next sync finds Proton's groups different (ContactsSyncAdapter.groupDrift) and fetches and rewrites the
     * contact, unless it holds an unsent edit; again at every sync until a download writes it with all its groups. A
     * modify time set back would be used up by a download that could not write every group (a group not made this sync),
     * and the contact would stay out of its groups. A contact whose invented name the repair took off on Proton has a mark
     * of its own (ContactNameRepair.STALE_NAME), its groups being as they were.
     */
    const val STALE_GROUPS = "!stale"

    /**
     * The phone groups of a downloaded contact whose Proton groups are [labelIds]: [groupRowIds] those of its labels that
     * have a phone group this sync ([links]); [known] whether that is all of them, which a label read without a group
     * leaves false, as does a sync that could not read Proton's labels at all ([labelsRead]) for a contact in any group.
     * A label that has no phone group by design ([groupless]: a system label's name, or a group the phone deleted whose
     * label is still on Proton) counts as resolved.
     */
    data class Memberships(val groupRowIds: List<Long>, val known: Boolean, val resolvedLabelIds: List<String>)

    fun memberships(labelIds: List<String>?, links: Map<String, Long>, labelsRead: Boolean, groupless: Set<String>): Memberships {
        val ids = labelIds.orEmpty()
        val resolved = if (labelsRead) ids.filter { it in links || it in groupless } else emptyList()
        return Memberships(resolved.mapNotNull { links[it] }, known = resolved.size == ids.size, resolved)
    }

    /**
     * What a download writes as the groups of a contact ([Memberships]) and what it records as Proton's groups for it
     * (ContactSyncEntity.serverLabels, B-110). Known: its groups, and Proton's list. Not known, into an existing row
     * ([newRow] false): the row keeps the memberships it has (null), and the record stays [recorded], so a later sync with
     * every group at hand writes them; through 2.2.9 a sync that could not read the labels wrote such a contact without
     * any group and recorded Proton's list, so the phone lost its groups for good and its next upload took them off
     * Proton too. Not known, as a new row: the groups at hand, recorded as just those, so a later sync adds the others.
     */
    fun membershipWrite(m: Memberships, labelIds: List<String>?, newRow: Boolean, recorded: String?): Pair<List<Long>?, String?> = when {
        m.known -> m.groupRowIds to ContactsSyncAdapter.labelKey(labelIds)
        !newRow -> null to recorded
        else -> m.groupRowIds to ContactsSyncAdapter.labelKey(m.resolvedLabelIds)
    }

    /**
     * The groups a download writes for a contact on the phone: [wanted], Proton's, and those of [phoneOnly], made on this phone and
     * not on Proton, it is in ([memberOf]). On a plan without contact groups (Code 2027) such a group stays on the phone, and through
     * 2.2.10 a contact changed in Proton web left it (2.2.11, B-125). Null, which leaves the memberships as they are, where [wanted]
     * is or they cannot be read.
     */
    fun withPhoneOnly(wanted: List<Long>?, phoneOnly: Set<Long>, memberOf: () -> Set<Long>?): List<Long>? =
        if (wanted == null || phoneOnly.isEmpty()) wanted else memberOf()?.let { wanted + (it.intersect(phoneOnly) - wanted.toSet()) }

    /**
     * The group name an upload puts into a contact's CATEGORIES: Proton maps those to labels by name. A linked group
     * whose new phone name has not reached Proton yet ([syncedName] still the label's name) names the label as Proton
     * has it, so an upload in between does not make a second label of the new name; any other group, its own [title].
     */
    fun categoryName(title: String?, sourceId: String?, syncedName: String?): String? =
        if (sourceId != null && !syncedName.isNullOrEmpty()) syncedName else title
}
