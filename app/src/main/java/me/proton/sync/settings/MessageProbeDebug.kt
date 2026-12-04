package me.proton.sync.settings

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.IllegalFormatException
import java.util.Locale
import me.proton.sync.Plurals
import me.proton.sync.R
import me.proton.sync.SyncLog

/**
 * Debug builds' message-probe verb (tools/debug/sync-debug.sh message-probe, through
 * SyncSettingsActivity.handleDebugCommand): one string or plural of the app in one of its languages, shown as a reason,
 * an error or an instruction is shown since 2.2.3 ([AppDialogBuilder.showMessage], with the flow's own title when one is
 * named), or as a toast, to see on a phone what a toast cuts and that the dialog shows it whole. An argument is a
 * number, a string's name after an at sign (that string in the same language; two such joined by & are joined as the
 * app joins type names) or text as it is; a plural takes its count first. Only the text follows the language asked for:
 * the title and OK are read through the screen, in the app's language (app-language sets that). Logs the name, the
 * language and the length, never an argument.
 */
internal object MessageProbeDebug {
    private const val TAG = "DebugCommand"

    /** Takes the verb's extras off [intent] (name, lang, toast, title, arg1 to arg4) and shows the text. */
    fun run(activity: AppCompatActivity, intent: Intent) {
        val extras = listOf("name", "lang", "title", "arg1", "arg2", "arg3", "arg4").associateWith { intent.getStringExtra(it) }
        val asToast = intent.getBooleanExtra("toast", false)
        for (key in extras.keys + "toast") intent.removeExtra(key)
        show(
            activity, extras["name"].orEmpty(), extras["lang"].orEmpty(), asToast, extras["title"],
            (1..4).mapNotNull { extras["arg$it"] },
        )
    }

    private fun show(activity: AppCompatActivity, name: String, language: String, asToast: Boolean, titleName: String?, args: List<String>) {
        val res = activity.resources
        val app = language.isEmpty() || language == "-"
        val context: Context = if (app) activity else activity.createConfigurationContext(
            Configuration(res.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        )
        // Each strings.xml names its own language, so a code the app does not ship (it would show English) is refused.
        if (!app && context.getString(R.string.plural_rules_language) != language) {
            SyncLog.w(TAG, "message_probe ignored: '$language' is not one of the app's languages")
            return
        }
        val titleId = titleName?.let { res.getIdentifier(it, "string", activity.packageName) } ?: 0
        if (titleName != null && titleId == 0) {
            SyncLog.w(TAG, "message_probe ignored: no string named $titleName for the title")
            return
        }
        val values = args.map { arg ->
            argument(activity, context, arg) ?: run {
                SyncLog.w(TAG, "message_probe ignored: an argument names a string this build does not have")
                return
            }
        }.toTypedArray()
        val stringId = res.getIdentifier(name, "string", activity.packageName)
        val pluralId = res.getIdentifier(name, "plurals", activity.packageName)
        val text: CharSequence = try {
            when {
                stringId != 0 -> if (values.isEmpty()) context.getText(stringId) else context.getString(stringId, *values)
                pluralId != 0 && values.firstOrNull() is Int -> Plurals.text(context, pluralId, values[0] as Int, *values)
                else -> {
                    SyncLog.w(TAG, "message_probe ignored: no string named $name, nor a plural with its count first")
                    return
                }
            }
        } catch (e: IllegalFormatException) {
            SyncLog.w(TAG, "message_probe ignored: $name does not take these arguments")
            return
        }
        if (asToast) Toast.makeText(activity, text, Toast.LENGTH_LONG).show() else AppDialogBuilder.showMessage(activity, text, titleId)
        SyncLog.i(
            TAG,
            "message_probe: $name in ${if (app) "the app's language" else language} as a " +
                (if (asToast) "toast" else "dialog" + if (titleName != null) " titled $titleName" else "") +
                ", ${text.length} characters",
        )
    }

    /** A number, @name or @a&@b read in [context]'s language (joined as the app joins type names), else the text. */
    private fun argument(activity: AppCompatActivity, context: Context, arg: String): Any? {
        if (!arg.startsWith("@")) return arg.toIntOrNull() ?: arg
        return arg.split("&").map { part ->
            val id = activity.resources.getIdentifier(part.removePrefix("@"), "string", activity.packageName)
            if (id == 0) return null
            context.getString(id)
        }.joinToString(context.getString(R.string.label_joiner))
    }
}
