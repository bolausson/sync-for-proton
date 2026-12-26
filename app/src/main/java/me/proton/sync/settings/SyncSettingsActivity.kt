package me.proton.sync.settings

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.PreferenceManager
import dagger.hilt.android.AndroidEntryPoint
import me.proton.sync.Plurals
import me.proton.sync.ProtonSyncApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.proton.sync.FileLogController
import me.proton.sync.FullResyncHold
import me.proton.sync.FullResyncPreparation
import me.proton.sync.FullResyncRecord
import me.proton.sync.calendar.FullResyncCalendar
import me.proton.sync.calendar.ResyncFingerprint
import me.proton.sync.calendar.SeriesLengths
import me.proton.sync.LogRedaction
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPermissions
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncScheduling
import me.proton.sync.SyncUtils
import me.proton.sync.SyncWorker
import me.proton.sync.R
import me.proton.sync.calendar.CalendarDownloadDebug
import me.proton.sync.calendar.ChurnFixture
import me.proton.sync.calendar.DefaultCalendarService
import me.proton.sync.calendar.EventCacheDebug
import me.proton.sync.calendar.EventInstancesDebug
import me.proton.sync.calendar.GuestExclusionsDebug
import me.proton.sync.calendar.IcalTimeZoneUpdates
import me.proton.sync.calendar.PrimaryCalendarDebug
import me.proton.sync.calendar.PrimaryCalendarMemory
import me.proton.sync.calendar.TimeZoneDebugCommands
import me.proton.sync.calendar.TimeZoneRuleSource
import me.proton.sync.calendar.TzDataFreshness
import me.proton.sync.contacts.ContactNameMode
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.account.LoginActivity
import me.proton.sync.account.SignInErrors
import me.proton.sync.api.HumanVerification
import me.proton.sync.api.AuthInterceptor
import me.proton.sync.api.protonErrorSuffix
import me.proton.sync.backup.BackupFlowController
import me.proton.sync.backup.BackupFormat
import me.proton.sync.backup.ImportManager
import me.proton.sync.billing.BillingUi
import me.proton.sync.billing.ScheduledChange
import me.proton.sync.billing.SubscriptionGate
import me.proton.sync.billing.SubscriptionManager
import me.proton.sync.billing.SubscriptionState
import me.proton.sync.billing.scheduledChangeLabel
import me.proton.sync.billing.trialDaysLeft
import me.proton.sync.contacts.ConflictResolutionReceiver
import me.proton.sync.databinding.ActivitySettingsBinding
import me.proton.sync.databinding.SettingsAccountCardBinding
import me.proton.sync.databinding.SettingsOverviewCardBinding
import me.proton.sync.databinding.SettingsSubscriptionCardBinding
import me.proton.sync.recovery.DataRecovery
import me.proton.sync.recovery.StartOver
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@AndroidEntryPoint
class SyncSettingsActivity : AppCompatActivity() {

    @Inject lateinit var sessionManager: AccountSessionManager
    @Inject lateinit var syncDatabase: me.proton.sync.db.SyncDatabase

    /** "Remove older events from this phone", per calendar: the row's dialog and the offer when the range narrows. */
    private val rangeTrimDialog by lazy { RangeTrimDialog(this, syncDatabase) }

    /** The "Default calendar" row's waiting dialog, list and change of Proton's default. */
    private val defaultCalendarPicker by lazy { DefaultCalendarPicker(this, syncDatabase) }

    /** The decision dialog about a new event an app wrote into a calendar someone else shared with the account. */
    private val newEventHoldDialog by lazy { NewEventHoldDialog(this, syncDatabase) }
    @Inject lateinit var subscriptionManager: SubscriptionManager
    @Inject lateinit var photoSizeCalibrator: me.proton.sync.contacts.PhotoSizeCalibrator
    @Inject lateinit var keyManager: me.proton.sync.crypto.KeyManager
    @Inject lateinit var srpAuthHandler: me.proton.sync.api.SrpAuthHandler

    /** Cached AccountManager instance — same singleton each call, so look it up once. */
    private val accountManager: AccountManager by lazy { AccountManager.get(this) }

    // ---- Backup / restore (SAF) ----
    // Launchers must live on the Activity (Android requires registerForActivityResult to
    // be called before STARTED); their callbacks delegate to [backupController], which
    // owns all of the dialog flow. The controller is built in onCreate after Hilt has
    // injected the dependencies it needs.
    private lateinit var backupController: BackupFlowController

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument(BackupFormat.MIME)
    ) { uri -> if (uri != null) backupController.onExportUriChosen(uri) }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) backupController.startImport(uri) }

    // Folder picker for "Save logs to file". On success we persist a long-lived write grant
    // for the tree, remember it, and start the file sink; on cancel we revert the switch
    // unless logging was already active (e.g. user just wanted to keep the existing folder).
    private val pickLogFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) { /* some providers don't grant persistably; sink still tries */ }
            PreferenceManager.getDefaultSharedPreferences(this).edit()
                .putString(SyncPreferences.KEY_LOG_FOLDER_URI, uri.toString())
                .putBoolean(SyncPreferences.KEY_FILE_LOGGING, true)
                .apply()
            FileLogController.enable(this, uri)
            SyncLog.i("SyncSettings", "File logging enabled by user")
        } else if (!FileLogController.isActive()) {
            // User backed out without ever choosing a folder — leave the feature off.
            PreferenceManager.getDefaultSharedPreferences(this).edit()
                .putBoolean(SyncPreferences.KEY_FILE_LOGGING, false)
                .apply()
        }
        refreshFileLoggingUi()
    }

    private lateinit var binding: ActivitySettingsBinding

    /**
     * Tracks the rendered account cards alongside the accounts they represent so the
     * sync-status listener can flip each card's spinner without re-inflating. Rebuilt
     * by [buildAccountCards] every time the activity resumes or the account list changes.
     */
    private data class AccountCardHandle(
        val parentAccount: Account,
        val abAccount: Account,
        /** The account's pages: everything that can be set. */
        val binding: SettingsAccountCardBinding,
        /** The account's card on the overview. */
        val overview: SettingsOverviewCardBinding,
        /**
         * Re-reads the last-sync / last-fail timestamps from SharedPreferences and
         * updates the card's date labels in place. Called from [refreshSyncIndicators]
         * so the labels reflect a fresh sync result the moment it lands, even if the
         * activity is still on screen and hasn't been resumed.
         */
        val refreshSyncDates: () -> Unit
    )
    private val accountCardHandles = mutableListOf<AccountCardHandle>()

    /** Handle returned by [ContentResolver.addStatusChangeListener]; null when unregistered. */
    private var syncStatusObserverHandle: Any? = null

    /**
     * The SYNC_OBSERVER_TYPE_SETTINGS listener that keeps the hero's automatic-sync line ([refreshAutoSyncNotice]) in
     * step with Android's switch while the screen is in front; null when unregistered (onPause).
     */
    private var autoSyncObserverHandle: Any? = null

    /**
     * Safety-net poll for the sync indicators. The SYNC_OBSERVER_TYPE_ACTIVE listener can fire
     * just BEFORE [ContentResolver.isSyncActive] reflects the final inactive transition, so the
     * LAST account to finish syncing could keep a stuck spinner until the screen is reopened.
     * While any account is active or queued, [refreshSyncIndicators] re-arms this runnable so the
     * spinner clears within one interval even if no further listener event arrives.
     */
    private val syncPollRunnable = Runnable { refreshSyncIndicators() }
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Accounts where the user just pressed "Sync now" / "Sync all accounts" but Android
     * hasn't promoted the request to active yet — typically because another account is
     * holding the per-authority slot. Stored as account and type → requestTimestampMs and
     * trimmed by [stillAskedFor] so a stale entry doesn't keep the indicator on
     * forever after the activity is resumed days later.
     *
     * Why we track this ourselves instead of using `ContentResolver.isSyncPending`: that
     * flag is also true for any account with auto-sync enabled and a periodic sync
     * scheduled (i.e. always), so it can't distinguish "queued right now" from
     * "scheduled for later".
     */
    private val userRequested = mutableMapOf<Pair<String, String>, Long>()

    private companion object {
        /** Debug builds only: the adb command extra, see [handleDebugCommand]. */
        const val DEBUG_COMMAND_EXTRA = "debug_command"

        /** Android's question for the contacts and calendar permissions ([askForAccess]). */
        const val REQUEST_ACCESS = 71

        /** How long after returning to this screen a paused, unpaid or suspended subscription is checked again. */
        const val LICENCE_RECHECK_DELAY_MS = 20_000L

        /** savedInstanceState key for the in-flight export's include-accounts choice. */
        const val KEY_PENDING_EXPORT_INCLUDE = "pending_export_include_accounts"

        /** savedInstanceState key: the outdated-time-zone-data notice was up, unanswered, when the screen went. */
        const val KEY_TZ_NOTICE_SHOWING = "tz_outdated_notice_showing"

        /** savedInstanceState key: [fromGuide]. */
        private const val KEY_FROM_GUIDE = "from_guide"

        /** savedInstanceState key: the screen was opened for a new event held in a shared calendar ([openedForNewEventHold]). */
        const val KEY_OPENED_FOR_NEW_EVENT_HOLD = "opened_for_new_event_hold"

        /** savedInstanceState key: the page over the overview ([page]). */
        const val KEY_PAGE = "settings_page"

        /** An account's avatar and its letter, by its place in the list: the app's own colours, each pair at least 4.5:1. */
        val AVATAR_COLORS = listOf(
            R.color.sfp_avatar_1 to R.color.sfp_on_avatar_1, R.color.sfp_text to R.color.sfp_surface, R.color.sfp_avatar_3 to R.color.sfp_on_avatar_3,
        )

        /** Re-check interval for the sync-indicator safety poll (clears a stuck last-account spinner). */
        const val SYNC_POLL_INTERVAL_MS = 1200L
    }

    /** This screen was re-created from saved state (rotation, process death): no start-up notices then. */
    private var restoredInstance = false

    /** Opened by an adb debug command ([handleDebugCommand]): no start-up notices either, except tz_warning show. */
    private var openedByDebugCommand = false

    /** The page over the overview, null: the overview itself. Set by [showPage] and [leavePage], drawn by [renderPage]. */
    private var page: SettingsPage? = null

    /** Where each page was scrolled to when another one opened from it, so Back returns to the same place. */
    private val pageScrolls = mutableMapOf<SettingsPage, Int>()

    /** Back, the button or the gesture, while a page is open; without one Android's own Back leaves the screen. */
    private val pageBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = leavePage()
    }

    /** The battery dialog went up in this onCreate: the next start-up dialog follows when it is dismissed. */
    private var batteryDialogShown = false

    /**
     * Opened from the prompt about a new event in a shared calendar ([handleNewEventHoldIntent]), or by the debug verb
     * that opens its dialog: only the decision dialog shows, no battery dialog, time zone notice or backup reminder.
     */
    private var openedForNewEventHold = false

    /** The setup guide, which has just shown the battery question, led to this screen. */
    private var fromGuide = false

    /** The outdated-time-zone-data notice, while it is up: kept to re-show it after a re-creation, and to close it. */
    private var tzNoticeDialog: AlertDialog? = null

    /** Re-created while the notice was up unanswered (rotation, dark mode): it comes back, it is not "shown". */
    private var resumeTzNotice = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        // A restored language that waits (ImportManager.setPendingLanguage): this screen replaced the import's screen
        // while its result dialog was up, which a rotation does. Before super.onCreate, so on Android 12 and older
        // AppCompat's own onCreate takes it in place; on 13 and later Android restarts this screen in it. A screen back
        // from Recents in a language the app has since left is restarted in the right one after this onCreate, as every
        // screen of the app is (AppLanguageHandOver.restoredScreens, 2.2.10).
        ImportManager.applyPendingLanguage(this)
        super.onCreate(savedInstanceState)
        if (DataRecovery.showsInsteadOf(this)) return
        restoredInstance = savedInstanceState != null
        resumeTzNotice = savedInstanceState?.getBoolean(KEY_TZ_NOTICE_SHOWING, false) == true
        // Opened for the decision about a new event in a shared calendar: still no other start-up dialog once re-created.
        openedForNewEventHold = savedInstanceState?.getBoolean(KEY_OPENED_FOR_NEW_EVENT_HOLD, false) == true
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Every control on this screen is drawn from the stored settings (the account cards again on every resume), so
        // Android's own saved view state is never wanted here, and it did harm. Restored after a rotation, a language
        // or dark mode change or process death, it set each switch to its saved position, and the switch's listener
        // stored that as a choice: the account cards share view ids, so the last card's switches went to every account,
        // and a position saved before a change made elsewhere (the log viewer, Android's own sync switches for the
        // account) undid that change. The scroll position is the scroll view's own and still comes back.
        binding.settingsContainer.isSaveFromParentEnabled = false
        binding.pageContainer.isSaveFromParentEnabled = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        page = SettingsPage.decode(savedInstanceState?.getString(KEY_PAGE))
        binding.toolbar.title = getString(R.string.app_name)
        ToolbarTitle.letWrap(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { leavePage() }
        onBackPressedDispatcher.addCallback(this, pageBack)
        binding.rowSubscriptionPage.setOnClickListener { showPage(SettingsPage(PageKind.SUBSCRIPTION)) }
        binding.rowAppPage.setOnClickListener { showPage(SettingsPage(PageKind.APP)) }
        binding.rowSetupGuide.setOnClickListener { startActivity(SetupGuideActivity.intent(this, null).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)) }

        // Build the backup controller now that Hilt has injected sessionManager,
        // syncDatabase, and subscriptionManager. The launchers above already reference
        // backupController in their callbacks — those only fire on user action after
        // onCreate completes, so the lateinit ordering is safe.
        backupController = BackupFlowController(
            activity = this,
            sessionManager = sessionManager,
            keyManager = keyManager,
            syncDatabase = syncDatabase,
            subscriptionManager = subscriptionManager,
            // An import can change the device-wide time-zone switch too (ImportManager applies it).
            onImportComplete = { buildAccountCards(); refreshTimeZoneUpdatesUi(); refreshVerboseLoggingUi(); refreshFileLoggingUi() },
        )

        // Restore the in-flight export choice if the Activity was recreated while the SAF
        // create-document picker was in front (otherwise a full backup could silently
        // downgrade to settings-only). The passphrase is collected after the picker, so
        // nothing secret is persisted here.
        savedInstanceState?.let {
            backupController.restoreState(it, KEY_PENDING_EXPORT_INCLUDE)
        }

        binding.btnAddAccount.setOnClickListener {
            val intent = Intent(this, LoginActivity::class.java)
            intent.putExtra(SyncConstants.EXTRA_ADD_ACCOUNT, true)
            startActivity(intent)
        }

        binding.textVersion.text = "${getString(R.string.app_name)} ${getString(R.string.version_label)}"
        // Append the live Room schema version, e.g. "… v1.6.13 (db 7)", so a migration can be
        // verified just by reading this line (or asking a user). Read off the main thread since
        // touching readableDatabase opens the DB (and applies any pending migration).
        CoroutineScope(Dispatchers.IO).launch {
            val dbVersion = try { syncDatabase.openHelper.readableDatabase.version } catch (_: Exception) { -1 }
            withContext(Dispatchers.Main) {
                binding.textVersion.text =
                    "${getString(R.string.app_name)} ${getString(R.string.version_label)} (db $dbVersion)"
            }
        }

        binding.linkPrivacyPolicy.setOnClickListener { openExternalUrl(getString(R.string.url_privacy_policy)) }
        binding.linkTermsConditions.setOnClickListener { openExternalUrl(getString(R.string.url_terms_conditions)) }
        binding.linkThirdPartyLicences.setOnClickListener { openLicences() }

        binding.btnViewLogs.setOnClickListener {
            startActivity(Intent(this, LogViewerActivity::class.java))
        }

        binding.btnSendReport.setOnClickListener { sendReport() }

        binding.btnExportBackup.setOnClickListener {
            backupController.showExportBackupDialog(exportBackupLauncher)
        }
        binding.btnImportBackup.setOnClickListener {
            // "*/*" because the .sppbackup extension has no registered MIME on most devices.
            FileDialogs.open(this, importBackupLauncher, arrayOf("*/*"))
        }
        binding.btnDataBackups.setOnClickListener {
            startActivity(Intent(this, BackupSettingsActivity::class.java))
        }
        // The start the user's own start-over makes ("Sign in again" on the recovery screen, 2.2.10): on to the sign-in at its
        // end, and no start-up dialog in the way. Never on a restore, nor from Recents another day: the system keeps the
        // original intent, extras and all.
        val signsIn = intent.getBooleanExtra(DataRecovery.EXTRA_SIGN_IN, false) && savedInstanceState == null &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        // Nor on the opening that ends the setup guide, which has just said it all.
        fromGuide = if (savedInstanceState != null) savedInstanceState.getBoolean(KEY_FROM_GUIDE, false)
            else intent.getBooleanExtra(SetupGuideActivity.EXTRA_FROM_GUIDE, false) && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        // Start-up dialogs one at a time, posted so they show after layout: the battery dialog (shown
        // synchronously below) goes first, and its dismissal brings the next; then the outdated-time-zone-data
        // notice, otherwise the first-run nudge to set up backups. The battery dialog comes on every open while
        // the app is not exempt, so the notice used to wait behind it for good. None of them on a screen opened for the
        // decision about a new event in a shared calendar: that dialog is what the user came for.
        binding.root.post {
            if (batteryDialogShown || openedForNewEventHold || signsIn || fromGuide) return@post
            showNextStartupNotice()
        }
        bindInfo(binding.infoBackup, R.string.backup_section_title, R.string.info_backup_body)

        // Debug-only: empirical probe for Proton's contact-photo size limit.
        if (me.proton.sync.BuildConfig.DEBUG) {
            binding.labelDebugSection.visibility = View.VISIBLE
            binding.btnCalibratePhotoSize.visibility = View.VISIBLE
            binding.btnCalibratePhotoSize.setOnClickListener { showCalibratePhotoSizeDialog() }
            binding.btnSimulateVanished.visibility = View.VISIBLE
            binding.btnSimulateVanished.setOnClickListener { showSimulateVanishedDialog() }
        }

        setupSyncAllAccountsButton()

        // Debug builds only: run a command passed by adb through DebugCommandActivity. Never on a restore:
        // the system keeps the original intent, extras and all.
        handleDebugCommand(intent, restored = savedInstanceState != null)
        // Tapped from the prompt about a new event in a shared calendar: its decision dialog, and no other start-up dialog.
        handleNewEventHoldIntent(intent, restored = savedInstanceState != null, fromCreate = true)
        // Re-created while that dialog was up (rotation, dark mode, a language change): it comes back, alone.
        val accounts = { name: String -> accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).firstOrNull { it.name == name } }
        if (newEventHoldDialog.restoreState(savedInstanceState, accounts) { refreshNewEventHolds(it) }) openedForNewEventHold = true

        setupVerboseLoggingToggle()
        setupFileLoggingToggle()
        refreshTimeZoneUpdatesUi()

        // Request battery optimization exemption if not already granted
        batteryDialogShown = if (openedForNewEventHold || signsIn || fromGuide) false else requestBatteryOptimizationIfNeeded()

        binding.btnBatterySettings.setOnClickListener {
            try {
                // Open app-specific settings where battery optimization can be changed
                val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (e: Exception) {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (e2: Exception) {
                    startActivity(Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS))
                }
            }
        }

        // Calm redesign: the status hero + quick-tools delegate to the (hidden) original
        // buttons so every existing handler is reused unchanged.
        binding.btnHeroSyncAll.setOnClickListener { binding.btnSyncAllAccounts.performClick() }
        binding.btnHeroSyncAll.setOnLongClickListener { binding.btnSyncAllAccounts.performLongClick() }
        binding.tileLogs.setOnClickListener { binding.btnViewLogs.performClick() }
        binding.tileBackup.setOnClickListener { binding.btnDataBackups.performClick() }
        binding.tileBattery.setOnClickListener { binding.btnBatterySettings.performClick() }
        binding.btnEmptyConnect.setOnClickListener { binding.btnAddAccount.performClick() }
        binding.btnEmptyImport.setOnClickListener { FileDialogs.open(this, importBackupLauncher, arrayOf("*/*")) }
        updateHeroStats()

        setupLanguageSelector()

        setupSubscriptionBanner()

        // Tap-to-explain (i) icons on the main-screen settings rows.
        bindInfo(binding.infoLanguage, R.string.label_language, R.string.info_language_body)
        bindTimeZoneUpdatesInfo()
        bindInfo(binding.infoBackgroundSync, R.string.label_background_sync_title, R.string.info_background_sync_body)
        bindInfo(binding.infoVerboseLogging, R.string.label_verbose_logging_title, R.string.info_verbose_logging_body)
        bindInfo(binding.infoFileLogging, R.string.label_file_logging_title, R.string.info_file_logging_body)
        bindInfo(binding.infoBtnSyncAllAccounts, R.string.btn_sync_all_accounts, R.string.info_btn_sync_all_accounts_body)

        buildAccountCards()
        // With several accounts the first one's; the other cards say that they need one too.
        if (signsIn) accountCardHandles.firstOrNull { signInNeeded(it.parentAccount) }?.binding?.btnReauth?.performClick()
    }

    /**
     * Finds names Android invented that an earlier version already wrote to Proton, and offers to
     * take them off again.
     *
     * Two steps on purpose. The scan reads and reports; only the second dialog writes, and it
     * states the count before it does. This is the one place in the feature that changes anything
     * on the server.
     */
    private fun repairInventedNames(account: android.accounts.Account) {
        val progress = AppDialogBuilder(this)
            .setTitle(R.string.label_name_repair)
            .setMessage(R.string.name_repair_scanning)
            .setCancelable(false)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(
            applicationContext, me.proton.sync.backup.BackupDependenciesEntryPoint::class.java
        )
        val repair = me.proton.sync.contacts.ContactNameRepair(
            deps.apiClient(), deps.contactDecryptor(), deps.sessionManager(), deps.keyManager()
        )

        val job = lifecycleScope.launch {
            val findings = try {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    repair.scan(account) { _, _ -> }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.dismiss()
                AppDialogBuilder.showMessage(
                    this@SyncSettingsActivity,
                    getString(R.string.name_repair_failed, e.message ?: e.javaClass.simpleName),
                    title = R.string.label_name_repair,
                )
                return@launch
            }
            progress.dismiss()
            if (findings.isEmpty()) {
                AppDialogBuilder(this@SyncSettingsActivity)
                    .setTitle(R.string.label_name_repair)
                    .setMessage(R.string.name_repair_none)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return@launch
            }
            val preview = findings.joinToString(LINE_BREAK) {
                it.displayName + "  ->  " + it.inventedName
            }
            AppDialogBuilder(this@SyncSettingsActivity)
                .setTitle(R.string.label_name_repair)
                .setMessage(
                    Plurals.text(this@SyncSettingsActivity, R.plurals.name_repair_found, findings.size, findings.size) +
                        LINE_BREAK + LINE_BREAK + preview
                )
                .setPositiveButton(R.string.name_repair_action) { _, _ ->
                    lifecycleScope.launch {
                        val outcome = try {
                            withContext(kotlinx.coroutines.Dispatchers.IO) {
                                repair.repair(account, findings, syncDatabase.contactSyncDao())
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            // The screen went away. Reporting that as a repair failure told the user
                            // their contacts were left half-fixed by an error, when they had simply
                            // navigated off, and swallowing it here would also break cancellation.
                            throw e
                        } catch (e: Exception) {
                            AppDialogBuilder.showMessage(
                                this@SyncSettingsActivity,
                                getString(R.string.name_repair_failed, e.message ?: e.javaClass.simpleName),
                                title = R.string.label_name_repair,
                            )
                            return@launch
                        }
                        // All repaired: a toast. Some left unchanged is a partial failure, and its second number lost its
                        // meaning where a toast cut it (Greek with four digits): a message with the flow's title.
                        if (outcome.failed == 0) {
                            val text = Plurals.text(this@SyncSettingsActivity, R.plurals.name_repair_done, outcome.repaired, outcome.repaired)
                            Toast.makeText(this@SyncSettingsActivity, text, Toast.LENGTH_LONG).show()
                        } else {
                            AppDialogBuilder.showMessage(
                                this@SyncSettingsActivity,
                                Plurals.text(this@SyncSettingsActivity, R.plurals.name_repair_partial, outcome.repaired, outcome.repaired, outcome.failed),
                                title = R.string.label_name_repair,
                            )
                        }
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
        progress.setOnShowListener {
            progress.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                .setOnClickListener {
                    job.cancel()
                    progress.dismiss()
                }
        }
        progress.show()
    }

    /** Separates a choice from the sentence explaining what it does. */
    private val LINE_BREAK = System.lineSeparator()

    private fun nameModeLabel(mode: ContactNameMode): Int = when (mode) {
        ContactNameMode.ANDROID -> R.string.name_mode_android
        ContactNameMode.NICKNAME -> R.string.name_mode_nickname
        ContactNameMode.GIVEN -> R.string.name_mode_given
        ContactNameMode.FAMILY -> R.string.name_mode_family
    }

    /**
     * The four choices, each with the consequence spelled out underneath.
     *
     * Written as outcomes rather than field names because the field name alone does not tell
     * anybody that one of these options is the reason a contact currently reads "app@example com".
     */
    private fun chooseNameMode(accountName: String, onChosen: (ContactNameMode) -> Unit) {
        val modes = listOf(
            ContactNameMode.ANDROID, ContactNameMode.NICKNAME,
            ContactNameMode.GIVEN, ContactNameMode.FAMILY,
        )
        val labels = modes.map {
            val text = getString(nameModeLabel(it)) + LINE_BREAK + getString(nameModeDescription(it))
            android.text.SpannableString(text)
        }.toTypedArray<CharSequence>()
        val current = ContactNameMode.of(this, accountName)
        AppDialogBuilder(this)
            .setTitle(R.string.name_mode_title)
            .setSingleChoiceItems(labels, modes.indexOf(current)) { dialog, which ->
                val chosen = modes[which]
                dialog.dismiss()
                if (chosen == current) return@setSingleChoiceItems
                ContactNameMode.set(this, accountName, chosen)
                onChosen(chosen)
                AppDialogBuilder.showMessage(this, R.string.name_mode_changed)
                // The re-apply rides the next sync rather than starting one here: it only rewrites
                // contacts Proton has no structured name for, and it should not queue a full sync
                // behind a setting the user may still be reading about.
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun nameModeDescription(mode: ContactNameMode): Int = when (mode) {
        ContactNameMode.ANDROID -> R.string.name_mode_android_desc
        ContactNameMode.NICKNAME -> R.string.name_mode_nickname_desc
        ContactNameMode.GIVEN -> R.string.name_mode_given_desc
        ContactNameMode.FAMILY -> R.string.name_mode_family_desc
    }

    /**
     * Wire an (i) info icon to open a dialog explaining the option it sits next to.
     * Title is the option's own label; body is the verbose explanation (with any
     * real-world caveats). Used for nearly every settings row (the time-zone row has its own,
     * [bindTimeZoneUpdatesInfo]); see [bindAccountCardInfoIcons] for the per-account-card icons.
     */
    private fun bindInfo(icon: View, @androidx.annotation.StringRes titleRes: Int, @androidx.annotation.StringRes bodyRes: Int) {
        icon.setOnClickListener {
            AppDialogBuilder(this)
                .setTitle(titleRes)
                .setMessage(bodyRes)
                .setPositiveButton(R.string.btn_info_dismiss, null)
                .show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        page?.let { outState.putString(KEY_PAGE, it.encode()) }
        // Non-secret: lets a full export survive a recreation during the SAF picker.
        // The actual backup orchestration lives in [BackupFlowController].
        backupController.saveState(outState, KEY_PENDING_EXPORT_INCLUDE)
        // A notice still waiting for its answer comes back on the re-created screen.
        outState.putBoolean(KEY_TZ_NOTICE_SHOWING, tzNoticeDialog?.isShowing == true)
        // So does the decision dialog about a new event in a shared calendar, and the screen opened for it stays so.
        outState.putBoolean(KEY_OPENED_FOR_NEW_EVENT_HOLD, openedForNewEventHold)
        // Through a rotation, dark mode or a language change only: the next opening asks again.
        outState.putBoolean(KEY_FROM_GUIDE, fromGuide && isChangingConfigurations)
        newEventHoldDialog.saveState(outState)
    }

    override fun onDestroy() {
        // Close the notice with the window it belongs to (no leaked window); not an answer.
        tzNoticeDialog?.dismiss()
        tzNoticeDialog = null
        deletionDialog?.dismiss()
        deletionDialog = null
        super.onDestroy()
    }

    /** The start-up dialog after the battery dialog: the outdated-time-zone-data notice, else the backup nudge. */
    private fun showNextStartupNotice() {
        if (isFinishing || isDestroyed) return
        if (maybeShowTzDataNotice()) return
        maybeShowBackupReminder()
    }

    /**
     * One-time first-run nudge recommending regular backups — shown to existing users
     * too (they're the cohort most at risk right now). Offers a one-tap route to enable
     * the in-app automatic backups, or a link to Proton's web export. Suppressed once the
     * user has already enabled auto-backups.
     *
     * [force] (the backup_reminder debug command) shows it whatever those conditions say.
     */
    private fun maybeShowBackupReminder(force: Boolean = false) {
        if (isFinishing || isDestroyed) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (!force) {
            if (prefs.getBoolean(SyncPreferences.KEY_BACKUP_ENABLED, false)) return // already set up
            if (prefs.getBoolean(SyncPreferences.KEY_BACKUP_REMINDER_OPTED_OUT, false)) return // user opted out for good

            // Re-show at most once per interval (weekly by default). Existing users who saw the old
            // one-shot have no last-shown stamp, so they get nudged on the next open, then weekly.
            val lastShown = prefs.getLong(SyncPreferences.KEY_BACKUP_REMINDER_LAST_SHOWN_MS, 0L)
            val intervalMs = SyncPreferences.BACKUP_REMINDER_INTERVAL_DAYS * 24L * 60L * 60L * 1000L
            if (lastShown > 0L && System.currentTimeMillis() - lastShown < intervalMs) return
        }

        val d = resources.displayMetrics.density
        val pad = (24 * d).toInt()
        val body = android.widget.TextView(this).apply {
            text = getString(R.string.backup_reminder_body)
            textSize = 15f
        }
        val dontRemind = android.widget.CheckBox(this).apply {
            text = getString(R.string.backup_reminder_dont_remind)
            setPadding(paddingLeft, (16 * d).toInt(), paddingRight, paddingBottom)
        }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, 0)
            addView(body)
            addView(dontRemind)
        }

        var engaged = false
        val dialog = AppDialogBuilder(this)
            .setTitle(R.string.backup_reminder_title)
            .setView(container)
            .setPositiveButton(R.string.backup_reminder_enable) { _, _ ->
                engaged = true
                startActivity(Intent(this, BackupSettingsActivity::class.java))
            }
            .setNeutralButton(R.string.backup_reminder_proton_export) { _, _ ->
                engaged = true
                showProtonExportHelp()
            }
            .setNegativeButton(R.string.backup_reminder_later, null)
            .create()
        dialog.setOnDismissListener {
            // Honour the checkbox only when the user is declining (Later / back / tap-outside),
            // not when they tapped through to set up backups or open the Proton export.
            if (!engaged && dontRemind.isChecked && !isFinishing && !isDestroyed) {
                confirmBackupReminderOptOut()
            }
        }
        dialog.show()
        // Stamp the show time so the next nudge is at least one interval away.
        prefs.edit().putLong(SyncPreferences.KEY_BACKUP_REMINDER_LAST_SHOWN_MS, System.currentTimeMillis()).apply()
    }

    /**
     * The backup reminder's "Proton web export". Proton's web apps export contacts (.vcf) and calendars
     * (.ics) from different places, and its help centre explains each on its own page, so this asks
     * which one. (It used to open the guide to importing a calendar.)
     */
    private fun showProtonExportHelp() {
        val pages = arrayOf(
            R.string.sync_contacts to "https://proton.me/support/proton-contacts",
            R.string.sync_calendar to "https://proton.me/support/protoncalendar-calendars"
        )
        AppDialogBuilder(this)
            .setTitle(R.string.backup_reminder_proton_export)
            .setItems(pages.map { getString(it.first) }.toTypedArray()) { _, which ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(pages[which].second)))
                } catch (_: Exception) { /* no browser */ }
            }
            .show()
    }

    /** Second, deliberate confirmation before we stop reminding about backups for good. */
    private fun confirmBackupReminderOptOut() {
        AppDialogBuilder(this)
            .setTitle(R.string.backup_reminder_optout_title)
            .setMessage(R.string.backup_reminder_optout_body)
            .setPositiveButton(R.string.backup_reminder_optout_confirm) { _, _ ->
                PreferenceManager.getDefaultSharedPreferences(this)
                    .edit().putBoolean(SyncPreferences.KEY_BACKUP_REMINDER_OPTED_OUT, true).apply()
            }
            .setNegativeButton(R.string.backup_reminder_optout_cancel, null)
            .show()
    }

    /**
     * Wire the (i) info icons on a single account card. The dialog title reuses each
     * option's own label; the body is its verbose explanation. Several options share
     * a body (the two fallback rows, the two notify-on-failure rows, the two sync-mode
     * radios, the past/future range rows) because the explanation is identical.
     */
    private fun bindAccountCardInfoIcons(c: SettingsAccountCardBinding) {
        bindInfo(c.infoDisplayName, R.string.label_display_name, R.string.info_display_name_body)
        bindInfo(c.infoEventLoop, R.string.sync_interval_title, R.string.info_event_loop_body)
        bindInfo(c.infoNotifyInProgress, R.string.label_notify_in_progress, R.string.info_notify_in_progress_body)
        bindInfo(c.infoSyncContacts, R.string.sync_contacts, R.string.info_sync_contacts_body)
        bindInfo(c.infoContactsFallback, R.string.dialog_title_contacts_fallback, R.string.info_fallback_full_sync_body)
        bindInfo(c.infoNotifyContacts, R.string.label_notify_on_failure, R.string.info_notify_on_failure_body)
        bindInfo(c.infoSyncCalendar, R.string.sync_calendar, R.string.info_sync_calendar_body)
        bindInfo(c.infoDefaultCalendar, R.string.label_default_calendar, R.string.info_default_calendar_body)
        bindInfo(c.infoNewEventHolds, R.string.notification_new_event_hold_title, R.string.info_new_event_holds_body)
        bindInfo(c.infoNewEventKept, R.string.notification_new_event_hold_title, R.string.info_new_event_holds_body)
        bindInfo(c.infoIncludeExternal, R.string.label_include_external_calendars, R.string.info_include_external_calendars_body)
        bindInfo(c.infoSyncModeAll, R.string.calendar_timeframe_title, R.string.info_sync_mode_body)
        bindInfo(c.infoSyncModeCustom, R.string.calendar_timeframe_title, R.string.info_sync_mode_body)
        bindInfo(c.infoPastEvents, R.string.calendar_timeframe_title, R.string.info_sync_range_window_body)
        bindInfo(c.infoFutureEvents, R.string.calendar_timeframe_title, R.string.info_sync_range_window_body)
        bindInfo(c.infoTrimOldEvents, R.string.label_trim_old_events, R.string.info_trim_old_events_body)
        bindInfo(c.infoCalendarFallback, R.string.dialog_title_calendar_fallback, R.string.info_fallback_full_sync_body)
        bindInfo(c.infoPollAttendee, R.string.label_poll_attendee_status, R.string.info_poll_attendee_body)
        bindInfo(c.infoNotifyCalendar, R.string.label_notify_on_failure, R.string.info_notify_on_failure_body)
        bindInfo(c.infoSendInvites, R.string.label_send_email_invites, R.string.info_send_invites_body)
        bindInfo(c.infoSendUpdates, R.string.label_send_email_updates, R.string.info_send_updates_body)
        bindInfo(c.infoSendCancellations, R.string.label_send_email_cancellations, R.string.info_send_cancellations_body)
        bindInfo(c.infoSendReplies, R.string.label_send_email_replies, R.string.info_send_replies_body)
        bindInfo(c.infoInviteSubjectTitle, R.string.label_invite_subject_include_title, R.string.info_invite_subject_title_body)
        // Action buttons on the card.
        bindInfo(c.infoBtnSyncContacts, R.string.btn_sync_contacts, R.string.info_btn_sync_contacts_body)
        bindInfo(c.infoBtnSyncCalendar, R.string.btn_sync_calendar, R.string.info_btn_sync_calendar_body)
        bindInfo(c.infoBtnSyncNow, R.string.btn_sync_now, R.string.info_btn_sync_now_body)
        bindInfo(c.infoBtnReauth, R.string.recovery_setup_button, R.string.info_btn_reauth_body)
        bindInfo(c.infoBtnRemove, R.string.btn_remove, R.string.info_btn_remove_body)
    }

    /** The second licence check after returning to this screen; see onResume. */
    private var licenceRecheck: Job? = null

    /** The wait for Billing before Google Play's payment message; see onResume. */
    private var paymentMessages: Job? = null

    /**
     * Keeps the card rows that show a stored value true while the screen is open. Each card's "Remove older events from
     * this phone" row: the choices, the "Include external calendars" switch and the calendar types each sync notes can
     * change under it (a sync forgetting a choice, "Remove synced data" finishing after the screen was re-created); the
     * calendar mappings it also counts are caught when the account's calendar sync ends (refreshSyncIndicators). Each
     * card's "Default calendar" row: the record a calendar sync or a change made on the row writes, also a change that
     * completes after a rotation re-created the screen. Each card's header line and rows about new events held in shared
     * calendars: the entries a sync holds or drops, and every answer, wherever it was given (the notification, the
     * dialog, a debug verb). A field: SharedPreferences holds its listeners only weakly. Called on the main thread.
     */
    private val cardRowListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null) return@OnSharedPreferenceChangeListener
        val handles = accountCardHandles.toList()
        for (handle in handles) {
            val name = handle.parentAccount.name
            // A calendar's type is the account's own range key, not one of an account whose name starts with its own and an
            // underscore (SyncPreferences.rangeKeysOf): that one's change redrew this card too.
            if (key == SyncPreferences.calendarTrimPastKey(name) || key == SyncPreferences.includeExternalCalendarsKey(name) ||
                (key.endsWith("_external") && SyncPreferences.rangeKeysOf(listOf(key), name, handles.map { it.parentAccount.name }).isNotEmpty())
            ) refreshTrimValue(handle.parentAccount)
            if (key == SyncPreferences.primaryCalendarLastKey(name)) refreshDefaultCalendarValue(handle.parentAccount)
            if (key == SyncPreferences.newEventHoldsKey(name)) refreshNewEventHolds(handle.parentAccount)
            // Posted with the sign-in notification and removed with it (ProtonSyncApp.notifyReLoginRequired).
            if (key == SyncPreferences.reLoginReasonKey(name)) refreshSignInNeeded(handle.parentAccount)
            // The contact filter removal question (B-107): asked, answered or settled, the card says so.
            if (me.proton.sync.RemoteDeletionGuard.isStateKey(key, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER, name)) {
                bindContactFilterQuestion(handle.binding, handle.overview, name)
            }
            // A large deletion on Proton held for the user's answer (B-107, 2.2.8): the same, for both types.
            if (me.proton.sync.RemoteDeletionGuard.isStateKey(key, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS, name) ||
                me.proton.sync.RemoteDeletionGuard.isStateKey(key, me.proton.sync.RemoteDeletionGuard.TYPE_CALENDAR, name)
            ) {
                bindDeletionQuestion(handle.overview, name)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from Android's settings with the access given there.
        syncWhatIsAllowedNow()
        // One check of the subscription per opening (2.2.10, B-010): the direct version asked its licence proxy twice
        // here (connect() and refreshState() both did), and its connect() is the background check, at most one an hour,
        // since. The play version connects Billing and reads the purchases, as before.
        CoroutineScope(Dispatchers.IO).launch {
            subscriptionManager.refreshForSettings()
            withContext(Dispatchers.Main) { updateSubscriptionBanner() }
        }
        // Back from Paddle's payment page (direct) or Google Play's subscription page (play) with sync off for a
        // pause, an unpaid renewal or a Google Play hold or pause: the provider can take a moment to collect, to
        // lift the hold or to resume, and while sync is off nothing else re-checks until the next app start (in the
        // direct version at most one an hour). So look once more, shortly after.
        val sub = subscriptionManager.currentState()
        licenceRecheck?.cancel()
        licenceRecheck = if (sub is SubscriptionState.Expired && (sub.paused || sub.paymentFailed || sub.suspended)) {
            lifecycleScope.launch {
                delay(LICENCE_RECHECK_DELAY_MS)
                withContext(Dispatchers.IO) { subscriptionManager.refreshState() }
            }
        } else null
        // Google Play's own message about a declined payment (play version; nothing in the direct one). On the
        // phone it is the only word about a grace period, which a Play purchase does not show. Not on a screen a
        // debug command opened: Google's snackbar would cover what the command is there to show.
        paymentMessages?.cancel()
        paymentMessages = if (openedByDebugCommand) null else lifecycleScope.launch {
            BillingUi.showPaymentMessages(this@SyncSettingsActivity, subscriptionManager)
        }
        updateSubscriptionBanner()
        // Before the cards are built, so no change between a card's read and the registration goes unseen.
        PreferenceManager.getDefaultSharedPreferences(this).registerOnSharedPreferenceChangeListener(cardRowListener)
        buildAccountCards()
        // New events held in shared calendars: drop the ones deleted, moved or synced meanwhile, and post their prompts
        // again (silently), off the main thread. The cards follow through cardRowListener.
        val app = applicationContext
        for (account in accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)) {
            if (me.proton.sync.calendar.NewEventHoldStore.snapshot(PreferenceManager.getDefaultSharedPreferences(this), account.name).isEmpty()) continue
            lifecycleScope.launch(Dispatchers.IO) { me.proton.sync.calendar.NewEventHolds.refreshOutsideSync(app, account, syncDatabase) }
        }
        maybeOfferDisplayNameRecovery()
        // The log viewer offers the same verbose toggle, so this screen has to re-read it on
        // the way back rather than trusting what it drew when it was created.
        refreshVerboseLoggingUi()
        refreshTimeZoneUpdatesUi()

        // Live "syncing now" indicator. Android fires this listener on a binder
        // thread whenever any sync starts or stops on the device — including the
        // periodic / scheduled syncs we don't initiate ourselves. We marshal back
        // to the main thread before touching views.
        if (syncStatusObserverHandle == null) {
            syncStatusObserverHandle = ContentResolver.addStatusChangeListener(
                ContentResolver.SYNC_OBSERVER_TYPE_ACTIVE
            ) {
                mainHandler.post { refreshSyncIndicators() }
            }
        }
        refreshSyncIndicators()
        // Android's own automatic sync switch, changed while this screen is in front (the quick settings tile, for
        // one): the hero's line follows at once. Android fires this on a binder thread for any sync setting.
        if (autoSyncObserverHandle == null) {
            autoSyncObserverHandle = ContentResolver.addStatusChangeListener(
                ContentResolver.SYNC_OBSERVER_TYPE_SETTINGS
            ) {
                mainHandler.post { if (!isFinishing && !isDestroyed) refreshAutoSyncNotice() }
            }
        }
        refreshAutoSyncNotice()
    }

    override fun onPause() {
        super.onPause()
        PreferenceManager.getDefaultSharedPreferences(this).unregisterOnSharedPreferenceChangeListener(cardRowListener)
        licenceRecheck?.cancel()
        licenceRecheck = null
        paymentMessages?.cancel()
        paymentMessages = null
        // Push any buffered log lines to disk now, so a user who leaves the app to grab the
        // file (e.g. to send it in) finds it up to date.
        if (FileLogController.isActive()) FileLogController.flushNow()
        mainHandler.removeCallbacks(syncPollRunnable)
        syncStatusObserverHandle?.let {
            // Intentional: listener may already be removed if framework garbage-collected the handle
            try { ContentResolver.removeStatusChangeListener(it) } catch (_: Throwable) {}
        }
        syncStatusObserverHandle = null
        autoSyncObserverHandle?.let {
            try { ContentResolver.removeStatusChangeListener(it) } catch (_: Throwable) {}
        }
        autoSyncObserverHandle = null
    }

    /**
     * The hero's line while Android's own automatic sync switch ("Auto sync data") is off: then no account syncs by
     * itself, not at its interval, not a Fallback full sync, not a setting's sync, only what the user starts
     * (SyncScheduling's background rule, the owner's rule since 2.2.0). Hidden while the subscription lets no sync
     * start, which the hero says instead. Only reads the switch. On every resume, with every hero update and when
     * Android reports a change of its sync settings ([autoSyncObserverHandle]). Main thread.
     */
    private fun refreshAutoSyncNotice() {
        val off = try {
            !ContentResolver.getMasterSyncAutomatically()
        } catch (e: Exception) {
            false
        }
        binding.textAutoSyncOff.visibility = if (off && subscriptionManager.isSyncAllowed()) View.VISIBLE else View.GONE
    }

    /**
     * Walks the rendered account cards and shows/hides each card's sync-progress
     * indicator based on whether either ContentResolver authority is currently
     * mid-sync for that account. Cheap — `isSyncActive` is a binder read.
     */
    private fun refreshSyncIndicators() {
        // Three visual states per card:
        //   active  — sync currently running     → spinning indeterminate ring
        //   pending — user just pressed sync, Android queued it behind another account's
        //             same-authority sync         → static empty ring (no animation)
        //   idle    — neither                    → indicator hidden
        //
        // isSyncActive() requires READ_SYNC_STATS (manifest, normal protection). If a
        // vendor strips the permission, swallow the SecurityException so the activity
        // still opens.
        val now = System.currentTimeMillis()
        // Drop entries older than the TTL — we never want a stale "queued" indicator
        // after the user comes back to the screen days later.
        userRequested.entries.removeAll { (what, asked) -> !stillAskedFor(asked, now, lastResult(what.first, what.second)) }

        // Track whether any sync is active across all accounts so we can disable the
        // global "Sync all accounts" button alongside the per-card ones. v1.4.21.
        // v1.4.22: per-card disable is now per-account; only the global button cares
        // about "any account in flight".
        var anyActive = false
        var anyPending = false
        var pageBusy = false
        val resyncInFlight = fullResyncInFlightAccounts
        val anyResyncInFlight = resyncInFlight.isNotEmpty()

        for (handle in accountCardHandles) {
            var calendarActive = false
            var contactsActive = false
            val active = try {
                calendarActive = ContentResolver.isSyncActive(handle.parentAccount, SyncConstants.AUTHORITY_CALENDAR)
                contactsActive = ContentResolver.isSyncActive(handle.abAccount, SyncConstants.AUTHORITY_CONTACTS)
                calendarActive || contactsActive
            } catch (e: SecurityException) {
                SyncLog.w("SyncSettings", "isSyncActive denied: ${e.message}")
                false
            }
            // A calendar sync changes what the "Remove older events" row counts, the calendar mappings above all, which
            // no preference reports (cardRowListener sees the rest): its end redraws the row. It redraws the "Default
            // calendar" row too, whose name is read from those mappings: a rename on Proton, or the chosen calendar's
            // first sync, leaves the record, which holds ids only, as it was.
            val calendarSyncEnded = !calendarActive && handle.parentAccount.name in calendarSyncSeen
            if (calendarActive) calendarSyncSeen.add(handle.parentAccount.name)
            else if (calendarSyncSeen.remove(handle.parentAccount.name)) refreshTrimValue(handle.parentAccount)
            if (calendarSyncEnded) refreshDefaultCalendarValue(handle.parentAccount)
            if (active) anyActive = true
            // Once a sync becomes active, it's no longer "queued" — drop the marker.
            // Each type for itself: the calendar may still wait behind another account's when the contacts are through.
            if (calendarActive) userRequested.remove(handle.parentAccount.name to "calendar")
            if (contactsActive) userRequested.remove(handle.parentAccount.name to "contacts")
            val pending = !active && userRequested.keys.any { it.first == handle.parentAccount.name }
            if (pending) anyPending = true

            val frame = handle.overview.syncIndicator
            val progress = handle.overview.syncIndicatorProgress
            val queued = handle.overview.syncIndicatorQueued
            when {
                active -> {
                    progress.visibility = View.VISIBLE
                    queued.visibility = View.GONE
                    frame.visibility = View.VISIBLE
                }
                pending -> {
                    progress.visibility = View.GONE
                    queued.visibility = View.VISIBLE
                    frame.visibility = View.VISIBLE
                }
                else -> frame.visibility = View.GONE
            }
            // Per-card disable: only this account's force-resync state matters here.
            // A force-resync of a different account is allowed to proceed in parallel
            // (different rows / tables / calendars).
            val cardResyncInFlight = handle.parentAccount.name in resyncInFlight
            val cardEnabled = !cardResyncInFlight && !active && !pending
            handle.binding.btnSyncContacts.isEnabled = cardEnabled
            handle.binding.btnSyncCalendar.isEnabled = cardEnabled
            handle.binding.btnSyncNow.isEnabled = cardEnabled
            // As holding one of these buttons does: no full re-sync into a sync that runs.
            // Nor for an account that must sign in again, as "Sync now" is not there then either ([refusesResync]).
            val resyncEnabled = cardEnabled && !signInNeeded(handle.parentAccount)
            handle.binding.rowFullResync.isEnabled = resyncEnabled
            handle.binding.rowFullResync.alpha = if (resyncEnabled) 1f else 0.4f
            if (page?.account == handle.parentAccount.name) pageBusy = active || pending || cardResyncInFlight
            handle.overview.btnOverviewSyncContacts.isEnabled = cardEnabled
            handle.overview.btnOverviewSyncCalendar.isEnabled = cardEnabled

            // The Android sync framework fires this listener when a sync transitions
            // active ↔ inactive. Re-render the date labels every tick so a sync that
            // just succeeded or failed is reflected on screen without the user having
            // to leave and re-enter Settings. Cheap (4 SharedPreferences reads + a
            // handful of view updates) and idempotent.
            handle.refreshSyncDates()
        }

        // The account's page says that it syncs, as its card on the overview does.
        binding.pageProgress.visibility = if (page?.account == null) View.GONE else if (pageBusy) View.VISIBLE else View.INVISIBLE

        // Calm: keep the overview status hero (status + contacts/events counts) in step with
        // live sync results — so the counts climb during a sync and settle when it finishes,
        // without needing to reopen the app.
        if (accountCardHandles.isNotEmpty()) {
            updateHeroStatus(accountCardHandles.map { it.parentAccount })
            updateHeroStats()
        }

        // Global "Sync all accounts" button — disabled if any account is syncing OR a
        // force resync is in flight on any account.
        binding.btnSyncAllAccounts.isEnabled = !anyResyncInFlight && !anyActive

        // Safety-net poll: the ACTIVE observer can fire before isSyncActive() settles, which would
        // otherwise leave the last-finishing account's spinner stuck until the screen is reopened.
        // Re-arm a short re-check while anything is still active or queued, or a full re-sync is being
        // prepared (one an earlier screen started ends without telling this one); stop once everything is idle.
        mainHandler.removeCallbacks(syncPollRunnable)
        if (anyActive || anyPending || anyResyncInFlight) {
            mainHandler.postDelayed(syncPollRunnable, SYNC_POLL_INTERVAL_MS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDebugCommand(intent, restored = false)
        handleNewEventHoldIntent(intent, restored = false, fromCreate = false)
    }

    /**
     * The prompt about a new event in a shared calendar was tapped (SyncNotificationHelper.showNewEventHoldPrompt): its
     * decision dialog for that account and event. Or the summary of the waiting events past the prompts' limit was
     * (SyncNotificationHelper.showNewEventHoldSummary, [me.proton.sync.calendar.NewEventHolds.EXTRA_WALK]): the walk
     * through them ([openNewEventHoldWalk]). Never on a restore or from Recents, where Android hands the old intent
     * back; the extras are removed either way. [fromCreate]: in onCreate, where no other start-up dialog may then show
     * ([openedForNewEventHold]). It only opens a dialog for an event that is really waiting or kept, and nothing is
     * decided without a button press, so the exported screen gives another app nothing.
     */
    private fun handleNewEventHoldIntent(intent: Intent?, restored: Boolean, fromCreate: Boolean) {
        if (intent == null) return
        val name = intent.getStringExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_ACCOUNT) ?: return
        val eventId = intent.getLongExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_EVENT, -1L)
        val walk = intent.getBooleanExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_WALK, false)
        intent.removeExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_ACCOUNT)
        intent.removeExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_EVENT)
        intent.removeExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_WALK)
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (walk && !restored && !fromHistory) {
            openNewEventHoldWalk(name, fromCreate)
            return
        }
        if (restored || fromHistory || eventId <= 0) return
        val account = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).firstOrNull { it.name == name } ?: return
        if (fromCreate) openedForNewEventHold = true
        newEventHoldDialog.show(account, eventId) { refreshNewEventHolds(account) }
    }

    /**
     * The summary's tap: the walk through the waiting events of the account [name], oldest first, as the account
     * card's waiting row opens it, and like that row not while a full re-sync of the account is being prepared (an
     * answer would wait with its sync for the re-sync's own request, and the rows it reads may be half wiped).
     */
    private fun openNewEventHoldWalk(name: String, fromCreate: Boolean) {
        val account = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).firstOrNull { it.name == name } ?: return
        if (fromCreate) openedForNewEventHold = true
        if (account.name in fullResyncInFlightAccounts) {
            AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
            return
        }
        newEventHoldDialog.show(account, walk = NewEventHoldDialog.Walk.WAITING) { refreshNewEventHolds(account) }
    }

    /**
     * Debug builds, the verb auto-sync: Android's own automatic sync switch (Settings, Accounts, Auto sync data). It is
     * device-wide, so it covers every account on the phone, other apps' too, not only this app's. [state] `show` only
     * reads it; `on` and `off` set it as that switch does. Nothing else in the app ever changes it (pinned by
     * BackgroundSyncRuleTest): the app's rule is to obey it. Returns the log line.
     */
    private fun debugAutoSync(state: String): String {
        val before = ContentResolver.getMasterSyncAutomatically()
        if (state != "show") ContentResolver.setMasterSyncAutomatically(state == "on")
        val after = ContentResolver.getMasterSyncAutomatically()
        return "auto_sync $state: Android's automatic sync was ${if (before) "on" else "off"}, is ${if (after) "on" else "off"} " +
            "(device-wide: while it is on, every account on the phone syncs by itself, except this app's accounts on " +
            "Manual only: the sync Android starts when the switch turns on ends at its start there, logged as not run, " +
            "and only Android's upload after an edit and a Fallback full sync that is on still run)"
    }

    /**
     * Debug builds: the settings backup buttons without the file picker, on a file in the app's own
     * external files folder (`files/debug/<file>`, default `debug-backup.sppbackup`).
     *
     * - `backup_export`: the export, with accounts and a password when one is given, settings only otherwise.
     * - `backup_import`: the import of that file, as the button runs it when the user confirms and skips
     *   any account already on the phone: accounts, settings, then the subscription step, without the
     *   result dialog. With the `overwrite` extra, as when the user chose to overwrite every account of the
     *   backup that is already on the phone (ImportManager.collidingAccounts): a same-name one is wiped and
     *   provisioned in place, under a Remote to Local full re-sync record (B-092, 2.2.10).
     * - `backup_import_dialog`: the same through the button's own last step, with its result dialog
     *   (BackupFlowController.applyImport).
     * - `backup_restore_subscription`: only the subscription step, without accounts or settings.
     *
     * Logs outcomes only, never credentials, the subscription id or the password.
     */
    private fun handleDebugBackupCommand(command: String, passphrase: String?, fileName: String?, intent: Intent) {
        val tag = "DebugCommand"
        val overwrite = intent.getBooleanExtra("overwrite", false)
        intent.removeExtra("overwrite")
        // A name it cannot take is refused rather than replaced by the default file, which would import another backup.
        if (fileName != null && !fileName.matches(Regex("[A-Za-z0-9._-]+"))) {
            SyncLog.w(tag, "$command ignored: a file name may hold only letters, digits, '.', '_' and '-'")
            return
        }
        val name = fileName ?: "debug-backup.${me.proton.sync.backup.BackupFormat.EXTENSION}"
        val file = java.io.File(getExternalFilesDir("debug"), name)
        val uri = android.net.Uri.fromFile(file)
        lifecycleScope.launch(Dispatchers.IO) {
            if (command == "backup_export") {
                val createdAt = java.time.Instant.now().toString()
                val result = me.proton.sync.backup.ExportManager.export(
                    this@SyncSettingsActivity, uri, sessionManager,
                    includeAccounts = passphrase != null, passphrase = passphrase, createdAtIso = createdAt,
                    subscriptionId = subscriptionManager.subscriptionIdForBackup()
                )
                SyncLog.i(tag, "backup_export: $result -> ${file.absolutePath}")
                return@launch
            }
            val outcome = me.proton.sync.backup.ImportManager.readEnvelope(this@SyncSettingsActivity, uri)
            if (outcome !is me.proton.sync.backup.ImportManager.ReadOutcome.Ok) {
                SyncLog.w(tag, "$command: cannot read ${file.absolutePath}: $outcome")
                return@launch
            }
            val payload = try {
                me.proton.sync.backup.ImportManager.decryptPayload(outcome.info, passphrase)
            } catch (e: Exception) {
                SyncLog.w(tag, "$command: cannot decrypt: ${e.javaClass.simpleName}")
                return@launch
            }
            val info = outcome.info
            SyncLog.i(
                tag,
                "$command: $name from the ${info.sourceFlavor} version ${info.sourceVersionCode}, " +
                    "this is the ${me.proton.sync.BuildConfig.FLAVOR} version; encrypted=${info.encrypted}, " +
                    "accounts=${payload.accounts.size}, settings=${payload.settings.size}, " +
                    "subscription id in file=${payload.subscriptionId != null}"
            )
            if (command == "backup_import_dialog") {
                // The button's own last step, on the main thread as the button starts it.
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) backupController.debugApplyImport(payload)
                    else SyncLog.w(tag, "backup_import_dialog: the screen closed before the import")
                }
                return@launch
            }
            // As the button (BackupFlowController.applyImport): the restore runs to its end even when this screen goes
            // meanwhile, and the subscription and the language still follow.
            withContext(NonCancellable) {
                val result = if (command == "backup_import") {
                    val overwriteNames = if (overwrite) {
                        me.proton.sync.backup.ImportManager.collidingAccounts(this@SyncSettingsActivity, payload).toSet()
                    } else emptySet()
                    if (overwrite) SyncLog.i(tag, "backup_import: overwriting ${overwriteNames.size} account(s) already on this phone")
                    me.proton.sync.backup.ImportManager.apply(
                        this@SyncSettingsActivity, sessionManager, keyManager, syncDatabase, payload,
                        overwriteNames = overwriteNames, restoreSettings = true
                    ).also { SyncLog.i(tag, "backup_import: $it") }
                } else {
                    null
                }
                val taken = me.proton.sync.backup.ImportManager.restoreSubscription(subscriptionManager, payload)
                SyncLog.i(tag, "$command: subscription id taken=$taken")
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        // The button's onImportComplete on this screen.
                        buildAccountCards()
                        refreshTimeZoneUpdatesUi()
                        refreshVerboseLoggingUi()
                        refreshFileLoggingUi()
                    }
                    // As the import button does once its result is seen, also with the screen gone: last, because the
                    // open screens then restart in the restored language.
                    result?.restoredLanguage?.let { me.proton.sync.backup.ImportManager.applyRestoredLanguage(applicationContext, it) }
                }
            }
        }
    }

    /**
     * Debug builds only: run what a button on this screen runs, without tapping it.
     *
     * Driving the app for device tests used to mean finding buttons in UI dumps and tapping screen
     * coordinates, which broke on every scroll position, collapsed card and screen size. adb starts
     * DebugCommandActivity with intent extras instead (`am start` with `-e debug_command sync -e account
     * <name>`, for example), it passes them on to this activity, and the command calls the very same code
     * the button does, minus its confirmation dialog:
     *
     *   debug_command = sync | remove_account | remove_account_android | resync_remote | resync_local |
     *                   backup_export | backup_import |
     *                   backup_import_dialog | backup_restore_subscription   (see handleDebugBackupCommand) |
     *                   billing_offers | plan_picker | billing_start | billing_sheet (plan = monthly | yearly) |
     *                   billing_manage | billing_update_payment | licence_reveal |
     *                   licence_remove (confirm = its Remove pressed: the stored id is taken off this phone) |
     *                   licences | logs | backup_settings | debug_log (file) |
     *                   dialog_titles (file, or show = a title string's name, body) |
     *                   app_language (tag = a language code of the app | system | show) |
     *                   signin_screen (step = keyboard | error | twofactor) | rule_editor_measure | word_breaks |
     *                   backup_export_cancel (probe = empty | kept, close = cancel | back | outside | destroy) |
     *                   message_probe (name, lang, toast, title, arg1 to arg4) |
     *                   log_redaction_probe | email_code (address) |
     *                   backup_reminder (part = export) | backup_scheduled | backup_archive (mb, or file) |
     *                   srp_modulus (username) | signin_probe (username) |
     *                   license_fixture (status) | license_enter (text or text_file, offline) |
     *                   tz_updates (state = on | off) | tz_info |
     *                   tz_probe (tzid, local) | tz_resolve (ids = a comma list | all) |
     *                   tz_warning (mode, version) | schedule_info |
     *                   auto_sync (state = on | off | show; Android's own switch, device-wide, and the one place the
     *                   app writes it, through debugAutoSync) |
     *                   age_signal (mode = show | reset | fake, answer = a fake's name; play version only) |
     *                   interval (seconds = a picker value | manual) | watchdog |
     *                   range (mode = all | custom, past, future) | external (state = on | off) | sweep_reset |
     *                   card_switch (switch = contacts | calendar | poll_attendees | external | notify_progress |
     *                   notify_contacts | notify_calendar | invites | updates | cancellations | replies | invite_title,
     *                   state = on | off) | card_button (section) | card_expand (actions) | card_reauth | contact_filters |
     *                   display_name (name) |
     *                   rule_editor (rule = new | edit | a name part, choices = the choices' names, comma-separated) |
     *                   trim (mode = check | on | off | interrupt, calendar = a name part | all) |
     *                   trim_dialog (offer, press = positive | negative) |
     *                   default_calendar (mode = list | open | cancel | pick, calendar = a name part, fixture = none |
     *                   offline | offline_save | timeout_save | refuse | auth | incomplete | none_own) |
     *                   retime_check | retime_run |
     *                   retime_fixture (event_id, minutes, mode = clean | dirty | edited | noreminders | guest | answer |
     *                   color) |
     *                   event_cache (event_id) | event_cache_proton (event_id) | repair_fixture (event_id) |
     *                   legacy_fixture (event_id, mode = organizer | baseline | recurrence | both | cancelled) |
     *                   settings_fixture (mode = fail | off) | guest_exclusions |
     *                   churn_fixture (calendar) | calendar_picks (account optional) |
     *                   bulk_deletion (mode = show | delete | keep) |
     *                   event_vanish (ids = a comma list | calendar = a name part, tombstone) |
     *                   refusal_fixture (what = event | contact | show | off, target = a row id | proton:<id> | new,
     *                   mode = refuse | reject | readonly) |
     *                   session_refusal (mode = on | unanswered | off | stop) | licence_check (mode = show | start, minutes) |
     *                   default_calendar_fixture (mode = fail | null | real | name, calendar = a name part) |
     *                   event_holds | event_hold (event_id, choice = move | keep | publish, expected_target, nosync) |
     *                   event_hold_dialog (event_id or -1, list = waiting | kept, press = move | keep | publish | none,
     *                   nosync) |
     *                   event_hold_prompt_fixture (lang = a language code, nomove, nopublish, clear; no account)
     *   account       = the account name as shown on its card
     *   section       = contacts | calendar | all   (default all)
     *
     * A few of these are test fixtures or read-only probes rather than buttons; the comment on each
     * branch says which. photo_probe and data_key (2.2.10) never reach this activity: DebugCommandActivity runs them itself.
     * In the recovery state it runs phone_copy too, and no other command does anything: this screen makes room for the
     * recovery screen before it gets here.
     *
     * Every command logs one "DebugCommand" line. A release build ignores the extra entirely. This
     * activity is exported for the system's account settings, so a command is only accepted with a
     * one-time token from the DUMP-protected DebugCommandActivity (see [me.proton.sync.DebugCommandGate]),
     * and never from an intent Android redelivers on a restore or from Recents.
     */
    private fun handleDebugCommand(intent: Intent?, restored: Boolean) {
        if (!me.proton.sync.BuildConfig.DEBUG || intent == null) return
        val command = intent.getStringExtra(DEBUG_COMMAND_EXTRA) ?: return
        val token = intent.getStringExtra("debug_token")
        val passphrase = intent.getStringExtra("passphrase")
        val fileName = intent.getStringExtra("file")
        intent.removeExtra(DEBUG_COMMAND_EXTRA)
        intent.removeExtra("debug_token")
        intent.removeExtra("passphrase")
        intent.removeExtra("file")
        openedByDebugCommand = true
        val tag = "DebugCommand"
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (restored || fromHistory || !me.proton.sync.DebugCommandGate.consume(token)) {
            SyncLog.w(tag, "'$command' ignored: not a fresh command from the debug entry point")
            return
        }
        if (command == "backup_export" || command == "backup_import" || command == "backup_import_dialog" ||
            command == "backup_restore_subscription"
        ) {
            handleDebugBackupCommand(command, passphrase, fileName, intent)
            return
        }
        // Subscription purchase flow, per flavor (the direct version logs that Play offers do not apply).
        when (command) {
            "billing_offers" -> {
                BillingUi.debugLogOffers(this, subscriptionManager)
                return
            }
            // The subscription card's hidden Remove licence key: ten taps on the card's title through its own
            // listener, as a finger would give them.
            "licence_reveal" -> {
                debugLicenceReveal(tag)
                return
            }
            // That button's confirmation dialog, as its tap opens it; with confirm=true its Remove is pressed too.
            // Refused where the card offers no such button: no stored subscription id, or the play version.
            "licence_remove" -> {
                val confirm = intent.getBooleanExtra("confirm", false)
                intent.removeExtra("confirm")
                if (BillingUi.removeLicenceKeyLabel(this, subscriptionManager) == null) {
                    SyncLog.w(tag, "licence_remove ignored: the card offers no Remove licence key (no stored subscription id, or the play version)")
                    return
                }
                val dialog = showRemoveLicenceKeyDialog()
                SyncLog.i(tag, "licence_remove: dialog=${dialog != null}, confirm=$confirm")
                if (confirm) dialog?.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.performClick()
                return
            }
            // The play version's plan picker; in the direct version, the Enter subscription ID dialog.
            "plan_picker" -> {
                SyncLog.i(tag, "plan_picker: opening the plan picker (direct version: the Enter subscription ID dialog)")
                BillingUi.showPurchaseOptions(this, subscriptionManager)
                return
            }
            // The card's trial, plan and renew button, through its handler: the direct version opens Paddle's
            // checkout page, the play version the plan picker.
            "billing_start" -> {
                SyncLog.i(tag, "billing_start: as the card's trial, plan or renew button")
                BillingUi.startPurchase(this, subscriptionManager)
                return
            }
            // The footer's "Third-party licences" link.
            "licences" -> {
                SyncLog.i(tag, "licences: opening the licences screen")
                openLicences()
                return
            }
            // The Language row's choice, through its handler (tag = a language code of the app, or system for "Auto
            // (system default)"), or with show where the choice is kept, changing nothing (debugAppLanguage).
            "app_language" -> {
                debugAppLanguage(intent, tag)
                return
            }
            // The Logs and Backups tiles, through the buttons they press.
            "logs" -> {
                SyncLog.i(tag, "logs: opening the log viewer")
                binding.btnViewLogs.performClick()
                return
            }
            // The Send report to developer button, through its listener: the mail chooser with the debug log attached, or
            // the message why it cannot be attached (B-096: until the phone restarts). Sends nothing by itself.
            "send_report" -> {
                SyncLog.i(tag, "send_report: pressing Send report to developer")
                binding.btnSendReport.performClick()
                return
            }
            // The Add account button: the sign-in screen, for a screenshot; step = keyboard, error or twofactor then acts on
            // that new screen through its views and its kept progress, sending nothing (SignInScreenDebug).
            "signin_screen" -> {
                SignInScreenDebug.open(this, binding.btnAddAccount, intent)
                return
            }
            // Test fixture, not a user action: a sign-in with made-up values through the Add account button, whose own
            // calls get canned answers on the phone (10406, or a 9001 with given methods and a played or real
            // verification page), so nothing reaches Proton (SignInFixtureDebug).
            "signin_fixture" -> {
                SignInFixtureDebug.run(this, binding.btnAddAccount, intent)
                return
            }
            "backup_settings" -> {
                SyncLog.i(tag, "backup_settings: opening the data backup settings")
                binding.btnDataBackups.performClick()
                return
            }
            // "Back up now" pressed on that screen, through its own listener: its waiting dialog and its result (2.2.12).
            "backup_now" -> {
                SyncLog.i(tag, "backup_now: opening the data backup settings, Back up now pressed")
                startActivity(Intent(this, BackupSettingsActivity::class.java).putExtra(BackupSettingsActivity.EXTRA_DEBUG_BACK_UP_NOW, true))
                return
            }
            // The rule editor's seven choices in every language of the app, laid out off screen at this phone's width,
            // font size and theme through the screen's own code (RuleEditorDebug.measure). Opens nothing.
            "rule_editor_measure" -> {
                RuleEditorDebug.measure(this)
                return
            }
            // Every screen in every language of the app, laid out off screen at this phone's width and font size: each
            // word split between two letters with no hyphen (WordBreakDebug, B-032). Opens nothing.
            "word_breaks" -> {
                WordBreakDebug.run(this)
                return
            }
            // Test fixture: a full export's passphrase prompt for a probe file it makes in the backup folder (probe =
            // empty | kept), closed as close says (cancel | back | outside | destroy), then whether the file is still
            // there; the probe is removed. Never exports (ExportCancelDebug).
            "backup_export_cancel" -> {
                me.proton.sync.backup.ExportCancelDebug.run(this, backupController, intent)
                return
            }
            // The log viewer's Save button, into files/debug/ instead of a picked document.
            "debug_log" -> {
                val name = fileName?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) } ?: "debug-log.txt"
                val file = java.io.File(getExternalFilesDir("debug"), name)
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        me.proton.sync.DebugLog.writeTo(this@SyncSettingsActivity, android.net.Uri.fromFile(file))
                        SyncLog.i(tag, "debug_log: written -> ${file.absolutePath}")
                    } catch (e: Exception) {
                        SyncLog.w(tag, "debug_log: failed: ${e.javaClass.simpleName}")
                    }
                }
                return
            }
            // The copy of the phone's contacts and events the recovery screen offers (PhoneCopyWriter, 2.2.10), into
            // files/debug/, and what it calls not on Proton yet, without that screen (PhoneCopyDebug). Read-only.
            "phone_copy" -> {
                me.proton.sync.backup.PhoneCopyDebug.run(applicationContext, lifecycleScope, intent)
                return
            }
            // Every dialog title in every language of the app, measured on this phone (DialogTitleDebug; the list comes
            // from tools/debug/dialog_title_list.py), or one title shown in a dialog that stays open, for a screenshot.
            "dialog_titles" -> {
                val show = intent.getStringExtra("show")
                if (show != null) {
                    DialogTitleDebug.show(this, show, intent.getStringExtra("body"))
                } else {
                    val name = fileName?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) } ?: "dialog-titles.txt"
                    DialogTitleDebug.run(this, java.io.File(getExternalFilesDir("debug"), name))
                }
                return
            }
            // A string or plural as a reason's or an error's message dialog (AppDialogBuilder.showMessage, with title a
            // string's name for the flow's title), or as a toast, in a language of the app: MessageProbeDebug. Logs the
            // name, the language and the length.
            "message_probe" -> {
                MessageProbeDebug.run(this, intent)
                return
            }
            // Test fixture: one line in each form the redaction knows, with made-up values. Since 2.0.4 SyncLog redacts
            // every line before any copy, so logcat, the viewer, the file copy and the debug log all show the same
            // line: five <redacted>, one code at proton.me, one code three times at *.com (case and %40 make no
            // difference), and the UUID uid as it is.
            "log_redaction_probe" -> {
                SyncLog.i(
                    tag,
                    "log_redaction_probe: token=probe0000000001 \"AccessToken\":\"probe0000000002\" " +
                        "Bearer probe0000000003 sub_${"0".repeat(26)} txn_${"0".repeat(26)} " +
                        "guest=a.b_c-d+x@proton.me case=Guest@Example.com encoded=guest%40example.com " +
                        "plain=guest@example.com uid=123e4567-e89b-12d3-a456-426614174000@proton.me"
                )
                FileLogController.flushNow()
                SyncLog.i(tag, "log_redaction_probe: file copy ${if (FileLogController.isActive()) "flushed" else "is off"}")
                return
            }
            // Test fixture: the code an address gets in this run's log, so a test phone's lines about one guest can be
            // found. Logged like any line, so it shows the code, never the address. The address is on the adb command
            // line, which adbd logs: test addresses only.
            "email_code" -> {
                val address = intent.getStringExtra("address").orEmpty()
                intent.removeExtra("address")
                if (LogRedaction.redact(address) == address) {
                    SyncLog.w(tag, "email_code ignored: not an address the log masks")
                    return
                }
                SyncLog.i(tag, "email_code: $address")
                return
            }
            "billing_sheet" -> {
                val plan = intent.getStringExtra("plan")
                intent.removeExtra("plan")
                BillingUi.debugLaunchSheet(this, subscriptionManager, yearly = plan == "yearly")
                return
            }
            // The card's Manage subscription and Update payment method buttons, through the handlers they call
            // (the direct version's Paddle portal links; the play version logs that they do not apply).
            "billing_manage", "billing_update_payment" -> {
                BillingUi.debugManage(this, subscriptionManager, updatePayment = command == "billing_update_payment")
                return
            }
            // Test fixture, not a user action: in the direct version a Paddle licence answer (past_due, unpaid, paused,
            // scheduled_cancel, scheduled_pause or trialing) run through the real handling; in the play version
            // "suspended", Google's answer for a held or paused subscription; "refresh" asks for the truth again.
            "license_fixture" -> {
                val status = intent.getStringExtra("status").orEmpty()
                intent.removeExtra("status")
                BillingUi.debugLicenseFixture(this, subscriptionManager, status)
                return
            }
            // The direct version's background licence check (B-010, 2.2.10), at most one an hour: show = read-only, when
            // the last check was and whether it would ask the proxy now; start = run it now, as an app start does, with
            // the last check recorded <minutes> ago first when given (play version: not applicable).
            "licence_check" -> {
                val mode = intent.getStringExtra("mode")
                val minutes = intent.getStringExtra("minutes")
                intent.removeExtra("mode")
                intent.removeExtra("minutes")
                BillingUi.debugLicenceCheck(this, subscriptionManager, mode, minutes?.toLongOrNull()?.takeIf { it in 0..100_000 })
                return
            }
            // The subscription dialog's Activate button with <text> in its field, through the button's own handler
            // (direct version; the play version logs that it does not apply). Safe on a phone with a real licence:
            // an entry Paddle does not accept never changes the stored id. With text_file instead of text, the text
            // is the trimmed content of files/debug/<text_file> in the app's external files folder, deleted as soon
            // as it is read: a real transaction id then never appears on the am start line, which adbd logs.
            "license_enter" -> {
                val text = intent.getStringExtra("text").orEmpty()
                val textFile = intent.getStringExtra("text_file")
                val offline = intent.getBooleanExtra("offline", false)
                intent.removeExtra("text")
                intent.removeExtra("text_file")
                intent.removeExtra("offline")
                if (textFile == null) {
                    BillingUi.debugLicenseEnter(this, subscriptionManager, text, offline)
                    return
                }
                if (!textFile.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*"))) {
                    SyncLog.w(tag, "license_enter ignored: text_file must be a file name in files/debug/, not a path")
                    return
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    val file = java.io.File(getExternalFilesDir("debug"), textFile)
                    val fromFile = try {
                        file.readText().trim()
                    } catch (e: Exception) {
                        SyncLog.w(tag, "license_enter: the text file cannot be read: ${e.javaClass.simpleName}")
                        null
                    } finally {
                        // Read or not, it goes: it may hold a real id.
                        if (file.exists() && !file.delete()) SyncLog.w(tag, "license_enter: the text file could not be deleted")
                    }
                    if (fromFile == null) return@launch
                    // Its length only, as for any entered text.
                    SyncLog.i(tag, "license_enter: ${fromFile.length} characters from the text file, which is deleted")
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            BillingUi.debugLicenseEnter(this@SyncSettingsActivity, subscriptionManager, fromFile, offline)
                        }
                    }
                }
                return
            }
            // The backup reminder as its timer shows it, or (part = export) the chooser behind its
            // "Proton web export" button.
            "backup_reminder" -> {
                val part = intent.getStringExtra("part")
                intent.removeExtra("part")
                if (part == "export") showProtonExportHelp() else maybeShowBackupReminder(force = true)
                SyncLog.i(tag, "backup_reminder: ${if (part == "export") "the Proton web export chooser" else "the reminder"} shown")
                return
            }
            // The scheduled backup's job body, now (BackupScheduleWorker.runScheduled): its own decision (automatic
            // backups on, Android's automatic sync switch, "Back up even when automatic sync is off"), then, when it
            // decides to run, its own backup, which DOWNLOADS every calendar and contact from Proton, records the result
            // and posts its notification. A skip records its own line only, under the last backup's. Logs both lines as
            // the Backups screen shows them, the skip line only while a scheduled backup would still be skipped (the
            // screen's rule, BackupResultLines.skipsNow). Reads Android's switch, never changes it.
            // The same through Android's scheduler (2.2.12): the worker itself once, now, with its network constraint, its quiet tries and WorkManager's backoff.
            "backup_worker" -> {
                androidx.work.WorkManager.getInstance(applicationContext).enqueue(
                    androidx.work.OneTimeWorkRequestBuilder<me.proton.sync.backup.BackupScheduleWorker>()
                        .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                        .build()
                )
                SyncLog.i(tag, "backup_worker: handed to WorkManager")
                return
            }
            // Fixture (2.3.2, B-047): an encrypted backup of made-up data made and opened, or one of files/debug/ opened; no account, no network.
            "backup_archive" -> {
                me.proton.sync.backup.BackupArchiveDebug.start(this, lifecycleScope, intent)
                return
            }
            "backup_scheduled" -> {
                val app = applicationContext
                lifecycleScope.launch(Dispatchers.IO) {
                    val line = try {
                        val run = me.proton.sync.backup.BackupScheduleWorker.runScheduled(app)
                        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
                        val whenOff = prefs.getBoolean(
                            SyncPreferences.KEY_BACKUP_WHEN_AUTO_SYNC_OFF, SyncPreferences.DEFAULT_BACKUP_WHEN_AUTO_SYNC_OFF
                        )
                        val master = ContentResolver.getMasterSyncAutomatically()
                        val (last, skipped) = me.proton.sync.backup.BackupResultLines.of(prefs, master)
                        "${run.name.lowercase()}; Android's automatic sync ${if (master) "on" else "off"}, " +
                            "\"Back up even when automatic sync is off\" ${if (whenOff) "on" else "off"}; " +
                            "the screen's lines: \"${last.text(app)}\" " +
                            (skipped?.let { "and \"${it.text(app)}\"" } ?: "and no skip line")
                    } catch (e: Exception) {
                        "failed: ${e.javaClass.simpleName}"
                    }
                    SyncLog.i(tag, "backup_scheduled: $line")
                }
                return
            }
            // Read-only probe: the first step of a sign-in for one username, and the checks a sign-in makes next:
            // Proton's signature on the SRP modulus and, since 2.2.10 (B-043), go-srp's checks on the modulus and the
            // server ephemeral, with their time. No proof is computed or sent.
            "srp_modulus" -> {
                val username = intent.getStringExtra("username").orEmpty()
                intent.removeExtra("username")
                if (username.isBlank()) {
                    SyncLog.w(tag, "srp_modulus ignored: no username")
                    return
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    val line = try {
                        srpAuthHandler.probeModulus(username)
                    } catch (e: Exception) {
                        "failed: ${e.javaClass.simpleName}"
                    }
                    SyncLog.i(tag, "srp_modulus: $line")
                }
                return
            }
            // Test fixture, not a user action: one sign-in for one username with a random password, so
            // Proton refuses it (Code 8002) and the log shows the Code and the exact message the sign-in
            // screen would show. No real password ever travels over adb. Proton counts it as a failed
            // attempt and may ask for a CAPTCHA, so use the test account, and never in a loop.
            "signin_probe" -> {
                val username = intent.getStringExtra("username").orEmpty()
                intent.removeExtra("username")
                if (username.isBlank()) {
                    SyncLog.w(tag, "signin_probe ignored: no username")
                    return
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    val line = try {
                        srpAuthHandler.login(username, "sfp-probe-" + java.util.UUID.randomUUID())
                        "unexpected: Proton accepted a random password"
                    } catch (e: me.proton.sync.api.SrpAuthHandler.CaptchaRequiredException) {
                        val methods = me.proton.sync.api.VerificationMethods.normalize(e.methods)
                        val decision = when (me.proton.sync.api.VerificationMethods.decide(methods, e.webUrl, e.token)) {
                            is me.proton.sync.api.VerificationMethods.Decision.OpenPage -> "would open Proton's verification page"
                            me.proton.sync.api.VerificationMethods.Decision.SessionApprovalOnly -> "would stop: an approval on another device only"
                            me.proton.sync.api.VerificationMethods.Decision.Unsupported -> "would stop: no method the page completes"
                        }
                        "human verification required (Code 9001), methods=[${me.proton.sync.api.VerificationMethods.printable(methods)}]; " +
                            "the sign-in screen $decision"
                    } catch (e: Exception) {
                        "${SignInErrors.kindOf(e)}: \"${SignInErrors.message(this@SyncSettingsActivity, e)}\""
                    }
                    SyncLog.i(tag, "signin_probe: $line")
                }
                return
            }
            // The "Update time zones online" switch, through the same path as the switch itself.
            "tz_updates" -> {
                val state = intent.getStringExtra("state")
                intent.removeExtra("state")
                if (state != "on" && state != "off") {
                    SyncLog.w(tag, "tz_updates ignored: state must be on or off, not '$state'")
                    return
                }
                setTimeZoneUpdates(state == "on")
                refreshTimeZoneUpdatesUi()
                SyncLog.i(tag, "tz_updates: $state (rule source ${if (state == "on") "online for one-off events" else "the phone's"}; " +
                    "ical4j updater ${IcalTimeZoneUpdates.PROPERTY}=${System.getProperty(IcalTimeZoneUpdates.PROPERTY)})")
                return
            }
            // Read-only: the phone's tz data, the switch, the notice, each account's re-time state.
            "tz_info" -> {
                val dao = syncDatabase.calendarEventSyncDao()
                lifecycleScope.launch(Dispatchers.IO) {
                    try { TimeZoneDebugCommands.info(applicationContext, dao) } catch (e: Exception) {
                        SyncLog.w(tag, "tz_info failed: ${e.message}")
                    }
                }
                return
            }
            // Read-only: per account, the subscription gate, the interval, the switches, the periodic syncs and the
            // watchdogs' WorkManager states (their names are not in dumpsys), and what is left of the removed event
            // loop's jobs.
            "schedule_info" -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    try { SyncScheduling.debugLogSchedules(applicationContext) } catch (e: Exception) {
                        SyncLog.w(tag, "schedule_info failed: ${e.message}")
                    }
                }
                return
            }
            // Fixture: the next calendar syncs find a calendar's own key refused, or an address without a usable key; off, or the app's end, ends it.
            "key_fixture" -> {
                val what = intent.getStringExtra("state").orEmpty()
                intent.removeExtra("state")
                if (what != "calendar" && what != "address" && what != "off") return SyncLog.w(tag, "key_fixture ignored: calendar, address or off, not '$what'").let { }
                me.proton.sync.crypto.KeyAttention.fixture = what.takeIf { it != "off" }
                SyncLog.i(tag, "key_fixture: $what")
                return
            }
            // Android's own automatic sync switch, device-wide (debugAutoSync); show is read-only.
            "auto_sync" -> {
                val state = intent.getStringExtra("state").orEmpty()
                intent.removeExtra("state")
                if (state != "on" && state != "off" && state != "show") {
                    SyncLog.w(tag, "auto_sync ignored: state must be on, off or show, not '$state'")
                    return
                }
                try { SyncLog.i(tag, debugAutoSync(state)) } catch (e: SecurityException) {
                    SyncLog.w(tag, "auto_sync $state failed: ${e.message}")
                }
                return
            }
            // Read-only, no network: every calendar row on the phone (every account's, as a third-party picker sees
            // them), its IS_PRIMARY as stored and as read, each account's last primary-calendar decision, and the row
            // each common pick rule would choose. Display names only for this app's rows (of account, when given).
            "calendar_picks" -> {
                val only = intent.getStringExtra("account")?.takeIf { it.isNotBlank() && it != "all" }
                intent.removeExtra("account")
                lifecycleScope.launch(Dispatchers.IO) {
                    try { PrimaryCalendarDebug.logPicks(applicationContext, only) } catch (e: Exception) {
                        SyncLog.w(tag, "calendar_picks failed: ${e.message}")
                    }
                }
                return
            }
            // Read-only (may fetch from tzurl.org in ON mode, as a sync would): one local time, converted.
            "tz_probe" -> {
                val tzid = intent.getStringExtra("tzid").orEmpty()
                val local = intent.getStringExtra("local").orEmpty()
                intent.removeExtra("tzid")
                intent.removeExtra("local")
                lifecycleScope.launch(Dispatchers.IO) { TimeZoneDebugCommands.probe(applicationContext, tzid, local) }
                return
            }
            // Read-only: the zone each id goes up as, or every zone id of this phone that would go up as UTC.
            "tz_resolve" -> {
                val ids = intent.getStringExtra("ids") ?: "all"
                intent.removeExtra("ids")
                lifecycleScope.launch(Dispatchers.Default) { TimeZoneDebugCommands.resolveIds(ids) }
                return
            }
            // The outdated-data notice: show it now, forget its answer, or judge a pretended tz data version.
            "tz_warning" -> {
                val mode = intent.getStringExtra("mode")
                val version = intent.getStringExtra("version")
                intent.removeExtra("mode")
                intent.removeExtra("version")
                val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                when (mode) {
                    "show" -> {
                        val shown = maybeShowTzDataNotice(force = true)
                        SyncLog.i(tag, "tz_warning show: ${if (shown) "shown" else "not shown"}")
                    }
                    "reset" -> {
                        prefs.edit().remove(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_ANSWER)
                            .remove(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_LAST_SHOWN_MS).apply()
                        SyncLog.i(tag, "tz_warning reset: the notice's answer and last showing are forgotten")
                    }
                    "fake" -> {
                        if (version == null || TzDataFreshness.year(version) == null) {
                            SyncLog.w(tag, "tz_warning fake ignored: '$version' is not a tz release such as 2021a")
                            return
                        }
                        prefs.edit().putString(SyncPreferences.KEY_DEBUG_TZDATA_VERSION_OVERRIDE, version).apply()
                        SyncLog.i(tag, "tz_warning fake: the settings screen now judges tz data $version (never the rules)")
                    }
                    "real" -> {
                        prefs.edit().remove(SyncPreferences.KEY_DEBUG_TZDATA_VERSION_OVERRIDE).apply()
                        SyncLog.i(tag, "tz_warning real: the settings screen judges the phone's own tz data again")
                    }
                    else -> SyncLog.w(tag, "tz_warning ignored: mode must be show, reset, fake or real, not '$mode'")
                }
                refreshTimeZoneUpdatesUi()
                return
            }
            // The age signal the play version asks Google Play for (B-002, 2.2.10; AgeSignalRequester says what each mode
            // does): show is read-only, reset and fake make the check run again on this screen. Play only.
            "age_signal" -> {
                me.proton.sync.agesignal.AgeSignal.debugCommand(this, intent)
                return
            }
            // The rating card the play version asks Google Play for (B-112, 2.2.15; RatingDebug says what each mode does): show is
            // read-only. Play only.
            "rating" -> {
                me.proton.sync.rating.RatingRequest.debugCommand(this, intent)
                return
            }
            // Test fixture: one made-up prompt about a new event in a shared calendar, as a sync posts one, under a
            // made-up account name (refused while an account has it), in a language of the app (lang); clear takes it
            // down. Reads and writes no hold store, calendar, account or Proton (debugEventHoldPromptFixture).
            "event_hold_prompt_fixture" -> {
                debugEventHoldPromptFixture(intent, tag)
                return
            }
        }
        val am = AccountManager.get(this)
        val name = intent.getStringExtra("account")
        val account = am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).firstOrNull { it.name == name }
        // A page of this screen, for a screenshot or the ui verbs; the app's own pages need no account.
        if (command == "settings_page") {
            debugSettingsPage(account, intent, tag)
            return
        }
        if (account == null) {
            SyncLog.w(tag, "'$command' ignored: no account named '$name'")
            return
        }
        val abAccount = Account(SyncUtils.addressBookAccountName(am, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
        val section = intent.getStringExtra("section")?.takeIf { it in setOf("contacts", "calendar", "all") } ?: "all"
        SyncLog.i(tag, "Running '$command' for '${account.name}' (section=$section)")
        when (command) {
            "sync" -> {
                val started = requestManualSync(account, abAccount, section)
                SyncLog.i(
                    tag,
                    "Sync requested for '${account.name}': contacts=${started.contacts} " +
                        "calendar=${started.calendar}"
                )
            }
            // Destructive and deliberately unguarded, like the resync verbs: this is a debug build and
            // the point is to exercise the sign-out that removal performs. Signing back in needs the
            // account password, so do not aim it at an account you cannot re-add.
            "remove_account" -> {
                SyncLog.w(tag, "Removing account '${account.name}' and signing it out of Proton")
                removeAccount(account, abAccount)
                buildAccountCards()
            }
            // The same removal as Android's Settings, Accounts make it (B-022, 2.2.10): AccountManager.removeAccount, which
            // asks the authenticator first, and it ends the session on Proton. Destructive and unguarded like the above.
            "remove_account_android" -> SessionDebug.removeThroughAndroid(this, account) { buildAccountCards() }
            "resync_remote" -> performFullResyncRemoteToLocal(account, abAccount, section)
            "resync_local" -> performFullResyncLocalToRemote(account, abAccount, section)
            // The account's full re-sync records (B-092, 2.2.10; ResyncRecordDebug): show is read-only (with a calendar
            // record's stamped rows); age moves a record's times into the past, for the expiry test; clear removes it.
            "resync_record" -> ResyncRecordDebug.run(applicationContext, account, section, intent, lifecycleScope)
            // The account's sync interval picker: stores one of its values as the dialog does, then runs
            // the picker's handler. "manual" is its "Manual only" (-1).
            "interval" -> {
                val raw = intent.getStringExtra("seconds")
                intent.removeExtra("seconds")
                val values = resources.getStringArray(R.array.sync_interval_values)
                val v = if (raw == "manual") "-1" else raw
                if (v == null || v !in values) {
                    SyncLog.w(tag, "interval ignored: '$raw' is not one of ${values.filter { it != "-1" }.joinToString()} or manual")
                } else {
                    PreferenceManager.getDefaultSharedPreferences(this).edit()
                        .putString(SyncPreferences.eventLoopIntervalKey(account.name), v).apply()
                    applySyncInterval(account)
                    buildAccountCards()
                    SyncLog.i(tag, "interval: '${account.name}' set to $v")
                }
            }
            // The calendar range, as the All / Custom radios and the Past / Future pickers store it, then the
            // calendar sync request they send when no offer is due (afterRangeStored; none while Android's automatic
            // sync is off). Day counts of 1 to SyncPreferences.MAX_RANGE_DAYS, as the custom dialog allows (2.2.10;
            // any positive count until then). It never opens the "Remove older events" offer the radios and pickers
            // open when the range narrows (trim_dialog with offer shows that), so with automatic sync on, a narrowed
            // range's sync removes older events from the calendars removal is on for without asking.
            "range" -> {
                val mode = intent.getStringExtra("mode")
                val past = CardValueLabels.customDays(intent.getStringExtra("past"))
                val future = CardValueLabels.customDays(intent.getStringExtra("future"))
                intent.removeExtra("mode")
                intent.removeExtra("past")
                intent.removeExtra("future")
                val editor = PreferenceManager.getDefaultSharedPreferences(this).edit()
                val stored = when {
                    mode == "all" -> {
                        editor.putString(SyncPreferences.calendarSyncModeKey(account.name), SyncPreferences.SYNC_MODE_ALL)
                        true
                    }
                    mode == "custom" && past != null && future != null -> {
                        editor.putString(SyncPreferences.calendarSyncModeKey(account.name), SyncPreferences.SYNC_MODE_CUSTOM)
                            .putString(SyncPreferences.calendarPastDaysKey(account.name), "$past")
                            .putString(SyncPreferences.calendarFutureDaysKey(account.name), "$future")
                        true
                    }
                    else -> false
                }
                if (stored) {
                    editor.apply()
                    buildAccountCards()
                    SyncLog.i(tag, "range: '${account.name}' set to $mode" + if (mode == "custom") " $past $future" else "")
                    afterRangeStored(account, offerTrim = false)
                } else {
                    SyncLog.w(tag, "range ignored: give all, or custom with two day counts of 1 to ${SyncPreferences.MAX_RANGE_DAYS}")
                }
            }
            // The "Include external calendars" switch, through the switch's own handler.
            "external" -> {
                val state = intent.getStringExtra("state")
                intent.removeExtra("state")
                if (state != "on" && state != "off") {
                    SyncLog.w(tag, "external ignored: state must be on or off, not '$state'")
                } else {
                    setIncludeExternalCalendars(account, state == "on")
                    buildAccountCards()
                    SyncLog.i(tag, "external: 'Include external calendars' $state for '${account.name}'")
                }
            }
            // A switch on the account's card, through its own listener as a tap runs it (on = checked), on cards drawn
            // from the stored settings first. Contacts or calendar off opens the "Remove synced data" offer, as the
            // switch does.
            "card_switch" -> {
                val which = intent.getStringExtra("switch")
                val state = intent.getStringExtra("state")
                intent.removeExtra("switch")
                intent.removeExtra("state")
                buildAccountCards()
                val switches = accountCardHandles.firstOrNull { it.parentAccount == account }?.binding?.let {
                    mapOf(
                        "contacts" to it.switchContacts, "calendar" to it.switchCalendar,
                        "poll_attendees" to it.switchPollAttendeeStatus, "external" to it.switchExcludeExternal,
                        "notify_progress" to it.switchNotifyInProgress, "notify_contacts" to it.switchNotifyContacts,
                        "notify_calendar" to it.switchNotifyCalendar, "invites" to it.switchSendInvites,
                        "updates" to it.switchSendUpdates, "cancellations" to it.switchSendCancellations, "replies" to it.switchSendReplies,
                        "invite_title" to it.switchInviteSubjectIncludeTitle,
                    )
                }.orEmpty()
                val view = switches[which]
                if (view == null || (state != "on" && state != "off")) {
                    SyncLog.w(tag, "card_switch ignored: switch must be one of ${switches.keys.joinToString()}, state on or off")
                } else {
                    val already = view.isChecked == (state == "on")
                    view.isChecked = state == "on"
                    SyncLog.i(tag, "card_switch: '$which' $state for '${account.name}'" + if (already) " (it already was)" else "")
                }
            }
            // A sync button of the account's card (section: contacts, calendar, all = Sync now), through its own
            // listener as a tap runs it: a real sync, as the button starts one. Never the long press (full re-sync).
            "card_button" -> debugCardButton(account, section, tag)
            // The card header's tap, for a screenshot; actions also scrolls its last rows into view. Starts nothing.
            "card_expand" -> debugCardExpand(account, intent, tag)
            // The card's Re-authenticate through its own listener: the sign-in screen for this account, its name filled
            // in (B-104). Types nothing, sends nothing.
            "card_reauth" -> debugCardReauth(account, tag)
            // The card's Display name dialog with [name] typed and OK pressed, through the dialog's own handler and its
            // checks (blank, unchanged, taken): the account renamed in place, its old name's session and unlocked keys
            // dropped with it (2.2.10, B-120 review). Shows the dialog's result message.
            "display_name" -> {
                val newName = intent.getStringExtra("name")?.trim().orEmpty()
                intent.removeExtra("name")
                applyDisplayNameRename(account, newName)
            }
            // Test fixture (human verification, 2.2.4): on = every request of the account except the sign-in (and the sign-in screen's own)
            // gets a synthetic Code 9001 answer ("human verification required") without the network, as a customer's
            // phone got from Proton, so its next sync pauses and posts the verification notification. off = Proton
            // answers again, and the account's mark, its sync pause and that notification go. stop = Proton answers
            // again and its mark is dropped, as if it had aged out, while the pause, the notification and each type's
            // recorded failure stay: the next clean sync of each failed type the user starts takes them down, as when
            // Proton stops asking by itself. app-version (2.3.2, B-045) = the same requests get Proton's refusal of the app's
            // version instead (HTTP 400, Code 5003), until off or stop. Nothing is sent to Proton by any of them.
            "verification_probe" -> {
                val mode = intent.getStringExtra("mode")
                intent.removeExtra("mode")
                when (mode) {
                    "on", "app-version" -> {
                        AuthInterceptor.debugAnswerAppVersionRefused = mode == "app-version"
                        AuthInterceptor.debugAnswerVerificationRequiredFor = account.name
                        SyncLog.i(tag, "verification_probe $mode: requests of '${account.name}' other than the sign-in get Code ${if (mode == "on") 9001 else 5003}")
                    }
                    "off" -> {
                        if (AuthInterceptor.debugAnswerVerificationRequiredFor == account.name) {
                            AuthInterceptor.debugAnswerVerificationRequiredFor = null
                        }
                        HumanVerification.clear(account.name)
                        SyncUtils.clearSyncPause(this, account.name)
                        SyncUtils.clearVerificationFailures(this, account.name)
                        ProtonSyncApp.cancelReLoginNotification(this, account.name)
                        SyncLog.i(tag, "verification_probe off: '${account.name}' answered by Proton again; mark, pause and notification cleared")
                    }
                    "stop" -> {
                        if (AuthInterceptor.debugAnswerVerificationRequiredFor == account.name) {
                            AuthInterceptor.debugAnswerVerificationRequiredFor = null
                        }
                        HumanVerification.clear(account.name)
                        SyncLog.i(tag, "verification_probe stop: '${account.name}' answered by Proton again, mark aged out; pause and notification left to the next clean syncs")
                    }
                    else -> SyncLog.w(tag, "verification_probe: mode must be on, app-version, off or stop, not '$mode'")
                }
            }
            // Test fixture (B-023, 2.2.10): on = the account's current session answers as one Proton ended (401, and its
            // refresh refused with 422 Code 10013) without the network, so its next sync asks to sign in again and pauses
            // in that run; unanswered = the same 401s with the refresh answered 503, a failed run that asks nothing; off =
            // Proton answers again and the marks, pause and notification go; stop = the marks only
            // (SessionDebug.sessionRefusal).
            "session_refusal" -> {
                val mode = intent.getStringExtra("mode")
                intent.removeExtra("mode")
                SessionDebug.sessionRefusal(this, account, mode)
            }
            // Test fixture: forget the custom range's daily sweep marks, so each calendar's next sync sweeps again.
            "sweep_reset" -> debugSweepReset(account, tag)
            // "Remove older events from this phone": check logs what it would take from each calendar (read-only);
            // on and off set it for the large calendars whose name contains the extra, or all, as the dialog's Save
            // does, then run the row's own handler (afterTrimSaved), which asks for the calendar sync for the
            // calendars it switched on.
            "trim" -> {
                val mode = intent.getStringExtra("mode")
                val namePart = intent.getStringExtra("calendar").orEmpty().ifBlank { "all" }
                intent.removeExtra("mode")
                intent.removeExtra("calendar")
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        RangeTrimDebug.run(applicationContext, account, syncDatabase, mode, namePart, tag) { newlyOn ->
                            runOnUiThread { afterTrimSaved(account, newlyOn, offered = false) }
                        }
                    } catch (e: Exception) {
                        SyncLog.w(tag, "trim failed: ${e.message}")
                    }
                }
            }
            // The same dialog the row opens (offer = as when the range was narrowed), to look at without a tap, and
            // press = positive or negative answers it through that button's own handler. The dialog logs what it
            // showed, or why nothing; an answer refreshes the cards and asks for the sync as the row's or the offer's
            // own does. Nothing is asked when no dialog is shown: the verb changed no range.
            "trim_dialog" -> {
                val offer = intent.getBooleanExtra("offer", false)
                val press = when (intent.getStringExtra("press")) {
                    "positive" -> android.content.DialogInterface.BUTTON_POSITIVE
                    "negative" -> android.content.DialogInterface.BUTTON_NEGATIVE
                    else -> null
                }
                intent.removeExtra("offer")
                intent.removeExtra("press")
                SyncLog.i(tag, "trim_dialog: requested for '${account.name}'" + (if (offer) " as the offer" else "") +
                    if (press != null) ", pressing ${if (press == android.content.DialogInterface.BUTTON_POSITIVE) "positive" else "negative"}" else "")
                rangeTrimDialog.show(account, offer = offer, press = press) { newlyOn ->
                    buildAccountCards()
                    afterTrimSaved(account, newlyOn, offered = offer)
                }
            }
            // The "Default calendar" row, through the row's own entry point (DefaultCalendarPicker.show): list is its
            // load without a dialog (Proton read and logged; it brings the phone's flag in line when that differs from
            // Proton), open is the row's tap, cancel the tap with the waiting dialog's Cancel pressed through its own
            // listener as soon as it shows, and pick the tap with the one offered calendar whose name matches pressed
            // through the list's own item listener (one PUT settings/calendar, unless Proton already stores that id;
            // when Proton confirms a calendar that has no row on this phone yet, also the ordinary calendar sync that
            // brings it down, none while Android's automatic sync is off). A fixture stands in for Proton, and none
            // sends a change.
            "default_calendar" -> {
                val mode = intent.getStringExtra("mode")
                val namePart = intent.getStringExtra("calendar")
                val fixture = intent.getStringExtra("fixture")
                intent.removeExtra("mode")
                intent.removeExtra("calendar")
                intent.removeExtra("fixture")
                val debug = DefaultCalendarPicker.Debug.parse(mode, namePart, fixture)
                if (debug == null) {
                    SyncLog.w(
                        tag,
                        "default_calendar ignored: mode must be list, open, cancel or pick <name part>; fixture none, " +
                            "offline, offline_save, timeout_save, refuse, auth, incomplete or none_own"
                    )
                } else {
                    SyncLog.i(
                        tag,
                        "default_calendar: $mode for '${account.name}'" +
                            (if (debug.namePart != null && debug.mode == DefaultCalendarPicker.Debug.Mode.PICK) " '${debug.namePart}'" else "") +
                            if (debug.fixture != DefaultCalendarService.Fixture.NONE) ", fixture ${debug.fixture.name.lowercase()}" else ""
                    )
                    defaultCalendarPicker.show(account, debug)
                }
            }
            // Read-only, no network: the calendar editors this phone has, and per held new event in a shared calendar its
            // state, row, buttons, prompt and what the next upload does with it (NewEventHoldDebug). Never sweeps;
            // opening the screen runs its own refresh as on every resume.
            "event_holds" -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        me.proton.sync.calendar.NewEventHoldDebug.log(applicationContext, account, syncDatabase, tag)
                    } catch (e: Exception) {
                        SyncLog.w(tag, "event_holds failed: ${e.message}")
                    }
                }
            }
            // Read-only, GETs only (2.2.10, INV-6): the keys Proton lists for one guest address and the key an invitation
            // and a shared event of this account would be encrypted to (GuestKeyDebug). Test addresses only: adbd logs it.
            "guest_keys" -> me.proton.sync.calendar.GuestKeyDebug.start(this, lifecycleScope, account, intent)
            // Read-only, GETs only (2.2.12, B-028): every calendar key of the account, unlocked as a sync does it, and what it is used for.
            "calendar_keys" -> me.proton.sync.calendar.CalendarKeyDebug.start(this, lifecycleScope, account)
            // Read-only (2.2.12): the account's calendars built as a backup does, and what would make it incomplete; no file is written.
            "backup_check" -> me.proton.sync.backup.BackupCheckDebug.start(this, lifecycleScope, account)
            // The prompt's buttons, through the same handler (NewEventHoldActions.answer, origin debug): move and publish
            // on a waiting or kept event, keep on a waiting one. Move and publish then ask for the calendar sync as the
            // user's own, as the buttons do; nosync skips only that request, and while Android's automatic sync is on
            // Android still syncs after a Move (a provider change) and any later sync sends a published event. Keep
            // sends nothing anywhere. expected_target is the calendar a Move button was drawn for, as the
            // notification's carries it: another than the default now gives FAILED and the prompt again for the new
            // default.
            "event_hold" -> {
                val eventId = intent.getLongExtra("event_id", -1L)
                val choice = debugHoldChoice(intent.getStringExtra("choice"))
                val nosync = intent.getBooleanExtra("nosync", false)
                val expectedTarget = intent.getLongExtra("expected_target", -1L).takeIf { it >= 0 }
                intent.removeExtra("event_id")
                intent.removeExtra("choice")
                intent.removeExtra("nosync")
                intent.removeExtra("expected_target")
                if (eventId <= 0 || choice == null) {
                    SyncLog.w(tag, "event_hold ignored: give an event id and move, keep or publish")
                } else {
                    val app = applicationContext
                    me.proton.sync.calendar.NewEventHoldActions.scope.launch {
                        try {
                            val outcome = me.proton.sync.calendar.NewEventHoldActions.answer(
                                app, syncDatabase, account, eventId, choice, expectedTargetCalendarId = expectedTarget,
                                origin = "debug", requestSync = !nosync
                            )
                            SyncLog.i(tag, "event_hold: ${choice.name.lowercase()} on event $eventId for '${account.name}': $outcome" +
                                (expectedTarget?.let { " (expected target $it)" } ?: "") +
                                if (nosync) " (nosync: no sync requested)" else "")
                            withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) refreshNewEventHolds(account) }
                        } catch (e: Exception) {
                            SyncLog.w(tag, "event_hold failed: ${e.message}")
                        }
                    }
                }
            }
            // The decision dialog: event_id as the notification opens it, else list = waiting (default) or kept as the
            // card's rows open their walk; press = move, keep or publish presses the button carrying it through its own
            // listener (none: look only). nosync skips only an answer's sync request (with Android's automatic sync on,
            // Android still syncs after a Move, and any later sync sends a published event). No other start-up dialog
            // follows, as when the notification opens it.
            "event_hold_dialog" -> {
                val eventId = intent.getLongExtra("event_id", -1L).takeIf { it > 0 }
                val walk = if (intent.getStringExtra("list") == "kept") NewEventHoldDialog.Walk.KEPT else NewEventHoldDialog.Walk.WAITING
                val pressed = intent.getStringExtra("press")
                val press = debugHoldChoice(pressed)
                val nosync = intent.getBooleanExtra("nosync", false)
                intent.removeExtra("event_id")
                intent.removeExtra("list")
                intent.removeExtra("press")
                intent.removeExtra("nosync")
                if (press == null && pressed != null && pressed != "none") {
                    SyncLog.w(tag, "event_hold_dialog ignored: press must be move, keep, publish or none, not '$pressed'")
                } else {
                    openedForNewEventHold = true
                    SyncLog.i(tag, "event_hold_dialog: requested for '${account.name}', " +
                        (eventId?.let { "event $it" } ?: "the ${walk.name.lowercase()} list") +
                        (press?.let { ", pressing ${it.name.lowercase()}" } ?: "") + if (nosync) " (nosync)" else "")
                    newEventHoldDialog.show(account, eventId, walk, press, requestSync = !nosync) { refreshNewEventHolds(account) }
                }
            }
            // The Fallback full sync job's body, once, now (SyncWorker.runOnce, what the job runs): per type an
            // ordinary sync request, or a SyncWorker line saying why not. Nothing while Android's automatic sync is off.
            "watchdog" -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        SyncWorker.runOnce(applicationContext, account.name, if (section == "all") "both" else section)
                    } catch (e: Exception) {
                        SyncLog.w(tag, "watchdog failed: ${e.message}")
                    }
                }
            }
            // The re-time pass: "check" plans without writing, "run" makes the next sync run it.
            "retime_check" -> {
                val dao = syncDatabase.calendarEventSyncDao()
                lifecycleScope.launch(Dispatchers.IO) {
                    try { TimeZoneDebugCommands.retimeCheck(applicationContext, account, dao) } catch (e: Exception) {
                        SyncLog.w(tag, "retime check failed: ${e.message}")
                    }
                }
            }
            "retime_run" -> TimeZoneDebugCommands.retimeRun(applicationContext, account)
            // Test fixture: one synced row made to look stored with other rules (see TimeZoneDebugCommands).
            "retime_fixture" -> {
                val eventId = intent.getLongExtra("event_id", -1L)
                val minutes = intent.getIntExtra("minutes", 0)
                val mode = intent.getStringExtra("mode")
                intent.removeExtra("event_id")
                intent.removeExtra("minutes")
                intent.removeExtra("mode")
                val dao = syncDatabase.calendarEventSyncDao()
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        TimeZoneDebugCommands.retimeFixture(applicationContext, account, dao, eventId, minutes, mode)
                    } catch (e: Exception) {
                        SyncLog.w(tag, "retime_fixture failed: ${e.message}")
                    }
                }
            }
            // Test fixtures (2.2.10): a row moved into the range as if Proton had moved it out (B-013), one event whose
            // writes fail until off (B-017), and a row holding what Proton's copy may lack, downloaded again (B-036); show
            // logs the download counts or the row's columns (CalendarDownloadDebug). And read-only, event_instances: one
            // row's occurrences as the provider holds them (EventInstancesDebug, EventExpansion). Nothing goes to Proton.
            "window_fixture", "download_fault", "stale_fixture", "event_instances" -> debugCalendarDownloadFixture(command, account, intent, tag)
            "single_edit_link" -> debugCalendarDownloadFixture(command, account, intent, tag)
            // Test fixture, not a user action: what this account's next calendar syncs take as Proton's calendar settings
            // (mode = fail, null for DefaultCalendarID null, name with calendar = a part of one calendar's name for its
            // Proton id) instead of asking, or real to ask Proton again. Nothing is sent to Proton and no sync is
            // requested (see PrimaryCalendarDebug).
            "default_calendar_fixture" -> {
                val mode = intent.getStringExtra("mode")
                val namePart = intent.getStringExtra("calendar")
                intent.removeExtra("mode")
                intent.removeExtra("calendar")
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        PrimaryCalendarDebug.setFixture(applicationContext, account, syncDatabase.calendarSyncDao(), mode, namePart)
                    } catch (e: Exception) {
                        SyncLog.w(tag, "default_calendar_fixture failed: ${e.message}")
                    }
                }
            }
            // The collision prompt's buttons (keep-local = "Keep mine", keep-remote = "Use Proton's") for the event
            // [android_event_id], through the prompt's own receiver, as a tap on the notification runs it.
            "event_conflict" -> {
                val choice = intent.getStringExtra("choice")
                val rowId = intent.getStringExtra("android_event_id")?.toLongOrNull()
                intent.removeExtra("choice")
                intent.removeExtra("android_event_id")
                lifecycleScope.launch(Dispatchers.IO) {
                    val mapping = rowId?.let { syncDatabase.calendarEventSyncDao().getByAndroidId(account.name, it) }
                    val action = when (choice) {
                        "keep-local" -> me.proton.sync.calendar.EventConflictReceiver.ACTION_KEEP_LOCAL
                        "keep-remote" -> me.proton.sync.calendar.EventConflictReceiver.ACTION_KEEP_REMOTE
                        else -> null
                    }
                    if (mapping == null || action == null) {
                        SyncLog.w(tag, "event_conflict ignored: no mapping for row $rowId or no choice ($choice)")
                        return@launch
                    }
                    SyncLog.i(tag, "event_conflict: $choice for row $rowId (event ${mapping.protonEventId})")
                    me.proton.sync.calendar.EventConflictReceiver().onReceive(applicationContext, Intent(action).apply {
                        putExtra(me.proton.sync.calendar.EventConflictReceiver.EXTRA_ACCOUNT_NAME, account.name)
                        putExtra(me.proton.sync.calendar.EventConflictReceiver.EXTRA_PROTON_EVENT_ID, mapping.protonEventId)
                        putExtra(me.proton.sync.calendar.EventConflictReceiver.EXTRA_ANDROID_EVENT_ID, rowId)
                        putExtra(
                            me.proton.sync.calendar.EventConflictReceiver.EXTRA_NOTIFICATION_ID,
                            ("event_conflict_${account.name}_${mapping.protonEventId}").hashCode()
                        )
                    })
                }
            }
            // Test fixture (B-102): send = the next uploads keep the user's own attendee rows, as 2.2.6 sent them; off =
            // the release rule (left out). Sends nothing itself.
            "own_rows_fixture" -> {
                val mode = intent.getStringExtra("mode")
                intent.removeExtra("mode")
                val key = SyncPreferences.debugOwnRowsFixtureKey(account.name)
                val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                when (mode) {
                    "send" -> prefs.edit().putString(key, mode).apply()
                    "off" -> prefs.edit().remove(key).apply()
                }
                SyncLog.i(tag, "own_rows_fixture for '${account.name}': ${prefs.getString(key, null) ?: "off (the release rule)"}")
            }
            // Test fixture (B-126): emails to guests whose answer is lost (UnsureEmailDebug).
            "email_fault" -> me.proton.sync.calendar.UnsureEmailDebug.start(this, account, intent)
            // What an upload sends (2.2.10, EventCacheDebug): event_cache is read-only (one event's mapping as the upload
            // reads it: the repair's reset, what its update carries over, by name; the guest baseline and the mark of
            // cleared reminders), event_cache_proton the same with Proton's own reminder state of the event read once (B-035);
            // repair_fixture resets one event as the one-time repair does (B-113); legacy_fixture makes its mapping one from
            // before IsOrganizer, the RECURRENCE-ID or the baseline was recorded (2.2.10, readProtonCopy; the modes organizer,
            // baseline, recurrence and both: EventCacheDebug.legacyFixture), or with cancelled a single edit's row one a
            // calendar app cancelled under 2.2.9 (CancelledEditRepair, armed again); settings_fixture (mode = fail | off) makes
            // the next calendar syncs take every calendar's settings read as failed (B-012). None writes to Proton or requests
            // a sync.
            "event_cache", "event_cache_proton", "repair_fixture", "legacy_fixture" -> {
                val eventId = intent.getLongExtra("event_id", -1L)
                intent.removeExtra("event_id")
                val mode = intent.getStringExtra("mode")
                intent.removeExtra("mode")
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val dao = syncDatabase.calendarEventSyncDao()
                        when (command) {
                            "repair_fixture" -> EventCacheDebug.repairFixture(applicationContext, account, dao, syncDatabase.calendarSyncDao(), eventId)
                            "legacy_fixture" -> EventCacheDebug.legacyFixture(applicationContext, account, dao, eventId, mode)
                            else -> EventCacheDebug.show(applicationContext, account, dao, eventId, command)
                        }
                    } catch (e: Exception) {
                        SyncLog.w(tag, "$command failed: ${e.message}")
                    }
                }
            }
            "settings_fixture" -> {
                val mode = intent.getStringExtra("mode")
                intent.removeExtra("mode")
                EventCacheDebug.settingsFixture(applicationContext, account, mode)
            }
            // Read-only, no network (2.2.10, GuestExclusions): the occurrences of repeating invitations kept deleted on this
            // phone, those waiting for the upload, and the invitations' single edits (GuestExclusionsDebug).
            "guest_exclusions" -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        GuestExclusionsDebug.show(applicationContext, account, syncDatabase.calendarEventSyncDao())
                    } catch (e: Exception) {
                        SyncLog.w(tag, "guest_exclusions failed: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
            // Test fixture: a read-only external calendar made to look re-imported under new ids (see ChurnFixture).
            "churn_fixture" -> {
                val namePart = intent.getStringExtra("calendar").orEmpty()
                intent.removeExtra("calendar")
                if (namePart.isBlank()) {
                    SyncLog.w(tag, "churn_fixture ignored: no calendar name given")
                } else {
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            ChurnFixture.run(
                                applicationContext, account, syncDatabase.calendarSyncDao(),
                                syncDatabase.calendarEventSyncDao(), namePart
                            )
                        } catch (e: Exception) {
                            SyncLog.w(tag, "churn_fixture failed: ${e.message}")
                        }
                    }
                }
            }
            // The contact filter rule editor without a tap (RuleEditorDebug.open): rule = new opens a blank rule as the
            // rule list's Add rule does, choices preset as if tapped; edit the same blank rule as a stored one is shown;
            // a name part the first stored rule whose name contains it, as a tap on its row. Nothing is stored unless
            // Save or Delete is pressed on the phone.
            "rule_editor" -> RuleEditorDebug.open(this, account.name, intent)
            // The card's Contact filters row, through its own listener: the account's rule list. Starts nothing.
            "contact_filters" -> debugContactFilters(account, tag, intent)
            // The contact filter removal question (B-107): show is read-only; delete and keep answer it with the
            // notification's own handler, ask-again with the Contact filters screen's (FilterRemovalDebug.answer).
            "filter_removal" -> FilterRemovalDebug.answer(applicationContext, syncDatabase, account.name, abAccount, intent, lifecycleScope)
            // Test fixture: the probe rule, a probe's row and mapping taken away, or its modify time set to 0.
            "filter_fixture" -> FilterRemovalDebug.fixture(applicationContext, syncDatabase, account.name, abAccount, intent, lifecycleScope)
            // Test fixture (B-100): throwaway contacts named "Sync fixture B-100 ..." on Proton and on the phone, and a
            // read-only report of them (ContactCardFixture). Touches no other contact.
            "contact_fixture" -> debugContactFixture(account, abAccount, intent, tag)
            // The one-time re-sign of the encrypted cards versions up to 2.2.7 signed over another text (B-100): show is
            // read-only, run does the pass now from the start, reset makes the next contacts sync run it (ContactCardResignPass).
            "contact_resign" -> debugContactResign(account, abAccount, intent, tag)
            // The card's question about a large deletion on Proton (B-107, 2.2.8), through its own handler; press = delete
            // or keep presses that button once it shows.
            "deletion_question" -> {
                val press = intent.getStringExtra("press")
                intent.removeExtra("press")
                SyncLog.i(tag, "deletion_question for '${account.name}': waiting ${waitingDeletionTypes(account.name)}${press?.let { ", pressing $it" }.orEmpty()}")
                binding.root.post { askDeletionQuestion(account, press) }
            }
            // The question about a large deletion made on this phone (B-020, 2.2.10): show is read-only; delete and keep
            // press the notification's Delete on Proton and Keep on Proton through its own receiver (BulkDeletionDebug).
            "bulk_deletion" -> BulkDeletionDebug.answer(applicationContext, syncDatabase, account, intent, lifecycleScope)
            // Test fixture (B-020, B-030): mapped events gone from the phone without a tombstone, as when the provider loses
            // rows, or with tombstone deleted as a calendar app does (BulkDeletionDebug.vanish); the next calendar sync
            // sends their deletions. Requests no sync.
            "event_vanish" -> BulkDeletionDebug.vanish(applicationContext, syncDatabase, account, intent, lifecycleScope)
            // Test fixture (B-030, 2.2.10): Proton's answer to one event's or contact's upload or deletion made a refusal on
            // the phone, without the network (RefusalFixtureDebug, RefusalFixture); show and off. Requests no sync.
            "refusal_fixture" -> RefusalFixtureDebug.run(applicationContext, syncDatabase, account, intent, lifecycleScope)
            // Deletions made on Proton applied to the phone (2.2.10, B-018 and B-020): show is read-only; gone makes events
            // look deleted on Proton, fault makes their removal fail (RemoteRemovalDebug). Requests no sync.
            "remote_removal" -> RemoteRemovalDebug.run(applicationContext, syncDatabase, account, intent, lifecycleScope)
            else -> SyncLog.w(tag, "Unknown command '$command'")
        }
    }

    /** The event_hold and event_hold_dialog debug verbs' move, keep or publish; null for anything else. */
    private fun debugHoldChoice(text: String?): me.proton.sync.calendar.NewEventHoldActions.Choice? = when (text) {
        "move" -> me.proton.sync.calendar.NewEventHoldActions.Choice.MOVE
        "keep" -> me.proton.sync.calendar.NewEventHoldActions.Choice.KEEP
        "publish" -> me.proton.sync.calendar.NewEventHoldActions.Choice.PUBLISH
        else -> null
    }

    /**
     * The card_button debug verb: the sync button of [account]'s card for [section] (contacts, calendar, or all for Sync
     * now), pressed through its own listener once the screen has rebuilt its cards (posted: onResume rebuilds them after
     * a command ran). A button a finger cannot press now (off while a sync runs or waits, or a re-sync is prepared) is
     * not pressed. Never the long press, which offers the full re-sync.
     */
    private fun debugCardButton(account: Account, section: String, tag: String) {
        binding.root.post {
            val card = accountCardHandles.firstOrNull { it.parentAccount == account }?.binding
            val button = when (section) {
                "contacts" -> card?.btnSyncContacts
                "calendar" -> card?.btnSyncCalendar
                else -> card?.btnSyncNow
            }
            when {
                button == null -> SyncLog.w(tag, "card_button ignored: no card for '${account.name}'")
                !button.isEnabled -> SyncLog.w(
                    tag,
                    "card_button: $section not pressed for '${account.name}': the button is off while a sync runs or " +
                        "waits, or a re-sync is prepared",
                )
                else -> {
                    SyncLog.i(tag, "card_button: pressing $section for '${account.name}'")
                    button.performClick()
                }
            }
        }
    }

    /**
     * The card_reauth debug verb: [account]'s Re-authenticate button through its own listener, posted as card_button is
     * (onResume rebuilds the cards after this command has run). Logs whether the card shows the sign-in warning (B-104).
     */
    private fun debugCardReauth(account: Account, tag: String) {
        binding.root.post {
            val card = accountCardHandles.firstOrNull { it.parentAccount == account }?.binding
            if (card == null) {
                SyncLog.w(tag, "card_reauth ignored: no card for '${account.name}'")
            } else {
                SyncLog.i(tag, "card_reauth: pressing Re-authenticate for '${account.name}' (sign-in warning shown: " +
                    "${accountCardHandles.first { it.parentAccount == account }.overview.accountSigninRow.visibility == View.VISIBLE})")
                card.btnReauth.performClick()
            }
        }
    }

    /**
     * The licence_reveal debug verb: ten taps on the subscription card's title through its own listener. Posted,
     * because on a screen this command creates, onCreate sets that listener (setupSubscriptionBanner) only after
     * handleDebugCommand has run, and a performClick() on a view without a listener does nothing.
     */
    private fun debugLicenceReveal(tag: String) {
        binding.root.post {
            repeat(HiddenLicenceButton.TAPS) { binding.subscriptionCard.textSubscriptionTitle.performClick() }
            SyncLog.i(
                tag,
                "licence_reveal: shown=${HiddenLicenceButton.shown}, " +
                    "button=${binding.subscriptionCard.btnSubscriptionRemoveLicenceKey.visibility == View.VISIBLE}",
            )
        }
    }

    /**
     * The card_expand debug verb: [account]'s page, opened through its overview card's own listener, posted because
     * onResume rebuilds the cards after a command ran. The extra actions also scrolls the page's last rows (Sign in again,
     * Full re-sync, Remove) into view. Starts nothing. The ui verbs (DebugUi, debug builds) open, list and press the rest.
     */
    private fun debugCardExpand(account: Account, intent: Intent, tag: String) {
        val actions = intent.getBooleanExtra("actions", false)
        intent.removeExtra("actions")
        binding.root.post {
            val handle = accountCardHandles.firstOrNull { it.parentAccount == account }
            if (handle == null) {
                SyncLog.w(tag, "card_expand ignored: no card for '${account.name}'")
                return@post
            }
            handle.overview.accountHeader.performClick()
            if (actions) {
                val last = handle.binding.btnRemoveAccount
                last.post { last.requestRectangleOnScreen(android.graphics.Rect(0, 0, last.width, last.height), true) }
            }
            SyncLog.i(tag, "card_expand: the page of '${account.name}' is open" + if (actions) ", last rows in view" else "")
        }
    }

    /**
     * The settings_page debug verb: the page named by the extra page (account, contacts, calendar, emails with [account];
     * subscription, app, overview without), posted as card_expand is. Starts nothing.
     */
    private fun debugSettingsPage(account: Account?, intent: Intent, tag: String) {
        val name = intent.getStringExtra("page").orEmpty()
        intent.removeExtra("page")
        binding.root.post {
            val kind = PageKind.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            when {
                name == "overview" -> showPage(null)
                // The setup guide: for that account as after its sign-in, without one as "App & data" opens it.
                name == "guide" -> startActivity(SetupGuideActivity.intent(this, account?.name))
                kind == null || kind.ofAccount && account == null -> {
                    SyncLog.w(tag, "settings_page ignored: account, contacts, calendar or emails with an account, or subscription, app, overview")
                    return@post
                }
                else -> showPage(SettingsPage(kind, account?.name.takeIf { kind.ofAccount }))
            }
            SyncLog.i(tag, "settings_page: ${page?.kind ?: "overview"} shown")
        }
    }

    /**
     * The window_fixture (B-013), download_fault (B-017) and stale_fixture (B-036) debug commands, 2.2.10, off the main
     * thread; see CalendarDownloadDebug. window_fixture takes the row (event_id) and the days; download_fault a mode (off,
     * show) or the row; stale_fixture the row and a mode (text, exclusion, rule, rdate, show). And the read-only
     * event_instances (EventInstancesDebug, 2.2.10): the row and the days to look at (none: 45). And single_edit_link
     * (SingleEditLinkDebug, 2.3.2): the row that loses its link, or none for the read-only look. None sends anything to Proton or
     * asks for a sync.
     */
    private fun debugCalendarDownloadFixture(command: String, account: Account, intent: Intent, tag: String) {
        val eventId = intent.getLongExtra("event_id", -1L).takeIf { it >= 0 }
        val days = intent.getIntExtra("days", 0)
        val mode = intent.getStringExtra("mode")
        intent.removeExtra("event_id")
        intent.removeExtra("days")
        intent.removeExtra("mode")
        val dao = syncDatabase.calendarEventSyncDao()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                when {
                    command == "single_edit_link" ->
                        me.proton.sync.calendar.SingleEditLinkDebug.run(applicationContext, account, dao, eventId)
                    command != "download_fault" && eventId == null -> SyncLog.w(tag, "$command ignored: no row id")
                    command == "window_fixture" && eventId != null ->
                        CalendarDownloadDebug.windowFixture(applicationContext, account, dao, eventId, days)
                    command == "stale_fixture" && eventId != null ->
                        CalendarDownloadDebug.staleFixture(applicationContext, account, dao, syncDatabase.calendarSyncDao(), eventId, mode)
                    command == "event_instances" && eventId != null ->
                        EventInstancesDebug.show(applicationContext, account, eventId, days)
                    else ->
                        CalendarDownloadDebug.downloadFault(applicationContext, account, dao, syncDatabase.calendarSyncDao(), mode, eventId)
                }
            } catch (e: Exception) {
                SyncLog.w(tag, "$command failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** The contact_fixture debug command (B-100), off the main thread; see ContactCardFixture. */
    private fun debugContactFixture(account: Account, abAccount: Account, intent: Intent, tag: String) {
        val mode = intent.getStringExtra("mode").orEmpty()
        val shape = intent.getStringExtra("shape")
        intent.removeExtra("mode")
        intent.removeExtra("shape")
        val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(
            applicationContext, me.proton.sync.backup.BackupDependenciesEntryPoint::class.java
        )
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                me.proton.sync.contacts.ContactCardFixture.run(
                    applicationContext, account, abAccount, mode, shape, deps, syncDatabase.contactSyncDao()
                )
            } catch (e: Exception) {
                SyncLog.w(tag, "contact_fixture failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * The sweep_reset debug command: the account's own daily sweep marks go, not those of an account whose name starts with
     * its own and an underscore (SyncPreferences.rangeKeysOf, 2.2.10), so each of its calendars' next sync sweeps again.
     */
    private fun debugSweepReset(account: Account, tag: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val names = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }
        val marks = SyncPreferences.rangeKeysOf(prefs.all.keys, account.name, names).filter { it.endsWith("_swept_day") }
        prefs.edit().apply { marks.forEach { remove(it) } }.apply()
        SyncLog.i(tag, "sweep_reset: ${marks.size} daily sweep mark(s) of '${account.name}' removed")
    }

    /** The contact_resign debug command (B-100), off the main thread; see ContactCardResignPass.debug. */
    private fun debugContactResign(account: Account, abAccount: Account, intent: Intent, tag: String) {
        val mode = intent.getStringExtra("mode").orEmpty()
        intent.removeExtra("mode")
        val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(
            applicationContext, me.proton.sync.backup.BackupDependenciesEntryPoint::class.java
        )
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                me.proton.sync.contacts.ContactCardResignPass.debug(
                    applicationContext, account, abAccount, mode, deps, syncDatabase.contactSyncDao()
                )
            } catch (e: Exception) {
                SyncLog.w(tag, "contact_resign failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * The contact_filters debug verb: the Contact filters row of [account]'s card, through its own listener (posted); with
     * the extra test the same screen opened to press its Test rules row once it is up (B-049).
     */
    private fun debugContactFilters(account: Account, tag: String, intent: Intent) {
        val pressTest = intent.getBooleanExtra("test", false)
        intent.removeExtra("test")
        binding.root.post {
            val row = accountCardHandles.firstOrNull { it.parentAccount == account }?.binding?.rowContactFilters
            if (row == null) {
                SyncLog.w(tag, "contact_filters ignored: no card for '${account.name}'")
                return@post
            }
            if (pressTest) {
                SyncLog.i(tag, "contact_filters: opening the contact filter rules of '${account.name}' and pressing Test rules")
                startActivity(
                    Intent(this, ContactFilterRulesActivity::class.java)
                        .putExtra(ContactFilterRulesActivity.EXTRA_ACCOUNT_NAME, account.name)
                        .putExtra(ContactFilterRulesActivity.EXTRA_DEBUG_PRESS_TEST, true)
                )
            } else {
                SyncLog.i(tag, "contact_filters: opening the contact filter rules of '${account.name}'")
                row.performClick()
            }
        }
    }

    /**
     * The app_language debug verb: the extra tag is one of the app's language codes, or system for "Auto (system
     * default)", applied through the Language row's own handler ([applyAppLanguage]) once the screen is resumed, as a
     * tap would be; show logs where the choice is kept (AppCompat, the app's own preference, whether AppCompat's
     * one-time hand-over of its own record to Android's per-app language is marked done (Android 13 and later) or
     * whether that record exists (below Android 13), Android's per-app language, this screen's configuration) and
     * changes nothing.
     */
    private fun debugAppLanguage(intent: Intent, tag: String) {
        val raw = intent.getStringExtra("tag")
        intent.removeExtra("tag")
        val appCompat = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales().toLanguageTags()
        if (raw == "show") {
            val handOver = packageManager.getComponentEnabledSetting(
                android.content.ComponentName(this, me.proton.sync.AppLanguageHandOver.HOLDER_SERVICE)
            )
            val platform = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.toLanguageTags()
            } else {
                "none below Android 13"
            }
            val stored = PreferenceManager.getDefaultSharedPreferences(this).getString(SyncPreferences.KEY_APP_LANGUAGE_TAG, null)
            // The hand-over exists only on Android 13 and later; below, AppCompat's own record is what keeps the choice
            // (read through LocaleManagerCompat, which reads that record below 13; '' = no record).
            val handOverText = when {
                android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU ->
                    "only on Android 13 and later; AppCompat's record '" +
                        androidx.core.app.LocaleManagerCompat.getApplicationLocales(this).toLanguageTags() + "'"
                handOver == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> "done"
                else -> "not done ($handOver)"
            }
            SyncLog.i(
                tag,
                "app_language show: AppCompat '$appCompat', stored '$stored', hand-over $handOverText, " +
                    "Android '$platform', this screen '${resources.configuration.locales.toLanguageTags()}'",
            )
            return
        }
        val language = if (raw == "system") "" else raw.orEmpty()
        val asLanguage = android.content.res.Configuration(resources.configuration)
            .apply { setLocale(java.util.Locale.forLanguageTag(language)) }
        // Each strings.xml names its own language, so a code the app does not ship (it would show English) is refused.
        val shipped = language.isEmpty() || (language.matches(Regex("[a-z]{2}")) &&
            createConfigurationContext(asLanguage).getString(R.string.plural_rules_language) == language)
        if (raw == null || !shipped) {
            SyncLog.w(tag, "app_language ignored: '$raw' is not one of the app's languages, system or show")
            return
        }
        SyncLog.i(tag, "app_language: $raw (was '$appCompat')")
        binding.root.post { applyAppLanguage(language) }
    }

    /**
     * The event_hold_prompt_fixture debug verb: one made-up prompt about a new event in a shared calendar, posted as a
     * sync posts one (NewEventHoldDebug.postPromptFixture) in the extra lang or, without one, the app's language as a sync
     * posts it, with Move unless nomove and Publish unless nopublish; clear takes it down. Reads and writes no hold store, calendar, account or Proton.
     */
    private fun debugEventHoldPromptFixture(intent: Intent, tag: String) {
        val lang = intent.getStringExtra("lang")?.takeIf { it.matches(Regex("[a-z]{2}")) }
        val clear = intent.getBooleanExtra("clear", false)
        val move = !intent.getBooleanExtra("nomove", false)
        val publish = !intent.getBooleanExtra("nopublish", false)
        for (extra in listOf("lang", "clear", "nomove", "nopublish")) intent.removeExtra(extra)
        if (clear) {
            me.proton.sync.calendar.NewEventHoldDebug.clearPromptFixture(this)
            SyncLog.i(tag, "event_hold_prompt_fixture: taken down")
        } else {
            me.proton.sync.calendar.NewEventHoldDebug.postPromptFixture(this, lang, move, publish, tag)
        }
    }

    /** What a manual sync request actually started. requestSync ignores setSyncAutomatically. */
    private data class ManualSyncResult(
        val contacts: Boolean, val calendar: Boolean,
        /** The types switched on that did not start for want of permission (SyncPermissions). */
        val notAllowed: List<String> = emptyList()
    )

    /**
     * Ask Android for a manual sync of [section] ("contacts", "calendar" or "all").
     *
     * One implementation for the three buttons and the debug verb. They each built the same bundle and
     * called the same guard, so they agreed by inspection rather than by construction, and the rule for debug
     * commands is that each one runs the same code as the button it stands for.
     *
     * Any section that includes contacts clears the skipped contact-conflict decisions, because that is
     * what the prompt recording them promises. Only "all" marks the account as awaiting a sync.
     *
     * The extras are a user's tap's (SyncScheduling.userSyncExtras): while Android's automatic sync is off or the
     * account is on Manual only, a sync that fails is not retried in the background; the card shows the failure,
     * and the next tap tries again.
     */
    private fun requestManualSync(account: Account, abAccount: Account, section: String): ManualSyncResult {
        val bundle = SyncScheduling.userSyncExtras(this, account.name, userSyncNow = true)
        // Whenever contacts are in scope, not only on "everything". These decisions are contact
        // conflicts and nothing else, and the prompt that records them tells the user both versions
        // stay "until your next manual sync". Asking for a contacts sync is that sync, and it did not
        // re-ask: the question came back only if the user happened to press the larger button instead.
        if (section != "calendar") ConflictResolutionReceiver.clearAllSkipDecisions(this, account.name)
        // Only the types the account actually has switched on. requestSync ignores
        // setSyncAutomatically, so "sync everything" used to run an authority the user had just switched
        // off, and on the very next tap it downloaded back the contacts or calendars they had chosen to
        // remove from the phone. "Everything" means everything this account syncs, not everything it could.
        val contacts = section != "calendar" &&
            requestSyncIfEnabled(abAccount, SyncConstants.AUTHORITY_CONTACTS, bundle)
        val calendar = section != "contacts" &&
            requestSyncIfEnabled(account, SyncConstants.AUTHORITY_CALENDAR, bundle)
        val notAllowed = missingAccess(listOf(account)).filter { section == "all" || it == section }
        markUserRequestedSync(account.name, listOfNotNull("contacts".takeIf { contacts }, "calendar".takeIf { calendar }))
        return ManualSyncResult(contacts = contacts, calendar = calendar, notAllowed = notAllowed)
    }

    /** The types one of [accounts] has switched on and the app has no access to on this phone (SyncPermissions.missing). */
    private fun missingAccess(accounts: List<Account>): List<String> {
        val on = HashSet<String>()
        for (account in accounts) {
            val book = Account(SyncUtils.addressBookAccountName(accountManager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            if (ContentResolver.getSyncAutomatically(book, SyncConstants.AUTHORITY_CONTACTS)) on += SyncPermissions.CONTACTS
            if (ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR)) on += SyncPermissions.CALENDAR
        }
        return SyncPermissions.missing(on) { SyncPermissions.allowed(this, it) }
    }

    private fun typeNames(types: List<String>): String =
        types.joinToString(getString(R.string.label_joiner)) { getString(if (it == SyncPermissions.CONTACTS) R.string.sync_contacts else R.string.sync_calendar) }

    /** Says which of [types] did not sync for want of permission, with the way to give it (2.2.12, B-130); false where none did. */
    private fun saysNotAllowed(types: List<String>): Boolean {
        if (types.isEmpty()) return false
        AppDialogBuilder(this)
            .setTitle(R.string.sfp_hero_no_permission)
            .setMessage(getString(R.string.sfp_hero_subtitle_no_permission, typeNames(types)))
            .setPositiveButton(R.string.btn_allow_access) { _, _ -> askForAccess() }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
        return true
    }

    /** When Android was asked for access last ([askForAccess]), on the clock that runs on in sleep; 0 for never on this screen. */
    private var accessAskedAt = 0L

    /** Whether Android would have explained the question asked last (SyncPermissions.onlyInSettings). */
    private var accessExplained = false

    /** Android's question for what is missing. Where Android asks no more its answer opens the app's page in Android's settings. */
    private fun askForAccess() {
        val missing = missingAccess(accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).toList())
        if (missing.isEmpty()) return syncWhatIsAllowedNow()
        val permissions = missing.flatMap { SyncPermissions.of(it) }
        accessExplained = permissions.any { shouldShowRequestPermissionRationale(it) }
        accessAskedAt = android.os.SystemClock.elapsedRealtime()
        requestPermissions(permissions.toTypedArray(), REQUEST_ACCESS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Empty: the question was broken off, unanswered.
        if (requestCode != REQUEST_ACCESS || permissions.isEmpty()) return
        val elapsed = android.os.SystemClock.elapsedRealtime() - accessAskedAt
        if (grantResults.none { it == android.content.pm.PackageManager.PERMISSION_GRANTED } &&
            SyncPermissions.onlyInSettings(elapsed, accessExplained, explains = permissions.any { shouldShowRequestPermissionRationale(it) })
        ) try {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null)))
        } catch (e: android.content.ActivityNotFoundException) {
            SyncLog.w("SyncSettings", "Android's settings for this app do not open")
        }
        syncWhatIsAllowedNow()
    }

    /** The sync of each type the app has got access to since the hero named it, for the accounts that have it switched on. */
    private fun syncWhatIsAllowedNow() {
        val accounts = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).toList()
        val now = SyncPermissions.waiting.takeAllowed(missingAccess(accounts))
        if (now.isEmpty()) return
        if (subscriptionManager.isSyncAllowed()) for (account in accounts) if (account.name !in fullResyncInFlightAccounts) {
            val book = Account(SyncUtils.addressBookAccountName(accountManager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            for (type in now) requestManualSync(account, book, type)
        }
        updateHeroStatus(accounts)
        updateHeroStats()
    }

    /** When a sync of that type last ended for the account, well or not (0: never). */
    private fun lastResult(accountName: String, type: String): Long = PreferenceManager.getDefaultSharedPreferences(this).let {
        maxOf(it.getLong(SyncPreferences.lastSyncKey(accountName, type), 0L), it.getLong(SyncPreferences.lastSyncFailedKey(accountName, type), 0L))
    }

    /** Mark these types of the account as awaiting sync after the user asked for one. Triggers a refresh. Main thread. */
    private fun markUserRequestedSync(accountName: String, types: List<String>) {
        if (types.isEmpty()) return
        for (type in types) userRequested[accountName to type] = System.currentTimeMillis()
        refreshSyncIndicators()
    }

    private fun setupSubscriptionBanner() {
        // Ten taps on the card's icon or title show the hidden Remove licence key (direct version only: the play
        // version's BillingUi.removeLicenceKeyLabel is null, so its card never shows the button).
        val revealTap = View.OnClickListener {
            if (HiddenLicenceButton.tap(android.os.SystemClock.elapsedRealtime())) {
                SyncLog.i("SyncSettings", "Subscription card: the hidden Remove licence key is shown")
                updateSubscriptionBanner()
            }
        }
        binding.subscriptionCard.iconSubscription.setOnClickListener(revealTap)
        binding.subscriptionCard.textSubscriptionTitle.setOnClickListener(revealTap)
        // Tied to this screen's lifecycle: a free-standing scope kept every destroyed instance (each
        // rotation or language change) collecting and redrawing for the life of the process. While
        // stopped nothing is drawn; StateFlow hands the current value over again on restart.
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                launch { subscriptionManager.state.collect { updateSubscriptionBanner() } }
                // The play card's wording depends on the offers Google returns, which load after the state.
                launch { subscriptionManager.productDetailsVersion.collect { updateSubscriptionBanner() } }
            }
        }
    }

    /**
     * The hidden Remove licence key's tap: its confirmation (direct version), with the card redrawn once the dialog
     * closes. A removal from a card that already reads "no subscription" changes no state, and the state collector alone
     * would then leave the button standing.
     */
    private fun showRemoveLicenceKeyDialog(): androidx.appcompat.app.AlertDialog? =
        BillingUi.confirmRemoveLicenceKey(this, subscriptionManager)?.also { it.setOnDismissListener { updateSubscriptionBanner() } }

    private fun updateSubscriptionBanner() {
        val card = binding.subscriptionCard
        val state = subscriptionManager.currentState()
        val dateFmt = DateFormat.getDateInstance(DateFormat.MEDIUM)

        card.btnSubscriptionManage.setOnClickListener { BillingUi.openManageSubscription(this@SyncSettingsActivity, subscriptionManager, state) }
        // Side by side unless a branch below stacks them. The two payment-problem states show two
        // long labels ("Update payment method" and "Manage subscription" run to 40-59 characters),
        // which a horizontal row cannot hold in most languages.
        card.subscriptionButtonRow.orientation = LinearLayout.HORIZONTAL
        // Only the direct version shows it, and only in the branches that call showEnterIdButton.
        card.btnSubscriptionEnterId.visibility = View.GONE
        // Shown below, after the state's own buttons, only once ten taps revealed it.
        card.btnSubscriptionRemoveLicenceKey.visibility = View.GONE

        when (state) {
            SubscriptionState.Unknown,
            SubscriptionState.NoSubscription -> {
                // Per flavor: Paddle always starts with the trial; Google offers one only to accounts
                // that never had this subscription, so the play version promises it only when offered.
                // The direct version's button opens Paddle's checkout, and the id it ends with goes in
                // through Enter subscription ID.
                val (status, action) = BillingUi.noSubscriptionTexts(this@SyncSettingsActivity, subscriptionManager)
                card.textSubscriptionStatus.text = status
                card.btnSubscriptionAction.text = action
                card.btnSubscriptionAction.visibility = View.VISIBLE
                card.btnSubscriptionAction.setOnClickListener { BillingUi.startPurchase(this@SyncSettingsActivity, subscriptionManager) }
                card.btnSubscriptionManage.visibility = View.GONE
                showEnterIdButton(card)
                card.iconSubscription.setImageResource(android.R.drawable.ic_lock_lock)
            }
            is SubscriptionState.Trial -> {
                val daysLeft = trialDaysLeft(state.expiresAtMs, System.currentTimeMillis())
                card.textSubscriptionStatus.text = scheduledChangeText(state.scheduledChange, dateFmt)
                    ?: Plurals.text(this@SyncSettingsActivity, R.plurals.label_subscription_trial_days, daysLeft, daysLeft)
                // None in the direct version: its trial already is the subscription (BillingUi.upgradeLabel).
                val upgrade = BillingUi.upgradeLabel(this)
                upgrade?.let { card.btnSubscriptionAction.text = it }
                card.btnSubscriptionAction.visibility = if (upgrade != null) View.VISIBLE else View.GONE
                card.btnSubscriptionAction.setOnClickListener { BillingUi.startPurchase(this@SyncSettingsActivity, subscriptionManager) }
                card.btnSubscriptionManage.visibility = View.VISIBLE
                // Direct version: the trial's id is the one a second phone needs, and the dialog shows it.
                showEnterIdButton(card)
                card.iconSubscription.setImageResource(android.R.drawable.ic_menu_recent_history)
            }
            is SubscriptionState.Active -> if (state.paymentFailed) {
                // Paddle could not take the renewal and is retrying for up to 30 days. Sync keeps
                // running meanwhile, so this only asks for a new payment method; Manage stays for
                // anyone who would rather cancel.
                card.textSubscriptionStatus.text = getString(R.string.label_subscription_grace)
                card.btnSubscriptionAction.text = getString(R.string.btn_update_payment_method)
                card.btnSubscriptionAction.visibility = View.VISIBLE
                card.btnSubscriptionAction.setOnClickListener { BillingUi.openUpdatePayment(this@SyncSettingsActivity, subscriptionManager, state) }
                card.btnSubscriptionManage.visibility = View.VISIBLE
                card.subscriptionButtonRow.orientation = LinearLayout.VERTICAL
                card.iconSubscription.setImageResource(android.R.drawable.stat_sys_warning)
            } else {
                // "Renews" no longer holds once Paddle has a cancellation or a pause scheduled. The play
                // version has no renewal date (a Play purchase carries none), so its line names Google Play.
                card.textSubscriptionStatus.text = scheduledChangeText(state.scheduledChange, dateFmt)
                    ?: BillingUi.activeStatusText(this)
                    ?: getString(R.string.label_subscription_active, dateFmt.format(Date(state.expiresAtMs)))
                card.btnSubscriptionAction.visibility = View.GONE
                card.btnSubscriptionManage.visibility = View.VISIBLE
                card.iconSubscription.setImageResource(android.R.drawable.checkbox_on_background)
            }
            is SubscriptionState.Grace -> {
                card.textSubscriptionStatus.text = getString(R.string.label_subscription_grace)
                card.btnSubscriptionAction.text = getString(R.string.btn_manage_subscription)
                card.btnSubscriptionAction.visibility = View.VISIBLE
                card.btnSubscriptionAction.setOnClickListener { BillingUi.openManageSubscription(this@SyncSettingsActivity, subscriptionManager, state) }
                card.btnSubscriptionManage.visibility = View.GONE
                card.iconSubscription.setImageResource(android.R.drawable.stat_sys_warning)
            }
            is SubscriptionState.Expired -> if (state.suspended) {
                // Play version only: Google Play holds the subscription after a declined renewal, or the subscriber
                // paused it, and the phone cannot tell which. Google's subscription page undoes either, so Manage
                // subscription is the one button. No Renew: Google's guidance for a suspended subscription is its
                // subscriptions center, where a fix restores the subscription the user already pays for, while Renew
                // would sell a new one (and a paused subscription looks the same as a held one here).
                card.textSubscriptionStatus.text =
                    BillingUi.suspendedStatusText(this) ?: getString(R.string.label_subscription_expired)
                card.btnSubscriptionAction.visibility = View.GONE
                card.btnSubscriptionManage.visibility = View.VISIBLE
                card.iconSubscription.setImageResource(android.R.drawable.stat_sys_warning)
            } else if (state.paused) {
                // Paused, not ended: the subscription id is kept, so sync comes back by itself if the
                // subscription is resumed. Manage reaches the paused subscription itself. Renew stays
                // too, because a customer cannot usually resume a paused subscription on their own: it
                // opens a new purchase (Paddle's checkout in the direct version), and Enter subscription
                // ID takes the new id, which replaces the kept one.
                card.textSubscriptionStatus.text = getString(R.string.label_subscription_paused)
                card.btnSubscriptionAction.text = getString(R.string.btn_renew)
                card.btnSubscriptionAction.visibility = View.VISIBLE
                card.btnSubscriptionAction.setOnClickListener { BillingUi.startPurchase(this@SyncSettingsActivity, subscriptionManager) }
                card.btnSubscriptionManage.visibility = View.VISIBLE
                card.subscriptionButtonRow.orientation = LinearLayout.VERTICAL
                showEnterIdButton(card)
                card.iconSubscription.setImageResource(android.R.drawable.stat_sys_warning)
            } else if (state.paymentFailed) {
                // Unpaid: the first charge after the trial failed, or a renewal stayed past due too
                // long, so sync is off. The id is kept and the next licence check after Paddle
                // collects turns sync back on, so the one thing to offer is the payment page; Manage
                // stays for cancelling. Enter subscription ID (direct version) takes a new
                // subscription's id instead, and its dialog shows the kept one.
                card.textSubscriptionStatus.text = getString(R.string.label_subscription_unpaid)
                card.btnSubscriptionAction.text = getString(R.string.btn_update_payment_method)
                card.btnSubscriptionAction.visibility = View.VISIBLE
                card.btnSubscriptionAction.setOnClickListener { BillingUi.openUpdatePayment(this@SyncSettingsActivity, subscriptionManager, state) }
                card.btnSubscriptionManage.visibility = View.VISIBLE
                card.subscriptionButtonRow.orientation = LinearLayout.VERTICAL
                showEnterIdButton(card)
                card.iconSubscription.setImageResource(android.R.drawable.stat_sys_warning)
            } else {
                card.textSubscriptionStatus.text = getString(R.string.label_subscription_expired)
                card.btnSubscriptionAction.text = getString(R.string.btn_renew)
                card.btnSubscriptionAction.visibility = View.VISIBLE
                card.btnSubscriptionAction.setOnClickListener { BillingUi.startPurchase(this@SyncSettingsActivity, subscriptionManager) }
                card.btnSubscriptionManage.visibility = View.GONE
                showEnterIdButton(card)
                card.iconSubscription.setImageResource(android.R.drawable.stat_notify_error)
            }
        }

        // The hidden Remove licence key (direct version): on any card while an id is stored, once ten taps on the
        // card's icon or title showed it, until the app is left (HiddenLicenceButton). After a removal the card is the
        // no-subscription one, whose Enter subscription ID takes the same id again, or another.
        val removeLabel = if (HiddenLicenceButton.shown) BillingUi.removeLicenceKeyLabel(this, subscriptionManager) else null
        if (removeLabel != null) {
            card.btnSubscriptionRemoveLicenceKey.text = removeLabel
            card.btnSubscriptionRemoveLicenceKey.visibility = View.VISIBLE
            card.btnSubscriptionRemoveLicenceKey.setOnClickListener { showRemoveLicenceKeyDialog() }
            card.subscriptionButtonRow.orientation = LinearLayout.VERTICAL
        }

        // With the buttons that open Paddle's portal, so it is read before either is tapped (direct version
        // only). Every state whose card offers Update payment method shows Manage subscription as well.
        val note = BillingUi.manageNote(this)
        card.textSubscriptionNote.text = note
        card.textSubscriptionNote.visibility =
            if (note != null && card.btnSubscriptionManage.visibility == View.VISIBLE) View.VISIBLE else View.GONE

        binding.textSubscriptionRow.text = card.textSubscriptionStatus.text
        binding.textSubscriptionRow.visibility = View.VISIBLE
        placeSubscriptionCard()

        // The hero says when sync is off for want of a subscription, so it follows the state too.
        if (accountCardHandles.isNotEmpty()) updateHeroStatus(accountCardHandles.map { it.parentAccount })
    }

    /**
     * The subscription card stands on the overview while it needs the user ([subscriptionNeedsUser]), and on its own page
     * otherwise, which a row on the overview opens. One card, moved: its buttons and their wiring exist once.
     */
    private fun placeSubscriptionCard() {
        val onOverview = page?.kind != PageKind.SUBSCRIPTION && subscriptionNeedsUser(subscriptionManager.currentState())
        val home: ViewGroup = if (onOverview) binding.subscriptionSlot else binding.pageSubscription
        val card = binding.subscriptionCard.root
        if (card.parent !== home) {
            (card.parent as? ViewGroup)?.removeView(card)
            home.addView(card)
        }
        binding.rowSubscriptionPage.visibility = if (onOverview) View.GONE else View.VISIBLE
        binding.hairlineSubscriptionPage.visibility = binding.rowSubscriptionPage.visibility
    }

    // --- Pages ---

    /** Keeps the second tap of a double tap off the page it opened. */
    private val secondTap by lazy { SecondTap(this) }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean = secondTap.swallows(ev) || super.dispatchTouchEvent(ev)

    /** Opens [to], or the overview with null. Its place is the top, as a new page's is. */
    private fun showPage(to: SettingsPage?) {
        page?.let { pageScrolls[it] = binding.pageScroll.scrollY }
        page = to
        secondTap.pageChanged()
        renderPage()
        binding.pageScroll.scrollTo(0, 0)
    }

    /** Back from the open page: to the account from a page inside it, else to the overview, each where it was left. */
    private fun leavePage() {
        val to = (page ?: return).parent()
        pageScrolls.remove(page)
        page = to
        secondTap.pageChanged()
        renderPage()
        val y = to?.let { pageScrolls[it] } ?: 0
        binding.pageScroll.post { binding.pageScroll.scrollTo(0, y) }
    }

    /**
     * Draws [page]: the overview or that page, the toolbar that names it and, over a page inside an account, whose it is,
     * and the way back. A page of an account that is gone falls back to the overview. Called with every rebuild of the
     * cards, so it changes nothing that is already right.
     */
    private fun renderPage() {
        val now = SettingsPage.shown(page, accountCardHandles.map { it.parentAccount.name })
        page = now
        val hasAccounts = accountCardHandles.isNotEmpty()
        binding.mainScroll.visibility = if (hasAccounts && now == null) View.VISIBLE else View.GONE
        binding.pageScroll.visibility = if (now != null) View.VISIBLE else View.GONE
        for (handle in accountCardHandles) {
            val card = handle.binding
            val kind = now?.kind.takeIf { now?.account == handle.parentAccount.name }
            card.root.visibility = if (kind != null) View.VISIBLE else View.GONE
            card.pageAccount.visibility = if (kind == PageKind.ACCOUNT) View.VISIBLE else View.GONE
            card.pageContacts.visibility = if (kind == PageKind.CONTACTS) View.VISIBLE else View.GONE
            card.pageCalendar.visibility = if (kind == PageKind.CALENDAR) View.VISIBLE else View.GONE
            card.pageEmails.visibility = if (kind == PageKind.EMAILS) View.VISIBLE else View.GONE
        }
        binding.pageSubscription.visibility = if (now?.kind == PageKind.SUBSCRIPTION) View.VISIBLE else View.GONE
        binding.pageApp.visibility = if (now?.kind == PageKind.APP) View.VISIBLE else View.GONE
        placeSubscriptionCard()
        // Room for it on an account's pages, so nothing moves when a sync starts; refreshSyncIndicators shows it.
        if (now?.account == null) binding.pageProgress.visibility = View.GONE
        else if (binding.pageProgress.visibility == View.GONE) refreshSyncIndicators()
        val title = when (now?.kind) {
            null -> getString(R.string.app_name)
            PageKind.ACCOUNT -> now.account
            PageKind.CONTACTS -> getString(R.string.sfp_group_contacts)
            PageKind.CALENDAR -> getString(R.string.sfp_group_calendar)
            PageKind.EMAILS -> getString(R.string.sfp_group_email_attendees)
            PageKind.SUBSCRIPTION -> getString(R.string.label_subscription)
            PageKind.APP -> getString(R.string.sfp_section_app)
        }
        binding.toolbar.title = title
        binding.toolbar.subtitle = when (now?.kind) {
            PageKind.ACCOUNT -> countsText(accountCounts[now.account])
            PageKind.CONTACTS, PageKind.CALENDAR, PageKind.EMAILS -> now.account
            else -> null
        }
        if (now == null) {
            binding.toolbar.navigationIcon = null
        } else {
            binding.toolbar.setNavigationIcon(R.drawable.ic_sfp_arrow_left)
            binding.toolbar.setNavigationContentDescription(R.string.btn_navigate_back)
        }
        // TalkBack says the page's name when it opens, as for a screen of its own.
        ViewCompat.setAccessibilityPaneTitle(binding.pageScroll, if (now != null) title else null)
        pageBack.isEnabled = now != null
    }

    /**
     * The card's line for a cancellation or a pause Paddle has scheduled (direct version only), dated like the
     * card's other dates, or null when nothing is scheduled.
     */
    private fun scheduledChangeText(change: ScheduledChange?, dateFmt: DateFormat): String? =
        change?.let { getString(scheduledChangeLabel(it), dateFmt.format(Date(it.effectiveAtMs))) }

    /**
     * The card's Enter subscription ID button (direct version only; the play version has no label for it, so
     * nothing changes on its cards): on the cards where sync is off and a subscription id is the way back (no
     * subscription, paused, unpaid, expired), and on the trial card, whose dialog shows the id a second phone
     * needs. Not on the active cards, nor on the play version's suspended card: Google Play needs no id. Stacked
     * under the other buttons, because two long labels do not fit side by side.
     */
    private fun showEnterIdButton(card: SettingsSubscriptionCardBinding) {
        val label = BillingUi.enterIdLabel(this) ?: return
        card.btnSubscriptionEnterId.text = label
        card.btnSubscriptionEnterId.visibility = View.VISIBLE
        card.btnSubscriptionEnterId.setOnClickListener { BillingUi.showPurchaseOptions(this, subscriptionManager) }
        card.subscriptionButtonRow.orientation = LinearLayout.VERTICAL
    }

    // Purchase / manage UI is flavor-specific (Play billing sheet vs Paddle web
    // checkout + paste): see BillingUi in src/play and src/direct. The shared code
    // above only calls BillingUi.startPurchase(...), enterIdLabel(...) and upgradeLabel(...),
    // showPurchaseOptions(...) and openManageSubscription(...).

    private fun buildAccountCards() {
        // The cards on the overview, and each account's pages; only what this function adds stands in either.
        val container = binding.accountsContainer
        val pages = binding.accountPages
        container.removeAllViews()
        pages.removeAllViews()
        // Card-handle list is rebuilt in lockstep with the views; sync-state listener
        // walks it to flip indicators without re-inflating.
        accountCardHandles.clear()

        val accounts = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)

        binding.btnAddAccount.setText(if (accounts.isEmpty()) R.string.btn_sign_in_with_proton else R.string.btn_add_another_account)

        // Global sync button is always visible when at least one account exists.
        // Label switches between singular ("Sync now") and plural ("Sync all accounts")
        // based on how many accounts the user has signed in. The long-press hint applies
        // in both cases (long-press still triggers a forced full re-sync).
        val hasAccounts = accounts.isNotEmpty()
        // Calm: the first-run / empty state replaces the whole scroll + app bar when there
        // are no accounts.
        binding.emptyState.visibility = if (hasAccounts) View.GONE else View.VISIBLE
        binding.appBar.visibility = if (hasAccounts) View.VISIBLE else View.GONE
        if (hasAccounts) {
            updateHeroStatus(accounts.toList())
        }
        // Calm: the old "Sync all" row/hint are replaced by the status hero, so keep them
        // hidden regardless of account count (the hero's "Sync all now" delegates to them).
        binding.rowSyncAllAccounts.visibility = View.GONE
        binding.textSyncAllHint.visibility = View.GONE
        binding.btnSyncAllAccounts.text = getString(
            if (accounts.size >= 2) R.string.btn_sync_all_accounts else R.string.btn_sync_now
        )

        for ((index, account) in accounts.withIndex()) {
            val abAccount = Account(SyncUtils.addressBookAccountName(accountManager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            // Pass parent + attachToParent=false so the root MaterialCardView's
            // layout_marginBottom from XML is preserved (otherwise inflate() drops
            // the LayoutParams and cards stack edge-to-edge with no breathing room).
            val cardBinding = SettingsAccountCardBinding.inflate(LayoutInflater.from(this), pages, false)
            val overview = SettingsOverviewCardBinding.inflate(LayoutInflater.from(this), container, false)
            // The label refresher is assigned later, once updateLastSyncLabels is in
            // scope; this lateinit-style holder lets the handle hold a stable reference
            // we can swap before any external caller (the sync-status listener) fires.
            var cardRefreshSyncDates: () -> Unit = {}
            accountCardHandles.add(
                AccountCardHandle(account, abAccount, cardBinding, overview) { cardRefreshSyncDates() }
            )

            // Tap-to-explain (i) icons on every row of this card.
            bindAccountCardInfoIcons(cardBinding)

            // --- Display name ---
            val displayName = getDisplayName(accountManager, account)
            overview.accountName.text = displayName
            overview.avatarLetter.text = displayName.first().uppercase()
            // Each account in a colour of its own, so two are told apart at a glance; the name beside it is what counts.
            val (circle, letter) = AVATAR_COLORS[index % AVATAR_COLORS.size]
            overview.avatarCircle.backgroundTintList = androidx.core.content.ContextCompat.getColorStateList(this, circle)
            overview.avatarLetter.setTextColor(androidx.core.content.ContextCompat.getColor(this, letter))

            // Show the immutable canonical Proton username under the display name when
            // the two differ. After a rename (or a typo'd rename) the user can still
            // tell which Proton account the card represents.
            val protonUsername = accountManager.getUserData(account, "proton_username")
            val canonical = when {
                protonUsername.isNullOrBlank() -> null
                protonUsername.contains('@') -> protonUsername
                else -> "$protonUsername@proton.me"
            }
            if (canonical != null && canonical != displayName) {
                overview.accountProtonUsername.text = canonical
                overview.accountProtonUsername.visibility = View.VISIBLE
            } else {
                overview.accountProtonUsername.visibility = View.GONE
            }

            // Alias value
            val alias = accountManager.getUserData(account, "alias")
            cardBinding.valueAlias.text = alias ?: displayName

            // --- The way to the account's page, and from it to the pages inside it ---
            overview.accountHeader.setOnClickListener { showPage(SettingsPage(PageKind.ACCOUNT, account.name)) }
            // So does a tap anywhere else on the card; for TalkBack the header is that button.
            for (row in listOf(overview.overviewContactsRow, overview.overviewCalendarRow)) {
                row.setOnClickListener { overview.accountHeader.performClick() }
            }
            // Two rows named "Settings" stand on the page.
            cardBinding.rowContactsPage.contentDescription = "${getString(R.string.sfp_group_contacts)}, ${getString(R.string.settings_title)}"
            cardBinding.rowCalendarPage.contentDescription = "${getString(R.string.sfp_group_calendar)}, ${getString(R.string.settings_title)}"
            ViewCompat.replaceAccessibilityAction(
                overview.accountHeader, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                getString(R.string.btn_open_settings), null,
            )
            cardBinding.rowContactsPage.setOnClickListener { showPage(SettingsPage(PageKind.CONTACTS, account.name)) }
            cardBinding.rowCalendarPage.setOnClickListener { showPage(SettingsPage(PageKind.CALENDAR, account.name)) }
            cardBinding.rowEmailsPage.setOnClickListener { showPage(SettingsPage(PageKind.EMAILS, account.name)) }

            // --- The overview card's own buttons: each presses the one on the account's page, so what it does, checks and
            // says exists once. ---
            overview.btnOverviewSyncContacts.contentDescription = "${getString(R.string.btn_sync_contacts)}, $displayName"
            overview.btnOverviewSyncCalendar.contentDescription = "${getString(R.string.btn_sync_calendar)}, $displayName"
            overview.btnOverviewSyncContacts.setOnClickListener { cardBinding.btnSyncContacts.performClick() }
            overview.btnOverviewSyncContacts.setOnLongClickListener { cardBinding.btnSyncContacts.performLongClick() }
            overview.btnOverviewSyncCalendar.setOnClickListener { cardBinding.btnSyncCalendar.performClick() }
            overview.btnOverviewSyncCalendar.setOnLongClickListener { cardBinding.btnSyncCalendar.performLongClick() }
            overview.btnOverviewSignin.setOnClickListener { cardBinding.btnReauth.performClick() }
            cardBinding.btnBannerSignin.setOnClickListener { cardBinding.btnReauth.performClick() }
            overview.accountHoldsRow.setOnClickListener { cardBinding.rowNewEventHolds.performClick() }
            overview.accountFilterQuestionRow.setOnClickListener { cardBinding.rowContactFilters.performClick() }
            cardBinding.rowFullResync.setOnClickListener { showFullResyncDialog(account, abAccount) }

            // --- Alias row ---
            cardBinding.rowAlias.setOnClickListener {
                showAliasDialog(accountManager, account)
            }

            // --- Toggles ---
            cardBinding.switchContacts.isChecked =
                ContentResolver.getSyncAutomatically(abAccount, SyncConstants.AUTHORITY_CONTACTS)
            cardBinding.switchContacts.setOnCheckedChangeListener { _, checked ->
                setSyncEnabled(abAccount, SyncConstants.AUTHORITY_CONTACTS, checked, account.name)
                if (!checked) offerToRemoveSyncedData(account, abAccount, calendar = false)
                cardRefreshSyncDates()
                updateHeroStatus(accountCardHandles.map { it.parentAccount })
            }

            cardBinding.switchCalendar.isChecked =
                ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR)
            cardBinding.switchCalendar.setOnCheckedChangeListener { _, checked ->
                setSyncEnabled(account, SyncConstants.AUTHORITY_CALENDAR, checked, account.name)
                if (!checked) offerToRemoveSyncedData(account, abAccount, calendar = true)
                cardRefreshSyncDates()
                updateHeroStatus(accountCardHandles.map { it.parentAccount })
            }

            // --- Default calendar: Proton's default for this account, shown from the stored decision, changed on Proton
            // through the row's list (DefaultCalendarPicker). Shown whether calendar sync is on or off. ---
            refreshDefaultCalendarValue(account)
            cardBinding.rowDefaultCalendar.setOnClickListener { defaultCalendarPicker.show(account) }

            // --- New events an app wrote into a calendar someone shared with the account: the header line while any
            // waits, and the rows that walk the waiting and the kept ones one decision dialog at a time. ---
            // Like the sync buttons, both refuse while a full re-sync of the account is being prepared: an answer then
            // waits with its sync for the re-sync's own request (FullResyncHold), and the rows it reads may be half wiped.
            refreshNewEventHolds(account)
            cardBinding.rowNewEventHolds.setOnClickListener {
                if (account.name in fullResyncInFlightAccounts) {
                    AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
                    return@setOnClickListener
                }
                newEventHoldDialog.show(account, walk = NewEventHoldDialog.Walk.WAITING) { refreshNewEventHolds(account) }
            }
            cardBinding.rowNewEventKept.setOnClickListener {
                if (account.name in fullResyncInFlightAccounts) {
                    AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
                    return@setOnClickListener
                }
                newEventHoldDialog.show(account, walk = NewEventHoldDialog.Walk.KEPT) { refreshNewEventHolds(account) }
            }

            val pollAttendeeKey = SyncPreferences.pollAttendeeStatusKey(account.name)
            cardBinding.switchPollAttendeeStatus.isChecked = prefs.getBoolean(pollAttendeeKey, false)
            cardBinding.switchPollAttendeeStatus.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(pollAttendeeKey, checked).apply()
            }

            // --- Calendar sync range: All vs Custom radio + dropdowns ---
            val syncModeKey = SyncPreferences.calendarSyncModeKey(account.name)
            val pastKey = SyncPreferences.calendarPastDaysKey(account.name)
            val futureKey = SyncPreferences.calendarFutureDaysKey(account.name)

            // One-time migration to the v1.4.12 syncMode model. Only runs once per
            // account — guarded by absence of the syncMode pref. Existing users keep
            // their behaviour intact:
            //   * Legacy "0 = All" on either dimension → syncMode = "all" (and reset
            //     the matching day count to its default so the Custom UI later shows
            //     real numbers).
            //   * Any other stored past/future value → syncMode = "custom" (preserve
            //     the explicit choice the user made before).
            //   * No stored value at all → no migration; the new "all" default kicks
            //     in via DEFAULT_SYNC_MODE on first read.
            if (!prefs.contains(syncModeKey)) {
                val legacyPast = prefs.getString(pastKey, null)
                val legacyFuture = prefs.getString(futureKey, null)
                val legacyAll = legacyPast == "0" || legacyFuture == "0"
                val hadCustomChoice = (legacyPast != null && legacyPast != "0") ||
                    (legacyFuture != null && legacyFuture != "0")
                val editor = prefs.edit()
                when {
                    legacyAll -> {
                        editor.putString(syncModeKey, SyncPreferences.SYNC_MODE_ALL)
                        if (legacyPast == "0") editor.putString(pastKey, "${SyncPreferences.DEFAULT_PAST_DAYS}")
                        if (legacyFuture == "0") editor.putString(futureKey, "${SyncPreferences.DEFAULT_FUTURE_DAYS}")
                    }
                    hadCustomChoice -> editor.putString(syncModeKey, SyncPreferences.SYNC_MODE_CUSTOM)
                    // else: brand-new account, fall through to DEFAULT_SYNC_MODE on read
                }
                editor.apply()
            }

            // --- Remove older events from this phone, per calendar, under Custom range (RangeTrimDialog). Offered with
            // its counts when the range is narrowed: Custom chosen, or Past events shortened. ---
            // Through the live card: a rebuild on resume, with the dialog open across it, replaces this one.
            fun showTrimValue() = refreshTrimValue(account)
            val afterTrimChoice: (Set<me.proton.sync.calendar.RangeTrimRunner.Choice>) -> Unit = { newlyOn ->
                afterTrimSaved(account, newlyOn, offered = false)
            }
            showTrimValue()
            cardBinding.rowTrimOldEvents.setOnClickListener { rangeTrimDialog.show(account, offer = false, onSaved = afterTrimChoice) }

            cardBinding.switchExcludeExternal.isChecked =
                prefs.getBoolean(SyncPreferences.includeExternalCalendarsKey(account.name), false)
            cardBinding.switchExcludeExternal.setOnCheckedChangeListener { _, checked ->
                setIncludeExternalCalendars(account, checked)
                // A holiday or subscribed calendar counts for "Remove older events" only while it syncs.
                showTrimValue()
            }
            val pastEntries = resources.getStringArray(R.array.calendar_past_entries)
            val pastValues = resources.getStringArray(R.array.calendar_past_values)
            bindDropdownPref(
                labelView = cardBinding.valuePastEvents,
                clickableRow = cardBinding.rowPastEvents,
                dialogTitle = getString(R.string.dialog_title_past_events),
                entries = pastEntries,
                values = pastValues,
                prefKey = pastKey,
                defaultValue = "180",
                prefs = prefs,
                read = { v -> CardValueLabels.rangeDays(v, SyncPreferences.DEFAULT_PAST_DAYS, pastValues.asList()) },
                // Shortened against the value the picker opened with, the stored one, never one this card read at build;
                // both read as the sync and the removal read them (not a whole number: the default; below 1: 1).
                // Nothing when the choice reads as the value the picker opened with (bindDropdownPref).
                onChangedFrom = { before, chosen ->
                    fun days(v: String) = SyncPreferences.calendarRangeDays(v, SyncPreferences.DEFAULT_PAST_DAYS)
                    afterRangeStored(account, offerTrim = days(chosen) < days(before))
                }
            )

            val futureEntries = resources.getStringArray(R.array.calendar_future_entries)
            val futureValues = resources.getStringArray(R.array.calendar_future_values)
            bindDropdownPref(
                labelView = cardBinding.valueFutureEvents,
                clickableRow = cardBinding.rowFutureEvents,
                dialogTitle = getString(R.string.dialog_title_future_events),
                entries = futureEntries,
                values = futureValues,
                prefKey = futureKey,
                defaultValue = "365",
                prefs = prefs,
                read = { v -> CardValueLabels.rangeDays(v, SyncPreferences.DEFAULT_FUTURE_DAYS, futureValues.asList()) },
                onChangedFrom = { _, _ -> afterRangeStored(account, offerTrim = false) }
            )

            // Apply current sync mode to the radios + custom group, and wire toggles.
            fun applySyncMode(mode: String) {
                val isAll = mode == SyncPreferences.SYNC_MODE_ALL
                cardBinding.radioSyncModeAll.isChecked = isAll
                cardBinding.radioSyncModeCustom.isChecked = !isAll
                cardBinding.groupCustomRange.visibility = if (isAll) android.view.View.GONE else android.view.View.VISIBLE
            }
            applySyncMode(prefs.getString(syncModeKey, SyncPreferences.DEFAULT_SYNC_MODE) ?: SyncPreferences.DEFAULT_SYNC_MODE)
            // Each sends its calendar sync request only when it changes the mode, as the sync reads it (anything but
            // All is the custom range).
            cardBinding.rowSyncModeAll.setOnClickListener {
                val wasCustom = (prefs.getString(syncModeKey, SyncPreferences.DEFAULT_SYNC_MODE) ?: SyncPreferences.DEFAULT_SYNC_MODE) !=
                    SyncPreferences.SYNC_MODE_ALL
                prefs.edit().putString(syncModeKey, SyncPreferences.SYNC_MODE_ALL).apply()
                applySyncMode(SyncPreferences.SYNC_MODE_ALL)
                if (wasCustom) afterRangeStored(account, offerTrim = false)
            }
            cardBinding.rowSyncModeCustom.setOnClickListener {
                val wasAll = (prefs.getString(syncModeKey, SyncPreferences.DEFAULT_SYNC_MODE) ?: SyncPreferences.DEFAULT_SYNC_MODE) ==
                    SyncPreferences.SYNC_MODE_ALL
                prefs.edit().putString(syncModeKey, SyncPreferences.SYNC_MODE_CUSTOM).apply()
                applySyncMode(SyncPreferences.SYNC_MODE_CUSTOM)
                if (wasAll) afterRangeStored(account, offerTrim = true)
            }

            // --- Per-account sync settings ---
            val intervalEntries = resources.getStringArray(R.array.sync_interval_entries)
            val intervalValues = resources.getStringArray(R.array.sync_interval_values)
            // Off, then the interval picker's periods, not its Manual only (B-122).
            val (fallbackOptions, fallbackOptionValues) =
                CardValueLabels.fallbackChoices(getString(R.string.label_off), intervalEntries, intervalValues)

            // Sync interval (per account, both contacts and calendar): the period of Android's periodic syncs
            val syncIntervalKey = SyncPreferences.eventLoopIntervalKey(account.name)
            bindDropdownPref(
                labelView = cardBinding.valueEventLoop,
                clickableRow = cardBinding.rowEventLoop,
                dialogTitle = getString(R.string.sync_interval_title),
                entries = intervalEntries,
                values = intervalValues,
                prefKey = syncIntervalKey,
                defaultValue = "3600",
                prefs = prefs,
                read = { v -> CardValueLabels.syncInterval(v, intervalValues.asList()) },
                onChanged = { applySyncInterval(account) }
            )

            // "Show notification while syncing" — gates the IMPORTANCE_MIN ongoing notif.
            // Default true so users see something is happening; flip off if they find it noisy.
            // Sync adapters consult this pref before posting; clearing already-posted notifs
            // when toggled off happens naturally on the next sync cycle.
            val notifyInProgressKey = SyncPreferences.notifySyncInProgressKey(account.name)
            cardBinding.switchNotifyInProgress.isChecked = prefs.getBoolean(notifyInProgressKey, true)
            cardBinding.switchNotifyInProgress.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(notifyInProgressKey, checked).apply()
                if (!checked) {
                    // Immediate feedback: drop any currently-displayed progress notif for this account.
                    SyncNotificationHelper.cancelOngoingForAccount(this, account.name)
                }
            }

            // The Fallback full sync rows (per account), each read against its own picker's choices.
            bindFallbackRow(
                account, "contacts",
                labelView = cardBinding.valueContactsFallback,
                clickableRow = cardBinding.rowContactsFallback,
                dialogTitle = getString(R.string.dialog_title_contacts_fallback),
                entries = fallbackOptions,
                values = fallbackOptionValues,
                enabledKey = SyncPreferences.fallbackContactsEnabledKey(account.name),
                intervalKey = SyncPreferences.fallbackContactsIntervalKey(account.name),
                prefs = prefs,
            )
            bindFallbackRow(
                account, "calendar",
                labelView = cardBinding.valueCalendarFallback,
                clickableRow = cardBinding.rowCalendarFallback,
                dialogTitle = getString(R.string.dialog_title_calendar_fallback),
                entries = fallbackOptions,
                values = fallbackOptionValues,
                enabledKey = SyncPreferences.fallbackCalendarEnabledKey(account.name),
                intervalKey = SyncPreferences.fallbackCalendarIntervalKey(account.name),
                prefs = prefs,
            )

            // --- Re-authenticate ---
            cardBinding.btnReauth.visibility = View.VISIBLE
            bindSignInNeeded(cardBinding, overview, account)
            cardBinding.btnReauth.setOnClickListener {
                val intent = Intent(this, LoginActivity::class.java).apply {
                    putExtra(LoginActivity.EXTRA_ACCOUNT_NAME, account.name)
                    putExtra(SyncConstants.EXTRA_REAUTH, true)
                }
                startActivity(intent)
            }

            // --- Notification toggles ---
            val notifyContactsKey = SyncPreferences.notifySyncFailureKey("contacts", account.name)
            cardBinding.switchNotifyContacts.isChecked = prefs.getBoolean(notifyContactsKey, true)
            cardBinding.switchNotifyContacts.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(notifyContactsKey, checked).apply()
            }

            // Which contacts sync. The value on the right states the effect so the card answers
            // the question without being opened; the rules themselves need their own screen.
            bindInfo(
                cardBinding.infoContactFilters,
                R.string.label_contact_filters,
                R.string.info_contact_filters_body
            )
            cardBinding.rowContactFilters.setOnClickListener {
                ContactFilterRulesActivity.start(this, account.name)
            }
            // Deliberately not a count. Plural categories differ per language (Polish needs four
            // forms, Irish five) and a missing one is a lint error, which is a lot of grammar to
            // maintain for a value that sits one tap from the rules themselves.
            // contactFiltersValue also says when the removal question waits (B-107).
            bindContactFilterQuestion(cardBinding, overview, account.name)
            // A large deletion on Proton waiting for the user's answer: a tap asks it here (B-107, 2.2.8).
            bindDeletionQuestion(overview, account.name)
            overview.accountDeletionQuestionRow.setOnClickListener { askDeletionQuestion(account) }

            // Where a display name lands when Proton has no first or last name for the contact.
            bindInfo(
                cardBinding.infoNameMode,
                R.string.label_name_mode,
                R.string.name_mode_info
            )
            cardBinding.valueNameMode.text = getString(nameModeLabel(ContactNameMode.of(this, account.name)))
            cardBinding.rowNameMode.setOnClickListener {
                chooseNameMode(account.name) {
                    cardBinding.valueNameMode.text = getString(nameModeLabel(it))
                }
            }
            cardBinding.rowNameRepair.setOnClickListener { repairInventedNames(account) }

            val notifyCalendarKey = SyncPreferences.notifySyncFailureKey("calendar", account.name)
            cardBinding.switchNotifyCalendar.isChecked = prefs.getBoolean(notifyCalendarKey, true)
            cardBinding.switchNotifyCalendar.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(notifyCalendarKey, checked).apply()
            }

            val sendInvitesKey = SyncPreferences.sendCalendarInvitesKey(account.name)
            cardBinding.switchSendInvites.isChecked = prefs.getBoolean(sendInvitesKey, false)
            cardBinding.switchSendInvites.setOnCheckedChangeListener { _, checked ->
                setSendsToGuests(account, sendInvitesKey, checked)
            }

            val sendUpdatesKey = SyncPreferences.sendCalendarUpdatesKey(account.name)
            cardBinding.switchSendUpdates.isChecked = prefs.getBoolean(sendUpdatesKey, false)
            cardBinding.switchSendUpdates.setOnCheckedChangeListener { _, checked ->
                setSendsToGuests(account, sendUpdatesKey, checked)
            }

            val sendCancellationsKey = SyncPreferences.sendCalendarCancellationsKey(account.name)
            cardBinding.switchSendCancellations.isChecked = prefs.getBoolean(sendCancellationsKey, false)
            cardBinding.switchSendCancellations.setOnCheckedChangeListener { _, checked ->
                setSendsToGuests(account, sendCancellationsKey, checked)
            }

            val sendRepliesKey = SyncPreferences.sendCalendarRepliesKey(account.name)
            cardBinding.switchSendReplies.isChecked = prefs.getBoolean(sendRepliesKey, SyncPreferences.DEFAULT_SEND_CALENDAR_REPLIES)
            cardBinding.switchSendReplies.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(sendRepliesKey, checked).apply()
            }

            val inviteSubjectIncludeTitleKey = SyncPreferences.inviteSubjectIncludeTitleKey(account.name)
            cardBinding.switchInviteSubjectIncludeTitle.isChecked =
                prefs.getBoolean(inviteSubjectIncludeTitleKey, false)
            cardBinding.switchInviteSubjectIncludeTitle.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(inviteSubjectIncludeTitleKey, checked).apply()
            }

            // --- Last sync dates (clickable to cycle format) ---
            val dateFormatNames = arrayOf("short", "medium", "long", "iso", "eu")

            fun formatLastSync(millis: Long, formatIdx: Int): String {
                if (millis == 0L) return getString(R.string.label_never)
                val date = java.util.Date(millis)
                return when (dateFormatNames[formatIdx]) {
                    "iso" -> java.text.SimpleDateFormat("yyyy.MM.dd HH:mm", java.util.Locale.US).format(date)
                    "eu" -> java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.US).format(date)
                    else -> {
                        val style = when (dateFormatNames[formatIdx]) {
                            "short" -> java.text.DateFormat.SHORT
                            "long" -> java.text.DateFormat.LONG
                            else -> java.text.DateFormat.MEDIUM
                        }
                        java.text.DateFormat.getDateTimeInstance(style, java.text.DateFormat.SHORT, java.util.Locale.getDefault()).format(date)
                    }
                }
            }

            // Date format and timestamps are re-read on every label update so a sync that
            // finishes while the activity is still on screen reflects immediately (the
            // sync-status listener re-invokes this lambda).
            // The tick for a sync that was, none for "Never".
            fun synced(millis: Long, formatIdx: Int) = (if (millis > 0L) "\u2713 " else "") + formatLastSync(millis, formatIdx)

            fun updateLastSyncLabels() {
                val formatIdx = dateFormatNames.indexOf(
                    prefs.getString(SyncPreferences.LAST_SYNC_DATE_FORMAT_KEY, "medium")
                ).coerceAtLeast(0)
                val lastContactsSync = prefs.getLong(SyncPreferences.lastSyncKey(account.name, "contacts"), 0L)
                val lastContactsFail = prefs.getLong(SyncPreferences.lastSyncFailedKey(account.name, "contacts"), 0L)
                val lastCalendarSync = prefs.getLong(SyncPreferences.lastSyncKey(account.name, "calendar"), 0L)
                val lastCalendarFail = prefs.getLong(SyncPreferences.lastSyncFailedKey(account.name, "calendar"), 0L)

                cardBinding.textContactsLastSync.text = synced(lastContactsSync, formatIdx)
                cardBinding.textContactsLastSync.alpha = 1f

                // Contacts failure \u2014 only show when the most recent attempt actually failed.
                // Stale red dates (lastFail < lastSync) mislead the user into thinking
                // something is wrong right now when it's months-old history.
                val showContactsFail = lastContactsFail > 0L && lastContactsFail > lastContactsSync
                if (showContactsFail) {
                    cardBinding.textContactsLastFail.text = "\u2717 ${formatLastSync(lastContactsFail, formatIdx)}"
                    cardBinding.textContactsLastFail.setTextColor(0xFFE57373.toInt())
                    cardBinding.textContactsLastFail.alpha = 0.8f
                    cardBinding.textContactsLastFail.visibility = View.VISIBLE
                } else {
                    cardBinding.textContactsLastFail.visibility = View.GONE
                }

                cardBinding.textCalendarLastSync.text = synced(lastCalendarSync, formatIdx)
                cardBinding.textCalendarLastSync.alpha = 1f

                val showCalendarFail = lastCalendarFail > 0L && lastCalendarFail > lastCalendarSync
                if (showCalendarFail) {
                    cardBinding.textCalendarLastFail.text = "\u2717 ${formatLastSync(lastCalendarFail, formatIdx)}"
                    cardBinding.textCalendarLastFail.setTextColor(0xFFE57373.toInt())
                    cardBinding.textCalendarLastFail.alpha = 0.8f
                    cardBinding.textCalendarLastFail.visibility = View.VISIBLE
                } else {
                    cardBinding.textCalendarLastFail.visibility = View.GONE
                }

                // The overview card: the same dates, whichever of the two is the latest, or that the type is off.
                fun showState(state: android.widget.TextView, button: View, type: String, on: Boolean, synced: android.widget.TextView, failed: android.widget.TextView) {
                    val bad = failed.visibility == View.VISIBLE
                    state.text = when {
                        !on -> getString(R.string.label_off)
                        // Nothing of the type syncs, whatever the dates say; the status above has the button (B-130).
                        !SyncPermissions.allowed(this, type) -> getString(R.string.sfp_hero_no_permission)
                        bad -> failed.text
                        else -> synced.text
                    }
                    state.setTextColor(androidx.core.content.ContextCompat.getColor(this, if (on && bad) R.color.sfp_danger else R.color.sfp_text_secondary))
                    // A failure explains itself here too (showSyncFailureDialog).
                    if (on && bad) state.setOnClickListener { failed.performClick() } else { state.setOnClickListener(null); state.isClickable = false }
                    button.visibility = if (on && !signInNeeded(account)) View.VISIBLE else View.GONE
                }
                showState(
                    overview.overviewContactsState, overview.btnOverviewSyncContacts, SyncPermissions.CONTACTS,
                    ContentResolver.getSyncAutomatically(abAccount, SyncConstants.AUTHORITY_CONTACTS),
                    cardBinding.textContactsLastSync, cardBinding.textContactsLastFail,
                )
                showState(
                    overview.overviewCalendarState, overview.btnOverviewSyncCalendar, SyncPermissions.CALENDAR,
                    ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR),
                    cardBinding.textCalendarLastSync, cardBinding.textCalendarLastFail,
                )
            }
            updateLastSyncLabels()

            val onDateFormatClick = android.view.View.OnClickListener {
                val current = dateFormatNames.indexOf(
                    prefs.getString(SyncPreferences.LAST_SYNC_DATE_FORMAT_KEY, "medium")
                ).coerceAtLeast(0)
                val next = (current + 1) % dateFormatNames.size
                prefs.edit().putString(SyncPreferences.LAST_SYNC_DATE_FORMAT_KEY, dateFormatNames[next]).apply()
                updateLastSyncLabels()
            }
            cardBinding.textContactsLastSync.setOnClickListener(onDateFormatClick)
            cardBinding.textCalendarLastSync.setOnClickListener(onDateFormatClick)

            // Red \u2717 rows: tap shows the failure-explanation dialog (with the friendly reason
            // and a "View logs" shortcut), long-press still cycles the date format so the
            // existing feature is reachable without rewiring it onto the green \u2713 rows.
            cardBinding.textContactsLastFail.setOnClickListener {
                val ts = prefs.getLong(SyncPreferences.lastSyncFailedKey(account.name, "contacts"), 0L)
                showSyncFailureDialog(account.name, "contacts", ts)
            }
            cardBinding.textContactsLastFail.setOnLongClickListener {
                onDateFormatClick.onClick(it); true
            }
            cardBinding.textCalendarLastFail.setOnClickListener {
                val ts = prefs.getLong(SyncPreferences.lastSyncFailedKey(account.name, "calendar"), 0L)
                showSyncFailureDialog(account.name, "calendar", ts)
            }
            cardBinding.textCalendarLastFail.setOnLongClickListener {
                onDateFormatClick.onClick(it); true
            }
            // Capture the refresher so refreshSyncIndicators() can re-render labels
            // immediately when a background sync completes.
            cardRefreshSyncDates = ::updateLastSyncLabels

            // --- Action buttons ---
            // --- Per-section sync buttons ---
            cardBinding.btnSyncContacts.setOnClickListener {
                if (!subscriptionManager.isSyncAllowed()) {
                    AppDialogBuilder.showMessage(this, R.string.sync_disabled_no_subscription)
                    return@setOnClickListener
                }
                if (account.name in fullResyncInFlightAccounts) {
                    AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
                    return@setOnClickListener
                }
                SyncLog.i("UserAction", "Manual contacts sync requested for '${account.name}'")
                // Announcing a sync that was declined is worse than saying nothing: the user
                // switched the type off, tapped a button, and was told it had started.
                // Started: a toast. Declined: the reason, as a message a toast no longer cuts.
                val result = requestManualSync(account, abAccount, "contacts")
                if (saysNotAllowed(result.notAllowed)) return@setOnClickListener
                if (result.contacts) {
                    Toast.makeText(this, getString(R.string.toast_contacts_sync_started), Toast.LENGTH_SHORT).show()
                } else {
                    AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_skipped, getString(R.string.sync_contacts)))
                }
            }
            cardBinding.btnSyncContacts.setOnLongClickListener {
                showFullResyncDialog(account, abAccount, "contacts")
                true
            }

            cardBinding.btnSyncCalendar.setOnClickListener {
                if (!subscriptionManager.isSyncAllowed()) {
                    AppDialogBuilder.showMessage(this, R.string.sync_disabled_no_subscription)
                    return@setOnClickListener
                }
                if (account.name in fullResyncInFlightAccounts) {
                    AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
                    return@setOnClickListener
                }
                SyncLog.i("UserAction", "Manual calendar sync requested for '${account.name}'")
                val result = requestManualSync(account, abAccount, "calendar")
                if (saysNotAllowed(result.notAllowed)) return@setOnClickListener
                if (result.calendar) {
                    Toast.makeText(this, getString(R.string.toast_calendar_sync_started), Toast.LENGTH_SHORT).show()
                } else {
                    AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_skipped, getString(R.string.sync_calendar)))
                }
            }
            cardBinding.btnSyncCalendar.setOnLongClickListener {
                showFullResyncDialog(account, abAccount, "calendar")
                true
            }

            // --- Sync all ---
            cardBinding.btnSyncNow.setOnClickListener {
                if (!subscriptionManager.isSyncAllowed()) {
                    AppDialogBuilder.showMessage(this, R.string.sync_disabled_no_subscription)
                    return@setOnClickListener
                }
                if (account.name in fullResyncInFlightAccounts) {
                    AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
                    return@setOnClickListener
                }
                SyncLog.i("UserAction", "Manual sync (contacts + calendar) requested for '${account.name}'")
                // The two buttons beside this one already refuse to announce a sync that was declined.
                // This one said "Sync started" whatever happened, so an account with both types
                // switched off reported a sync on every tap and never ran one.
                val started = requestManualSync(account, abAccount, "all")
                if (started.contacts || started.calendar) {
                    Toast.makeText(this, getString(R.string.toast_sync_started), Toast.LENGTH_SHORT).show()
                }
                if (!saysNotAllowed(started.notAllowed) && !started.contacts && !started.calendar) {
                    AppDialogBuilder.showMessage(this, R.string.toast_sync_nothing_enabled)
                }
            }

            cardBinding.btnSyncNow.setOnLongClickListener {
                showFullResyncDialog(account, abAccount)
                true
            }

            cardBinding.btnRemoveAccount.setOnClickListener {
                showRemoveDialog(account, abAccount)
            }

            // The screen's own buttons got theirs once it was created (SoftHyphenViews.screens; 2.2.10, B-032).
            SoftHyphenViews.showWhenNeededIn(cardBinding.root)
            SoftHyphenViews.showWhenNeededIn(overview.root)
            pages.addView(cardBinding.root)
            container.addView(overview.root)
        }
        showCounts()
        renderPage()
        // Counted once every card stands, a renamed or imported account's too.
        updateHeroStats()
    }

    // --- Display name helpers ---

    private fun getDisplayName(am: AccountManager, account: Account): String {
        // Account.name is already the display name (set during login)
        return account.name
    }

    /** The contacts and events on this phone by account name, as [updateHeroStats] read them last. */
    private var accountCounts: Map<String, AccountCounts> = emptyMap()

    /**
     * Counts each account's contacts and events in the phone's own storage, off the main thread, and shows them on the
     * account's card, on its page and, together, in the status. Best-effort: a count the phone does not give (no access)
     * is left out.
     */
    private fun updateHeroStats() {
        val owners = accountCardHandles.map { AccountCounts.Owner(it.parentAccount.name, it.abAccount.name) }
        if (owners.isEmpty()) return
        lifecycleScope.launch {
            val counts = withContext(Dispatchers.IO) {
                val calendars = countCalendars()
                AccountCounts.of(countContactRows(), calendars.orEmpty(), calendars?.let { countEventRows(it.keys) }, owners)
            }
            // The cards built again meanwhile (a rename) count for themselves.
            val current = accountCardHandles.map { AccountCounts.Owner(it.parentAccount.name, it.abAccount.name) } == owners
            if (!isFinishing && !isDestroyed && current && counts != accountCounts) {
                accountCounts = counts
                showCounts()
                renderPage()
            }
        }
    }

    /** The address book account of every contact row of this app, or null without access. */
    private fun countContactRows(): List<String>? = try {
        contentResolver.query(
            android.provider.ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(android.provider.ContactsContract.RawContacts.ACCOUNT_NAME),
            "${android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND ${android.provider.ContactsContract.RawContacts.DELETED} = 0",
            arrayOf(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK), null
        )?.use { c -> buildList { while (c.moveToNext()) c.getString(0)?.let(::add) } }.orEmpty()
    } catch (_: Exception) { null }

    /** This app's calendars, each with its account, or null without access. */
    private fun countCalendars(): Map<Long, String>? = try {
        contentResolver.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI,
            arrayOf(android.provider.CalendarContract.Calendars._ID, android.provider.CalendarContract.Calendars.ACCOUNT_NAME),
            "${android.provider.CalendarContract.Calendars.ACCOUNT_TYPE} = ?", arrayOf(ProtonSyncApp.ACCOUNT_TYPE), null
        )?.use { c -> buildMap { while (c.moveToNext()) put(c.getLong(0), c.getString(1).orEmpty()) } }.orEmpty()
    } catch (_: Exception) { null }

    /** The calendar of every event in [calendars], or null without access. */
    private fun countEventRows(calendars: Set<Long>): List<Long>? = try {
        if (calendars.isEmpty()) emptyList() else contentResolver.query(
            android.provider.CalendarContract.Events.CONTENT_URI,
            arrayOf(android.provider.CalendarContract.Events.CALENDAR_ID),
            // What calendar apps show: not the cancelled rows that hide a series' excluded dates.
            "${android.provider.CalendarContract.Events.CALENDAR_ID} IN (${calendars.joinToString(",") { "?" }}) AND " +
                "${android.provider.CalendarContract.Events.DELETED} = 0 AND " +
                "(${android.provider.CalendarContract.Events.STATUS} IS NULL OR " +
                "${android.provider.CalendarContract.Events.STATUS} != ${android.provider.CalendarContract.Events.STATUS_CANCELED})",
            calendars.map { it.toString() }.toTypedArray(), null
        )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
    } catch (_: Exception) { null }

    /** "128 contacts, 89 events", without what is not known; null when neither is. */
    private fun countsText(counts: AccountCounts?): String? = listOfNotNull(
        counts?.contacts?.let { countText(R.plurals.backup_count_contacts, it) },
        counts?.events?.let { countText(R.plurals.backup_count_events, it) },
    ).ifEmpty { null }?.joinToString(", ")

    /** "12,345 contacts", grouped as the app's language does. */
    private fun countText(@androidx.annotation.PluralsRes id: Int, count: Int): String =
        Plurals.text(this, id, count, count).replaceFirst("$count", java.text.NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(count))

    /** [accountCounts] on the overview: each account's on its card, the total in the status. */
    private fun showCounts() {
        for (handle in accountCardHandles) {
            val counts = accountCounts[handle.parentAccount.name]
            handle.overview.overviewContactsCount.text =
                counts?.contacts?.let { countText(R.plurals.backup_count_contacts, it) } ?: getString(R.string.sfp_group_contacts)
            handle.overview.overviewCalendarCount.text =
                counts?.events?.let { countText(R.plurals.backup_count_events, it) } ?: getString(R.string.sfp_group_calendar)
        }
        val total = countsText(AccountCounts.total(accountCardHandles.map { accountCounts[it.parentAccount.name] }))
        binding.heroCounts.text = total
        binding.heroCounts.visibility = if (total != null) View.VISIBLE else View.GONE
    }

    /**
     * Derive the overview hero status from per-account sync state, first match wins: "nothing is
     * syncing yet" when no account has a sync type switched on; "sync is off" when the subscription
     * lets no sync start; "waiting for the first sync" when nothing enabled has ever completed;
     * "needs attention" when any ENABLED account/authority has a failure newer than its last success
     * (the same rule the account cards use for their red fail line) or its account must sign in again
     * ([needsAttention]); otherwise the green
     * "everything's synced".
     */
    private fun updateHeroStatus(accounts: List<Account>) {
        // Before the branches below, each of which may return: the line follows the subscription with them.
        refreshAutoSyncNotice()
        val am = AccountManager.get(this)
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val needsAttention = needsAttention(accounts.map { account ->
            val abAccount = Account(SyncUtils.addressBookAccountName(am, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            fun type(on: Boolean, type: String) = TypeState(
                on, prefs.getLong(SyncPreferences.lastSyncKey(account.name, type), 0L), prefs.getLong(SyncPreferences.lastSyncFailedKey(account.name, type), 0L),
            )
            AccountState(
                signInNeeded(account),
                listOf(
                    type(ContentResolver.getSyncAutomatically(abAccount, SyncConstants.AUTHORITY_CONTACTS), "contacts"),
                    type(ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR), "calendar"),
                ),
            )
        })
        // Nothing switched on anywhere. Reached most often by a brand new account whose owner
        // answered "not now" to the setup chooser, and the green state is actively wrong there:
        // "Everything's synced" is technically true of an empty set of enabled accounts, but it
        // tells somebody who has just finished signing in that they are done when nothing has been
        // set up at all. Checked before needsAttention because a disabled account cannot fail.
        val nothingEnabled = accounts.none { account ->
            val abAccount = Account(
                SyncUtils.addressBookAccountName(am, account),
                ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK
            )
            ContentResolver.getSyncAutomatically(abAccount, SyncConstants.AUTHORITY_CONTACTS) ||
                ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR)
        }
        if (nothingEnabled) {
            showHeroWarning(R.string.sfp_hero_nothing_enabled, R.string.sfp_hero_subtitle_nothing_enabled)
            return
        }
        // Sync is switched on, but the subscription gate drops every sync before it starts, so
        // neither "waiting" nor "synced" is true. Checked before both, and before needsAttention,
        // because an old failure is not what stops sync now.
        if (!subscriptionManager.isSyncAllowed()) {
            showHeroWarning(R.string.sfp_hero_sync_off, R.string.sfp_hero_subtitle_sync_off)
            return
        }
        // Android lets the app at none of it: no sync of that type starts, whatever the lines below would say (2.2.12, B-130).
        val missing = missingAccess(accounts)
        SyncPermissions.waiting.saw(missing)
        if (missing.isNotEmpty()) {
            showHeroNoAccess(missing)
            return
        }
        // Enabled, but nothing has ever completed. "Everything's synced" is wrong here in the way
        // that matters most: it is the first thing a new user sees after choosing what to sync, it
        // shows a green tick above two zero counts, and it claims a result before any sync has run.
        // It is also what a user sees when every sync is being skipped, which is exactly when they
        // need to be told that nothing has happened yet. Checked AFTER needsAttention so a first
        // sync that actually failed still reports the failure rather than looking merely pending.
        val awaitingFirstSync = run {
            val lastSuccesses = accounts.flatMap { account ->
                val abAccount = Account(
                    SyncUtils.addressBookAccountName(am, account),
                    ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK
                )
                buildList {
                    if (ContentResolver.getSyncAutomatically(abAccount, SyncConstants.AUTHORITY_CONTACTS)) {
                        add(prefs.getLong(SyncPreferences.lastSyncKey(account.name, "contacts"), 0L))
                    }
                    if (ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR)) {
                        add(prefs.getLong(SyncPreferences.lastSyncKey(account.name, "calendar"), 0L))
                    }
                }
            }
            // One that failed, or needs the user, says so (2.2.12), but for the first sync after a start-over, whose card explains itself.
            lastSuccesses.isNotEmpty() && lastSuccesses.all { it == 0L } && (!needsAttention || accounts.any { StartOver.isFresh(prefs, it.name) })
        }
        if (awaitingFirstSync) {
            when {
                // After a start-over (recovery.StartOver) the sign-in comes first, and all contacts and events are on the phone.
                accounts.any(::signInNeeded) -> showHeroWarning(R.string.sfp_hero_warn, R.string.sfp_hero_subtitle_warn)
                accounts.any { StartOver.isFresh(prefs, it.name) } -> showHeroWarning(R.string.sfp_hero_awaiting_first_sync, null)
                else -> showHeroWarning(R.string.sfp_hero_awaiting_first_sync, R.string.sfp_hero_subtitle_awaiting_first_sync)
            }
            return
        }
        if (needsAttention) {
            showHeroWarning(R.string.sfp_hero_warn, R.string.sfp_hero_subtitle_warn)
        } else {
            binding.heroStatusBox.setCardBackgroundColor(
                androidx.core.content.ContextCompat.getColor(this, R.color.sfp_good_container))
            binding.heroStatusIcon.setImageResource(R.drawable.ic_status_check)
            binding.heroStatusIcon.clearColorFilter()
            binding.heroTitle.setText(R.string.sfp_hero_ok)
            binding.heroAllow.visibility = View.GONE
            binding.heroSubtitle.visibility = View.VISIBLE
            binding.heroSubtitle.setText(R.string.sfp_hero_subtitle_ok)
        }
    }

    /** The hero for [types] the app has no access to, with the button that asks for it. */
    private fun showHeroNoAccess(types: List<String>) {
        showHeroWarning(R.string.sfp_hero_no_permission, R.string.sfp_hero_subtitle_no_permission)
        binding.heroSubtitle.text = getString(R.string.sfp_hero_subtitle_no_permission, typeNames(types))
        binding.heroAllow.visibility = View.VISIBLE
        binding.heroAllow.setOnClickListener { askForAccess() }
    }

    /** The hero in its amber warning style, with [title] and [subtitle], null for none. */
    private fun showHeroWarning(@StringRes title: Int, @StringRes subtitle: Int?) {
        binding.heroAllow.visibility = View.GONE
        binding.heroStatusBox.setCardBackgroundColor(
            androidx.core.content.ContextCompat.getColor(this, R.color.sfp_warn_container))
        binding.heroStatusIcon.setImageResource(R.drawable.ic_sfp_warn)
        binding.heroStatusIcon.setColorFilter(
            androidx.core.content.ContextCompat.getColor(this, R.color.sfp_warn))
        binding.heroTitle.setText(title)
        binding.heroSubtitle.visibility = if (subtitle == null) View.GONE else View.VISIBLE
        subtitle?.let { binding.heroSubtitle.setText(it) }
    }

    // --- Dialogs ---

    private fun showAliasDialog(am: AccountManager, account: Account) {
        showRenameAccountDialog(account)
    }

    /**
     * Editable rename dialog for the parent account's display name. Calls the
     * atomic [ProtonSyncApp.renameParentAccount] helper, which re-points every
     * Room row, CalendarContract.Calendars row, SharedPreferences key, the
     * linked address-book account's parent link, and the in-memory session
     * cache before deleting the old account.
     */
    private fun showRenameAccountDialog(account: Account) {
        val input = android.widget.EditText(this).apply {
            setText(account.name)
            setSelectAllOnFocus(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            hint = getString(R.string.dialog_hint_display_name)
            setPadding(60, 40, 60, 20)
        }
        val container = android.widget.FrameLayout(this).apply {
            val dp = (24 * resources.displayMetrics.density).toInt()
            setPadding(dp, (8 * resources.displayMetrics.density).toInt(), dp, 0)
            addView(input)
        }

        AppDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_display_name))
            .setMessage(getString(R.string.dialog_message_display_name))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_ok)) { _, _ ->
                val newName = input.text.toString().trim()
                applyDisplayNameRename(account, newName)
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    /**
     * One-time prompt offered on the first v1.3.97+ launch to accounts whose name was
     * silently overwritten by the v1.3.80 forced rename. Heuristic: account name matches
     * the email-shaped form derived from `proton_username`, AND we have no record that
     * the user has chosen this name themselves (set at login or via the rename dialog),
     * AND the prompt has not already been shown for this account.
     *
     * The user-chosen flag won't be present on legacy accounts that pre-date its
     * introduction, which is the whole point — those are the accounts most likely
     * to have lost their custom name. We accept that users who genuinely picked the
     * canonical email at login will see one prompt they can dismiss.
     */
    private fun maybeOfferDisplayNameRecovery() {
        val am = accountManager
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val candidate = am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).firstOrNull { account ->
            if (prefs.getBoolean(SyncPreferences.displayNameRecoveryOfferedKey(account.name), false)) return@firstOrNull false
            if (prefs.getBoolean(SyncPreferences.displayNameUserChosenKey(account.name), false)) return@firstOrNull false
            val protonUsername = am.getUserData(account, "proton_username") ?: return@firstOrNull false
            val canonical = if (protonUsername.contains('@')) protonUsername else "$protonUsername@proton.me"
            account.name == canonical
        } ?: return

        // Mark as offered up front so dismissing or backing out also counts. Stops the
        // prompt from re-firing on every onResume during the same session.
        prefs.edit()
            .putBoolean(SyncPreferences.displayNameRecoveryOfferedKey(candidate.name), true)
            .apply()

        AppDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_display_name_recovery))
            .setMessage(getString(R.string.dialog_message_display_name_recovery))
            .setPositiveButton(getString(R.string.btn_set_display_name)) { _, _ ->
                showRenameAccountDialog(candidate)
            }
            .setNegativeButton(getString(R.string.btn_skip), null)
            .show()
    }

    private fun applyDisplayNameRename(account: Account, newName: String) {
        // Each answer is a message: the name in it has any length, which a toast cut after two lines.
        if (newName.isBlank()) {
            AppDialogBuilder.showMessage(this, R.string.toast_display_name_blank)
            return
        }
        if (newName == account.name) return
        // No colon in a new name (2.2.10): KeyManager keeps an account's rings under "<name>:...", where a name with a colon
        // reads as another account's (AccountIdentity.hasKeySeparator; ProtonSyncApp.renameParentAccount refuses it too).
        if (me.proton.sync.account.AccountIdentity.hasKeySeparator(newName)) {
            AppDialogBuilder.showMessage(this, R.string.error_display_name_colon)
            return
        }

        val am = accountManager
        // Nor one another renamed account's address book still has, until the app's next start (SyncUtils.isAddressBookOfAnother).
        if (am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).any { it.name == newName } || SyncUtils.isAddressBookOfAnother(am, newName, account.name)) {
            AppDialogBuilder.showMessage(this, getString(R.string.toast_display_name_taken, newName))
            return
        }

        val app = application as ProtonSyncApp
        val ok = app.renameParentAccount(account, newName)
        if (ok) {
            // Mark name as user-chosen so the recovery prompt skips this account.
            PreferenceManager.getDefaultSharedPreferences(this)
                .edit()
                .putBoolean(SyncPreferences.displayNameUserChosenKey(newName), true)
                .putBoolean(SyncPreferences.displayNameRecoveryOfferedKey(newName), true)
                .apply()
            AppDialogBuilder.showMessage(this, getString(R.string.toast_display_name_renamed, newName))
            page = page?.renamed(account.name, newName)
            buildAccountCards()
        } else {
            AppDialogBuilder.showMessage(this, R.string.toast_display_name_failed)
        }
    }

    /**
     * A card row's picker: [entries] for [values], opened on [checked] (CardValueLabels.checkedIndex: the choice the row
     * shows, -1 for none; until 2.2.10 the stored text looked up among [values], so a stored 3630, which the row shows
     * as one hour, checked nothing, B-122). A choice is stored under [prefKey], then [onSelected] runs; "custom" asks
     * for its day count first ([showCustomValueDialog]).
     */
    private fun showListDialog(
        title: String,
        entries: Array<String>,
        values: Array<String>,
        prefKey: String,
        prefs: android.content.SharedPreferences,
        checked: Int,
        onSelected: () -> Unit
    ) {
        AppDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(entries, checked) { dialog, which ->
                if (values[which] == "custom") {
                    dialog.dismiss()
                    showCustomValueDialog(title, prefKey, prefs, onSelected)
                } else {
                    prefs.edit().putString(prefKey, values[which]).apply()
                    onSelected()
                    dialog.dismiss()
                }
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    /**
     * The "Custom (days)…" entry of the Past and Future events pickers, the only lists with one: a day count of 1 to
     * SyncPreferences.MAX_RANGE_DAYS (CardValueLabels.customDays), OK only while one is typed. Until 2.2.10 it also
     * took minutes for an interval, which no interval list offers any more (their custom entry went with the 15-minute
     * minimum), and told the two apart by the preference's key: for an account whose name holds "interval" a day count
     * of 14 was stored as 840 (B-122). Its hint was English in every language; its message was "Enter value in %s:"
     * around the word "days", which read wrong in ten languages ("Wert eingeben in Tage:"); it took any count, a huge
     * one making the removal of older events throw; and OK with none closed it without a word.
     */
    private fun showCustomValueDialog(
        title: String,
        prefKey: String,
        prefs: android.content.SharedPreferences,
        onSelected: () -> Unit
    ) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(SyncPreferences.MAX_RANGE_DAYS.toString().length))
            hint = getString(R.string.hint_custom_days, 14)
            setPadding(60, 40, 60, 20)
        }

        val dialog = AppDialogBuilder(this)
            .setTitle(title + getString(R.string.label_custom_suffix))
            .setMessage(R.string.dialog_message_enter_days)
            .setView(input)
            .setPositiveButton(getString(R.string.btn_ok)) { _, _ ->
                val days = CardValueLabels.customDays(input.text) ?: return@setPositiveButton
                prefs.edit().putString(prefKey, days.toString()).apply()
                onSelected()
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
        val ok = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        ok.isEnabled = false
        input.doAfterTextChanged { ok.isEnabled = CardValueLabels.customDays(it) != null }
    }

    /**
     * Ask Proton to end this account's session, without blocking the removal that follows.
     *
     * Fired on a scope that outlives this activity, because the user is about to leave the screen and
     * a revoke cancelled half way would be worse than one that never ran: the account would be gone
     * locally with the session still live on Proton.
     *
     * Read HERE, on the calling thread, before the caller tears the account down. The first version
     * launched the coroutine and let it look the session up for itself, which lost the race every time:
     * HTTP 401, and the session still listed on Proton afterwards. The same code as Android's removal in
     * its Settings (ProtonAccountAuthenticator.getAccountRemovalAllowed, 2.2.10, B-022).
     */
    private fun revokeProtonSession(accountName: String) {
        me.proton.sync.account.RemovedAccountSession.end(applicationContext, accountName)
    }

    /**
     * Everything removing an account does, in the order it has to happen.
     *
     * One implementation for the dialog and for the debug verb, so the verb cannot drift from the
     * button it stands for. It does NOT refresh the screen: the dialog does that itself, and the debug
     * path has no screen to refresh.
     */
    private fun removeAccount(account: Account, abAccount: Account) {
        val am = accountManager
        // Tell Proton the session is finished, BEFORE the account goes: the call needs the very token
        // and uid that removal destroys. Without it the refresh token stayed valid until it expired on
        // its own and the session went on being listed in Proton's account settings, so "remove account"
        // only ever meant "forget it here".
        //
        // Best effort on purpose, and never in the way: offline, an expired token or Proton being down
        // must not stop somebody removing an account from their own phone. The removal below runs either
        // way.
        revokeProtonSession(account.name)
        am.removeAccountExplicitly(abAccount)
        am.removeAccountExplicitly(account)
        // The session goes BEFORE the keys, as in ImportManager's removal and the accounts listener (2.2.10, B-120
        // review): a sync that waited for the keys reads the session again before it unlocks them and after, and finding
        // none unlocks nothing or drops what it unlocked (SignedInUnlock). No session may be left to find once the keys
        // are cleared: an unlock in between made a new ring for the removed account.
        sessionManager.removeSession(account.name)
        // Unlocked private keys live in memory for the process lifetime; without this they outlive the
        // account they belong to until the app is killed. With them the key cache's clock: an account added
        // again under this name within half an hour took the sign-in's keys for a full load (SyncUtils.forgetKeys).
        SyncUtils.forgetKeys(keyManager, account.name)
    }

    private fun showRemoveDialog(account: Account, abAccount: Account) {
        AppDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_remove_account))
            .setMessage(getString(R.string.dialog_message_remove_account, getDisplayName(accountManager, account)))
            .setPositiveButton(getString(R.string.dialog_title_remove_account)) { _, _ ->
                removeAccount(account, abAccount)
                buildAccountCards()
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    /**
     * The "Include external calendars" switch (and the external and card_switch debug verbs): stored, then the calendar
     * sync that applies it is asked for ([onCalendarSettingStored]); none while Android's automatic sync is off, and the
     * next sync applies it then.
     */
    private fun setIncludeExternalCalendars(account: Account, include: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(this).edit()
            .putBoolean(SyncPreferences.includeExternalCalendarsKey(account.name), include).apply()
        onCalendarSettingStored(account, "external calendars")
    }

    /**
     * One of the switches for emails to guests ([key]). The first one switched on asks for the calendar sync (2.3.4, B-146): it records the guests
     * of the events that are here (CalendarSyncAdapter.lookAtEveryEventOnce), and a guest taken off before that is never told.
     */
    private fun setSendsToGuests(account: Account, key: String, on: Boolean) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val before = SyncPreferences.sendsToGuests(prefs, account.name)
        prefs.edit().putBoolean(key, on).apply()
        if (on && !before) onCalendarSettingStored(account, "emails to guests")
    }

    /**
     * A calendar setting of [account] was stored ([change] names it for the log): ask for the calendar sync that applies
     * it (SyncScheduling.requestSettingsSync, which logs whether it asked and why not). While a full re-sync of the
     * account's calendar is being prepared, started on this screen or on an earlier one, requestSettingsSync holds it
     * (FullResyncHold) until [markResyncEnd]: a sync started inside the preparation would upload the rows it marks, with
     * invitation emails.
     */
    private fun onCalendarSettingStored(account: Account, change: String) {
        SyncScheduling.requestSettingsSync(applicationContext, account, change)
    }

    /**
     * The calendar range of [account] was stored (a radio, a picker, the range debug verb). [offerTrim] when it narrowed:
     * the "Remove older events" offer opens, and the range's sync waits for its answer, because a narrower range takes
     * more from the calendars removal is already on for, and Keep them switches removal off for those first. When no
     * offer is due or none is shown, the sync is asked for at once.
     */
    private fun afterRangeStored(account: Account, offerTrim: Boolean) {
        if (offerTrim) {
            rangeTrimDialog.show(account, offer = true, onNotShown = { onCalendarSettingStored(account, "range") }) { newlyOn ->
                afterTrimSaved(account, newlyOn, offered = true)
            }
        } else {
            onCalendarSettingStored(account, "range")
        }
    }

    /**
     * "Remove older events" was saved for [account] ([newlyOn]: the calendars the answer switched on): the row shows the
     * stored choices again, and the calendar sync is asked for. [offered]: the answer to a narrowed range's offer, which
     * sends the range's own request. From the row, only when a calendar was switched on: switched off, nothing is
     * removed, so nothing needs a sync.
     */
    private fun afterTrimSaved(account: Account, newlyOn: Set<me.proton.sync.calendar.RangeTrimRunner.Choice>, offered: Boolean) {
        refreshTrimValue(account)
        if (offered) {
            onCalendarSettingStored(account, "range")
        } else if (newlyOn.isNotEmpty()) {
            onCalendarSettingStored(account, "remove older events")
        }
    }

    /**
     * The "Remove older events from this phone" row of [account]'s card as it is on screen now (a rebuild on resume
     * replaces the cards), from the stored choices.
     */
    private fun refreshTrimValue(account: Account) {
        // A newer redraw cancels the one still reading, so the latest read is the one written. Main thread only.
        trimValueJobs.remove(account.name)?.cancel()
        trimValueJobs[account.name] = lifecycleScope.launch {
            val n = rangeTrimDialog.enabledCount(account)
            val card = accountCardHandles.firstOrNull { it.parentAccount == account }?.binding ?: return@launch
            card.valueTrimOldEvents.text =
                if (n == 0) getString(R.string.label_off) else Plurals.text(this@SyncSettingsActivity, R.plurals.trim_value_on, n, n)
        }
    }

    /** The redraw of each account's "Remove older events" row still running ([refreshTrimValue]). */
    private val trimValueJobs = HashMap<String, Job>()

    /**
     * The "Default calendar" row of [account]'s card as it is on screen now (a rebuild on resume replaces the cards): the
     * calendar the stored decision names (PrimaryCalendarMemory), which a calendar sync and a change made on the row
     * write, under the name its calendar mapping holds now. The record keeps the calendar's id only, never its name, so
     * the name is read live, off the main thread, from the app's own database. The name line is hidden while no calendar
     * is known: before the first calendar sync with this version or the first opening of the list, when the account has
     * no active calendar of its own, and while the chosen calendar has no mapping on this phone (calendar sync off, or
     * not synced yet). The end of the account's calendar sync redraws it too ([refreshSyncIndicators]), so a rename on
     * Proton, or the chosen calendar's first sync, shows while the screen is open.
     */
    private fun refreshDefaultCalendarValue(account: Account) {
        val last = PrimaryCalendarMemory.decode(
            PreferenceManager.getDefaultSharedPreferences(this).getString(SyncPreferences.primaryCalendarLastKey(account.name), null)
        )
        val chosenId = last?.protonCalendarId
        defaultCalendarValueJobs.remove(account.name)?.cancel()
        defaultCalendarValueJobs[account.name] = lifecycleScope.launch {
            val name = if (chosenId == null) null else withContext(Dispatchers.IO) {
                try {
                    syncDatabase.calendarSyncDao().getByProtonId(account.name, chosenId)?.displayName
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }?.removePrefix("${account.name} - ")
            val card = accountCardHandles.firstOrNull { it.parentAccount == account }?.binding ?: return@launch
            card.valueDefaultCalendar.text = name.orEmpty()
            card.valueDefaultCalendar.visibility = if (name.isNullOrBlank()) View.GONE else View.VISIBLE
        }
    }

    /** The redraw of each account's "Default calendar" row still running ([refreshDefaultCalendarValue]). */
    private val defaultCalendarValueJobs = HashMap<String, Job>()

    /**
     * The header line and the two Calendar rows of [account]'s card as they are on screen now, from the held new events
     * (NewEventHoldStore): "N events waiting for your choice" in the header and in the first row, "N events kept only on
     * this phone" in the second, each shown only while its count is above 0. Main thread; the store is a preference, so
     * nothing is read from the database or the provider.
     */
    private fun refreshNewEventHolds(account: Account) {
        val handle = accountCardHandles.firstOrNull { it.parentAccount == account } ?: return
        val card = handle.binding
        val counts = me.proton.sync.calendar.NewEventHoldStore.counts(PreferenceManager.getDefaultSharedPreferences(this), account.name)
        val waiting = counts.waiting
        val kept = counts.kept
        val waitingText = if (waiting > 0) Plurals.text(this, R.plurals.label_new_event_holds, waiting, waiting) else ""
        handle.overview.accountHoldsStatus.text = waitingText
        handle.overview.accountHoldsRow.visibility = if (waiting > 0) View.VISIBLE else View.GONE
        showWaiting(handle.overview)
        card.labelNewEventHolds.text = waitingText
        card.rowNewEventHolds.visibility = if (waiting > 0) View.VISIBLE else View.GONE
        card.hairlineNewEventHolds.visibility = if (waiting > 0) View.VISIBLE else View.GONE
        card.labelNewEventKept.text = if (kept > 0) Plurals.text(this, R.plurals.label_new_event_kept, kept, kept) else ""
        card.rowNewEventKept.visibility = if (kept > 0) View.VISIBLE else View.GONE
        card.hairlineNewEventKept.visibility = if (kept > 0) View.VISIBLE else View.GONE
    }

    /**
     * The card's sign-in warning (B-104): the badge on the avatar and the "Authentication required" row, shown while
     * [account] needs signing in again, so the collapsed list says which account the overview's warning means. That is
     * while its sign-in notification's reason is recorded (an expired session, a verification Proton asks for, locked
     * keys: ProtonSyncApp.notifyReLoginRequired, removed when the account signs in again), or while no mailbox
     * password is stored. Main thread.
     */
    private fun bindSignInNeeded(card: SettingsAccountCardBinding, overview: SettingsOverviewCardBinding, account: Account) {
        val needed = signInNeeded(account)
        overview.avatarSigninBadge.visibility = if (needed) View.VISIBLE else View.GONE
        overview.accountSigninRow.visibility = if (needed) View.VISIBLE else View.GONE
        card.signinBanner.visibility = if (needed) View.VISIBLE else View.GONE
        // Nothing to start until then: the banner's button is the one to press.
        (card.btnSyncNow.parent as View).visibility = if (needed) View.GONE else View.VISIBLE
        showWaiting(overview)
    }

    /** The overview card's strip of what waits for the user, shown while any of its rows is. */
    private fun showWaiting(overview: SettingsOverviewCardBinding) {
        val rows = listOf(overview.accountSigninRow, overview.accountHoldsRow, overview.accountFilterQuestionRow, overview.accountDeletionQuestionRow)
        overview.accountWaiting.visibility = if (rows.any { it.visibility == View.VISIBLE }) View.VISIBLE else View.GONE
    }

    /** Whether [account] needs signing in again, as [bindSignInNeeded] says. */
    private fun signInNeeded(account: Account): Boolean =
        sessionManager.getSession(account).mailboxPassword == null ||
            PreferenceManager.getDefaultSharedPreferences(this).getString(SyncPreferences.reLoginReasonKey(account.name), null) != null

    /**
     * The Contact filters row's value and the collapsed card's question row (B-107): "Waiting for your choice" and
     * "Contact rules would remove contacts" while a sync holds contacts the rules would take off this phone and no answer
     * is given (the rules screen takes it, also with the app's notifications off), otherwise what the rules do.
     * isInactive, not isEmpty: a rule list where everything is switched off filters nothing. Main thread.
     */
    private fun bindContactFilterQuestion(card: SettingsAccountCardBinding, overview: SettingsOverviewCardBinding, accountName: String) {
        val t = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        val waiting = me.proton.sync.RemoteDeletionGuard.pendingCount(this, t, accountName) > 0 &&
            !me.proton.sync.RemoteDeletionGuard.isApproved(this, t, accountName)
        card.valueContactFilters.text = getString(
            when {
                waiting -> R.string.contact_filters_value_waiting
                me.proton.sync.contacts.filter.ContactFilterStore.load(this, accountName).isInactive -> R.string.contact_filters_value_all
                else -> R.string.contact_filters_value_filtered
            }
        )
        overview.accountFilterQuestionRow.visibility = if (waiting) View.VISIBLE else View.GONE
        showWaiting(overview)
    }

    /**
     * The types (contacts first, then calendar) whose large deletion on Proton waits for the user's answer
     * (RemoteDeletionGuard: held, and no Delete given yet).
     */
    private fun waitingDeletionTypes(accountName: String): List<String> =
        listOf(me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS, me.proton.sync.RemoteDeletionGuard.TYPE_CALENDAR).filter { t ->
            me.proton.sync.RemoteDeletionGuard.pendingCount(this, t, accountName) > 0 &&
                !me.proton.sync.RemoteDeletionGuard.isApproved(this, t, accountName)
        }

    /** The card header's row for a waiting deletion question (B-107, 2.2.8). Main thread. */
    private fun bindDeletionQuestion(overview: SettingsOverviewCardBinding, accountName: String) {
        overview.accountDeletionQuestionRow.visibility = if (waitingDeletionTypes(accountName).isNotEmpty()) View.VISIBLE else View.GONE
        showWaiting(overview)
    }

    /**
     * The question the notification asks about a large deletion on Proton, asked here (B-107, 2.2.8): until 2.2.7 it was
     * only a notification, so with the app's notifications off nobody was asked and the deleted items stayed on the
     * phone. Its buttons answer as the notification's do (RemoteDeletionReceiver.answerDelete / answerKeep); contacts
     * first, then the calendar's question if one waits too. [press] (debug verb) presses delete or keep once it shows.
     */
    private fun askDeletionQuestion(account: Account, press: String? = null) {
        deletionDialog?.dismiss()
        deletionDialog = null
        val type = waitingDeletionTypes(account.name).firstOrNull() ?: return
        // The held ids as shown: an answer reaches only these (a sync may hold more meanwhile; then it asks again).
        val seen = me.proton.sync.RemoteDeletionGuard.pendingIds(this, type, account.name)
        val count = seen.size
        val body = Plurals.text(
            this,
            if (type == me.proton.sync.RemoteDeletionGuard.TYPE_CALENDAR) R.plurals.remote_deletion_body_calendar
            else R.plurals.remote_deletion_body_contacts,
            count, count, account.name
        )
        val dialog = AppDialogBuilder(this)
            .setTitle(R.string.remote_deletion_title)
            .setMessage(body)
            .setPositiveButton(R.string.remote_deletion_delete) { _, _ ->
                SyncLog.i("UserAction", "Deletion question ($type) of '${account.name}' answered on the card: Delete from phone")
                me.proton.sync.RemoteDeletionReceiver.answerDelete(applicationContext, account.name, type, expected = seen)
                binding.root.post { if (!isFinishing && !isDestroyed) askDeletionQuestion(account) }
            }
            .setNegativeButton(R.string.remote_deletion_keep) { _, _ ->
                SyncLog.i("UserAction", "Deletion question ($type) of '${account.name}' answered on the card: Keep on phone")
                me.proton.sync.RemoteDeletionReceiver.answerKeep(applicationContext, account.name, type, expected = seen)
                binding.root.post { if (!isFinishing && !isDestroyed) askDeletionQuestion(account) }
            }
            .setNeutralButton(R.string.btn_cancel, null)
            .create()
        dialog.setOnDismissListener { if (deletionDialog === dialog) deletionDialog = null }
        deletionDialog = dialog
        dialog.show()
        when (press) {
            "delete" -> dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.performClick()
            "keep" -> dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.performClick()
        }
    }

    /** The card's deletion question while it is up, so a second one replaces it and the screen's end closes it. */
    private var deletionDialog: androidx.appcompat.app.AlertDialog? = null

    /** [bindSignInNeeded] for [account]'s card and page as they are on screen now; its sync buttons follow. */
    private fun refreshSignInNeeded(account: Account) {
        val handle = accountCardHandles.firstOrNull { it.parentAccount == account } ?: return
        bindSignInNeeded(handle.binding, handle.overview, account)
        handle.refreshSyncDates()
        updateHeroStatus(accountCardHandles.map { it.parentAccount })
        // "Full re-sync" goes with it.
        refreshSyncIndicators()
    }

    /** Accounts whose calendar sync this screen saw running, so its end redraws their "Remove older events" row. */
    private val calendarSyncSeen = HashSet<String>()

    // --- Sync interval helpers ---

    /**
     * The sync interval picker's handler, run once it has stored the new value (and by the "interval"
     * debug command): both periodic syncs follow the stored interval.
     */
    private fun applySyncInterval(account: Account) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val seconds = SyncPreferences.getLongFromStringPref(prefs, SyncPreferences.eventLoopIntervalKey(account.name), 3600)
        val abAcct = Account(
            SyncUtils.addressBookAccountName(accountManager, account),
            ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK
        )
        // "Manual only" is the sentinel -1 SECONDS (any period of 0 or below reads so: SyncPreferences.isManualOnlyInterval),
        // and manual has to mean manual: applyPeriodicSync removes both periodic syncs for it, the hourly ones armed at
        // provisioning included, which are what actually run the adapter. Any other value re-arms them at that period,
        // for whichever types are switched on (arming one for a type the user turned off would bring back what the
        // switch stops), and nothing while the subscription is inactive; the subscription observer arms them from the
        // stored value when it turns active.
        SyncUtils.applyPeriodicSync(this, abAcct, SyncConstants.AUTHORITY_CONTACTS, account.name)
        SyncUtils.applyPeriodicSync(this, account, SyncConstants.AUTHORITY_CALENDAR, account.name)
        val outcome = when {
            SyncPreferences.isManualOnlyInterval(seconds) -> "set to Manual only: both periodic syncs removed"
            SubscriptionGate.isSyncAllowedCached(this) -> "set to ${seconds}s; periodic syncs re-armed to match"
            else -> "set to ${seconds}s; not armed while the subscription is inactive"
        }
        SyncLog.i("SyncSettings", "Sync interval for '${account.name}' $outcome")
    }

    /**
     * Tap-to-explain dialog for the red ✗ failure date row. Shows the localized
     * failure timestamp and the friendly reason mapped from the stored raw error
     * via [SyncNotificationHelper.friendlyMessage]. Offers a shortcut to the
     * in-app log viewer for users who want the raw stack trace. Whether it says the sync
     * retries by itself or asks for a tap on Sync follows the account's state as the
     * dialog opens (SyncScheduling.userSyncRetriesFor).
     */
    private fun showSyncFailureDialog(accountName: String, syncType: String, failureMillis: Long) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val rawError = prefs.getString(SyncPreferences.lastSyncErrorMsgKey(syncType, accountName), null)
            .orEmpty()
        val friendly = SyncNotificationHelper.friendlyMessage(this, rawError, SyncScheduling.userSyncRetriesFor(this, accountName))
        val dateText = if (failureMillis > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, java.util.Locale.getDefault())
                .format(Date(failureMillis))
        } else getString(R.string.label_never)

        val message = buildString {
            append(getString(R.string.dialog_label_sync_last_failure, dateText))
            append("\n")
            append(getString(R.string.dialog_label_sync_reason, friendly))
        }
        AppDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_sync_failed))
            .setMessage(message)
            .setPositiveButton(getString(R.string.btn_ok), null)
            .setNeutralButton(getString(R.string.notification_action_view_details)) { _, _ ->
                startActivity(Intent(this, LogViewerActivity::class.java))
            }
            .show()
    }

    private fun showFullResyncDialog(account: Account, abAccount: Account, section: String = "all") {
        if (!subscriptionManager.isSyncAllowed()) {
            AppDialogBuilder.showMessage(this, R.string.sync_disabled_no_subscription)
            return
        }
        val one = listOf(account to abAccount)
        if (refusesResync(one)) return
        val sectionLabel = when (section) {
            "contacts" -> getString(R.string.label_contacts_lower)
            "calendar" -> getString(R.string.label_calendar_lower)
            else -> getString(R.string.label_all_data)
        }
        AppDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_full_resync, sectionLabel))
            .setMessage(getString(R.string.dialog_message_full_resync, sectionLabel, sectionLabel))
            .setPositiveButton(getString(R.string.btn_remote_to_local)) { _, _ ->
                // Again: a sync or another re-sync may have started while the question was up.
                if (refusesResync(one)) return@setPositiveButton
                Toast.makeText(this, getString(R.string.toast_preparing_resync), Toast.LENGTH_SHORT).show()
                performFullResyncRemoteToLocal(account, abAccount, section)
            }
            .setNegativeButton(getString(R.string.btn_local_to_remote)) { _, _ ->
                if (refusesResync(one)) return@setNegativeButton
                Toast.makeText(this, getString(R.string.toast_preparing_resync), Toast.LENGTH_SHORT).show()
                performFullResyncLocalToRemote(account, abAccount, section)
            }
            .setNeutralButton(getString(R.string.btn_cancel), null)
            .show()
    }

    /**
     * Whether a sync of [account] runs, or was asked for here and has not started yet: the rule that greys out its sync
     * buttons. A Remote to Local re-sync drops the records of what is synced before the rows; an upload that runs meanwhile
     * and finds a row without its record would create it on Proton a second time.
     */
    private fun syncUnderWay(account: Account, abAccount: Account): Boolean {
        val now = System.currentTimeMillis()
        if (userRequested.any { (what, asked) -> what.first == account.name && stillAskedFor(asked, now, lastResult(what.first, what.second)) }) return true
        return try {
            ContentResolver.isSyncActive(account, SyncConstants.AUTHORITY_CALENDAR) || ContentResolver.isSyncActive(abAccount, SyncConstants.AUTHORITY_CONTACTS)
        } catch (e: SecurityException) {
            SyncLog.w("SyncSettings", "isSyncActive denied: ${e.message}")
            false
        }
    }

    /**
     * Why no full re-sync of [accounts] (each with its address book) starts now, said in a dialog: one is being prepared,
     * a sync is under way, or the account must sign in again (Remote to Local would empty the phone, and nothing could come
     * down before). Asked before the question and again on its buttons, for one account and for all of them.
     */
    private fun refusesResync(accounts: List<Pair<Account, Account>>): Boolean {
        val signedOut = accounts.firstOrNull { (account, _) -> signInNeeded(account) }?.first
        when {
            accounts.any { (account, _) -> account.name in fullResyncInFlightAccounts } ->
                AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
            signedOut != null -> AppDialogBuilder(this)
                .setTitle(R.string.label_authentication_required)
                .setMessage(signedOut.name)
                .setPositiveButton(R.string.recovery_setup_button) { _, _ ->
                    accountCardHandles.firstOrNull { it.parentAccount == signedOut }?.binding?.btnReauth?.performClick()
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
            accounts.any { (account, abAccount) -> syncUnderWay(account, abAccount) } ->
                AppDialogBuilder.showMessage(this, R.string.full_resync_sync_running)
            else -> return false
        }
        return true
    }

    /**
     * Names of accounts whose full-resync coroutine (either direction) is currently
     * running. Per-account so that a force-resync of A doesn't grey out B's sync
     * buttons (B is independent — different rows, different calendar IDs, different
     * DB tables; Android's SyncManager already serializes per-authority).
     *
     * Read from FullResyncHold, process-wide: the coroutine outlives this screen, and a screen built again meanwhile
     * (a rotation, a language change, leaving and coming back) has to refuse the sync buttons too, whichever type the
     * re-sync covers, and hold a calendar setting change while it covers the calendar. Marked on the main thread ([markResyncStart], [markResyncEnd] from the coroutine's finally via
     * withContext(Main)); every mark re-runs [refreshSyncIndicators] so the affected card greys out the moment the
     * resync starts, before Android promotes the requestSync to "active", and re-enables the moment the preparation
     * ends. A screen built during another screen's preparation re-checks it on its poll until it ends. v1.4.22.
     */
    private val fullResyncInFlightAccounts: Set<String>
        get() = FullResyncHold.preparing()

    /** [section] is the narrowed one the preparation acts on: only that type's background requests are held. */
    private fun markResyncStart(accountName: String, section: String) {
        FullResyncHold.start(accountName, section)
        refreshSyncIndicators()
    }

    /**
     * Also asks for the sync of a calendar setting changed during the preparation (held by
     * SyncScheduling.requestSettingsSync), and the one calendar sync that the answers given meanwhile in the app's
     * notifications asked for (held by FullResyncHold.holdAnswerIfPreparing, [requestHeldAnswerSync]): this runs after
     * the re-sync's own request is posted, or after its preparation failed, on whichever screen started it.
     */
    private fun markResyncEnd(accountName: String) {
        val held = FullResyncHold.end(accountName)
        refreshSyncIndicators()
        if (held != null) SyncScheduling.requestSettingsSync(applicationContext, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), held)
        FullResyncHold.takeHeldAnswer(accountName)?.let { requestHeldAnswerSync(Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), it) }
    }

    /**
     * The calendar sync that answers in the app's notifications asked for while [account]'s calendar full re-sync was
     * being prepared, asked for now, after the re-sync's own request, as those answers ask for it: the user's own sync,
     * answering the account's own sync, with [userSyncNow] when one of them was a collision's answer. Their decisions
     * are stored already. Since 2.2.10 (B-092) the re-sync's own run of either direction uploads them too (through 2.2.9 a
     * forced Remote to Local run uploaded nothing), and whichever of the two runs first applies the re-sync's record
     * alike; a failed preparation starts no run: then this sync is the one that sends them, so it is asked for whatever
     * the re-sync's direction or outcome.
     */
    private fun requestHeldAnswerSync(account: Account, userSyncNow: Boolean) {
        val bundle = SyncScheduling.userSyncExtras(applicationContext, account.name, userSyncNow = userSyncNow, answering = account)
        val asked = requestSyncIfEnabled(account, SyncConstants.AUTHORITY_CALENDAR, bundle)
        SyncLog.i(
            "UserAction",
            "Answers given while the full re-sync of '${account.name}' was being prepared: " +
                if (asked) "calendar sync requested" else "no calendar sync requested, calendar sync is switched off"
        )
    }




    /**
     * Requests a sync only for an authority the account still has switched on.
     *
     * [ContentResolver.requestSync] does not consult `setSyncAutomatically`, so every manual sync
     * button reached authorities the user had disabled. Combined with the new offer to remove
     * synced data that is worse than untidy: switch calendar off, accept the removal, tap "sync
     * everything", and every event comes straight back with no explanation.
     */
    private fun requestSyncIfEnabled(account: Account, authority: String, bundle: Bundle): Boolean {
        if (!ContentResolver.getSyncAutomatically(account, authority)) {
            SyncLog.d("UserAction", "Not syncing $authority for '${account.name}': it is switched off")
            return false
        }
        if (!SyncPermissions.allowed(this, if (authority == SyncConstants.AUTHORITY_CONTACTS) SyncPermissions.CONTACTS else SyncPermissions.CALENDAR)) {
            SyncLog.w("UserAction", "Not syncing $authority for '${account.name}': the app has no permission for it on this phone")
            return false
        }
        ContentResolver.requestSync(account, authority, bundle)
        return true
    }

    /**
     * Switches one sync type on or off, including its periodic schedule.
     *
     * Setting `setSyncAutomatically` alone is not enough, and used not to matter: provisioning
     * armed the periodic sync for every new account whether or not it was ever going to be used,
     * so one was always already there to fall back on. Now that a new account starts with nothing
     * enabled, an account switched on from this screen had auto-sync but no hourly poll, and only
     * synced when something else happened to tickle the authority.
     *
     * Removing the schedule on the way down matters less, but leaving an hourly job armed for an
     * account the user has just switched off is a wakeup that can never do any work.
     */
    private fun setSyncEnabled(
        account: Account,
        authority: String,
        enabled: Boolean,
        parentAccountName: String,
    ) {
        ContentResolver.setIsSyncable(account, authority, 1)
        ContentResolver.setSyncAutomatically(account, authority, enabled)
        // A type switched off no longer counts as failing for a human verification: when it was the only one, the
        // "verification required" notification and the pause come down (never another reason's notification).
        if (!enabled) SyncUtils.takeDownVerificationIfNoneLeft(this, parentAccountName, "SyncSettings")
        // Through the shared writer, which reads the account's schedule. This used to arm a
        // hardcoded hour, one row above the schedule setting: choose "Manual only", toggle this
        // switch off and on, and the hourly sync was back. That is the exact tap somebody
        // troubleshooting "it still syncs" makes, so the fix for the schedule never survived
        // that tap.
        SyncUtils.applyPeriodicSync(this, account, authority, parentAccountName)
    }

    /**
     * Asks whether the data this account already put on the phone should come off with the switch.
     *
     * Turning sync off only ever stopped future syncs, so everything already downloaded stayed
     * where it was with nothing in the app offering to clear it. That reads as a bug rather than a
     * choice: a user could be left with a calendar full of events they never wanted on
     * their device and no way to remove them short of deleting the whole account.
     *
     * Keeping is the default and the safer answer, because removal is not reversible from here.
     * The wording says plainly that Proton itself is untouched, since "remove my calendar" is
     * exactly the sentence a user would fear means the opposite.
     */
    private fun offerToRemoveSyncedData(account: Account, abAccount: Account, calendar: Boolean) {
        // Without the permission the app can take nothing off the phone, only its records of it (2.2.12, B-130).
        if (!SyncPermissions.allowed(this, if (calendar) SyncPermissions.CALENDAR else SyncPermissions.CONTACTS)) return
        AppDialogBuilder(this)
            .setTitle(if (calendar) R.string.remove_synced_calendar_title else R.string.remove_synced_contacts_title)
            .setMessage(if (calendar) R.string.remove_synced_calendar_body else R.string.remove_synced_contacts_body)
            .setNegativeButton(R.string.remove_synced_keep, null)
            .setPositiveButton(R.string.remove_synced_remove) { _, _ ->
                CoroutineScope(Dispatchers.IO).launch {
                    val removed = if (calendar) {
                        me.proton.sync.SyncedDataRemover.removeCalendars(this@SyncSettingsActivity, account, syncDatabase)
                    } else {
                        me.proton.sync.SyncedDataRemover.removeContacts(
                            this@SyncSettingsActivity, abAccount, account.name, syncDatabase,
                        )
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@SyncSettingsActivity,
                            Plurals.text(this@SyncSettingsActivity, 
                                if (calendar) R.plurals.remove_synced_calendar_done
                                else R.plurals.remove_synced_contacts_done,
                                removed,
                                removed,
                            ),
                            Toast.LENGTH_LONG,
                        ).show()
                        refreshSyncIndicators()
                        // The removal cleared "Remove older events" too (SyncedDataRemover.removeCalendars).
                        if (calendar) refreshTrimValue(account)
                    }
                }
            }
            .show()
    }


    /** Set by [sectionsStillEnabled]: the sync types it declined to touch, already localised. */
    private var skippedSyncTypes: String = ""

    /** Set by [sectionsStillEnabled]: of these the ones it left out only because the app may not read or write them. */
    private var unpermittedSyncTypes: String = ""

    /** Says which part of a full re-sync did not run for want of a permission, which reads as switched off otherwise (2.2.11, B-127). */
    private fun showUnpermitted() {
        if (unpermittedSyncTypes.isNotEmpty()) AppDialogBuilder.showMessage(this, unpermittedSyncTypes + "\n\n" + getString(R.string.recovery_no_permission))
    }

    /**
     * Narrows a forced-resync request to the sync types this account still has switched on.
     *
     * Both forced resyncs destroy first and rebuild second: Remote to Local hard-deletes every
     * local row and mapping before asking for a download, and Local to Remote marks everything
     * dirty before asking for an upload. Now that the adapters refuse to run for a switched-off
     * authority, letting a resync touch one would be the worst of both worlds, wiping the data and
     * then being denied the sync that puts it back. Skipping the section entirely is the only safe
     * answer, and doing nothing is exactly what the user asked for when they switched it off.
     *
     * @return the section to act on, or null if nothing is left to do.
     */
    private fun sectionsStillEnabled(account: Account, abAccount: Account, section: String): String? {
        fun allowed(vararg permissions: String) = permissions.all { checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        val contactsAllowed = allowed(android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.WRITE_CONTACTS)
        val calendarAllowed = allowed(android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR)
        val contactsOn = ContentResolver.getSyncAutomatically(abAccount, SyncConstants.AUTHORITY_CONTACTS)
        val calendarOn = ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR)
        val narrowed = me.proton.sync.FullResyncPreparation.sectionOf(section, contactsOn, calendarOn, contactsAllowed, calendarAllowed)
        // Name what was actually skipped. The first version of this message said contacts and
        // calendar were "both switched off", which was wrong whenever only one of them was, and
        // it was long enough to be truncated in a toast. Reusing the type names the rest of the
        // screen already uses keeps it short and keeps it true.
        skippedSyncTypes = buildList {
            if ((section == "contacts" || section == "all") && !(contactsOn && contactsAllowed)) add(getString(R.string.sync_contacts))
            if ((section == "calendar" || section == "all") && !(calendarOn && calendarAllowed)) add(getString(R.string.sync_calendar))
        }.joinToString(getString(R.string.label_joiner))
        unpermittedSyncTypes = buildList {
            if ((section == "contacts" || section == "all") && contactsOn && !contactsAllowed) add(getString(R.string.sync_contacts))
            if ((section == "calendar" || section == "all") && calendarOn && !calendarAllowed) add(getString(R.string.sync_calendar))
        }.joinToString(getString(R.string.label_joiner))
        if (narrowed != section) {
            SyncLog.i(
                "UserAction",
                "Resync for '${account.name}' narrowed from '$section' to '${narrowed ?: "nothing"}': " +
                    "contacts=${if (!contactsAllowed) "not allowed" else if (contactsOn) "on" else "off"}, calendar=${if (!calendarAllowed) "not allowed" else if (calendarOn) "on" else "off"}"
            )
        }
        return narrowed
    }

    private fun performFullResyncRemoteToLocal(account: Account, abAccount: Account, requested: String = "all") {
        var section = sectionsStillEnabled(account, abAccount, requested) ?: run {
            if (unpermittedSyncTypes.isNotEmpty()) showUnpermitted()
            else AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_skipped, skippedSyncTypes))
            return
        }
        // It would empty a calendar the app does not download (2.2.12, B-028): the calendars stay as they are, and the message says why.
        if (section != "contacts" && androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean(SyncPreferences.calendarKeyRefusedKey(account.name), false)) {
            SyncLog.w("UserAction", "Remote to Local re-sync of '${account.name}' leaves the calendars alone: the key of one is refused")
            AppDialogBuilder.showMessage(this, getString(R.string.error_calendar_key))
            if (section == "calendar") return
            section = "contacts"
        }
        showUnpermitted()
        SyncLog.i("UserAction", "Force Remote→Local resync requested for '${account.name}' (section=$section)")
        markResyncStart(account.name, section)
        CoroutineScope(Dispatchers.IO).launch {
            // The re-sync's record of each type, written before anything changes (B-092, 2.2.10): every sync that follows,
            // whoever starts it, settles the downloaded entries the phone marks instead of uploading them, and only those.
            val prepared = FullResyncPreparation.Prepared(account.name, SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL)
            try {
                FullResyncPreparation.open(applicationContext, prepared, account, abAccount, section)
                if (section == "contacts" || section == "all") {
                    prepared.changing(FullResyncRecord.TYPE_CONTACTS)
                    // Read the mappings BEFORE clearing them: they are the only record of which
                    // rows came from Proton, and everything below depends on knowing that.
                    val mappings = syncDatabase.contactSyncDao().getAllByAccount(account.name)
                    // Without the contacts made since the phone's contacts storage was cleared, whose rows old mappings name (2.2.12).
                    val fromProton = me.proton.sync.contacts.VanishedRows.rowsFromProton(this@SyncSettingsActivity, abAccount, account.name, mappings)
                    syncDatabase.contactSyncDao().deleteAllByAccount(account.name)
                    // The collision answers and prompts about the rows wiped below go too (2.2.10, with review finding
                    // SH-1): kept, an answer applied to the copy downloaded again, and "Use Proton's" dropped its next edit.
                    me.proton.sync.contacts.ContactConflictPrompts.forgetRemovedCopies(
                        this@SyncSettingsActivity, account.name, mappings.map { it.protonContactId }
                    )
                    // The local rows any held deletion asked about are about to be wiped and re-downloaded,
                    // so the question is void. Both contact types; the kept sets stay, being user decisions.
                    me.proton.sync.RemoteDeletionGuard.forgetHolds(
                        this@SyncSettingsActivity, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS, account.name
                    )
                    me.proton.sync.RemoteDeletionGuard.forgetHolds(
                        this@SyncSettingsActivity, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER, account.name
                    )
                    // A reload retries everything, including contacts once found too large for this phone.
                    me.proton.sync.contacts.ContactDownloadHolds.clear(
                        androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@SyncSettingsActivity),
                        account.name
                    )
                    // Delete AS A SYNC ADAPTER, for the same reason the calendar branch below does.
                    // A plain delete only tombstones the rows (DELETED=1, DIRTY=1), so a resync left
                    // one dead row per contact behind for good: nothing clears a tombstone the
                    // adapter never acknowledges, and they accumulate on every resync. Worse, a
                    // tombstone with DIRTY=1 and a surviving mapping is what uploadDirtyContacts
                    // turns into a REMOTE delete, so "reload my phone from Proton" was one
                    // statement-ordering away from emptying the account on the server. Only the
                    // deleteAllByAccount above, which happens to run first and strand the mappings,
                    // stood between this and that. A hard delete cannot be pushed anywhere.
                    // Only the rows that came from Proton. Deleting by account predicate also
                    // destroyed contacts that exist nowhere else, such as one created on the phone
                    // while offline whose upload has not run yet: hard-deleted, no tombstone, and
                    // no copy on the server to re-download. SyncedDataRemover was fixed for exactly
                    // this and this path was left behind.
                    var purged = 0
                    for (chunk in fromProton.chunked(400)) {
                        val placeholders = chunk.joinToString(",") { "?" }
                        purged += contentResolver.delete(
                            SyncUtils.asCallerSyncAdapter(
                                android.provider.ContactsContract.RawContacts.CONTENT_URI,
                                abAccount
                            ),
                            "${android.provider.ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                                "${android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                                "${android.provider.ContactsContract.RawContacts._ID} IN ($placeholders)",
                            (listOf(abAccount.name, abAccount.type) + chunk.map { it.toString() }).toTypedArray()
                        )
                    }
                    SyncLog.d("UserAction", "Force Remote→Local: hard-cleared $purged local contact row(s) for '${account.name}'")
                }

                if (section == "calendar" || section == "all") {
                    prepared.changing(FullResyncRecord.TYPE_CALENDAR)
                    // Same reasoning as the contacts branch: capture what came from Proton first.
                    val protonEventIds = syncDatabase.calendarEventSyncDao()
                        .androidEventIdsByAccount(account.name).toSet()
                    syncDatabase.calendarEventSyncDao().deleteAllByAccount(account.name)
                    // Clear stored modelEventId and sync range so the next sync does a full fetch
                    syncDatabase.calendarSyncDao().deleteAllByAccount(account.name)
                    // Same as the contacts branch: the rows those holds were about are going away.
                    me.proton.sync.RemoteDeletionGuard.forgetHolds(
                        this@SyncSettingsActivity, me.proton.sync.RemoteDeletionGuard.TYPE_CALENDAR, account.name
                    )
                    val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@SyncSettingsActivity)
                    // The account's own, not those of an account whose name starts with this one's and an underscore (2.2.10).
                    val names = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }
                    prefs.edit().apply {
                        SyncPreferences.rangeKeysOf(prefs.all.keys, account.name, names).forEach { remove(it) }
                        apply()
                    }
                    val calCursor = contentResolver.query(
                        android.provider.CalendarContract.Calendars.CONTENT_URI,
                        arrayOf(android.provider.CalendarContract.Calendars._ID),
                        "${android.provider.CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${android.provider.CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
                        arrayOf(account.name, account.type),
                        null
                    )
                    calCursor?.use { c ->
                        while (c.moveToNext()) {
                            val calId = c.getLong(0)
                            // Delete all events in this calendar (but keep the calendar entry —
                            // deleting calendar entries causes race conditions where just-inserted
                            // events are invisible to reconcileDeletedEvents and get deleted remotely).
                            // Delete AS A SYNC ADAPTER so the provider HARD-deletes the rows instead of
                            // soft-deleting them: a plain (user) delete marks rows DELETED=1 (tombstones),
                            // which the next sync's reconcile then spends ~45s "cleaning up" — and shows
                            // under the "uploading" notification phase, falsely implying an upload. A
                            // hard delete leaves no tombstones (and can never be pushed to the server).
                            // Only Proton's events. An event created on the phone and not yet
                            // uploaded has no mapping and no server copy, so clearing the whole
                            // calendar destroyed it with nothing able to bring it back.
                            // A row carrying a Proton id (_SYNC_ID, or ORIGINAL_SYNC_ID on an exception)
                            // came from Proton too, even without a mapping: a sync that died between
                            // inserting the row and saving its mapping leaves exactly that. Keeping it
                            // as "local" let the re-download adopt it, and when it was a tombstone the
                            // next sync sent its deletion to Proton. An event created on the phone
                            // never has either id.
                            val localIds = mutableListOf<Long>()
                            contentResolver.query(
                                android.provider.CalendarContract.Events.CONTENT_URI,
                                arrayOf(
                                    android.provider.CalendarContract.Events._ID,
                                    android.provider.CalendarContract.Events._SYNC_ID,
                                    android.provider.CalendarContract.Events.ORIGINAL_SYNC_ID
                                ),
                                "${android.provider.CalendarContract.Events.CALENDAR_ID} = ?",
                                arrayOf(calId.toString()),
                                null
                            )?.use { ec ->
                                while (ec.moveToNext()) {
                                    val id = ec.getLong(0)
                                    val fromProton = id in protonEventIds ||
                                        !ec.getString(1).isNullOrEmpty() || !ec.getString(2).isNullOrEmpty()
                                    if (fromProton) localIds.add(id)
                                }
                            }
                            var deleted = 0
                            for (chunk in localIds.chunked(400)) {
                                val ph = chunk.joinToString(",") { "?" }
                                deleted += contentResolver.delete(
                                    SyncUtils.asCallerSyncAdapter(android.provider.CalendarContract.Events.CONTENT_URI, account),
                                    "${android.provider.CalendarContract.Events._ID} IN ($ph)",
                                    chunk.map { it.toString() }.toTypedArray()
                                )
                            }
                            SyncLog.d("UserAction", "Force Remote→Local: hard-cleared $deleted local event row(s) from calId=$calId for '${account.name}'")
                        }
                    }
                }

                // Ready just before the request: a sync that started before this may apply the records, never end them.
                FullResyncPreparation.readyAll(applicationContext, prepared)
                withContext(Dispatchers.Main) {
                    val bundle = SyncScheduling.forcedResyncExtras(SyncConstants.EXTRA_FORCE_REMOTE_TO_LOCAL)
                    if (section == "contacts" || section == "all") {
                        ContentResolver.requestSync(abAccount, SyncConstants.AUTHORITY_CONTACTS, bundle)
                        markUserRequestedSync(account.name, listOf("contacts"))
                    }
                    if (section == "calendar" || section == "all") {
                        ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, bundle)
                        markUserRequestedSync(account.name, listOf("calendar"))
                    }
                    val label = when (section) {
                        "contacts" -> getString(R.string.label_contacts_lower)
                        "calendar" -> getString(R.string.label_calendar_lower)
                        else -> getString(R.string.label_all_data)
                    }
                    Toast.makeText(this@SyncSettingsActivity, getString(R.string.toast_redownloading, label), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                SyncLog.e("UserAction", "Force Remote→Local local-wipe/sync-request FAILED for '${account.name}' (section=$section): ${e.message} - mappings/events may persist and the next sync could unchanged-skip and re-download nothing", e)
                FullResyncPreparation.failed(applicationContext, prepared)
                withContext(Dispatchers.Main) {
                    // The error's own text has any length. This job outlives the screen: a gone one gets the toast.
                    AppDialogBuilder.showMessage(this@SyncSettingsActivity, getString(R.string.toast_resync_failed, e.message ?: ""))
                }
            } finally {
                withContext(Dispatchers.Main) { markResyncEnd(account.name) }
            }
        }
    }

    /**
     * The Local to Remote preparation's step before its stamps and again before its DIRTY mark, for the calendar (2.2.10, the
     * other side of B-016): every event of [calIds] a calendar app saved in a shape the provider's clean-up of a sync
     * adapter's write leaves without a length (a series with an end time and no length, a one-off event or a single edit with
     * a length and no end time), given its length as Android keeps it for its kind (SeriesLengths), so the stamps and the
     * mark that follow, the sync adapter's writes, leave it its length and as stamped; and every event an earlier version's
     * write already left with neither, given the length its mapping's time record holds, which the re-sync would otherwise
     * send Proton as none. The event mappings stay through the re-sync, so their baselines are kept in step. The second pass
     * ([phase] "before the mark") takes an event a calendar app saved while the stamps were written: a row still as stamped
     * keeps its standing (SeriesLengths.restamp). Logged when it did anything or failed; returns the pass, whose failure the
     * first call throws, once the baselines of the rows it wrote followed them: the preparation stops before its stamps (a
     * row written stays so, which changes nothing it shows). The second one's is only logged: the preparation has changed
     * its rows by then, and a row it could not write loses its length at the mark, as before 2.2.10. Throws when there is
     * no calendar provider.
     */
    private suspend fun convertSeriesForResync(account: Account, calIds: List<Long>, phase: String): SeriesLengths.Pass {
        val client = contentResolver.acquireContentProviderClient(android.provider.CalendarContract.AUTHORITY)
            ?: throw IllegalStateException("no calendar provider")
        val pass = client.use { SeriesLengths.passCalendars(it, account, syncDatabase.calendarEventSyncDao(), calIds) }
        if (pass.eventful) {
            val line = "Full re-sync (calendar, Local to Remote) of '${account.name}': $phase, event lengths kept as Android " +
                "expects: ${pass.summary()}"
            if (pass.failure == null) SyncLog.i("UserAction", line) else SyncLog.w("UserAction", line)
        }
        return pass
    }

    /**
     * The Local to Remote preparation's stamps (ResyncFingerprint.stampAll, B-092, 2.2.10): every event row of [calIds],
     * with [record]'s id and the row's fingerprint, timed for the log, before any row is marked. Throws when one cannot be
     * written: the preparation stops before it changes anything of the calendar.
     */
    private fun stampResyncEvents(account: Account, calIds: List<Long>, record: FullResyncRecord.Record) {
        val started = android.os.SystemClock.elapsedRealtime()
        val stamped = ResyncFingerprint.stampAll(contentResolver, account, calIds, record.id)
        SyncLog.i(
            "UserAction",
            "Full re-sync record ${record.id} (calendar, Local to Remote): $stamped event row(s) of ${calIds.size} calendar(s) " +
                "stamped in ${android.os.SystemClock.elapsedRealtime() - started} ms"
        )
    }

    /**
     * The answers the user gave in the app's notifications while this Local to Remote preparation ran, carried out on what it
     * has just written (FullResyncHold; 2.2.10, review finding R9CAL-REV-5). [afterStamps]: the stamps come off the event rows
     * an answer sends ("Keep mine" on a collision prompt, Move or Publish of a held new event; FullResyncCalendar.release), so
     * they go up as in any sync, with their emails. Else, after the DIRTY mark: the mark comes off the rows whose edit an
     * answer dropped ("Keep Proton's"; FullResyncCalendar.unmark), so the next download writes Proton's version. Written before
     * the stamps or the mark, such an answer was undone by them. Nothing when none was given. A failure is logged and the
     * preparation goes on: those events then go up as the re-sync's, or are asked about again. Logs ids and counts only.
     */
    private fun carryOutAnswers(account: Account, record: FullResyncRecord.Record, afterStamps: Boolean) {
        val rows = if (afterStamps) FullResyncHold.takeReleased(account.name) else FullResyncHold.takeDropped(account.name)
        if (rows.isEmpty()) return
        val what = "Full re-sync record ${record.id} (calendar, Local to Remote): ${rows.size} event row(s) answered about during " +
            "its preparation, " + if (afterStamps) "which go up as in any sync" else "whose version on Proton was chosen"
        try {
            val client = contentResolver.acquireContentProviderClient(android.provider.CalendarContract.AUTHORITY)
                ?: throw IllegalStateException("no calendar provider")
            val done = client.use {
                if (afterStamps) FullResyncCalendar.release(it, account, record, rows) else FullResyncCalendar.unmark(it, account, record, rows)
            }
            SyncLog.i("UserAction", "$what: $done ${if (afterStamps) "stamp(s)" else "mark(s)"} taken off again")
        } catch (e: Exception) {
            SyncLog.w("UserAction", "$what: the ${if (afterStamps) "stamps" else "marks"} could not be taken off again (${e.javaClass.simpleName})")
        }
    }

    private fun performFullResyncLocalToRemote(account: Account, abAccount: Account, requested: String = "all") {
        val section = sectionsStillEnabled(account, abAccount, requested) ?: run {
            if (unpermittedSyncTypes.isNotEmpty()) showUnpermitted()
            else AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_skipped, skippedSyncTypes))
            return
        }
        showUnpermitted()
        SyncLog.i("UserAction", "Force Local→Remote resync requested for '${account.name}' (section=$section)")
        markResyncStart(account.name, section)
        CoroutineScope(Dispatchers.IO).launch {
            // The re-sync's record of each type, written before anything changes (B-092, 2.2.10): the calendar's rows are
            // stamped below, and every sync that follows, whoever starts it, sends a row as the re-sync's (no emails) only
            // while it is still as stamped. The contacts' record has no rule of its own and keeps Android's retries going.
            val prepared = FullResyncPreparation.Prepared(account.name, SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE)
            try {
                FullResyncPreparation.open(applicationContext, prepared, account, abAccount, section)
                if (section == "contacts" || section == "all") {
                    prepared.changing(FullResyncRecord.TYPE_CONTACTS)
                    // Keep sync mappings so dirty contacts match existing remote contacts
                    // (update instead of create — deleting mappings would cause duplicates)

                    // Mark all local contacts as dirty so they get uploaded
                    val values = android.content.ContentValues().apply {
                        put(android.provider.ContactsContract.RawContacts.DIRTY, 1)
                    }
                    contentResolver.update(
                        android.provider.ContactsContract.RawContacts.CONTENT_URI,
                        values,
                        // Live rows only. Flagging a dead row that nothing had processed turned it
                        // into a deletion on Proton, of a contact nobody deleted this time.
                        "${android.provider.ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                            "${android.provider.ContactsContract.RawContacts.DELETED} = 0",
                        arrayOf(abAccount.name, abAccount.type)
                    )

                    // Trigger contact sync (will upload all dirty contacts)
                    FullResyncPreparation.ready(applicationContext, prepared, FullResyncRecord.TYPE_CONTACTS)
                    val contactBundle = SyncScheduling.forcedResyncExtras(SyncConstants.EXTRA_FORCE_LOCAL_TO_REMOTE)
                    ContentResolver.requestSync(abAccount, SyncConstants.AUTHORITY_CONTACTS, contactBundle)
                    runOnUiThread { markUserRequestedSync(account.name, listOf("contacts")) }
                }

                if (section == "calendar" || section == "all") {
                    val calIds = mutableListOf<Long>()
                    contentResolver.query(
                        android.provider.CalendarContract.Calendars.CONTENT_URI,
                        arrayOf(android.provider.CalendarContract.Calendars._ID),
                        "${android.provider.CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${android.provider.CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
                        arrayOf(account.name, account.type),
                        null
                    )?.use { cursor ->
                        while (cursor.moveToNext()) calIds.add(cursor.getLong(0))
                    }
                    // Events a calendar app saved in a shape the provider's clean-up of a sync adapter's write leaves without
                    // a length (a series with an end time and no length, a one-off event with a length and no end time) get it
                    // as Android keeps it for their kind first (SeriesLengths; 2.2.10, the other side of B-016): the stamps
                    // below and the mark after them are the sync adapter's writes, which the provider tidies so, and such an
                    // event went up with no length and, no longer as stamped, as an edit with its emails. And an event an
                    // earlier version's write left with none gets back the one its mapping recorded. A failure stops the
                    // preparation here.
                    convertSeriesForResync(account, calIds, "before the stamps").failure?.let { throw it }
                    // Every event row stamped with this re-sync and its fingerprint before anything is marked (B-092): a write
                    // the phone refuses stops the preparation here, with nothing changed, never a fallback to rules for all.
                    stampResyncEvents(account, calIds, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR))
                    // An answer given meanwhile found no stamp to take off its event's rows: they come off now (R9CAL-REV-5).
                    carryOutAnswers(account, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR), afterStamps = true)
                    prepared.changing(FullResyncRecord.TYPE_CALENDAR)

                    // Delete calendar sync mappings so all events appear as "new" dirty events
                    syncDatabase.calendarSyncDao().deleteAllByAccount(account.name)
                    // Every row is about to be uploaded. Make that sync check their stored times first: the
                    // re-time pass only tags a row whose times differ (it writes nothing to the phone's
                    // calendar), the upload sends Proton's own text for every time nobody edited (UploadTimes),
                    // and the download re-applies the tagged row from Proton once its upload has gone.
                    PreferenceManager.getDefaultSharedPreferences(this@SyncSettingsActivity).edit()
                        .remove(SyncPreferences.timeZoneRetimeKey(account.name)).apply()

                    // Mark all local calendar events as dirty so they get uploaded. An event a calendar app saved in such a
                    // shape while the stamps were written gets its length first, as above, or the mark took it; a failure
                    // there is logged and the mark goes on.
                    convertSeriesForResync(account, calIds, "before the mark")
                    if (calIds.isNotEmpty()) {
                        val placeholders = calIds.joinToString(",") { "?" }
                        val values = android.content.ContentValues().apply {
                            put(android.provider.CalendarContract.Events.DIRTY, 1)
                        }
                        val syncUri = android.provider.CalendarContract.Events.CONTENT_URI.buildUpon()
                            .appendQueryParameter(android.provider.CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                            .appendQueryParameter(android.provider.CalendarContract.Calendars.ACCOUNT_NAME, account.name)
                            .appendQueryParameter(android.provider.CalendarContract.Calendars.ACCOUNT_TYPE, account.type)
                            .build()
                        contentResolver.update(
                            syncUri,
                            values,
                            "${android.provider.CalendarContract.Events.CALENDAR_ID} IN ($placeholders)",
                            calIds.map { it.toString() }.toTypedArray()
                        )
                    }
                    // And the mark goes again from an event whose pending edit the user dropped meanwhile ("Keep Proton's").
                    carryOutAnswers(account, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR), afterStamps = false)

                    // Trigger calendar sync (will upload all dirty events)
                    FullResyncPreparation.ready(applicationContext, prepared, FullResyncRecord.TYPE_CALENDAR)
                    val calBundle = SyncScheduling.forcedResyncExtras(SyncConstants.EXTRA_FORCE_LOCAL_TO_REMOTE)
                    ContentResolver.requestSync(account, android.provider.CalendarContract.AUTHORITY, calBundle)
                    runOnUiThread { markUserRequestedSync(account.name, listOf("calendar")) }
                }

                val label = when (section) {
                    "contacts" -> getString(R.string.label_contacts_lower)
                    "calendar" -> getString(R.string.label_calendar_lower)
                    else -> getString(R.string.label_all_data)
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@SyncSettingsActivity, getString(R.string.toast_uploading, label), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                SyncLog.e("UserAction", "Force Local→Remote preparation FAILED for '${account.name}' (section=$section): ${e.message}", e)
                FullResyncPreparation.failed(applicationContext, prepared)
                withContext(Dispatchers.Main) {
                    // As in performFullResyncRemoteToLocal: a message, or the toast once the screen is gone.
                    AppDialogBuilder.showMessage(this@SyncSettingsActivity, getString(R.string.toast_resync_failed, e.message ?: ""))
                }
            } finally {
                withContext(Dispatchers.Main) { markResyncEnd(account.name) }
            }
        }
    }

    /**
     * Bind a clickable row in an account card to a list-of-values preference.
     *
     * Replaces the boilerplate "read pref → format label → setOnClickListener {
     * re-read → showListDialog → on-select update label }" pattern that buildAccountCards
     * repeats for the past-events, future-events, and sync interval rows.
     *
     * Live re-read inside the click handler matters because the user may have changed
     * the value via another path (e.g. a different card on the same activity) before
     * tapping again — without the re-read the dialog would pre-select a stale value.
     *
     * @param read The row's reading of a stored value against [values] (CardValueLabels, B-122): the row shows it in
     *   words, and the picker opens on the choice it shows. Read again after a choice, so a custom count that is one of
     *   the picker's own (30 days) reads as its entry (1 month) at once, as after a rebuild.
     * @param onChanged Optional side-effect after a new value is persisted (called
     *   with the freshly-read value from prefs to keep semantics consistent with
     *   the inline code that re-reads after `showListDialog` saves).
     */
    private fun bindDropdownPref(
        labelView: android.widget.TextView,
        clickableRow: android.view.View,
        dialogTitle: String,
        entries: Array<String>,
        values: Array<String>,
        prefKey: String,
        defaultValue: String,
        prefs: android.content.SharedPreferences,
        read: (String) -> CardValueLabels.Shown,
        onChanged: (newValue: String) -> Unit = {},
        /**
         * With the value the picker opened with too (a card rebuilt while it was open holds an older one of its own),
         * only when the choice reads differently: choosing the entry a stored "030" shows (one month) stores "30", no
         * change.
         */
        onChangedFrom: (oldValue: String, newValue: String) -> Unit = { _, _ -> }
    ) {
        fun show(value: String) {
            labelView.text = CardValueLabels.text(this, read(value), entries)
        }
        show(SyncPreferences.getStringOrDefault(prefs, prefKey, defaultValue))
        clickableRow.setOnClickListener {
            val live = SyncPreferences.getStringOrDefault(prefs, prefKey, defaultValue)
            showListDialog(dialogTitle, entries, values, prefKey, prefs, CardValueLabels.checkedIndex(read(live), values.asList())) {
                val chosen = SyncPreferences.getStringOrDefault(prefs, prefKey, defaultValue)
                show(chosen)
                onChanged(chosen)
                if (read(chosen) != read(live)) onChangedFrom(live, chosen)
            }
        }
    }

    /**
     * A Fallback full sync row of [account] ([type] "contacts" or "calendar"): its value as the watchdog reads its
     * switch ([enabledKey]) and interval ([intervalKey]), against its picker's [values] (Off, then the interval
     * picker's periods: CardValueLabels.fallbackChoices), and the picker, which opens on the choice the row shows
     * (B-122). Off stores -1 and the switch off; a period, the switch on and the watchdog armed at it while the
     * subscription lets sync run (the subscription observer arms it from the stored value when it turns active).
     */
    private fun bindFallbackRow(
        account: Account,
        type: String,
        labelView: android.widget.TextView,
        clickableRow: View,
        dialogTitle: String,
        entries: Array<String>,
        values: Array<String>,
        enabledKey: String,
        intervalKey: String,
        prefs: android.content.SharedPreferences,
    ) {
        fun read() = CardValueLabels.fallbackInterval(
            prefs.getBoolean(enabledKey, false),
            prefs.getString(intervalKey, SyncPreferences.DEFAULT_FALLBACK_INTERVAL_SECONDS),
            values.asList(),
        )
        labelView.text = CardValueLabels.text(this, read(), entries)
        clickableRow.setOnClickListener {
            showListDialog(dialogTitle, entries, values, intervalKey, prefs, CardValueLabels.checkedIndex(read(), values.asList())) {
                val selected = SyncPreferences.getStringOrDefault(prefs, intervalKey, "-1")
                prefs.edit().putBoolean(enabledKey, selected != "-1").apply()
                labelView.text = CardValueLabels.text(this, read(), entries)
                if (selected == "-1") {
                    SyncWorker.scheduleForAccount(this, account.name, type, -1)
                    return@showListDialog
                }
                val seconds = selected.toLongOrNull() ?: 43200
                if (SubscriptionGate.isSyncAllowedCached(this)) {
                    SyncWorker.scheduleForAccount(this, account.name, type, SyncWorker.intervalMinutesFor(seconds))
                } else {
                    val which = type.replaceFirstChar { it.uppercase() }
                    SyncLog.i("SyncSettings", "$which fallback for '${account.name}' set to ${seconds}s; not armed while the subscription is inactive")
                }
            }
        }
    }

    // --- Battery optimization ---

    /** Open an external URL in the user's browser; no-op if no browser is available. */
    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (_: Exception) { /* no browser */ }
    }

    /** The footer's "Third-party licences" link, and the licences debug command. */
    private fun openLicences() {
        startActivity(Intent(this, LicencesActivity::class.java))
    }

    /** The Send report to developer button, and the send-report debug command ([SendReport], shared with the recovery screen). */
    private fun sendReport() = SendReport.start(this)

    /**
     * DEBUG-ONLY. Reproduce the "events vanished without a tombstone" glitch the
     * bulk-deletion guard protects against ([me.proton.sync.calendar.BulkDeletionGuard]).
     * Hard-deletes a chosen calendar's synced event rows AS A SYNC ADAPTER (no tombstones)
     * while keeping the Room mappings, then triggers a sync, so reconcileDeletedEvents sees
     * mappings with no local rows and the guard should HOLD + post the confirm notification.
     * Proton is never touched. Since 2.2.10 only the rows a mapping names (BulkDeletionDebug.simulateVanished, which
     * the event-vanish verb's button mode runs too): the calendar's other rows exist only on this phone (never
     * uploaded, or new events held in a shared calendar, waiting or kept), and deleting them lost them for good.
     */
    private fun showSimulateVanishedDialog() {
        data class CalRow(val id: Long, val name: String, val account: String) {
            /** Never the calendar's name (2.2.10, B-117); the dialog shows it from [name]. */
            override fun toString(): String = "CalRow(id=$id, name=${me.proton.sync.SecretFields.shown(name)}, account=$account)"
        }
        val cals = mutableListOf<CalRow>()
        try {
            contentResolver.query(
                android.provider.CalendarContract.Calendars.CONTENT_URI,
                arrayOf(
                    android.provider.CalendarContract.Calendars._ID,
                    android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                    android.provider.CalendarContract.Calendars.ACCOUNT_NAME
                ),
                "${android.provider.CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
                arrayOf(ProtonSyncApp.ACCOUNT_TYPE),
                null
            )?.use { c ->
                while (c.moveToNext()) cals.add(CalRow(c.getLong(0), c.getString(1) ?: "?", c.getString(2) ?: "?"))
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Could not read calendars: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        if (cals.isEmpty()) {
            Toast.makeText(this, "No Proton calendars on this device", Toast.LENGTH_LONG).show()
            return
        }
        val labels = cals.map { "${it.name}  (${it.account})" }.toTypedArray()
        AppDialogBuilder(this)
            .setTitle("Simulate vanished events")
            .setItems(labels) { _, i ->
                val cal = cals[i]
                AppDialogBuilder(this)
                    .setTitle("Simulate vanished events")
                    .setMessage(
                        "Hard-delete the synced events of '${cal.name}' WITHOUT tombstones (mimics a " +
                        "Calendar-Storage glitch), keeping the sync mappings, then sync. Events only on " +
                        "this phone (never uploaded, waiting or kept) stay.\n\n" +
                        "The bulk-deletion guard should HOLD the deletion and show the confirm " +
                        "notification - Proton is NOT touched.\n\nProceed?"
                    )
                    .setPositiveButton("Simulate") { _, _ -> runSimulateVanished(cal.id, cal.name, cal.account) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runSimulateVanished(calId: Long, name: String, accountName: String) {
        val account = Account(accountName, ProtonSyncApp.ACCOUNT_TYPE)
        lifecycleScope.launch(Dispatchers.IO) {
            // The mapped rows only, then the calendar sync (2.2.10); the event-vanish verb's button mode runs the same.
            val done = try {
                BulkDeletionDebug.simulateVanished(applicationContext, syncDatabase, account, calId)
            } catch (e: Exception) {
                SyncLog.e("SimVanished", "hard-delete failed", e)
                null
            }
            withContext(Dispatchers.Main) {
                if (done == null) {
                    AppDialogBuilder.showMessage(this@SyncSettingsActivity, "Could not remove the events of '$name': see the log")
                } else if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@SyncSettingsActivity,
                        "Vanished ${done.removed} synced events from '$name' (mappings kept, ${done.unmapped} only on " +
                            "this phone left alone) - syncing…",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * DEBUG-ONLY. Empirical probe for Proton's contact-photo size limit.
     *
     * Picks the parent (calendar) account, runs [PhotoSizeCalibrator.calibrate]
     * on a background thread, and shows the summary in a copy-friendly dialog
     * once it's done. Full step-by-step output goes to the sync log.
     */
    private fun showCalibratePhotoSizeDialog() {
        val am = accountManager
        val accounts = am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        if (accounts.isEmpty()) {
            Toast.makeText(this, "Sign in to a Proton account first.", Toast.LENGTH_SHORT).show()
            return
        }
        // Multi-account: pick the first; user can re-run for others.
        val account = accounts.first()

        AppDialogBuilder(this)
            .setTitle(R.string.dialog_calibrate_photo_title)
            .setMessage(getString(R.string.dialog_calibrate_photo_message))
            .setPositiveButton(android.R.string.ok) { _, _ -> runPhotoSizeCalibration(account.name) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runPhotoSizeCalibration(accountName: String) {
        Toast.makeText(this, R.string.dialog_calibrate_photo_running, Toast.LENGTH_LONG).show()
        CoroutineScope(Dispatchers.IO).launch {
            val result = try {
                photoSizeCalibrator.calibrate(accountName)
            } catch (e: Exception) {
                SyncLog.e("SyncSettings", "Photo size calibration crashed: ${e.message}", e)
                null
            }
            withContext(Dispatchers.Main) {
                val message = result?.let {
                    buildString {
                        appendLine(it.summaryLine())
                        appendLine()
                        appendLine("Per-step results:")
                        for (step in it.steps) {
                            append(if (step.accepted) "  OK  " else "  X   ")
                            append("${step.step.dimensionPx}x${step.step.dimensionPx} ")
                            append("q=${step.step.jpegQuality}  ")
                            append("raw=${step.rawJpegBytes / 1024}KB  ")
                            append("enc=${step.encryptedWireBytes / 1024}KB  ")
                            append("HTTP ${step.httpCode}")
                            if (step.accepted) append(if (step.roundTripVerified) "  ✓rt" else "  ?rt")
                            appendLine()
                        }
                    }
                } ?: "Calibration failed - see Sync Log."

                AppDialogBuilder(this@SyncSettingsActivity)
                    .setTitle(R.string.dialog_calibrate_photo_done_title)
                    .setMessage(message)
                    .setPositiveButton("Copy") { _, _ ->
                        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("calibration", message))
                        Toast.makeText(this@SyncSettingsActivity, "Copied", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    /**
     * Wire the global "Sync all accounts" button. Tap = manual sync of contacts +
     * calendar across every Proton account. Long-press = pick a force-resync direction
     * (Remote→Local / Local→Remote) and apply to every account.
     *
     * Hidden when there's <= 1 account because the per-account card's own
     * button is functionally identical and rendering both is redundant.
     */
    private fun setupSyncAllAccountsButton() {
        binding.btnSyncAllAccounts.setOnClickListener {
            if (!subscriptionManager.isSyncAllowed()) {
                AppDialogBuilder.showMessage(this, R.string.sync_disabled_no_subscription)
                return@setOnClickListener
            }
            // Not the ones whose full re-sync is being prepared, as their own buttons: its own sync follows.
            val all = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
            if (all.isEmpty()) return@setOnClickListener
            val accounts = all.filter { it.name !in fullResyncInFlightAccounts }
            if (accounts.isEmpty()) {
                AppDialogBuilder.showMessage(this, getString(R.string.toast_resync_in_flight))
                return@setOnClickListener
            }
            SyncLog.i("UserAction", "Manual sync all accounts requested (${accounts.size} accounts)")
            var syncing = 0
            for (account in accounts) {
                val abAccount = Account(SyncUtils.addressBookAccountName(accountManager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
                // Only what each account still has switched on. This is the button actually hit
                // in the field: calendar sync off, the events removed on request, then
                // one tap here and every event came back. The per-account button was guarded and
                // this one, which is larger and far more prominent, was not. Both now go through
                // the same helper, so that guard cannot be present in one and missing in the other.
                val started = requestManualSync(account, abAccount, "all")
                if (started.contacts || started.calendar) syncing++
            }
            val notAllowed = missingAccess(accounts)
            // The count of accounts that actually started one, not of accounts that exist. With every
            // type switched off everywhere this used to report syncing three accounts and sync none.
            // None started: the reason, as a message, as the card's own Sync now button gives it.
            if (syncing > 0) {
                Toast.makeText(this, Plurals.text(this@SyncSettingsActivity, R.plurals.toast_sync_all_started, syncing, syncing), Toast.LENGTH_SHORT).show()
            }
            if (!saysNotAllowed(notAllowed) && syncing == 0) {
                AppDialogBuilder.showMessage(this, R.string.toast_sync_nothing_enabled)
            }
        }
        binding.btnSyncAllAccounts.setOnLongClickListener {
            showForceResyncAllDialog()
            true
        }
    }

    /**
     * Force-resync dialog for the "Sync all accounts" long-press. Mirrors the per-account
     * dialog ([showFullResyncDialog]) but applies the chosen direction to every account.
     */
    private fun showForceResyncAllDialog() {
        if (!subscriptionManager.isSyncAllowed()) {
            AppDialogBuilder.showMessage(this, R.string.sync_disabled_no_subscription)
            return
        }
        // An account that must sign in again is left out; with none left, the refusal below asks for that.
        val all = accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        val accounts = all.filterNot(::signInNeeded).ifEmpty { all.toList() }
        if (accounts.isEmpty()) return
        val withBooks = accounts.map { it to Account(SyncUtils.addressBookAccountName(accountManager, it), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK) }
        if (refusesResync(withBooks)) return
        AppDialogBuilder(this)
            .setTitle(Plurals.text(this@SyncSettingsActivity, R.plurals.dialog_title_full_resync_all, accounts.size, accounts.size))
            .setMessage(getString(R.string.dialog_message_full_resync_all))
            .setPositiveButton(getString(R.string.btn_remote_to_local)) { _, _ ->
                if (refusesResync(withBooks)) return@setPositiveButton
                Toast.makeText(this, getString(R.string.toast_preparing_resync), Toast.LENGTH_SHORT).show()
                for (account in accounts) {
                    val abAccount = Account(SyncUtils.addressBookAccountName(accountManager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
                    performFullResyncRemoteToLocal(account, abAccount, "all")
                }
            }
            .setNegativeButton(getString(R.string.btn_local_to_remote)) { _, _ ->
                if (refusesResync(withBooks)) return@setNegativeButton
                Toast.makeText(this, getString(R.string.toast_preparing_resync), Toast.LENGTH_SHORT).show()
                for (account in accounts) {
                    val abAccount = Account(SyncUtils.addressBookAccountName(accountManager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
                    performFullResyncLocalToRemote(account, abAccount, "all")
                }
            }
            .setNeutralButton(getString(R.string.btn_cancel), null)
            .show()
    }

    /**
     * Held as a field so [refreshVerboseLoggingUi] can detach it before setting the checked
     * state programmatically, the same pattern the file-logging switch uses. Without that,
     * re-reading the preference would re-fire the listener and log a user action nobody took.
     */
    private val verboseLoggingCheckedListener =
        android.widget.CompoundButton.OnCheckedChangeListener { _, checked ->
            PreferenceManager.getDefaultSharedPreferences(this)
                .edit().putBoolean(SyncPreferences.KEY_VERBOSE_LOGGING, checked).apply()
            SyncLog.setVerboseEnabled(checked)
            SyncLog.i("SyncSettings", "Verbose logging ${if (checked) "enabled" else "disabled"} by user")
        }

    private fun setupVerboseLoggingToggle() {
        val current = PreferenceManager.getDefaultSharedPreferences(this).getBoolean(
            SyncPreferences.KEY_VERBOSE_LOGGING,
            SyncPreferences.DEFAULT_VERBOSE_LOGGING
        )
        binding.switchVerboseLogging.isChecked = current
        SyncLog.setVerboseEnabled(current)
        binding.switchVerboseLogging.setOnCheckedChangeListener(verboseLoggingCheckedListener)
    }

    /**
     * Re-read the verbose preference into the switch.
     *
     * The log viewer carries the same toggle, writing the same preference, so changing it there
     * left this screen showing a stale position until the activity was recreated. Two controls
     * for one setting have to agree, or the one that lies is worse than not having it.
     */
    private fun refreshVerboseLoggingUi() {
        val current = PreferenceManager.getDefaultSharedPreferences(this).getBoolean(
            SyncPreferences.KEY_VERBOSE_LOGGING,
            SyncPreferences.DEFAULT_VERBOSE_LOGGING
        )
        if (binding.switchVerboseLogging.isChecked == current) return
        binding.switchVerboseLogging.setOnCheckedChangeListener(null)
        binding.switchVerboseLogging.isChecked = current
        binding.switchVerboseLogging.setOnCheckedChangeListener(verboseLoggingCheckedListener)
    }

    /**
     * "Update time zones online" (device-wide, default off). One path for the switch, the notice's "Turn on",
     * the debug verb and an import, so they cannot drift: the preference, which the next sync reads as its rule
     * source (TimeZoneRuleSource.snapshot), then a calendar sync request for each account the background rule allows
     * (TimeZoneRuleSource.requestRetimeSyncs), whose re-time pass corrects the events already on the phone; every
     * other account re-times at its next sync. Nothing is fetched here; ical4j's own updater stays off for good.
     */
    private fun setTimeZoneUpdates(enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(this)
            .edit().putBoolean(SyncPreferences.KEY_TIMEZONE_UPDATES, enabled).apply()
        TimeZoneRuleSource.requestRetimeSyncs(applicationContext, "online time zone updates turned ${if (enabled) "on" else "off"}")
    }

    /**
     * A field so [refreshTimeZoneUpdatesUi] can detach it and not log a flip nobody made. A flip by hand is the
     * user's answer to the outdated-time-zone-data notice as well: it is never recommended to someone who
     * chose for themselves.
     */
    private val timeZoneUpdatesCheckedListener =
        android.widget.CompoundButton.OnCheckedChangeListener { _, checked ->
            setTimeZoneUpdates(checked)
            PreferenceManager.getDefaultSharedPreferences(this).edit()
                .putString(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_ANSWER, if (checked) "on" else "off").apply()
            refreshTimeZoneDataHint()
            SyncLog.i("UserAction", "Online time zone updates ${if (checked) "enabled" else "disabled"} by user")
        }

    /** Show the stored choice (onCreate, onResume, after an import or the debug verb), listener detached. */
    private fun refreshTimeZoneUpdatesUi() {
        val sw = binding.switchTimezoneUpdates
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = TimeZoneRuleSource.isOnlineEnabled(PreferenceManager.getDefaultSharedPreferences(this))
        sw.setOnCheckedChangeListener(timeZoneUpdatesCheckedListener)
        refreshTimeZoneDataHint()
    }

    /**
     * The hint line under the switch: visible exactly while this phone's tz data looks stuck
     * (TzDataFreshness) and the switch is off, whatever the notice's answer was.
     */
    private fun refreshTimeZoneDataHint() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val version = TimeZoneRuleSource.displayedTzdataVersion(prefs)
        val show = !TimeZoneRuleSource.isOnlineEnabled(prefs) &&
            TzDataFreshness.isOutdated(version, java.time.Year.now().value)
        binding.textTimezoneDataOutdated.text = if (show) getString(R.string.sfp_timezone_data_outdated, version) else ""
        binding.textTimezoneDataOutdated.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** The (i) of the switch: like [bindInfo], with this phone's tz data version in the text. */
    private fun bindTimeZoneUpdatesInfo() {
        binding.infoTimezoneUpdates.setOnClickListener {
            val version = TimeZoneRuleSource.displayedTzdataVersion(PreferenceManager.getDefaultSharedPreferences(this))
                ?: getString(R.string.tz_data_version_unknown)
            AppDialogBuilder(this)
                .setTitle(R.string.label_timezone_updates_title)
                .setMessage(getString(R.string.info_timezone_updates_text, version))
                .setPositiveButton(R.string.btn_info_dismiss, null)
                .show()
        }
    }

    /**
     * The one-time notice that this phone's tz data looks stuck, recommending "Update time zones online" and
     * saying plainly what that sends to whom. Shown on opening this screen when all of these hold: not a
     * re-created screen and not a debug command; the switch is off; the data looks outdated (TzDataFreshness);
     * no answer is stored; at least one account syncs its calendar; and it was not shown in the last week.
     *
     * Only an answer ends it: "Turn on" and "Keep off", or flipping the switch by hand. Back and a tap outside
     * do nothing, and a screen re-created while it is up (rotation, a dark-mode switch) shows it again at once
     * ([resumeTzNotice]). Leaving the app with it unanswered brings it back after a week.
     * [force] (debug "tz-warning show") skips the conditions.
     *
     * @return true when the dialog went up.
     */
    private fun maybeShowTzDataNotice(force: Boolean = false): Boolean {
        if (isFinishing || isDestroyed) return false
        if (tzNoticeDialog?.isShowing == true) return true
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val version = TimeZoneRuleSource.displayedTzdataVersion(prefs)
        val resume = resumeTzNotice
        resumeTzNotice = false
        if (!force) {
            if (!resume && (restoredInstance || openedByDebugCommand)) return false
            if (TimeZoneRuleSource.isOnlineEnabled(prefs)) return false
            if (prefs.contains(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_ANSWER)) return false
            if (!TzDataFreshness.isOutdated(version, java.time.Year.now().value)) return false
            if (!resume) {
                val lastShown = prefs.getLong(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_LAST_SHOWN_MS, 0L)
                val intervalMs = SyncPreferences.TZ_OUTDATED_NOTICE_INTERVAL_DAYS * 24L * 60L * 60L * 1000L
                if (lastShown > 0L && System.currentTimeMillis() - lastShown < intervalMs) return false
                if (!anyAccountSyncsCalendar()) return false
            }
        }
        tzNoticeDialog = AppDialogBuilder(this)
            .setCancelable(false)
            .setTitle(R.string.tz_outdated_title)
            .setMessage(
                getString(
                    R.string.tz_outdated_body,
                    version ?: getString(R.string.tz_data_version_unknown),
                    getString(R.string.label_timezone_updates_title)
                )
            )
            .setPositiveButton(R.string.tz_outdated_turn_on) { _, _ ->
                prefs.edit().putString(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_ANSWER, "on").apply()
                setTimeZoneUpdates(true)
                refreshTimeZoneUpdatesUi()
                SyncLog.i("UserAction", "Outdated time zone data notice: turned online time zone updates on")
            }
            .setNegativeButton(R.string.tz_outdated_keep_off) { _, _ ->
                prefs.edit().putString(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_ANSWER, "off").apply()
                SyncLog.i("UserAction", "Outdated time zone data notice: kept online time zone updates off")
            }
            .setOnDismissListener { tzNoticeDialog = null }
            .show()
        if (!resume) {
            prefs.edit().putLong(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_LAST_SHOWN_MS, System.currentTimeMillis()).apply()
        }
        SyncLog.i("SyncSettings", "${if (resume) "Showed again" else "Showed"} the outdated time zone data notice (tz data ${version ?: "unknown"})")
        return true
    }

    /** Whether any Proton account on this phone syncs its calendar: the notice is about calendar events. */
    private fun anyAccountSyncsCalendar(): Boolean = try {
        AccountManager.get(this).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).any {
            ContentResolver.getSyncAutomatically(it, SyncConstants.AUTHORITY_CALENDAR)
        }
    } catch (_: Exception) {
        false
    }

    // Reused for the "Save logs to file" switch. Held as a field so [refreshFileLoggingUi]
    // can detach it before programmatically setting the checked state (the picker / cancel
    // paths flip the switch themselves and must not re-fire this).
    private val fileLoggingCheckedListener =
        android.widget.CompoundButton.OnCheckedChangeListener { _, checked ->
            val prefs = PreferenceManager.getDefaultSharedPreferences(this)
            if (checked) {
                if (FileLogController.hasValidFolder(this)) {
                    // Folder already chosen and grant still held — just resume into it.
                    val uriStr = prefs.getString(SyncPreferences.KEY_LOG_FOLDER_URI, null)!!
                    prefs.edit().putBoolean(SyncPreferences.KEY_FILE_LOGGING, true).apply()
                    FileLogController.enable(this, android.net.Uri.parse(uriStr))
                    SyncLog.i("SyncSettings", "File logging enabled by user")
                    refreshFileLoggingUi()
                } else {
                    launchLogFolderPicker()
                }
            } else {
                prefs.edit().putBoolean(SyncPreferences.KEY_FILE_LOGGING, false).apply()
                FileLogController.disable()
                SyncLog.i("SyncSettings", "File logging disabled by user")
                refreshFileLoggingUi()
            }
        }

    private fun setupFileLoggingToggle() {
        binding.btnChooseLogFolder.setOnClickListener { launchLogFolderPicker() }
        refreshFileLoggingUi()
    }

    /**
     * Open the system folder picker; the result callback persists the grant and starts logging. On a phone without an app
     * for it FileDialogs says so and nothing opens: the switch goes back to what is so (2.2.10, review finding R13-UI-2).
     */
    private fun launchLogFolderPicker() {
        try {
            if (!FileDialogs.open(this, pickLogFolderLauncher, null)) refreshFileLoggingUi()
        } catch (e: Exception) {
            // No document UI available (rare). Don't leave the switch in a lying state.
            SyncLog.e("SyncSettings", "Could not open folder picker for log destination", e)
            refreshFileLoggingUi()
        }
    }

    /** Sync the switch, the folder row visibility, and the path label to the live sink state. */
    private fun refreshFileLoggingUi() {
        val active = FileLogController.isActive()
        val sw = binding.switchFileLogging
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = active
        sw.setOnCheckedChangeListener(fileLoggingCheckedListener)
        binding.rowLogFolder.visibility = if (active) View.VISIBLE else View.GONE
        if (active) {
            binding.textLogFolder.text =
                getString(R.string.label_log_folder_path, FileLogController.folderLabel(this) ?: "")
        }
    }

    private fun setupLanguageSelector() {
        // Supported languages sorted alphabetically by native name (AppLanguages).
        // "Auto (system default)" is always first.
        val sortedLanguages = AppLanguages.BY_NAME

        val languageTags = arrayOf("") + sortedLanguages.map { it.first }.toTypedArray()
        val languageNames = arrayOf(getString(R.string.label_language_auto)) +
            sortedLanguages.map { it.second }.toTypedArray()

        // Display current language
        val currentLocales = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        val currentTag = if (currentLocales.isEmpty) "" else currentLocales.get(0)?.toLanguageTag() ?: ""
        val currentIdx = languageTags.indexOf(currentTag).coerceAtLeast(0)
        binding.valueLanguage.text = languageNames[currentIdx]

        binding.rowLanguage.setOnClickListener {
            val checkedIdx = languageTags.indexOf(
                if (androidx.appcompat.app.AppCompatDelegate.getApplicationLocales().isEmpty) ""
                else androidx.appcompat.app.AppCompatDelegate.getApplicationLocales().get(0)?.toLanguageTag() ?: ""
            ).coerceAtLeast(0)

            AppDialogBuilder(this)
                .setTitle(getString(R.string.label_language))
                .setSingleChoiceItems(languageNames, checkedIdx) { dialog, which ->
                    applyAppLanguage(languageTags[which])
                    dialog.dismiss()
                }
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show()
        }
    }

    /**
     * The Language row's choice: [language] is one of the app's language tags, or "" for "Auto (system default)". Also
     * the app_language debug verb's (debugAppLanguage).
     */
    private fun applyAppLanguage(language: String) {
        // A pick here wins over a restored language still waiting (ImportManager.setPendingLanguage): forgotten before
        // this screen restarts in the pick, since its onCreate would apply the restored one over it.
        ImportManager.clearPendingLanguage(this)
        val localeList = if (language.isEmpty()) {
            androidx.core.os.LocaleListCompat.getEmptyLocaleList()
        } else {
            androidx.core.os.LocaleListCompat.forLanguageTags(language)
        }
        androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(localeList)
        // Also written to our own preferences, because AppCompat keeps the chosen
        // locale in framework state that the settings backup cannot see. Without this
        // a restore brought back every preference on this screen except the language.
        PreferenceManager.getDefaultSharedPreferences(this)
            .edit().putString(SyncPreferences.KEY_APP_LANGUAGE_TAG, language).apply()
    }

    /** @return true when the dialog went up. */
    private fun requestBatteryOptimizationIfNeeded(): Boolean {
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                // Show a dialog explaining the issue and offer to open settings
                AppDialogBuilder(this)
                    .setTitle(getString(R.string.dialog_title_battery))
                    .setMessage(getString(R.string.dialog_message_battery))
                    .setPositiveButton(getString(R.string.btn_open_settings)) { _, _ ->
                        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = android.net.Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    }
                    .setNegativeButton(getString(R.string.btn_later), null)
                    // Then the next start-up dialog, one at a time (showNextStartupNotice checks the screen is alive).
                    .setOnDismissListener { binding.root.post { showNextStartupNotice() } }
                    .show()
                return true
            }
        } catch (e: Exception) {
            SyncLog.w("SyncSettings", "Could not request battery exemption: ${e.message}")
        }
        return false
    }
}
