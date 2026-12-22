package me.proton.sync.settings

import android.content.Intent
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.contacts.filter.Combinator
import me.proton.sync.contacts.filter.ContactFilterStore
import me.proton.sync.contacts.filter.FilterRule
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import me.proton.sync.databinding.ActivityContactFilterRuleEditorBinding

/**
 * Debug builds' rule-editor verbs (tools/debug/sync-debug.sh rule-editor and rule-editor-measure, through
 * SyncSettingsActivity.handleDebugCommand). [open] shows the contact filter rule editor as the rule list opens it, without
 * a tap; [measure] lays the editor out off screen in every language of the app at this phone's width, font size and
 * theme, through the screen's own [ContactFilterRuleEditorActivity.letChoicesWrap], and logs the lines each choice takes
 * and any that is still cut. Logs rule ids, choice names and counts, never a rule's name. Writes nothing.
 */
internal object RuleEditorDebug {
    private const val TAG = "DebugCommand"

    /** The app's languages, as res/xml/locale_config.xml lists them; WordBreakDebug lays its screens out in them too. */
    internal val LANGUAGES = listOf(
        "en", "bg", "cs", "da", "de", "el", "es", "et", "fi", "fr", "ga", "hr", "hu",
        "it", "lt", "lv", "mt", "nb", "nl", "pl", "pt", "ro", "sk", "sl", "sv",
    )

    /**
     * Takes the verb's extras off [intent]. rule = new (or none): a blank rule as the list's Add rule makes it, with the
     * "New rule" title; edit: the same blank rule shown as a stored one is (the "Edit rule" title and Delete), for a
     * screenshot on an account with no rules; anything else: the first stored rule of [accountName] whose name contains
     * it, as a tap on its row. choices (sync|exclude, download|upload|both, all|any, comma-separated) preset a blank
     * rule's choices as if tapped. Nothing is stored unless Save or Delete is pressed on the phone.
     */
    fun open(activity: AppCompatActivity, accountName: String, intent: Intent) {
        val what = intent.getStringExtra("rule").orEmpty().trim()
        val choices = intent.getStringExtra("choices").orEmpty().split(',').map { it.trim() }
        intent.removeExtra("rule")
        intent.removeExtra("choices")
        // true: a new rule; false: a blank rule shown as a stored one; null: a stored rule found by its name.
        val blankIsNew = when (what) {
            "", "new" -> true
            "edit" -> false
            else -> null
        }
        val rule = if (blankIsNew != null) {
            preset(ContactFilterRulesActivity.blankRule(activity), choices)
        } else {
            ContactFilterStore.load(activity, accountName).rules.firstOrNull { it.name.contains(what, ignoreCase = true) }
        }
        if (rule == null) {
            SyncLog.w(TAG, "rule_editor ignored: no stored rule of this account has that name part")
            return
        }
        val shown = when (blankIsNew) {
            true -> "a new rule"
            false -> "a blank rule as a stored one (Edit rule, Delete)"
            null -> "stored rule ${rule.id}"
        }
        SyncLog.i(TAG, "rule_editor: opening $shown: ${rule.action} ${rule.direction} ${rule.match}")
        ContactFilterRuleEditorActivity.start(activity, accountName, rule.id, blankIsNew ?: false, rule)
    }

    /** [blank] with the choices named in [choices] picked, as taps on them would pick them. */
    private fun preset(blank: FilterRule, choices: List<String>): FilterRule = blank.copy(
        action = when {
            "sync" in choices -> RuleAction.SYNC
            "exclude" in choices -> RuleAction.EXCLUDE
            else -> blank.action
        },
        direction = when {
            "download" in choices -> RuleDirection.DOWNLOAD
            "upload" in choices -> RuleDirection.UPLOAD
            "both" in choices -> RuleDirection.BOTH
            else -> blank.direction
        },
        match = when {
            "all" in choices -> Combinator.ALL
            "any" in choices -> Combinator.ANY
            else -> blank.match
        },
    )

    /**
     * The editor in every language of the app, laid out off screen at this phone's width (displayMetrics, as the command
     * can run before the first layout), font scale and theme: per language the lines each choice takes, and CUT for one
     * that still ends in "..." or is still held to fewer lines than it needs, then a summary line. The off-screen inflater
     * has no AppCompat view factory, so the section labels are plain TextViews; the choices are MaterialButtons as on
     * screen. On the main thread: 25 inflations, under a second.
     */
    fun measure(activity: AppCompatActivity) {
        SyncLog.i(TAG, "rule_editor_measure: laying the rule editor out in every language")
        val width = activity.resources.displayMetrics.widthPixels
        val wrapped = mutableListOf<String>()
        var cut = 0
        var forced = false
        for (language in LANGUAGES) {
            val config = Configuration(activity.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
            val themed = ContextThemeWrapper(activity.createConfigurationContext(config), R.style.Theme_SyncForProton)
            val binding = ActivityContactFilterRuleEditorBinding.inflate(LayoutInflater.from(themed))
            // What the toggle group's addView left, before the screen's own code runs.
            forced = forced || binding.btnDirBoth.maxLines == 1
            ContactFilterRuleEditorActivity.letChoicesWrap(binding)
            // The check the screen's buttons get (SoftHyphenViews.screens; 2.2.10, B-032): a choice shows its label
            // without the soft hyphens its translation carries until a word needs them.
            SoftHyphenViews.showWhenNeededIn(binding.root)
            WordBreakDebug.layOut(binding.root, width)
            val shown = listOf(
                "action_sync" to binding.btnActionSync,
                "action_exclude" to binding.btnActionExclude,
                "direction_download" to binding.btnDirDownload,
                "direction_upload" to binding.btnDirUpload,
                "direction_both" to binding.btnDirBoth,
                "match_all" to binding.btnMatchAll,
                "match_any" to binding.btnMatchAny,
            ).map { (name, button) ->
                val text = button.layout
                val lines = text?.lineCount ?: 0
                val isCut = text == null || (0 until lines).any { text.getEllipsisCount(it) > 0 } ||
                    lines > button.maxLines || button.maxLines != Int.MAX_VALUE
                if (isCut) cut++
                if (lines > 1) wrapped += "$language:$name"
                "$name $lines" + if (isCut) " CUT" else ""
            }
            SyncLog.i(TAG, "rule_editor_measure $language: " + shown.joinToString(", "))
        }
        SyncLog.i(
            TAG,
            "rule_editor_measure: ${LANGUAGES.size} languages, $width px wide, font scale " +
                "${activity.resources.configuration.fontScale}; the toggle groups force one line: $forced; $cut cut; " +
                "on more than one line: " + wrapped.ifEmpty { listOf("none") }.joinToString(" "),
        )
    }
}
