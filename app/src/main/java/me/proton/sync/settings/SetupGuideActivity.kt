package me.proton.sync.settings

import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import me.proton.sync.billing.SubscriptionNotice
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dagger.hilt.android.AndroidEntryPoint
import me.proton.sync.ProtonSyncApp
import me.proton.sync.R
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncPermissions
import me.proton.sync.SyncUtils
import me.proton.sync.account.setupChooserSaveLabel
import me.proton.sync.backup.AccountProvisioner
import me.proton.sync.billing.SubscriptionManager
import me.proton.sync.databinding.ActivitySetupGuideBinding
import me.proton.sync.databinding.ItemGuideAccountBinding
import me.proton.sync.recovery.DataRecovery
import javax.inject.Inject

/** The setup guide's steps, in order. */
internal enum class GuideStep(@StringRes val title: Int) {
    /** Contacts, calendar, both or none, for each account of the guide. */
    WHAT(R.string.setup_choose_title),

    /** Android's battery use for the app. */
    BACKGROUND(R.string.dialog_title_battery),

    /** Where the contacts and events are seen, and what other apps may need for it. */
    APPS(R.string.guide_apps_title);

    fun next(): GuideStep? = entries.getOrNull(ordinal + 1)
    fun previous(): GuideStep? = entries.getOrNull(ordinal - 1)
}

/** One sync type of one account in the guide's first step: [on] already when the guide opened, or [picked] in it. */
internal data class GuideChoice(val account: String, val type: String, val on: Boolean, val picked: Boolean = on) {
    /** What the guide switches on. It never switches anything off: that is on the account's page, with what it means. */
    val switchesOn: Boolean get() = picked && !on

    companion object {
        /** The picks as [saved] kept them (their [key]s), over the choices read anew. */
        fun restored(choices: List<GuideChoice>, saved: Collection<String>?): List<GuideChoice> =
            if (saved == null) choices else choices.map { it.copy(picked = it.on || it.key in saved) }
    }

    val key: String get() = "$type:$account"
}

/** Whether the guide goes on to the battery and the other apps: only with something that syncs or is picked for it. */
internal fun List<GuideChoice>.goesOn(): Boolean = any { it.picked }

/**
 * The setup guide (B-145, 2.3.3): what to sync, running in the background, and where the contacts and events are seen.
 *
 * It opens by itself after a new account's sign-in, in place of the question that was asked there, and for that account
 * only; from "App & data" it runs again for every account. Skip leaves it at any step: what was not switched on stays off
 * and nothing else changes, as "Not now" did. Nothing is copied to the phone until the first step's button is pressed with
 * something picked, which is the point of asking (LoginActivity: a new account starts with both types off).
 */
@AndroidEntryPoint
class SetupGuideActivity : AppCompatActivity() {

    @Inject lateinit var subscriptionManager: SubscriptionManager

    private lateinit var binding: ActivitySetupGuideBinding
    private var step = GuideStep.WHAT
    private var choices: List<GuideChoice> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (DataRecovery.showsInsteadOf(this)) return
        binding = ActivitySetupGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Drawn from what is stored and picked, never from Android's saved view state, whose switches share ids.
        binding.guideContent.isSaveFromParentEnabled = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ToolbarTitle.letWrap(binding.toolbar)
        step = GuideStep.entries.firstOrNull { it.name == savedInstanceState?.getString(KEY_STEP) } ?: GuideStep.WHAT
        choices = GuideChoice.restored(readChoices(), savedInstanceState?.getStringArrayList(KEY_PICKED))
        accessAsked = savedInstanceState?.getBoolean(KEY_ACCESS_ASKED, false) == true
        batterySeen = savedInstanceState?.getBoolean(KEY_BATTERY_SEEN, false) == true
        binding.btnGuideSkip.setOnClickListener {
            SyncLog.i("UserAction", "Setup guide skipped at $step")
            leave()
        }
        binding.btnGuideNext.setOnClickListener { next() }
        binding.toolbar.setNavigationOnClickListener { back() }
        onBackPressedDispatcher.addCallback(this) { back() }
        binding.btnGuideBattery.setOnClickListener {
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        binding.btnGuideOpenContacts.setOnClickListener { open(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI)) }
        binding.btnGuideOpenCalendar.setOnClickListener {
            open(Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon().appendPath("time").appendPath("${System.currentTimeMillis()}").build()))
        }
        draw()
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                subscriptionManager.state.collect { drawSubscriptionNotice() }
            }
        }
    }

    /** That the app requires a subscription, while there is none (B-149). */
    private fun drawSubscriptionNotice() {
        binding.textGuideSubscription.visibility = if (SubscriptionNotice.isFor(subscriptionManager.currentState())) View.VISIBLE else View.GONE
        // A subscription found while the guide is open: neither the button nor its last page speaks of a missing one.
        drawButton()
        if (subscriptionManager.isSyncAllowed()) binding.textGuideNoSubscription.visibility = View.GONE
    }

    override fun onResume() {
        super.onResume()
        // Android's permission question is over, answered or not.
        accessPending = false
        // Back from Android's settings, where the battery use may have changed.
        if (::binding.isInitialized) drawBattery()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_STEP, step.name)
        outState.putStringArrayList(KEY_PICKED, ArrayList(choices.filter { it.picked }.map { it.key }))
        outState.putBoolean(KEY_ACCESS_ASKED, accessAsked)
        outState.putBoolean(KEY_BATTERY_SEEN, batterySeen)
    }

    /** The accounts of this guide, contacts and calendar of each: the one just added, or all of them. */
    private fun readChoices(): List<GuideChoice> {
        val only = intent.getStringExtra(EXTRA_ACCOUNT)
        val manager = AccountManager.get(this)
        return manager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).filter { only == null || it.name == only }.flatMap { account ->
            listOf(
                GuideChoice(account.name, SyncPermissions.CONTACTS, ContentResolver.getSyncAutomatically(addressBook(account), SyncConstants.AUTHORITY_CONTACTS)),
                GuideChoice(account.name, SyncPermissions.CALENDAR, ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR)),
            )
        }
    }

    private fun addressBook(account: Account) =
        Account(SyncUtils.addressBookAccountName(AccountManager.get(this), account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)

    private fun draw() {
        binding.textGuideStep.text = getString(R.string.guide_step, step.ordinal + 1, GuideStep.entries.size)
        // "What should this account sync?" of one account; not of several.
        val title = if (step == GuideStep.WHAT && choices.distinctBy { it.account }.size > 1) R.string.guide_what_title else step.title
        binding.textGuideTitle.setText(title)
        ViewCompat.setAccessibilityPaneTitle(binding.guideContent, getString(title))
        binding.guideWhat.visibility = if (step == GuideStep.WHAT) View.VISIBLE else View.GONE
        binding.guideBackground.visibility = if (step == GuideStep.BACKGROUND) View.VISIBLE else View.GONE
        binding.guideApps.visibility = if (step == GuideStep.APPS) View.VISIBLE else View.GONE
        if (step == GuideStep.WHAT) binding.toolbar.navigationIcon = null else {
            binding.toolbar.setNavigationIcon(R.drawable.ic_sfp_arrow_left)
            binding.toolbar.setNavigationContentDescription(R.string.btn_navigate_back)
        }
        binding.btnGuideSkip.visibility = if (step.next() == null) View.GONE else View.VISIBLE
        if (step == GuideStep.BACKGROUND) batterySeen = true
        // "Both are off to begin with": true of an account just added. One that syncs already cannot be switched off here.
        binding.textGuideWhat.setText(if (choices.none { it.on }) R.string.setup_choose_body else R.string.guide_what_off)
        // Only the kind of app that has something to show: switched on, and allowed by Android.
        fun shows(type: String): Boolean = choices.any { it.on && it.type == type } && SyncPermissions.allowed(this, type)
        binding.guideAppsContacts.visibility = if (shows(SyncPermissions.CONTACTS)) View.VISIBLE else View.GONE
        binding.guideAppsCalendar.visibility = if (shows(SyncPermissions.CALENDAR)) View.VISIBLE else View.GONE
        binding.guideAppsProton.visibility = if (shows(SyncPermissions.CALENDAR)) View.VISIBLE else View.GONE
        binding.textGuideContacts.text = getString(R.string.guide_apps_contacts, getString(R.string.account_title_address_book))
        // What Android does not let the app at does not sync, whatever else is true; the overview offers the question again.
        val missing = SyncPermissions.missing(choices.filter { it.on }.map { it.type }.toSet()) { SyncPermissions.allowed(this, it) }
        val allowed = choices.any { it.on && it.type !in missing }
        val waits = !subscriptionManager.isSyncAllowed() && allowed
        binding.textGuideNoAccess.visibility = if (missing.isNotEmpty()) View.VISIBLE else View.GONE
        binding.textGuideNoAccess.text = getString(R.string.sfp_hero_subtitle_no_permission,
            missing.joinToString(getString(R.string.label_joiner)) { getString(if (it == SyncPermissions.CONTACTS) R.string.sync_contacts else R.string.sync_calendar) })
        binding.textGuideApps.visibility = if (allowed) View.VISIBLE else View.GONE
        binding.textGuideNoSubscription.visibility = if (waits) View.VISIBLE else View.GONE
        drawChoices()
        drawBattery()
        binding.guideScroll.scrollTo(0, 0)
    }

    private fun drawChoices() {
        binding.guideAccounts.removeAllViews()
        val accounts = choices.groupBy { it.account }
        for ((name, types) in accounts) {
            val row = ItemGuideAccountBinding.inflate(LayoutInflater.from(this), binding.guideAccounts, false)
            row.guideAccountName.text = name
            for ((view, type) in listOf(row.switchGuideContacts to SyncPermissions.CONTACTS, row.switchGuideCalendar to SyncPermissions.CALENDAR)) {
                val choice = types.first { it.type == type }
                view.isChecked = choice.picked
                // One that syncs already stays so here (GuideChoice.switchesOn).
                view.isEnabled = !choice.on
                // Which account's it is, where TalkBack reads the same two words for each.
                if (accounts.size > 1) view.contentDescription = "${view.text}, $name"
                view.setOnCheckedChangeListener { _, checked ->
                    choices = choices.map { if (it.key == choice.key) it.copy(picked = checked) else it }
                    drawButton()
                }
            }
            binding.guideAccounts.addView(row.root)
        }
        drawButton()
    }

    /** What the button does: start the syncs picked (as the question it replaces said it), go on, or finish. */
    private fun drawButton() {
        binding.btnGuideNext.setText(
            when {
                step.next() == null || !choices.goesOn() -> R.string.guide_done
                step == GuideStep.WHAT && choices.any { it.switchesOn } -> setupChooserSaveLabel(subscriptionManager.isSyncAllowed())
                else -> R.string.btn_continue
            }
        )
    }

    private fun drawBattery() {
        val unrestricted = try {
            getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (_: Exception) { false }
        binding.textGuideBattery.setText(if (unrestricted) R.string.guide_battery_done else R.string.guide_battery_body)
        binding.btnGuideBattery.visibility = if (unrestricted) View.GONE else View.VISIBLE
    }

    private fun next() {
        // A second tap before Android's permission question is up.
        if (accessPending) return
        if (step == GuideStep.WHAT && askForAccess()) return
        if (step == GuideStep.WHAT) switchOn()
        // Nothing syncs: neither the battery nor the other apps matter then.
        if (!choices.goesOn()) return leave()
        step = step.next() ?: return leave()
        secondTap.pageChanged()
        draw()
    }

    private fun back() {
        step = step.previous() ?: return leave()
        draw()
    }

    /** Asks for what Android does not let the app at yet for the types picked; true while its question is up. */
    private fun askForAccess(): Boolean {
        val missing = choices.filter { it.picked }.map { it.type }.distinct().filterNot { SyncPermissions.allowed(this, it) }
        if (missing.isEmpty() || accessAsked) return false
        accessAsked = true
        accessPending = true
        requestPermissions(missing.flatMap { SyncPermissions.of(it) }.toTypedArray(), REQUEST_ACCESS)
        return true
    }

    /** Asked once a guide: a refusal is an answer, and the overview says what is missing and offers it again. */
    private var accessAsked = false

    /** Android's question was asked for and is not answered yet. */
    private var accessPending = false

    /** The button stands where it stood in the step before: a double tap goes one step on. */
    private val secondTap by lazy { SecondTap(this) }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean = secondTap.swallows(ev) || super.dispatchTouchEvent(ev)

    /** The battery step was shown, so the settings do not ask the same at once. */
    private var batterySeen = false

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_ACCESS) return
        accessPending = false
        // No answer at all (Android took its question away): the button asks again.
        if (grantResults.isEmpty()) accessAsked = false else if (step == GuideStep.WHAT) next()
    }

    private fun switchOn() {
        val manager = AccountManager.get(this)
        for (choice in choices.filter { it.switchesOn }) {
            val account = manager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).firstOrNull { it.name == choice.account } ?: continue
            if (choice.type == SyncPermissions.CONTACTS) {
                AccountProvisioner.enableSyncFor(this, addressBook(account), SyncConstants.AUTHORITY_CONTACTS, account.name)
            } else {
                AccountProvisioner.enableSyncFor(this, account, SyncConstants.AUTHORITY_CALENDAR, account.name)
            }
        }
        SyncLog.i(
            "UserAction",
            "Setup guide: switched on ${choices.filter { it.switchesOn }.joinToString { "${it.type} of '${it.account}'" }.ifEmpty { "nothing" }}, " +
                "subscription ${if (subscriptionManager.isSyncAllowed()) "active" else "inactive"}",
        )
        choices = choices.map { it.copy(on = it.picked) }
    }

    /**
     * Back to the page of the settings it was opened from; after a sign-in to a settings screen made anew, as one always
     * followed the sign-in, which leaves out the battery question only if the guide has just shown it.
     */
    private fun leave() {
        if (intent.getStringExtra(EXTRA_ACCOUNT) != null) startActivity(
            Intent(this, SyncSettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_FROM_GUIDE, batterySeen)
        )
        finish()
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            AppDialogBuilder.showMessage(this, R.string.guide_no_app)
        }
    }

    companion object {
        private const val EXTRA_ACCOUNT = "guide_account"
        private const val KEY_STEP = "guide_step"
        private const val KEY_PICKED = "guide_picked"
        private const val KEY_ACCESS_ASKED = "guide_access_asked"
        private const val KEY_BATTERY_SEEN = "guide_battery_seen"
        private const val REQUEST_ACCESS = 72

        /** On the settings' intent: the guide led there past its battery step, so no start-up question follows it at once. */
        const val EXTRA_FROM_GUIDE = "from_setup_guide"

        /** The guide for [account], just added, or for every account with null. */
        fun intent(context: Context, account: String?): Intent =
            Intent(context, SetupGuideActivity::class.java).apply { account?.let { putExtra(EXTRA_ACCOUNT, it) } }
    }
}
