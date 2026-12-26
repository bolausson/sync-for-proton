package me.proton.sync.settings

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.text.NumberFormat
import java.util.Locale
import me.proton.sync.Plurals
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.databinding.ActivityBackupSettingsBinding
import me.proton.sync.databinding.ActivityContactFilterRuleEditorBinding
import me.proton.sync.databinding.ActivityContactFilterRulesBinding
import me.proton.sync.databinding.ActivityLicencesBinding
import me.proton.sync.databinding.ActivityLogViewerBinding
import me.proton.sync.databinding.ActivityLoginBinding
import me.proton.sync.databinding.ActivityRecoveryBinding
import me.proton.sync.databinding.ActivitySettingsBinding
import me.proton.sync.databinding.ActivitySetupGuideBinding
import me.proton.sync.databinding.ItemGuideAccountBinding
import me.proton.sync.databinding.SettingsAccountCardBinding
import me.proton.sync.databinding.SettingsOverviewCardBinding

/**
 * Debug builds' word-breaks verb (tools/debug/sync-debug.sh word-breaks, through SyncSettingsActivity.handleDebugCommand;
 * 2.2.10, B-032): the app's screens in every language of the app, laid out off screen at this phone's width, font size
 * and theme, and every line that ends inside a word between two letters with no hyphen. In a view that hyphenates (the
 * buttons, the overview's tiles and counts, a wrapped toolbar title) that is a word Android has no break point for: no
 * hyphenation rules for its language on this version, or a hyphen in it, and no soft hyphen ([SoftHyphens]). In a view
 * that does not, any word wider than its line splits so.
 *
 * Laid out: the overview with one account card open and its advanced part shown, the log viewer, the contact filter
 * list with its removal question, the rule editor ("Edit rule", its choices as the screen lets them wrap), the backup
 * settings, the sign-in screen, the licences' title and the recovery screen. Each text view gets the language as its text
 * locale, as a screen in that language has it. Logs one line per split word (the screen, the view's id, the word with "|" where it
 * splits: the app's own labels, never anything a user typed), a line per language and a summary. Writes nothing and
 * opens nothing; one language per turn of the main thread.
 *
 * Since the labels hyphenate (2.2.10, B-032, Widget.SyncForProton.Label), the screens are laid out as narrow as they get
 * ([showEveryLabel]): the rows and lines a screen shows only in some states are shown (the card's custom range, its held
 * events' rows and its header's warning lines; the filter list's empty state and kept row; the overview's first-run
 * screen as a screen of its own, settings_empty), and a row's value the screen sets in code gets the longest text the
 * language has for it, measured in its view's paint, which narrows the row's title beside it most. Then every other
 * text such a view can show is laid out in it, one at a time, and that view checked again ([Inflated.others]): the
 * overview's title in each of its five states (the layout's own, "Everything's synced", first), each value's other
 * texts, each form of a plural, and the Language row with the language's own name ([AppLanguages]) after "Auto". A
 * value that is the user's own (the account's display name, the default calendar) stays empty.
 *
 * The buttons get the check every screen gives them (SoftHyphenViews), which shows a label without its soft hyphens
 * until a word needs them, as the frames it would skip on screen would. The pixels a soft hyphen adds to its word in a
 * view's paint (its letter spacing, which Android gives it as a letter) are logged too: per language for the labels
 * shown without them and those shown with them, and a line for each view where they show, a word needing them, at two
 * pixels or more each.
 */
internal object WordBreakDebug {
    private const val TAG = "DebugCommand"

    /** A soft hyphen that adds this many pixels or more to its word is logged with its view. */
    private const val SHOWN_PX = 2f

    /** A screen by the name the log gives it, inflated in one language when [inflate] is called. */
    private class Screen(val name: String, val inflate: () -> Inflated)

    /**
     * A screen's tree as [Screen.inflate] sets it up, and the other texts some of its views can show: each one laid out in
     * its view after the tree as it is, one at a time, and that view checked again.
     */
    private class Inflated(val root: View, val others: List<Pair<TextView, List<CharSequence>>> = emptyList())

    /** Counts that pick every plural form the app's languages have (one, two, few, many, other), as [showEveryLabel] uses. */
    private val COUNTS = listOf(1, 2, 3, 5, 7, 11, 12, 20, 21, 22, 101, 102)

    /**
     * The split words found so far: in views that hyphenate (B-032), and in views that do not. And the labels with soft
     * hyphens: shown without them ([held]), with the most pixels one would add, and shown with them ([shown]), likewise.
     */
    private class Totals(
        var hyphenating: Int = 0,
        var plain: Int = 0,
        var held: Int = 0,
        var heldPx: Float = 0f,
        var shown: Int = 0,
        var shownPx: Float = 0f,
    ) {
        fun add(other: Totals) {
            hyphenating += other.hyphenating
            plain += other.plain
            held += other.held
            heldPx = maxOf(heldPx, other.heldPx)
            shown += other.shown
            shownPx = maxOf(shownPx, other.shownPx)
        }

        /** The soft hyphen counts, as the per language lines and the summary give them. */
        fun hyphens(): String =
            "labels with soft hyphens: $held shown without them (one would add up to ${"%.1f".format(Locale.ROOT, heldPx)} px), " +
                "$shown with them (up to ${"%.1f".format(Locale.ROOT, shownPx)} px each)"
    }

    fun run(activity: AppCompatActivity) {
        val width = activity.resources.displayMetrics.widthPixels
        SyncLog.i(
            TAG,
            "word_breaks: every screen in every language, $width px wide, font scale " +
                "${activity.resources.configuration.fontScale}, Android ${Build.VERSION.SDK_INT}",
        )
        val handler = Handler(Looper.getMainLooper())
        val totals = Totals()
        val started = SystemClock.elapsedRealtime()
        val languages = RuleEditorDebug.LANGUAGES
        fun step(index: Int) {
            if (activity.isFinishing || activity.isDestroyed) {
                SyncLog.w(TAG, "word_breaks: the settings screen closed after $index languages")
                return
            }
            if (index == languages.size) {
                SyncLog.i(
                    TAG,
                    "word_breaks: ${languages.size} languages in ${SystemClock.elapsedRealtime() - started} ms: " +
                        "${totals.hyphenating} words split between letters in views that hyphenate, " +
                        "${totals.plain} in views that do not; ${totals.hyphens()}",
                )
                return
            }
            try {
                measure(activity, languages[index], width, totals)
            } catch (e: Exception) {
                SyncLog.w(TAG, "word_breaks ${languages[index]}: could not lay the screens out: ${e.javaClass.simpleName}")
            }
            handler.post { step(index + 1) }
        }
        step(0)
    }

    /** Every screen in [language]: its split words and its soft hyphens logged, and counted in [totals]. */
    private fun measure(activity: AppCompatActivity, language: String, width: Int, totals: Totals) {
        val locale = Locale.forLanguageTag(language)
        val config = Configuration(activity.resources.configuration).apply { setLocale(locale) }
        val themed = ContextThemeWrapper(activity.createConfigurationContext(config), R.style.Theme_SyncForProton)
        val found = Totals()
        for (screen in screens(LayoutInflater.from(themed), themed, language)) {
            val inflated = try {
                screen.inflate().also { inflated ->
                    val root = inflated.root
                    forEachText(root) { it.textLocales = LocaleList(locale) }
                    // As every screen's buttons get it (SoftHyphenViews.screens).
                    SoftHyphenViews.showWhenNeededIn(root)
                    layOut(root, width)
                }
            } catch (e: Exception) {
                SyncLog.w(TAG, "word_breaks $language ${screen.name}: could not lay it out: ${e.javaClass.simpleName}")
                continue
            }
            val root = inflated.root
            forEachText(root) { view -> check(view, "$language ${screen.name}/${idName(view)}", found) }
            try {
                for ((view, texts) in inflated.others) {
                    val first = view.text
                    for (text in texts) {
                        if (text.toString() == first.toString()) continue
                        view.text = text
                        layOut(root, width)
                        check(view, "$language ${screen.name}/${idName(view)}", found)
                    }
                    view.text = first
                }
            } catch (e: Exception) {
                SyncLog.w(TAG, "word_breaks $language ${screen.name}: could not lay its other texts out: ${e.javaClass.simpleName}")
            }
        }
        totals.add(found)
        SyncLog.i(
            TAG,
            "word_breaks $language: ${found.hyphenating} split in views that hyphenate, ${found.plain} in views that do " +
                "not; ${found.hyphens()}",
        )
    }

    /**
     * Logs each word [view] splits between two letters with no hyphen, as [where], counted in [found] by whether the view
     * hyphenates, and counts its soft hyphens ([countHyphens]). A view that is not shown, or has no layout, is skipped.
     */
    private fun check(view: TextView, where: String, found: Totals) {
        val layout = view.layout
        if (layout == null || !shown(view)) return
        val hyphenates = view.hyphenationFrequency != Layout.HYPHENATION_FREQUENCY_NONE
        for (line in 0 until layout.lineCount - 1) {
            if (layout.getEllipsisCount(line) > 0) continue
            val end = layout.getLineEnd(line)
            val hyphen = SoftHyphenViews.drewHyphen(layout, line)
            if (SoftHyphens.breakAt(layout.text, end, hyphen) != SoftHyphens.Break.MID_WORD) continue
            if (hyphenates) found.hyphenating++ else found.plain++
            SyncLog.i(
                TAG,
                "word_breaks $where: '${SoftHyphens.wordAround(layout.text, end)}' " +
                    if (hyphenates) "SPLIT (the view hyphenates)" else "split (no hyphenation in this view)",
            )
        }
        countHyphens(view, where, found)
    }

    /**
     * Counts [view]'s label in [found] if it has soft hyphens: shown without them (by its check) or with them, with the
     * pixels one adds in the view's paint. A view that shows them at [SHOWN_PX] or more each gets a line, as [where].
     */
    private fun countHyphens(view: TextView, where: String, found: Totals) {
        SoftHyphenViews.heldBack(view)?.let { label ->
            found.held++
            found.heldPx = maxOf(found.heldPx, perHyphen(view, label))
        }
        val text = view.text.toString()
        if (SoftHyphens.CHAR !in text) return
        val px = perHyphen(view, text)
        found.shown++
        found.shownPx = maxOf(found.shownPx, px)
        if (px >= SHOWN_PX) {
            SyncLog.i(
                TAG,
                "word_breaks $where: '${SoftHyphens.strip(text)}' shows its soft hyphens, ${"%.1f".format(Locale.ROOT, px)} px each",
            )
        }
    }

    /** The pixels each soft hyphen of [text] adds to it in [view]'s paint: none, unless the paint spaces its letters. */
    private fun perHyphen(view: TextView, text: String): Float {
        val count = text.count { it == SoftHyphens.CHAR }
        if (count == 0) return 0f
        return (view.paint.measureText(text) - view.paint.measureText(SoftHyphens.strip(text))) / count
    }

    /**
     * Measures and lays [root] out [width] pixels wide, the height as it needs, then makes the changes its buttons'
     * soft hyphen checks make before a frame on screen (SoftHyphenViews), laying it out again after each round. For a
     * screen laid out off screen, which draws no frame (also the rule-editor-measure verb, RuleEditorDebug).
     */
    internal fun layOut(root: View, width: Int) {
        fun pass() {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        }
        pass()
        repeat(SoftHyphens.MAX_CHANGES) {
            if (!SoftHyphenViews.settleIn(root)) return
            pass()
        }
    }

    /**
     * The screens of the class comment, each inflated in the language of [context] ([language], one of the app's tags) as
     * the screen itself sets it up.
     */
    private fun screens(inflater: LayoutInflater, context: Context, language: String): List<Screen> = listOf(
        Screen("settings") {
            val settings = ActivitySettingsBinding.inflate(inflater)
            // The overview with an account's card, and over it every page at once (SettingsPages): each is laid out at the
            // screen's width all the same, which is what the check reads.
            val card = SettingsAccountCardBinding.inflate(inflater, settings.accountPages, false)
            val overview = SettingsOverviewCardBinding.inflate(inflater, settings.accountsContainer, false)
            listOf(card.pageAccount, card.pageContacts, card.pageCalendar, card.pageEmails, settings.pageScroll, settings.pageApp)
                .forEach { it.visibility = View.VISIBLE }
            val others = showEveryLabel(settings, card, overview, context, language)
            settings.accountPages.addView(card.root)
            settings.accountsContainer.addView(overview.root)
            Inflated(settings.root, others)
        },
        Screen("settings_empty") {
            // The overview before the first account: its own titles, laid out in place of the account list.
            Inflated(ActivitySettingsBinding.inflate(inflater).also {
                it.mainScroll.visibility = View.GONE
                it.emptyState.visibility = View.VISIBLE
            }.root)
        },
        Screen("log_viewer") { Inflated(ActivityLogViewerBinding.inflate(inflater).also { ToolbarTitle.letWrap(it.toolbar) }.root) },
        Screen("contact_filters") {
            val filters = ActivityContactFilterRulesBinding.inflate(inflater)
            filters.removalQuestion.visibility = View.VISIBLE
            filters.emptyState.visibility = View.VISIBLE
            filters.rowKept.visibility = View.VISIBLE
            filters.hairlineKept.visibility = View.VISIBLE
            filters.valueKept.text = NumberFormat.getIntegerInstance(context.resources.configuration.locales[0]).format(1234)
            val actions = listOf(R.string.contact_filters_action_sync, R.string.contact_filters_action_exclude).map(context::getString)
            filters.valueFallthrough.text = longest(filters.valueFallthrough, actions)
            ToolbarTitle.letWrap(filters.toolbar)
            Inflated(filters.root, listOf(filters.valueFallthrough to actions))
        },
        Screen("rule_editor") {
            Inflated(ActivityContactFilterRuleEditorBinding.inflate(inflater).also {
                ContactFilterRuleEditorActivity.letChoicesWrap(it)
                it.toolbar.title = context.getString(R.string.contact_filter_edit_title)
                ToolbarTitle.letWrap(it.toolbar)
            }.root)
        },
        Screen("backup_settings") {
            Inflated(ActivityBackupSettingsBinding.inflate(inflater).also { ToolbarTitle.letWrap(it.toolbar) }.root)
        },
        Screen("sign_in") { Inflated(ActivityLoginBinding.inflate(inflater).root) },
        Screen("setup_guide") {
            // Its three steps at once, with an account.
            val guide = ActivitySetupGuideBinding.inflate(inflater)
            listOf(guide.guideWhat, guide.guideBackground, guide.guideApps, guide.textGuideNoSubscription).forEach { it.visibility = View.VISIBLE }
            guide.guideAccounts.addView(ItemGuideAccountBinding.inflate(inflater, guide.guideAccounts, false).root)
            guide.textGuideTitle.setText(GuideStep.WHAT.title)
            ToolbarTitle.letWrap(guide.toolbar)
            val button = listOf(R.string.btn_continue, R.string.setup_choose_save, R.string.guide_done).map(context::getString)
            Inflated(guide.root, listOf(guide.textGuideTitle to GuideStep.entries.map { context.getString(it.title) }, guide.btnGuideNext to button))
        },
        Screen("licences") { Inflated(ActivityLicencesBinding.inflate(inflater).also { ToolbarTitle.letWrap(it.toolbar) }.root) },
        Screen("recovery") {
            // Everything the recovery screen shows in one of its states or another, at once (RecoveryActivity, 2.2.10).
            val recovery = ActivityRecoveryBinding.inflate(inflater)
            fun counts(n: Int) = arrayOf(R.plurals.backup_count_contacts, R.plurals.backup_count_events).map { Plurals.text(context, it, n, n) }
            val (contacts, events) = counts(1234)
            recovery.textFacts.text = context.getString(R.string.recovery_not_on_proton, "$contacts, $events")
            recovery.textSavedContacts.text = context.getString(R.string.recovery_saved, contacts)
            recovery.textSavedEvents.text = context.getString(R.string.recovery_not_saved, events)
            for (view in listOf(recovery.content, recovery.textFacts, recovery.btnTryAgain, recovery.textSavedContacts, recovery.textSavedEvents)) {
                view.visibility = View.VISIBLE
            }
            ToolbarTitle.letWrap(recovery.toolbar)
            Inflated(recovery.root, listOf(
                recovery.textReason to listOf(R.string.recovery_text_not_answering, R.string.recovery_text_incomplete).map { context.getString(it) },
                recovery.textNotAffected to listOf(context.getString(R.string.recovery_not_affected_waiting)),
                recovery.textFacts to listOf(R.string.recovery_nothing_waiting, R.string.recovery_cannot_tell, R.string.recovery_only_here)
                    .map { context.getString(it) },
                recovery.textSavedContacts to listOf(
                    R.string.recovery_saving, R.string.recovery_too_large, R.string.recovery_unfinished, R.string.recovery_no_permission
                ).map { context.getString(it) },
            ))
        },
    )

    /**
     * The overview and [card] laid out as narrow as their labels get (the class comment): the rows and lines shown only
     * in some states, and each row's value at the longest text the language of [context] ([language]) has for it. Returns
     * the other texts of the views the screen sets in code, laid out after ([Inflated.others]).
     */
    private fun showEveryLabel(
        settings: ActivitySettingsBinding,
        card: SettingsAccountCardBinding,
        overview: SettingsOverviewCardBinding,
        context: Context,
        language: String,
    ): List<Pair<TextView, List<CharSequence>>> {
        val res = context.resources
        val others = mutableListOf<Pair<TextView, List<CharSequence>>>()
        fun strings(vararg ids: Int): List<CharSequence> = ids.map { context.getString(it) }
        fun plural(id: Int, n: Int): CharSequence = Plurals.text(context, id, n, n)
        // Each form the plural has in this language, once: texts that differ only in their number are one form.
        fun forms(id: Int): List<CharSequence> = COUNTS.map { plural(id, it) }.distinctBy { it.toString().filterNot(Char::isDigit) }
        // The view at the widest of the texts, which narrows a title beside it most; each other one laid out after.
        fun widest(view: TextView, texts: List<CharSequence>) {
            view.text = longest(view, texts)
            others += view to texts
        }
        // The overview's title in each of its states (SyncSettingsActivity.updateHeroStatus), the layout's own first.
        others += settings.heroTitle to strings(
            R.string.sfp_hero_ok, R.string.sfp_hero_warn, R.string.sfp_hero_awaiting_first_sync,
            R.string.sfp_hero_nothing_enabled, R.string.sfp_hero_sync_off, R.string.sfp_hero_no_permission,
        )
        // The Language row: "Auto", and the language chosen in the app, named in itself (the screen is in that language).
        settings.valueLanguage.text = context.getString(R.string.label_language_auto)
        AppLanguages.name(language)?.let { others += settings.valueLanguage to listOf(it) }
        // Shown in some states only: the custom range, the held events' rows, the header's warning lines.
        listOf(
            card.groupCustomRange, card.rowNewEventHolds, card.rowNewEventKept, card.signinBanner, overview.accountWaiting,
            overview.accountSigninRow, overview.accountHoldsRow, overview.accountFilterQuestionRow, overview.accountDeletionQuestionRow,
            settings.heroCounts,
        ).forEach { it.visibility = View.VISIBLE }
        // The counts, the total's two in one line (SyncSettingsActivity.countsText).
        widest(overview.overviewContactsCount, forms(R.plurals.backup_count_contacts) + strings(R.string.sfp_group_contacts))
        widest(overview.overviewCalendarCount, forms(R.plurals.backup_count_events) + strings(R.string.sfp_group_calendar))
        widest(settings.heroCounts, COUNTS.map { "${plural(R.plurals.backup_count_contacts, it)}, ${plural(R.plurals.backup_count_events, it)}" })
        widest(overview.accountHoldsStatus, forms(R.plurals.label_new_event_holds))
        widest(card.labelNewEventHolds, forms(R.plurals.label_new_event_holds))
        widest(card.labelNewEventKept, forms(R.plurals.label_new_event_kept))
        // The values beside the row titles: the pickers' entries, and a value they do not offer in words of its unit
        // (CardValueLabels, B-122). A Fallback full sync shows Off where the interval picker has Manual only.
        val intervals = res.getStringArray(R.array.sync_interval_entries).toList()
        val periods = forms(R.plurals.label_minutes_format) + forms(R.plurals.label_hours_format) +
            forms(R.plurals.label_days_format)
        widest(card.valueEventLoop, intervals + periods)
        val fallbacks = choices(res, R.array.sync_interval_entries, R.array.sync_interval_values) { it != "-1" } +
            strings(R.string.label_off) + periods
        widest(card.valueContactsFallback, fallbacks)
        widest(card.valueCalendarFallback, fallbacks)
        val days = forms(R.plurals.label_days_format)
        widest(card.valuePastEvents, choices(res, R.array.calendar_past_entries, R.array.calendar_past_values) + days)
        widest(card.valueFutureEvents, choices(res, R.array.calendar_future_entries, R.array.calendar_future_values) + days)
        widest(card.valueTrimOldEvents, strings(R.string.label_off) + forms(R.plurals.trim_value_on))
        val filters = strings(
            R.string.contact_filters_value_all, R.string.contact_filters_value_filtered, R.string.contact_filters_value_waiting,
        )
        widest(card.valueContactFilters, filters)
        val modes = strings(R.string.name_mode_android, R.string.name_mode_nickname, R.string.name_mode_given, R.string.name_mode_family)
        widest(card.valueNameMode, modes)
        return others
    }

    /**
     * The picker's entries of [entries] that a row shows as its value: all but the one that asks for a custom value, and
     * those whose value [shown] takes.
     */
    private fun choices(res: Resources, entries: Int, values: Int, shown: (String) -> Boolean = { true }): List<String> {
        val names = res.getStringArray(entries)
        val keys = res.getStringArray(values)
        return names.filterIndexed { i, _ -> keys.getOrNull(i).let { it != "custom" && (it == null || shown(it)) } }
    }

    /** The widest of [texts] in [view]'s paint. */
    private fun longest(view: TextView, texts: List<CharSequence>): CharSequence =
        texts.maxByOrNull { view.paint.measureText(it, 0, it.length) } ?: ""

    /** Runs [action] on every text view under [view], buttons and switches included. */
    private fun forEachText(view: View, action: (TextView) -> Unit) {
        if (view is TextView) action(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) forEachText(view.getChildAt(i), action)
    }

    /** Whether [view] and every view above it is visible: off screen nothing is attached, so isShown cannot tell. */
    private fun shown(view: View): Boolean =
        generateSequence(view) { it.parent as? View }.all { it.visibility == View.VISIBLE }

    private fun idName(view: View): String =
        if (view.id == View.NO_ID) "(no id)" else try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Exception) {
            view.id.toString()
        }
}
