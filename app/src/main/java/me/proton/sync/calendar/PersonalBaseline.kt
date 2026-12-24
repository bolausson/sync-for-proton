package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.api.models.EventNotification

/**
 * This member's own part of an event as the phone and Proton last agreed on it: the event's reminder rows, its colour, and
 * whether Proton's reminders were the calendar's defaults then (2.2.10, from the second round's review of the invitation's
 * personal part, F1).
 *
 * Proton keeps a member's reminders and colour per event apart from the event (its personal part), and a change of them on
 * Proton moves only the event's ModifyTime, never the LastEditTime the download compares (CalendarEventDetail.modifyTime).
 * So the phone kept its old reminders and colour when they changed on Proton web or Proton's apps (the backfill fills only
 * rows without reminders, and a colour is never cleared), and an upload sent the phone's copy back over them: an
 * invitation's upload with every answer (the first 2.2.10 round), an organiser's update since 1.6.25 (its personal part
 * always goes, as the update resets the reminders). Proton's own clients send the personal part with an answer only when
 * they mean to change it (web getChangePartstatActions; Proton's Android calendar, UpdateParticipationStatusUseCase: "if
 * null, we don't update personal part"), and their copy of it is Proton's own.
 *
 * So the mapping records it ([encode], CalendarEventSyncEntity.personalBaseline) right after a sync wrote or sent this part
 * of the event, in Proton's Type 0 calendars ([recorded]), the only ones the app uploads to; null on rows synced before
 * 2.2.10 ("not known"), which get one at their next unchanged download ([firstRecord]). After an organiser's upload whose
 * personal part Proton did not take it is [UNSAVED] ([afterPush]): the phone's part is the user's then, and Proton's is its
 * old one or the update's reset. With it:
 *  - an invitation's upload sends the personal part only for a change made on the phone ([remindersEdited], [colorEdited]),
 *    and what the phone did not change as Proton holds it now (InviteePersonalPart);
 *  - an organiser's reminders that are still the inherited defaults go up as the defaults ([keepsInheriting]), so a change
 *    of the calendar's defaults no longer pins the old ones on the event at its next edit on the phone;
 *  - the download brings Proton's change of this part down, each of the two parts only while the phone has not changed it
 *    since ([refresh]), and the backfill never fills a row whose reminders the phone removed since ([allowsBackfill]).
 * On an invitation synced before 2.2.10 the phone's reminders can be the user's own, which those versions never sent, or older
 * than Proton's: nothing tells which ([firstRecord]). Such a record says so ([Decoded.apart]), and neither side's go to the
 * other until one of them changes.
 * For an invitation the record also holds this account's answer as both sides last had it ([withAnswer], 2.2.12): an answer
 * given in Proton web moves no LastEditTime either, so the phone may show an older one, which went up with any change of the
 * invitation made on the phone and took the newer one back ([answerIsSynced]).
 * A colour gone from the row is no change of the phone's: calendar apps drop the column on some edits, and the download never
 * clears one (CalendarMapper). Pure, so it is tested without a device.
 */
internal object PersonalBaseline {

    /**
     * The phone's own part of an event: its reminder rows as [remindersText] writes them, and its colour as the upload sends
     * it ([colorOf]: the nearest of Proton's colours, null for none).
     */
    data class State(val reminders: String, val color: String?)

    private const val SEPARATOR = "|"
    private const val INHERITS = "i"

    /** The answers a user gives, as ATTENDEE_STATUS. */
    private val DECIDED = setOf(
        CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED, CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED, CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE
    )

    /**
     * The record after an organiser's upload whose personal part Proton did not take ([afterPush]): no reminder rows ever read
     * so, so the phone's reminders always differ from it, as after a change made on the phone. Its next upload sends the
     * phone's part again, the download never writes over it, and the backfill never fills it.
     */
    const val UNSAVED = "?"

    /** Whether events of a calendar of Proton's [calendarType] get a record: Type 0, the only one the app uploads to. */
    fun recorded(calendarType: Int): Boolean = calendarType == 0

    /**
     * Reminder rows (minutes before the start, CalendarContract method) as the upload sends them: 0 for an email, 1 for any
     * other method (CalendarSyncAdapter.buildIcalParts), with the minutes; each once, in a fixed order.
     */
    fun remindersText(rows: Collection<Pair<Int, Int>>): String =
        rows.map { (minutes, method) -> "${if (method == CalendarContract.Reminders.METHOD_EMAIL) 0 else 1}:$minutes" }
            .distinct().sorted().joinToString(",")

    /**
     * Proton's reminders as the download writes them into rows (CalendarMapper: the same minutes, an email for type 0, an
     * alert otherwise), in [remindersText]'s form; one whose trigger does not convert is left out, as the download leaves it.
     */
    fun remindersText(notifications: List<EventNotification>): String =
        notifications.mapNotNull { n ->
            ReminderTriggers.minutesBefore(n.trigger)?.let { "${if (n.type == 0) 0 else 1}:$it" }
        }.distinct().sorted().joinToString(",")

    /** A [remindersText] back as reminders, for the phone's rows alone. */
    private fun notificationsOf(text: String): List<EventNotification> = text.split(',').filter { it.isNotEmpty() }.map { one ->
        val (type, minutes) = one.split(':')
        EventNotification(type = type.toInt(), trigger = ReminderTriggers.of(minutes.toInt(), allDay = false))
    }

    /** The colour of a row's EVENT_COLOR ([argb]) as the upload sends it: the nearest of Proton's colours, null for none. */
    fun colorOf(argb: Int?): String? = argb?.let { ProtonColors.nearestAccentHex(it) }

    /** Proton's colour ("#RRGGBB") in [colorOf]'s form, so the two compare; null for none or a value that does not read. */
    fun colorOf(hex: String?): String? {
        val digits = hex?.trim()?.removePrefix("#") ?: return null
        if (digits.length != 6 && digits.length != 8) return null
        return digits.toLongOrNull(16)?.let { ProtonColors.nearestAccentHex(it.toInt()) }
    }

    /** The phone's part of an event from its reminder rows and EVENT_COLOR ([argb], null for none). */
    fun state(rows: Collection<Pair<Int, Int>>, argb: Int?): State = State(remindersText(rows), colorOf(argb))

    /** The record: [state], and whether Proton's reminders were the calendar's defaults ([inherits]). */
    fun encode(state: State, inherits: Boolean): String = encode(state, inherits, apart = null, answer = null)

    private fun encode(state: State, inherits: Boolean, apart: String?, answer: String?): String =
        state.reminders + SEPARATOR + (state.color ?: "") + SEPARATOR + (if (inherits) INHERITS else "") +
            (if (apart == null && answer == null) "" else SEPARATOR + apart.orEmpty()) + (if (answer == null) "" else SEPARATOR + answer)

    /**
     * [apart]: Proton's reminders ([protonsText]) when the phone's were found to be others ([firstRecord]); null where the two agreed.
     * [answer]: this account's answer to the invitation as both sides last had it ([answerText]); null where that is not known.
     */
    private class Decoded(val reminders: String, val color: String?, val inherits: Boolean, val apart: String?, val answer: String?)

    private fun decode(baseline: String): Decoded {
        val parts = baseline.split(SEPARATOR)
        return Decoded(parts[0], parts.getOrNull(1)?.ifEmpty { null }, parts.getOrNull(2) == INHERITS, parts.getOrNull(3)?.ifEmpty { null }, parts.getOrNull(4)?.ifEmpty { null })
    }

    /**
     * This account's answer to an invitation as the phone's attendee rows have it, for the record: the ATTENDEE_STATUS of every
     * row of its own addresses ([statuses]; calendar apps keep one beside the one from Proton's list), whatever their order.
     * Null without a row.
     */
    fun answerText(statuses: Collection<Int>): String? = statuses.sorted().joinToString(",").ifEmpty { null }

    /**
     * The record with [answer] ([answerText]), or without one (null), which reads as "not known". Only ever the answer both sides
     * have at that moment: what is recorded here is not sent again. No record takes none.
     */
    fun withAnswer(baseline: String?, answer: String?): String? =
        if (baseline == null || baseline == UNSAVED) baseline else decode(baseline).let { encode(State(it.reminders, it.color), it.inherits, it.apart, answer) }

    /** Whether the record knows this account's answer ([withAnswer]). */
    fun hasAnswer(baseline: String?): Boolean = baseline != null && decode(baseline).answer.let { it != null && it != UNDER_WAY }

    /** In the place of the answer while one goes up ([underWay]). */
    private const val UNDER_WAY = "?"

    /**
     * The record while an answer goes up: which one both sides have is not known until Proton's answer to that arrives, but one was given here, so a
     * record without any, as versions up to 2.2.12 left, is another thing ([overEverySpelling]).
     */
    fun underWay(baseline: String?): String? = withAnswer(baseline, UNDER_WAY)

    /**
     * Whether the answer the phone has ([answer]) is the one both sides last had, so that the change going up is another one: of
     * the reminders or colour ([phone]). Where neither explains why the invitation goes up the user may have given the same
     * answer again, over one from Proton web, and it counts as theirs. False where the record does not know the answer.
     */
    fun answerIsSynced(baseline: String?, answer: String?, phone: State): Boolean =
        hasAnswer(baseline) && decode(baseline!!).answer == answer && (remindersEdited(baseline, phone) || colorEdited(baseline, phone))

    /**
     * Whether the answer the phone has ([answer], [answerText]) was given there since the last sync: another one than both sides last had
     * (2.2.13, B-126). Null where either is not known.
     */
    fun answerGiven(baseline: String?, answer: String?): Boolean? =
        if (answer == null || !hasAnswer(baseline)) null else decode(baseline!!).answer != answer

    /** The ATTENDEE_STATUS values both sides last had for this account ([answerText]); null where that is not known. */
    fun recordedAnswer(baseline: String?): Set<Int>? =
        if (!hasAnswer(baseline)) null else decode(baseline!!).answer!!.split(',').mapNotNullTo(HashSet()) { it.toIntOrNull() }

    /**
     * The record with this account's answer over every row of its own, where a version up to 2.2.12 wrote it: over the addresses as the
     * account writes them ([exact], their ATTENDEE_STATUS), without those in another spelling ([others]), which it took for another guest's.
     * These count as unchanged. Where the exact ones are too and neither the reminders nor the colour ([phone]) say why the invitation goes
     * up, it may be one of these that was changed: the answer reads as not known then. Any other record as it is. (2.2.13)
     */
    fun overEverySpelling(baseline: String?, exact: Collection<Int>, others: Collection<Int>, phone: State?): String? {
        if (others.isEmpty() || baseline == null || baseline == UNSAVED) return baseline
        val explained = phone != null && (remindersEdited(baseline, phone) || colorEdited(baseline, phone))
        // None recorded, as those versions could not: an answer is on such a row alone, and the reminder or colour is what goes up.
        if (!hasAnswer(baseline)) {
            val older = decode(baseline).answer == null && explained && exact.none { it in DECIDED }
            return if (older) withAnswer(baseline, answerText(exact + others)) else baseline
        }
        val recorded = decode(baseline).answer!!.split(',').mapNotNull { it.toIntOrNull() }
        if (recorded.size != exact.size) return baseline
        return withAnswer(baseline, if (recorded.sorted() == exact.sorted() && !explained) null else answerText(recorded + others))
    }

    /** Proton's reminders for [Decoded.apart]: the calendar's defaults, whatever those are ([inherits]), or its own list. */
    private fun protonsText(reminders: List<EventNotification>?, inherits: Boolean): String =
        if (inherits) INHERITS else "=" + remindersText(reminders.orEmpty())

    /** Whether the phone's reminders ([current]) changed since the [baseline]; never without one ("not known"). */
    fun remindersEdited(baseline: String?, current: State): Boolean =
        baseline != null && decode(baseline).reminders != current.reminders

    /**
     * Whether the phone's colour ([current]) changed to another one since the [baseline]; never without one. A colour gone
     * from the row is not counted: calendar apps drop the column on some edits, and Proton's would be cleared for it.
     */
    fun colorEdited(baseline: String?, current: State): Boolean =
        baseline != null && current.color != null && current.color != decode(baseline).color

    /**
     * Whether an upload sends the phone's reminders as the calendar's defaults (null) whatever the defaults are now: Proton's
     * were the defaults at the [baseline], and the phone's ([current]) are still the rows written for them. Comparing them
     * with the calendar's current defaults instead pinned the old ones on the event once the defaults changed.
     */
    fun keepsInheriting(baseline: String?, current: State): Boolean =
        baseline != null && decode(baseline).let { it.inherits && it.reminders == current.reminders }

    /**
     * Whether the backfill may give a row that has no reminder rows the calendar's defaults: not when the [baseline] says it
     * had reminders at the last sync, as the phone has removed them since, and that removal is the user's, sent or not.
     */
    fun allowsBackfill(baseline: String?): Boolean = baseline == null || decode(baseline).reminders.isEmpty()

    /** The [baseline] once the backfill wrote [written] into the row: its colour as it was, Proton's state now ([inherits]). */
    fun afterBackfill(baseline: String, written: List<EventNotification>, inherits: Boolean): String =
        decode(baseline).let { encode(State(remindersText(written), it.color), inherits, apart = null, answer = it.answer) }

    /** Whether Proton's reminders for an event are the calendar's defaults: no list of its own ([protonList]) and no mark. */
    fun inheritsAfterDownload(protonList: List<EventNotification>?, cleared: Boolean): Boolean = protonList == null && !cleared

    /**
     * The first record of a clean row that has none (synced before 2.2.10), read from the row ([phone]) at an unchanged
     * download: its reminders count as the inherited defaults only when Proton's are the defaults ([inherits]) and the row
     * has exactly the reminders they amount to ([protonReminders], ClearedReminders.effective). A row that differs may hold
     * an older copy, or a change of the phone's own that never reached Proton, and sending it as the defaults would drop it.
     *
     * The user's own events went up with their reminders under those versions (but for July to September 2026, 1.6.25 to
     * 1.10.57), so there Proton's are the newer ones, and come down with its next change. An [invitation]'s never did
     * (InviteePersonalPart): the two are recorded as apart. Taken as agreed, the reminder the user had set for a meeting gave way
     * to the calendar's default as soon as a guest answered (review finding K1-1). Not where the phone has just the calendar's
     * [defaults], which the app wrote itself, and Proton a list of its own with a reminder in it: that was set there, and comes
     * down (CAL-UPG-1, [firstLook]). Beside an empty list of Proton's the defaults are the user's own too, as the app writes none
     * for one: an invitation from another Proton account comes with it.
     *
     * An own event [withGuests] is as an invitation where the phone's reminders are neither Proton's nor the calendar's defaults (2.2.13,
     * B-126): 1.6.25 to 1.10.57 sent them before the event's update, which reset them on Proton, so Proton's are not the newer ones, and
     * gave the meeting's reminder up for the default as soon as a guest answered. Without guests nothing but the user changes the event.
     *
     * Null for either whose calendar's defaults could not be read this time ([defaultsKnown] false): nothing tells the
     * app's own reminder from the user's then, and the record is made once.
     */
    fun firstRecord(
        phone: State,
        protonReminders: List<EventNotification>?,
        inherits: Boolean,
        invitation: Boolean,
        defaults: List<EventNotification>?,
        defaultsKnown: Boolean,
        withGuests: Boolean = false
    ): String? {
        val same = isAsWritten(phone, protonReminders)
        if (!defaultsKnown && (invitation || withGuests && !same)) return null
        val asWritten = !inherits && !protonReminders.isNullOrEmpty() && isAsWritten(phone, defaults)
        val own = !invitation && withGuests && phone.reminders.isNotEmpty() && !isAsWritten(phone, defaults)
        val apart = if ((invitation || own) && !same && !asWritten) protonsText(protonReminders, inherits) else null
        return encode(phone, inherits && protonReminders != null && same, apart, answer = null)
    }

    /** What the first look at a row without a record leaves: its [record], and what it writes into the row at once ([refresh]). */
    class FirstLook(val record: String?, val refresh: Refresh?)

    /**
     * The first look at a clean row that has no record ([firstRecord]). For an [invitation] Proton's reminders come down with it
     * where the record does not hold the phone's apart from them: the look counts the event's last change as seen, so left for
     * the next one, a reminder set in Proton web came only once the event changed again (second check, CAL-D-1). The colour
     * stays as it is, and so do the user's own events, whose reminders those versions sent.
     */
    fun firstLook(
        phone: State,
        protonReminders: List<EventNotification>?,
        inherits: Boolean,
        invitation: Boolean,
        defaults: List<EventNotification>?,
        defaultsKnown: Boolean,
        withGuests: Boolean = false
    ): FirstLook {
        val record = firstRecord(phone, protonReminders, inherits, invitation, defaults, defaultsKnown, withGuests)
        val now = if (invitation || missedWeeks(record, protonReminders)) {
            refresh(record, phone, protonReminders, protonColor = null, inherits, moved = false)?.takeIf { it.reminders != null }
        } else weeksBeside(null, phone, protonReminders)?.let { list ->
            // An own event whose reminders differ: they wait for its next change on Proton, but for the weeks, which the phone's next
            // edit would take off there.
            firstRecord(phone.copy(reminders = remindersText(list)), protonReminders, inherits, invitation, defaults, defaultsKnown, withGuests)?.let { Refresh(list, null, it) }
        }
        return FirstLook(now?.baseline ?: record, now)
    }

    /**
     * The record after this member's personal part went up: the phone's part ([phone]) once Proton took it ([saved]), with
     * [sent] telling whether its reminders went as the defaults. When Proton did not take it, an organiser's upload
     * ([organiser]: its update may have reset Proton's part) records [UNSAVED], and an invitation's keeps the one [before],
     * from which its next upload tells again what the phone changed. Where only the colour was the phone's own
     * ([remindersFromPhone] false), Proton's reminders went back as they were, and the record of the reminders stays: taken as
     * agreed, ones recorded as apart gave way to the calendar's defaults at the next sync (review finding CAL-UPG-2).
     */
    fun afterPush(
        before: String?,
        phone: State,
        sent: List<EventNotification>?,
        saved: Boolean,
        organiser: Boolean,
        remindersFromPhone: Boolean = true
    ): String? =
        when {
            saved && !remindersFromPhone && before != null && before != UNSAVED ->
                decode(before).let { encode(State(it.reminders, phone.color), it.inherits, it.apart, it.answer) }
            saved -> encode(phone, inherits = sent == null, apart = null, answer = before?.let { decode(it).answer })
            organiser -> UNSAVED
            else -> before
        }

    /** Whether [baseline] is of an event that has the calendar's default reminders. */
    fun inherits(baseline: String): Boolean = baseline != UNSAVED && decode(baseline).inherits

    /**
     * Whether the calendar's defaults changed since the [baseline] for an event that inherits them ([inherits], and
     * [protonReminders]: the defaults as they are now, null when not known or there are none): such a change moves no
     * ModifyTime of the event, so the download looks at its reminders for it too.
     */
    fun defaultsMoved(baseline: String?, protonReminders: List<EventNotification>?, inherits: Boolean): Boolean {
        if (baseline == null || baseline == UNSAVED || !inherits || protonReminders == null) return false
        val before = decode(baseline)
        val now = remindersText(protonReminders)
        return before.inherits && now.isNotEmpty() && now != before.reminders
    }

    /**
     * Whether the [baseline] was written by a version before 2.2.11, which could not read a reminder in weeks, and Proton's have
     * one: the phone never got it, and an edit there would delete it on Proton (B-126). It has Proton's reminders of now but for
     * those in weeks, as the agreed ones or as the ones they are apart from. Not a reminder the phone took away: that went up.
     */
    fun missedWeeks(baseline: String?, protonReminders: List<EventNotification>?): Boolean {
        if (baseline == null || baseline == UNSAVED || protonReminders.orEmpty().none { ReminderTriggers.inWeeks(it.trigger) }) return false
        val then = ReminderTriggers.withoutWeeks(protonReminders)
        val record = decode(baseline)
        if (record.apart != null) return record.apart == protonsText(then, inherits = false)
        // Where weeks are all Proton has, those versions could read none of its reminders, and kept and recorded the row's old ones.
        return record.reminders == remindersText(then.orEmpty()) ||
            then.isNullOrEmpty() && record.reminders.split(',').none { it in remindersText(protonReminders.orEmpty()).split(',') }
    }

    /**
     * The [phone]'s own reminders with the weeks Proton holds that it never saw, for an own event whose edit waits for its upload,
     * which sends the phone's whole list; null where there are none. Without a [baseline] the row is from before 2.2.10, and no
     * version since has shown it Proton's.
     */
    fun weeksBeside(baseline: String?, phone: State, protonReminders: List<EventNotification>?): List<EventNotification>? {
        if (baseline != null && (!missedWeeks(baseline, protonReminders) || decode(baseline).apart != null)) return null
        return weeksNotIn(phone.reminders, protonReminders).takeIf { it.isNotEmpty() }?.let { notificationsOf(phone.reminders) + it }
    }

    /**
     * The record once [weeksBeside] are in the row: Proton's reminders as they are now, so they come once, and one the user takes off
     * again before the upload stays off. Without a [baseline] the phone's part is the user's ([UNSAVED]).
     */
    fun withWeeks(baseline: String?, protonReminders: List<EventNotification>?, inherits: Boolean): String =
        if (baseline == null) UNSAVED else encode(State(remindersText(protonReminders.orEmpty()), decode(baseline).color), inherits)

    /** Whether the [phone]'s reminders are Proton's but for those in weeks, which no version before 2.2.11 could read. */
    fun lacksOnlyWeeks(phone: State?, protonReminders: List<EventNotification>?): Boolean =
        phone != null && weeksNotIn(phone.reminders, protonReminders).isNotEmpty() &&
            phone.reminders == remindersText(ReminderTriggers.withoutWeeks(protonReminders).orEmpty())

    /** The reminders in weeks of [protonReminders] that [reminders] (a [remindersText]) does not have. */
    private fun weeksNotIn(reminders: String, protonReminders: List<EventNotification>?): List<EventNotification> =
        protonReminders.orEmpty().filter { ReminderTriggers.inWeeks(it.trigger) && remindersText(listOf(it)) !in reminders.split(',') }

    /** Whether the [phone]'s reminders are the rows a download made of [list], this version or one before 2.2.11 (without the weeks). */
    private fun isAsWritten(phone: State, list: List<EventNotification>?): Boolean =
        phone.reminders == remindersText(list.orEmpty()) || phone.reminders == remindersText(ReminderTriggers.withoutWeeks(list).orEmpty())

    /**
     * What a download writes of this member's part ([refresh]): [reminders] and [color] (null: left as they are) and the
     * record afterwards ([baseline]).
     */
    class Refresh(val reminders: List<EventNotification>?, val color: String?, val baseline: String)

    /**
     * Proton's change of this member's part for a row the download did not write it into: each of the two parts only while
     * the phone's ([current], null when it could not be read) is still the [baseline]'s, as a change made on the phone since
     * is the user's, sent or not. Null when nothing can be learnt: no record, the record [UNSAVED], or both parts changed on
     * the phone. Proton's reminders ([protonReminders]: its list, none for the mark of cleared reminders, or the calendar's
     * defaults; null when that is not known or there are none, which leaves the rows alone) are written when they differ, and
     * Proton's colour ([protonColor]) when it has one that differs (none never clears the row's, as in CalendarMapper); a list
     * none of whose triggers converts is left alone, as the download leaves it. Reminders recorded as apart ([firstRecord])
     * count as the phone's own while Proton's are still the ones of then. [moved]: Proton's part changed since the record was
     * made; else a reminder in weeks it lacks is one a version before 2.2.11 could not read. The record then has Proton's part for what
     * the phone did not change ([inherits]: Proton's reminders are the defaults) and the old record's for what it did.
     */
    fun refresh(
        baseline: String?,
        current: State?,
        protonReminders: List<EventNotification>?,
        protonColor: String?,
        inherits: Boolean,
        moved: Boolean = true
    ): Refresh? {
        // What an older version could not read: a week the phone never saw (missedWeeks). Not where Proton's change is new.
        val missed = !moved && missedWeeks(baseline, protonReminders)
        if (baseline == null || baseline == UNSAVED || current == null) return null
        val before = decode(baseline)
        val apart = before.apart != null && (missed || before.apart == protonsText(protonReminders, inherits))
        val remindersOwn = before.reminders != current.reminders || apart
        val colorOwn = current.color != null && current.color != before.color
        if (remindersOwn && colorOwn && !missed) return null
        val unseen = if (missed) protonReminders.orEmpty().filter { ReminderTriggers.inWeeks(it.trigger) } else emptyList()
        // Changed on the phone since: the user's stay, with the week they never saw beside them.
        val reminders = if (remindersOwn) weeksNotIn(current.reminders, unseen).takeIf { it.isNotEmpty() && !apart }?.let { notificationsOf(current.reminders) + it } else protonReminders?.takeIf { list ->
            val text = remindersText(list)
            (list.isEmpty() || text.isNotEmpty()) && text != current.reminders
        }
        val protonState = colorOf(protonColor)
        val color = if (colorOwn) null else protonColor?.trim()?.takeIf { protonState != null && protonState != current.color }
        val record = encode(
            State(
                reminders = when {
                    // Proton's own list, not the old one with the weeks: the user may have added the same week by hand.
                    remindersOwn && !apart && missed -> remindersText(protonReminders.orEmpty())
                    remindersOwn -> before.reminders
                    reminders != null -> remindersText(reminders)
                    else -> current.reminders
                },
                color = when {
                    colorOwn -> before.color
                    color != null -> protonState
                    else -> current.color
                }
            ),
            inherits = if (remindersOwn && (apart || !missed)) before.inherits else inherits,
            apart = if (!remindersOwn) null else if (apart) protonsText(protonReminders, inherits) else before.apart,
            answer = before.answer
        )
        return Refresh(reminders, color, record)
    }

    /** The record's state for the debug build's event-cache verb: never a value, only whether the phone's part matches. */
    fun describe(baseline: String?, current: State?): String = when {
        baseline == null -> "not recorded (synced before 2.2.10, or not in a calendar the app uploads to: an answer goes alone)"
        baseline == UNSAVED -> "not saved (Proton did not take the last one: the next upload sends the phone's)"
        current == null -> "recorded (the phone's reminders or colour could not be read)"
        else -> "recorded (" + listOfNotNull(
            "reminders changed on this phone".takeIf { remindersEdited(baseline, current) },
            "colour changed on this phone".takeIf { colorEdited(baseline, current) }
        ).ifEmpty { listOf("the phone's reminders and colour match it") }.joinToString(", ") +
            (if (decode(baseline).inherits) "; Proton's reminders were the calendar's defaults" else "") +
            (if (decode(baseline).apart != null) "; the phone's reminders are others than Proton's since before 2.2.10, and stay" else "") + ")"
    }
}
