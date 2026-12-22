package me.proton.sync.settings

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.proton.sync.Plurals
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.RemoteDeletionReceiver
import me.proton.sync.contacts.filter.FilterRemovalAnswers
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dagger.hilt.android.AndroidEntryPoint
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.contacts.filter.Combinator
import me.proton.sync.contacts.filter.ContactFilterStore
import me.proton.sync.contacts.filter.FilterPresets
import me.proton.sync.contacts.filter.FilterRule
import me.proton.sync.contacts.filter.FilterRuleSet
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import me.proton.sync.databinding.ActivityContactFilterRulesBinding
import me.proton.sync.databinding.ItemContactFilterRuleBinding
import me.proton.sync.recovery.DataRecovery
import java.util.Collections
import java.util.UUID
import javax.inject.Inject

/**
 * The rules deciding which contacts reach this phone.
 *
 * Drawn as a decision chain rather than a list of toggles, because that is what it is: rules are
 * checked top to bottom and the first match decides. The position number and the permanent
 * "Everything else" row at the bottom exist to make that legible. Without the fall-through on
 * screen, a list of "sync if in group X" rules looks like it should already work and silently does
 * nothing, because the default is to sync everything.
 */
@AndroidEntryPoint
class ContactFilterRulesActivity : AppCompatActivity() {

    @Inject lateinit var syncDatabase: me.proton.sync.db.SyncDatabase

    private lateinit var binding: ActivityContactFilterRulesBinding
    private lateinit var accountName: String
    private lateinit var adapter: RuleAdapter

    private var ruleSet: FilterRuleSet = FilterRuleSet.EMPTY

    /**
     * Whether anything changed this visit.
     *
     * The revision is bumped once, in [onStop], not per edit. Every arrow tap bumping it would
     * force a full re-evaluation of the whole address book per tap.
     */
    private var dirty = false

    /**
     * Keeps the removal question and the kept row true while the screen is open (B-107): a sync asks or settles the
     * question, the notification is answered. A field: SharedPreferences holds its listeners only weakly.
     */
    private val removalStateListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != null && RemoteDeletionGuard.isStateKey(key, RemoteDeletionGuard.TYPE_CONTACTS_FILTER, accountName)) {
            renderRemovalState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (DataRecovery.showsInsteadOf(this)) return
        binding = ActivityContactFilterRulesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        accountName = intent.getStringExtra(EXTRA_ACCOUNT_NAME).orEmpty()
        if (accountName.isEmpty()) {
            finish()
            return
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        ToolbarTitle.letWrap(binding.toolbar)
        ruleSet = ContactFilterStore.load(this, accountName)

        adapter = RuleAdapter()
        binding.rulesRecycler.layoutManager = LinearLayoutManager(this)
        binding.rulesRecycler.adapter = adapter

        // Drag to reorder. The move is applied to the backing list as the finger travels so the
        // list tracks the drag, but it is persisted once in clearView: writing on every onMove
        // rewrites the whole preference file dozens of times in a single drag.
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                val rules = ruleSet.rules.toMutableList()
                Collections.swap(rules, from, to)
                ruleSet = ruleSet.copy(rules = rules)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                markDirtyAndSave()
                adapter.notifyDataSetChanged()
            }
        })
        touchHelper.attachToRecyclerView(binding.rulesRecycler)
        adapter.dragStarter = { vh -> touchHelper.startDrag(vh) }

        binding.rowFallthrough.setOnClickListener { chooseFallthrough() }
        binding.rowPreview.setOnClickListener {
            ContactFilterPreviewUi.run(this, syncDatabase, accountName, ruleSet)
        }
        binding.btnAddRule.setOnClickListener { addRule() }
        binding.btnTemplates.setOnClickListener { chooseTemplate() }
        // The removal question (B-107): answerable here, for a phone that never shows the notification, with the
        // notification's own answers.
        binding.btnRemovalDelete.setOnClickListener {
            SyncLog.i("UserAction", "Contact filter question of '$accountName' answered on the rules screen: Delete from phone")
            commitRuleEdits()
            RemoteDeletionReceiver.answerDelete(applicationContext, accountName, RemoteDeletionGuard.TYPE_CONTACTS_FILTER)
            renderRemovalState()
        }
        binding.btnRemovalKeep.setOnClickListener {
            SyncLog.i("UserAction", "Contact filter question of '$accountName' answered on the rules screen: Keep on phone")
            commitRuleEdits()
            RemoteDeletionReceiver.answerKeep(applicationContext, accountName, RemoteDeletionGuard.TYPE_CONTACTS_FILTER)
            renderRemovalState()
        }
        binding.rowKept.setOnClickListener { confirmAskAgain() }

        render()

        // Debug builds' contact-filters test verb (B-049): the Test rules row pressed through its own listener, once.
        if (me.proton.sync.BuildConfig.DEBUG && savedInstanceState == null &&
            intent.getBooleanExtra(EXTRA_DEBUG_PRESS_TEST, false)
        ) {
            intent.removeExtra(EXTRA_DEBUG_PRESS_TEST)
            binding.rowPreview.post { binding.rowPreview.performClick() }
        }
    }

    override fun onStart() {
        super.onStart()
        PreferenceManager.getDefaultSharedPreferences(this).registerOnSharedPreferenceChangeListener(removalStateListener)
    }

    override fun onResume() {
        super.onResume()
        // The editor writes through the store, so re-read rather than trusting the copy held here.
        ruleSet = ContactFilterStore.load(this, accountName)
        render()
        renderRemovalState()
    }

    override fun onStop() {
        super.onStop()
        PreferenceManager.getDefaultSharedPreferences(this).unregisterOnSharedPreferenceChangeListener(removalStateListener)
        commitRuleEdits()
    }

    /**
     * Commits this visit's edits: one revision up, which makes every cached verdict stale. One bump per editing session,
     * at the end of the visit, because a bump per keystroke would re-judge the whole address book repeatedly; earlier
     * only before the removal question is answered (B-107): an answer asks for a sync at once, and under the old revision
     * that sync would act on verdicts made by the rules as they were before the edit.
     */
    private fun commitRuleEdits() {
        if (!dirty) return
        ruleSet = ruleSet.copy(revision = ruleSet.revision + 1)
        ContactFilterStore.save(this, accountName, ruleSet)
        dirty = false
        SyncLog.i(TAG, "Contact filter rules committed for $accountName (rev ${ruleSet.revision})")
    }

    /** Whether a removal question waits for an answer (the notification's or this screen's). */
    private fun removalQuestionWaiting(): Boolean {
        val type = RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        return !RemoteDeletionGuard.isApproved(this, type, accountName) && RemoteDeletionGuard.pendingCount(this, type, accountName) > 0
    }

    private fun render() {
        val hasRules = ruleSet.rules.isNotEmpty()
        binding.emptyState.visibility = if (hasRules) View.GONE else View.VISIBLE
        binding.rulesRecycler.visibility = if (hasRules) View.VISIBLE else View.GONE
        // The empty state takes the free space itself (B-107 layout); the spacer only below a rule list.
        binding.rulesSpacer.visibility = if (hasRules) View.VISIBLE else View.GONE
        // The empty state used to promise that every contact syncs, while the fall-through row two
        // inches below it said not to sync anything. With no rules the fall-through decides
        // everything, so the text has to follow it.
        binding.emptyBody.setText(
            if (ruleSet.defaultAction == RuleAction.EXCLUDE) R.string.contact_filters_empty_none
            else R.string.contact_filters_empty_body
        )
        binding.valueFallthrough.text = getString(actionLabel(ruleSet.defaultAction))
        adapter.notifyDataSetChanged()
    }

    /**
     * The removal question and the kept contacts (B-107). The question shows while a sync holds contacts the rules would
     * take off this phone and no answer is given; the kept row while contacts kept at that question are on the phone
     * (counted from the mappings, so the kept id of a contact long gone does not count).
     */
    private fun renderRemovalState() {
        val type = RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        val waiting = if (removalQuestionWaiting()) RemoteDeletionGuard.pendingCount(this, type, accountName) else 0
        binding.removalQuestion.isVisible = waiting > 0
        binding.hairlineRemovalQuestion.isVisible = waiting > 0
        if (waiting > 0) {
            binding.removalQuestionBody.text =
                Plurals.text(this, R.plurals.contact_filter_removal_body, waiting, waiting, accountName)
        }
        val kept = RemoteDeletionGuard.keptIds(this, type, accountName)
        val dao = syncDatabase.contactSyncDao()
        val name = accountName
        lifecycleScope.launch {
            val onPhone = if (kept.isEmpty()) 0 else withContext(Dispatchers.IO) {
                dao.getAllByAccount(name).count { it.androidRawContactId != null && it.protonContactId in kept }
            }
            binding.rowKept.isVisible = onPhone > 0
            binding.hairlineKept.isVisible = onPhone > 0
            binding.valueKept.text = java.text.NumberFormat.getIntegerInstance().format(onPhone)
        }
    }

    /** The kept row's dialog: what Keep on phone did, and Ask again ([FilterRemovalAnswers.askAgain]). */
    private fun confirmAskAgain() {
        AppDialogBuilder(this)
            .setTitle(R.string.contact_filter_kept_row)
            .setMessage(R.string.contact_filter_kept_body)
            .setPositiveButton(R.string.contact_filter_kept_ask_again) { _, _ ->
                SyncLog.i("UserAction", "Contact filter kept contacts of '$accountName': Ask again")
                val app = applicationContext
                val dao = syncDatabase.contactSyncDao()
                val name = accountName
                // Not the screen's scope: leaving the screen must not stop it half way. The screen follows through
                // its preference listener when the kept set changes.
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        FilterRemovalAnswers.askAgain(app, dao, name)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Harmless part-way: the verdicts go before the kept set, so the contacts stay kept.
                        SyncLog.w(TAG, "Ask again failed: ${e.javaClass.simpleName}")
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun markDirtyAndSave() {
        dirty = true
        // Written immediately so a crash or a swipe away cannot lose the edit; the revision bump
        // that actually triggers re-evaluation still waits for onStop, unless a removal question waits:
        // its notification can be answered meanwhile, and the sync that follows must judge by these rules (B-107).
        ContactFilterStore.save(this, accountName, ruleSet)
        if (removalQuestionWaiting()) commitRuleEdits()
        render()
    }

    private fun move(from: Int, delta: Int) {
        val to = from + delta
        if (to < 0 || to >= ruleSet.rules.size) return
        val rules = ruleSet.rules.toMutableList()
        Collections.swap(rules, from, to)
        ruleSet = ruleSet.copy(rules = rules)
        markDirtyAndSave()
        binding.rulesRecycler.announceForAccessibility(
            getString(if (delta < 0) R.string.contact_filters_move_up else R.string.contact_filters_move_down)
        )
    }

    /**
     * The fall-through, and the only control here that can empty an address book on its own.
     *
     * Switching it to "do not sync" turns every contact no rule claims into a removal, which for
     * a list of one narrow rule is very nearly all of them. So this is the one setting that shows
     * its consequences before it is applied rather than after: the dry run runs first, names the
     * contacts, and the change is only written if the user goes ahead.
     */
    private fun chooseFallthrough() {
        val options = arrayOf(
            getString(R.string.contact_filters_action_sync),
            getString(R.string.contact_filters_action_exclude),
        )
        AppDialogBuilder(this)
            .setTitle(R.string.contact_filters_fallthrough)
            .setItems(options) { _, which ->
                val chosen = if (which == 0) RuleAction.SYNC else RuleAction.EXCLUDE
                if (chosen == ruleSet.defaultAction) return@setItems
                val candidate = ruleSet.copy(defaultAction = chosen)
                if (chosen == RuleAction.SYNC) {
                    // Widening what syncs takes nothing away, so it needs no confirmation.
                    ruleSet = candidate
                    markDirtyAndSave()
                } else {
                    ContactFilterPreviewUi.run(this, syncDatabase, accountName, candidate) {
                        ruleSet = candidate
                        markDirtyAndSave()
                    }
                }
            }
            .show()
    }

    private fun addRule() {
        openEditor(blankRule(this), isNew = true)
    }

    /**
     * Ready-made rules.
     *
     * These are not a separate kind of thing: a template inserts an ordinary rule which is then
     * edited, reordered or deleted like any other. They exist because nobody would discover
     * unaided that "the contacts Proton invents" is expressible as a subset test over the fields
     * that carry content.
     */
    private fun chooseTemplate() {
        val templates = listOf(
            Template(R.string.contact_filter_tpl_auto_created, R.string.contact_filter_tpl_auto_created_desc) {
                FilterPresets.looksAutoCreated(it)
            },
            Template(R.string.contact_filter_tpl_name_and_email, R.string.contact_filter_tpl_name_and_email_desc) {
                FilterPresets.onlyNameAndEmail(it)
            },
            Template(R.string.contact_filter_tpl_only_email, R.string.contact_filter_tpl_only_email_desc) {
                FilterPresets.onlyEmail(it)
            },
            Template(R.string.contact_filter_tpl_in_any_group, R.string.contact_filter_tpl_in_any_group_desc) {
                FilterPresets.inAnyGroup(it)
            },
        )
        val labels = templates.map { getString(it.titleRes) }.toTypedArray()
        AppDialogBuilder(this)
            .setTitle(R.string.contact_filters_templates)
            .setItems(labels) { _, which ->
                val template = templates[which]
                // The title becomes the rule's name, which is stored, exported and edited: without its soft hyphens (it is
                // also the confirmation's title, which hyphenates).
                val rule = template.build(SoftHyphens.strip(getString(template.titleRes)))
                AppDialogBuilder(this)
                    .setTitle(template.titleRes)
                    .setMessage(template.descRes)
                    .setPositiveButton(R.string.contact_filters_add) { _, _ ->
                        // "Sync only contacts in a group" does nothing over a sync-everything
                        // default, so the template sets the fall-through it needs to mean anything.
                        val flipsFallthrough = rule.action == RuleAction.SYNC &&
                            ruleSet.defaultAction != RuleAction.EXCLUDE
                        var candidate = ruleSet.copy(rules = ruleSet.rules + rule)
                        if (flipsFallthrough) {
                            candidate = candidate.copy(defaultAction = RuleAction.EXCLUDE)
                        }
                        if (flipsFallthrough) {
                            // Same gate the fall-through row enforces. Reaching that setting
                            // through a template is still reaching it, and it is the one control
                            // here that can empty an address book on its own, so the dry run runs
                            // first and names the contacts before anything is written.
                            ContactFilterPreviewUi.run(this, syncDatabase, accountName, candidate) {
                                ruleSet = candidate
                                markDirtyAndSave()
                            }
                        } else {
                            ruleSet = candidate
                            markDirtyAndSave()
                        }
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
            .show()
    }

    /** A ready-made rule offered in the templates dialog, with the text explaining what it does. */
    private class Template(
        val titleRes: Int,
        val descRes: Int,
        val build: (String) -> FilterRule,
    )

    private fun openEditor(rule: FilterRule, isNew: Boolean) {
        ContactFilterRuleEditorActivity.start(this, accountName, rule.id, isNew, rule)
    }

    private fun actionLabel(action: RuleAction): Int =
        if (action == RuleAction.SYNC) R.string.contact_filters_action_sync
        else R.string.contact_filters_action_exclude

    private fun directionLabel(direction: RuleDirection): Int = when (direction) {
        RuleDirection.DOWNLOAD -> R.string.contact_filters_direction_download
        RuleDirection.UPLOAD -> R.string.contact_filters_direction_upload
        RuleDirection.BOTH -> R.string.contact_filters_direction_both
    }

    private inner class RuleAdapter : RecyclerView.Adapter<RuleAdapter.VH>() {

        var dragStarter: ((RecyclerView.ViewHolder) -> Unit)? = null

        inner class VH(val b: ItemContactFilterRuleBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemContactFilterRuleBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = ruleSet.rules.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val rule = ruleSet.rules[position]
            val b = holder.b

            b.textPosition.text = (position + 1).toString()
            b.textName.text = rule.name
            b.textSummary.text = getString(actionLabel(rule.action)) +
                " · " + getString(directionLabel(rule.direction)) +
                if (rule.conditions.size < 2) "" else " · " + describeConditions(rule)

            // Disabled rules stay in place and keep their number: they are part of the chain the
            // user is reasoning about, just not currently applied.
            val alpha = if (rule.enabled) 1f else 0.45f
            b.textName.alpha = alpha
            b.textSummary.alpha = alpha
            b.textPosition.alpha = alpha

            b.switchEnabled.setOnCheckedChangeListener(null)
            b.switchEnabled.isChecked = rule.enabled
            b.switchEnabled.setOnCheckedChangeListener { _, checked ->
                val rules = ruleSet.rules.toMutableList()
                val idx = holder.bindingAdapterPosition
                if (idx == RecyclerView.NO_POSITION) return@setOnCheckedChangeListener
                rules[idx] = rules[idx].copy(enabled = checked)
                ruleSet = ruleSet.copy(rules = rules)
                markDirtyAndSave()
            }

            b.btnMoveUp.isEnabled = position > 0
            b.btnMoveUp.alpha = if (position > 0) 1f else 0.3f
            b.btnMoveUp.setOnClickListener {
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION) move(idx, -1)
            }

            b.btnMoveDown.isEnabled = position < ruleSet.rules.size - 1
            b.btnMoveDown.alpha = if (position < ruleSet.rules.size - 1) 1f else 0.3f
            b.btnMoveDown.setOnClickListener {
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION) move(idx, 1)
            }

            b.root.setOnClickListener {
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION) openEditor(ruleSet.rules[idx], isNew = false)
            }
            b.root.setOnLongClickListener {
                dragStarter?.invoke(holder)
                true
            }
        }

        /**
         * How the rule's conditions combine, and nothing else.
         *
         * The count used to be here and is deliberately gone. A counted noun needs a plural form
         * per language, and Polish and Irish do not agree with English about how many of those
         * there are; the number was also the least useful thing on the row, since opening the rule
         * shows the conditions themselves. With one condition there is nothing to combine, so the
         * chip is omitted entirely rather than reading "All conditions" about a single test.
         */
        private fun describeConditions(rule: FilterRule): String = getString(
            if (rule.match == Combinator.ALL) R.string.contact_filter_match_all
            else R.string.contact_filter_match_any
        )
    }

    companion object {
        private const val TAG = "ContactFilterUI"
        const val EXTRA_ACCOUNT_NAME = "account_name"

        /** Debug builds only: press Test rules once the screen is up (the contact-filters test verb, B-049). */
        internal const val EXTRA_DEBUG_PRESS_TEST = "debug_press_test"

        fun start(activity: AppCompatActivity, accountName: String) {
            activity.startActivity(
                android.content.Intent(activity, ContactFilterRulesActivity::class.java)
                    .putExtra(EXTRA_ACCOUNT_NAME, accountName)
            )
        }

        /** The rule Add rule opens the editor with; also the debug verb rule-editor's "new" (RuleEditorDebug.open). */
        internal fun blankRule(context: Context) = FilterRule(
            id = UUID.randomUUID().toString(),
            // The Add rule button's label, without the soft hyphens its translation carries for that narrow button
            // (2.2.10, B-032): a name is stored, exported and edited, and an invisible character has no place in it.
            name = SoftHyphens.strip(context.getString(R.string.contact_filters_add)),
            action = RuleAction.EXCLUDE,
            direction = RuleDirection.DOWNLOAD,
            match = Combinator.ALL,
            conditions = emptyList(),
        )
    }
}
