package com.clonetheapp.ui

import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.text.Editable
import android.text.TextWatcher
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import androidx.lifecycle.lifecycleScope
import com.clonetheapp.R
import com.clonetheapp.adapters.AndroidInstallAdapter
import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.AndroidKeyBackupManager
import com.clonetheapp.adapters.CloneHistoryStore
import com.clonetheapp.adapters.AndroidOutputStore
import com.clonetheapp.adapters.HistoryStatus
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstalledPackageFacts
import com.clonetheapp.adapters.PackageInstalledAppsAdapter
import com.clonetheapp.adapters.SafSourceAdapter
import com.clonetheapp.adapters.installedPackageFacts
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.container.DeviceProfile
import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.container.MemberInspector
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.keys.CloneKeyStore
import com.clonetheapp.core.pipeline.ClonePipeline
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.core.pipeline.PipelineEvent
import com.clonetheapp.preflight.InstallPreflight
import com.clonetheapp.preflight.PreflightInstallAdapter
import com.clonetheapp.preflight.PreflightProbe
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.PackageNameValidator
import com.clonetheapp.domain.SourceSummary
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Dark XML-Views shell. Renders one pinned screen per state family: sources
 * (Idle), form (SourceReady/FormConfirmed/Running), result (InstallPending/
 * Done/Failed). Task 12 wires the real adapters (SAF, installed capture,
 * PackageInstaller + preflight, storage, key backup, ClonePipeline) at this
 * composition root; the ViewModel keeps the T11 adapter seams.
 */
class MainActivity : AppCompatActivity() {

    // FIX (T13 device gate): plain field initializers ran in the Activity
    // constructor, BEFORE attachBaseContext, crashing on getCacheDir() /
    // getSharedPreferences(); `by lazy` defers construction to first use in
    // onCreate, when the base context is attached.
    private val deviceProfile by lazy {
        DeviceProfile(Build.SUPPORTED_ABIS.toList(), Build.VERSION.SDK_INT, resources.displayMetrics.densityDpi)
    }
    private val realSaf by lazy { SafSourceAdapter(this, deviceProfile) }
    private val realInstalled by lazy { PackageInstalledAppsAdapter(applicationContext) }
    // A3: process-scoped preflight chain with applicationContext-only sinks; the
    // retained VM can never keep a dead Activity alive through it, and recreation
    // does not register a second status receiver.
    private val installAdapter by lazy { AppInstallChain.get(applicationContext) }
    private val output by lazy { AndroidOutputStore(this) }
    // Task 7: Activity-free manager (app context); the launcher lambda is the
    // one place the Activity result contract is used, and rebind swaps it to
    // the recreated Activity's lambda along with the manager.
    private val keys by lazy {
        AndroidKeyBackupManager(applicationContext) { intent, code -> startActivityForResult(intent, code) }
    }

    private val pipeline = ClonePipeline(keyStore = { CloneKeyStore.loadOrCreate(keysDir()) })

    // F3: the run seam reports coarse progress plus pipeline events; the VM maps
    // stages to the bar and formats the bounded run log.
    private val realRun: suspend (CloneSpec, CloneSourceBinding?, onProgress: (String, Int) -> Unit, onEvent: (PipelineEvent) -> Unit) -> CloneArtifact =
        { spec, binding, onProgress, onEvent ->
            withContext(Dispatchers.Default) {
                // Running must engage immediately (keepScreenOn), so report before the run;
                // the first OPEN event then maps to 10% and the bar climbs from 5%.
                onProgress(getString(R.string.stage_cloning), 5)
                // B1: every run owns a unique scratch dir; two runs can never overwrite
                // each other's staged members. The dir dies with the run (any terminal).
                val scratch = newRunDir(cacheDir)
                try {
                    // A2: the binding comes FROM THE RETAINED VM; no Activity field
                    // carried across recreation can lose the picked source.
                    val source = binding?.file?.let { ApkSource.FileSource(it) }
                        ?: binding?.installedPackage?.let { pkg -> realInstalled.captureInstalled(pkg, scratch) }
                        ?: throw CloneException(ErrorCode.INPUT_UNREADABLE, member = "source", detail = "no clone source picked")
                    val artifact = pipeline.run(source, spec, scratch, output.clonesDir(), deviceProfile, onEvent)
                    // A1/R3-10: split members live in the scratch that is about to die;
                    // publish signed copies into a run-owned durable dir under cacheDir
                    // (released on Done exit), never the user-visible clones dir.
                    publishDurableArtifact(artifact, newDurableDir(cacheDir))
                } finally {
                    scratch.deleteRecursively()
                }
            }
        }

    private lateinit var vm: CloneViewModel
    private var currentScreen = 0
    private var boundSummary: SourceSummary? = null
    private var historyActionMode: ActionMode? = null
    private var lastHistoryRows: List<HistoryRowModel>? = null
    private var homeModel: AppPickerModel? = null
    private var homeAdapter: HomeAppsAdapter? = null
    private var homeLoaded = false
    private var selectedHomeMode: HomeMode = HomeMode.Apps

    /** D16: the shell children; set once in onCreate, never re-inflated. */
    private lateinit var contentContainer: ViewGroup
    private lateinit var shellDock: View
    private lateinit var shellIndicator: View

    /** D17: cached last-visible flag = the newest target render() asked for. */
    private var dockVisible = true

    /** D17: the target the dock rests at or fades toward; null before the first sync. */
    private var dockOnScreen: Boolean? = null

    /** D18: the current pill index; -1 while the dock is hidden (form/result). */
    private var dockPillIndex = -1

    companion object {
        internal const val installRequestCode = 4001
        internal const val reinstallRequestCode = 4006

        /** D18: the crossfade, the dock fade and the pill move share one clock. */
        private const val SHELL_ANIM_MS = 200L
    }

    /** History is Idle-only UI: back returns to Sources and never exits the app there. */
    private val historyBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            vm.closeHistory()
        }
    }

    /** v1.6: registered after [historyBack], so it handles picker back to landing. */
    private val homeBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when (homeBackAction(vm.shouldShowHistory(vm.state), vm.homeScreen)) {
                HomeBackAction.HistoryBack -> vm.closeHistory()
                HomeBackAction.PickerBack -> vm.homeScreen = HomeScreen.LANDING
                HomeBackAction.SettingsBack -> vm.homeScreen = HomeScreen.LANDING
                HomeBackAction.Default -> {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        }
    }

    @Suppress("DEPRECATION") // custom non-config retention is the sanctioned plain-field pattern here
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val retained = lastCustomNonConfigurationInstance as? CloneViewModel
        vm = retained ?: CloneViewModel(
            saf = realSaf,
            installedApps = realInstalled,
            installAdapter = installAdapter,
            output = output,
            runPipeline = realRun,
            scratchRoot = cacheDir,
            // A11/R3-10: orphaned durable member batches (cacheDir) are never live.
            durableRoot = cacheDir,
            history = CloneHistoryStore(CloneHistoryStore.fileFor(filesDir)),
            keyBackupManager = keys,
        )
        // B1: a recreated Activity adopts the live VM (state + running pipeline +
        // pending install survive) and rebinds the Activity-bound seams to itself.
        // Task 7: the key-backup manager (and its pick launcher) rebinds too,
        // while its pending state stays inside the retained VM.
        if (retained != null) retained.rebind(realSaf, output, keys, realRun)
        onBackPressedDispatcher.addCallback(this, historyBack)
        onBackPressedDispatcher.addCallback(this, homeBack)
        // D16: the shell inflates ONCE; every screen swaps inside content_container.
        setContentView(R.layout.activity_shell)
        contentContainer = findViewById(R.id.content_container)
        shellDock = findViewById(R.id.home_dock)
        shellIndicator = findViewById(R.id.dock_indicator)
        wireShell()
        bindSinks()
        render()
    }

    /**
     * D16/D17/D18: the one-time shell wiring. Insets and edge-to-edge attach ONCE
     * to the shell root; the dock routes bind ONCE because the dock never re-inflates.
     */
    private fun wireShell() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                baseLeft + maxOf(bars.left, cutout.left),
                baseTop + maxOf(bars.top, cutout.top),
                baseRight + maxOf(bars.right, cutout.right),
                baseBottom + maxOf(bars.bottom, ime.bottom, cutout.bottom),
            )
            insets
        }
        if (root.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(root)
        } else {
            root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    view.removeOnAttachStateChangeListener(this)
                    ViewCompat.requestApplyInsets(view)
                }

                override fun onViewDetachedFromWindow(view: View) = Unit
            })
        }
        wireDock()
        // D18: the cells are 0-width on the first dock layout; recompute on any
        // dock relayout so the pill never goes stale (IME padding, rotation).
        shellDock.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || b != ob) moveDockIndicator(animate = false)
        }
    }

    @Suppress("DEPRECATION")
    override fun onRetainCustomNonConfigurationInstance(): Any = vm

    override fun onResume() {
        super.onResume()
        // Task 4: re-arm the open control and invalidate pending opens on every
        // resume, unconditionally; then reload rows only while history shows.
        vm.refreshCloneLaunchState()
        if (historyReloadActive(currentScreen)) vm.loadHistory()
        // Stale-list fix: re-query off-main on every return to Home, preserving query.
        if (homeRefreshActive(currentScreen)) refreshHomeApps()
    }

    override fun onDestroy() {
        // A3: only a genuine finish tears the retained VM down; a configuration
        // change keeps the live run and install across recreation.
        vm.onHistoryMessage = null
        if (!isChangingConfigurations) vm.dispose()
        super.onDestroy()
    }

    private fun bindSinks() {
        vm.onUpdate = { runOnUiThread { render() } }
        // The VM marshals this to main; the store fires it from the io worker.
        vm.onOutputRevoked = { AndroidOutputStore.revokedPrompt(this, output) }
        // Task 2: runs on EVERY recreation; rebinding never resets the retained VM's
        // openInFlightPkgs or cloneLaunchState (a reset would allow a double launch).
        vm.onOpenRequested = { pkg, intent ->
            val asIntent = intent as? Intent
            if (asIntent == null) vm.onOpenLaunchFailed(pkg)
            else runCatching { startActivity(asIntent) }.onFailure { vm.onOpenLaunchFailed(pkg) }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestRoute(requestCode)) {
            // Task 7: routing only; the pending import lives in the retained VM.
            RequestRoute.KeyBackup -> vm.onKeyBackupPicked(data?.data)
            RequestRoute.Export -> output.onExportPicked(data?.data)
            RequestRoute.OutputTree -> output.onTreePicked(data?.data)
            RequestRoute.PickApk -> {
                // F2 (round 2): only routing here; staging + mining run on the VM's io dispatcher.
                vm.onPickDelivered(data?.data)
            }
            RequestRoute.ReinstallConfirm -> Unit // result ignored; outcome arrives via adapter broadcast
            // Install sender result (OK/cancel) carries NO install truth: the
            // typed outcome comes only from the adapter's status callback (T12).
            RequestRoute.Install, RequestRoute.Unknown -> Unit
        }
    }

    private fun keysDir(): File = File(applicationContext.filesDir, "keys")

    private fun screenFor(state: CloneState): Int = when (state) {
        is CloneState.Idle -> homeScreenLayout(vm.homeScreen)
        is CloneState.SourceReady, is CloneState.FormConfirmed, is CloneState.Running -> R.layout.screen_form
        is CloneState.InstallPending, is CloneState.Done, is CloneState.Failed -> R.layout.screen_result
    }

    private fun render() {
        val state = vm.state
        // screenFor FIRST, the history override SECOND: the override must win.
        var screen = screenFor(state)
        val historyShown = vm.shouldShowHistory(vm.state)
        if (historyShown) screen = R.layout.screen_history
        // Task 4: the SINGLE consume point for a rejected update tap, consumed AFTER
        // the screen computation so a rejection toast can never land on History.
        if (vm.consumeUpdateRejected()) {
            Toast.makeText(applicationContext, R.string.history_update_rejected, Toast.LENGTH_SHORT).show()
        }
        historyBack.isEnabled = historyShown
        homeBack.isEnabled = screen == R.layout.screen_picker || screen == R.layout.screen_settings
        if (screen != currentScreen) {
            // FIX 4: any screen change drops the form binding, so re-picking the same
            // source (or an installed set that changed in between) rebinds suggestions.
            boundSummary = null
            currentScreen = screen
            // D18: explicit crossfade. The outgoing child leaves immediately, so two
            // fades can never stack: each child owns its own ViewPropertyAnimator.
            val outgoing = contentContainer.getChildAt(0)
            val incoming = layoutInflater.inflate(screen, contentContainer, false)
            incoming.alpha = 0f
            outgoing?.animate()?.cancel()
            contentContainer.removeAllViews()
            contentContainer.addView(incoming)
            wire(screen)
            incoming.animate().alpha(1f).setDuration(SHELL_ANIM_MS).start()
        }
        // D17/D18: the dock lives in the shell; only its visibility and pill follow.
        syncDockVisibility(dockVisibleFor(screen))
        syncDockPill(screen)
        when (screen) {
            R.layout.screen_home -> renderLanding()
            R.layout.screen_picker -> Unit
            R.layout.screen_settings -> Unit
            R.layout.screen_form -> renderForm(state)
            R.layout.screen_history -> renderHistory(state)
            else -> renderResult(state)
        }
        if (vm.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** D16: shell-owned wiring only; the insets listener and dock attach in wireShell(). */
    private fun wire(screen: Int) {
        when (screen) {
            R.layout.screen_home -> wireLanding()
            R.layout.screen_picker -> wirePicker()
            R.layout.screen_settings -> wireSettings()
            R.layout.screen_form -> {
                findViewById<Button>(R.id.btn_confirm).setOnClickListener { confirmForm() }
                findViewById<Button>(R.id.btn_cancel).setOnClickListener { vm.cancel() }
                findViewById<Button>(R.id.btn_cancel_run).setOnClickListener { vm.cancel() }
                // Suggestion chips refill from the state-machine suggestions, which
                // are PackageNameGenerator/labelBase outputs for the current source.
                findViewById<View>(R.id.chip_suggest_package).setOnClickListener {
                    (vm.state as? CloneState.SourceReady)?.let { ready ->
                        findViewById<EditText>(R.id.edt_package).setText(ready.suggestedPackage)
                    }
                }
                findViewById<View>(R.id.chip_suggest_label).setOnClickListener {
                    (vm.state as? CloneState.SourceReady)?.let { ready ->
                        findViewById<EditText>(R.id.edt_label).setText(ready.suggestedLabel)
                    }
                }
                findViewById<EditText>(R.id.edt_package).addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        val message = formValidationMessage(
                            s?.toString().orEmpty(),
                            PackageNameValidator::isValidClonePackage,
                        )
                        findViewById<TextView>(R.id.txt_form_error).text = message ?: ""
                        findViewById<Button>(R.id.btn_confirm).isEnabled = message == null
                    }
                })
            }
            R.layout.screen_history -> {
                vm.onHistoryMessage = { notice ->
                    val anchor = findViewById<View>(android.R.id.content)
                    when (notice) {
                        is HistoryNotice.Unavailable -> Snackbar.make(
                            anchor,
                            R.string.history_reinstall_unavailable,
                            Snackbar.LENGTH_LONG,
                        ).setAction(R.string.history_delete_entry) {
                            vm.deleteHistoryEntries(setOf(notice.entry.clonePackage))
                        }.show()
                        is HistoryNotice.ReinstallStarted -> Snackbar.make(
                            anchor,
                            R.string.history_reinstall_started,
                            Snackbar.LENGTH_LONG,
                        ).show()
                        is HistoryNotice.UserAction -> notice.sender?.let { sender ->
                            vm.markReinstallSenderConsumed()
                            runCatching {
                                startIntentSenderForResult(sender, reinstallRequestCode, null, 0, 0, 0)
                            }.onFailure { vm.reinstallUserActionLaunchFailed() }
                        }
                        is HistoryNotice.ReinstallFailed -> {
                            val code = notice.code
                            val text = if (code != null && lookupErrorId("err_${code.name}") != null) {
                                errorCodeText(code.name, ::lookupErrorId) { id -> getString(id) }
                            } else {
                                getString(R.string.history_reinstall_failed)
                            }
                            Snackbar.make(anchor, text, Snackbar.LENGTH_LONG).show()
                        }
                        is HistoryNotice.ReinstallSucceeded -> {
                            val snackbar = Snackbar.make(
                                anchor,
                                R.string.history_reinstall_done,
                                Snackbar.LENGTH_LONG,
                            )
                            if (notice.canOpen) {
                                snackbar.setAction(R.string.open_clone) { vm.openClone(notice.clonePackage) }
                            }
                            snackbar.show()
                        }
                    }
                }
                findViewById<Button>(R.id.btn_history_clear).setOnClickListener { confirmClearHistory() }
                // Seed BEFORE attaching listeners so seeding never retriggers the VM.
                val search = findViewById<TextInputEditText>(R.id.inp_history_search)
                search.setText(vm.historyQuery)
                search.setSelection(search.text?.length ?: 0)
                search.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) { vm.setHistoryQuery(s?.toString().orEmpty()) }
                })
                val sort = findViewById<MaterialAutoCompleteTextView>(R.id.spr_history_sort)
                sort.setSimpleItems(R.array.history_sort_options)
                sort.setText(resources.getStringArray(R.array.history_sort_options)[vm.historySort.ordinal], false)
                sort.setOnItemClickListener { _, _, position, _ ->
                    vm.setHistorySort(HistorySort.entries[position])
                }
                val list = findViewById<ListView>(R.id.list_history)
                historyActionMode = null
                lastHistoryRows = null
                list.choiceMode = ListView.CHOICE_MODE_MULTIPLE_MODAL
                list.setMultiChoiceModeListener(object : AbsListView.MultiChoiceModeListener {
                    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                        mode.menuInflater.inflate(R.menu.menu_history_context, menu)
                        historyActionMode = mode
                        mode.title = getString(R.string.history_selection_count, list.checkedItemCount)
                        search.isEnabled = false
                        sort.isEnabled = false
                        (sort.parent as? View)?.isEnabled = false
                        return true
                    }

                    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

                    override fun onItemCheckedStateChanged(
                        mode: ActionMode,
                        position: Int,
                        id: Long,
                        checked: Boolean,
                    ) {
                        mode.title = getString(R.string.history_selection_count, list.checkedItemCount)
                    }

                    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = when (item.itemId) {
                        R.id.action_select_all -> {
                            for (i in 0 until list.adapter.count) list.setItemChecked(i, true)
                            true
                        }
                        R.id.action_delete -> {
                            val selected = mutableSetOf<String>()
                            for (i in 0 until list.adapter.count) {
                                if (list.isItemChecked(i)) {
                                    selected.add((list.adapter.getItem(i) as HistoryRowModel).entry.clonePackage)
                                }
                            }
                            val n = selected.size
                            if (n > 0) {
                                MaterialAlertDialogBuilder(this@MainActivity)
                                    .setTitle(R.string.history_delete_selected_title)
                                    .setMessage(resources.getQuantityString(R.plurals.history_delete_selected_message, n, n))
                                    .setNegativeButton(R.string.cancel, null)
                                    .setPositiveButton(R.string.history_delete_action) { _, _ ->
                                        vm.deleteHistoryEntries(selected)
                                        mode.finish()
                                    }
                                    .show()
                            }
                            true
                        }
                        else -> false
                    }

                    override fun onDestroyActionMode(mode: ActionMode) {
                        historyActionMode = null
                        list.clearChoices()
                        search.isEnabled = true
                        sort.isEnabled = true
                        (sort.parent as? View)?.isEnabled = true
                        (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
                    }
                })
            }
            else -> {
                findViewById<Button>(R.id.btn_open).setOnClickListener { vm.openClone() }
                findViewById<Button>(R.id.btn_install).setOnClickListener { vm.install() }
                findViewById<Button>(R.id.btn_keep).setOnClickListener { vm.keep() }
                findViewById<Button>(R.id.btn_export).setOnClickListener { vm.export() }
                findViewById<Button>(R.id.btn_new_clone).setOnClickListener { vm.cancel() }
            }
        }
    }

    private fun renderForm(state: CloneState) {
        val form = findViewById<View>(R.id.form_panel)
        val progress = findViewById<View>(R.id.progress_panel)
        when (state) {
            is CloneState.SourceReady -> {
                form.visibility = View.VISIBLE
                progress.visibility = View.GONE
                findViewById<View>(R.id.log_terminal_scroll).visibility = View.GONE
                if (boundSummary != state.summary) {
                    boundSummary = state.summary
                    findViewById<TextView>(R.id.txt_source_name).text = state.summary.labelBase
                    findViewById<TextView>(R.id.txt_source_pkg).text = state.summary.originalPackage
                    findViewById<TextView>(R.id.txt_output_dir).text =
                        getString(R.string.output_dir_line, output.clonesDir().absolutePath)
                    findViewById<EditText>(R.id.edt_package).setText(state.suggestedPackage)
                    findViewById<EditText>(R.id.edt_label).setText(state.suggestedLabel)
                    findViewById<CompoundButton>(R.id.swt_keep_label).isChecked = false
                }
            }
            is CloneState.FormConfirmed -> {
                form.visibility = View.GONE
                progress.visibility = View.VISIBLE
                // The localized initial phase is step 0 (Read).
                bindProgress(0, getString(R.string.running), 0)
                bindRunLog()
            }
            is CloneState.Running -> {
                form.visibility = View.GONE
                progress.visibility = View.VISIBLE
                bindProgress(state.progressPct, state.stage, CloneViewModel.stageIndex(state.stage))
                bindRunLog()
            }
            else -> Unit
        }
    }

    /**
     * F3: live terminal on the clone screen. Follows the tail ONLY when the user
     * is already at the bottom; a scrolled-up reader keeps their position.
     */
    private fun bindRunLog() {
        val scroll = findViewById<NestedScrollView>(R.id.log_terminal_scroll)
        val childHeight = scroll.getChildAt(0)?.height ?: 0
        val atBottom = childHeight > 0 && scroll.scrollY + scroll.height >= childHeight
        scroll.visibility = View.VISIBLE
        findViewById<TextView>(R.id.log_terminal).text = vm.runLogs.joinToString("\n")
        if (atBottom) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** F3: the completed run's trail on a result screen; no live updates, no autoscroll. */
    private fun bindResultRunLog() {
        findViewById<View>(R.id.log_terminal_scroll).visibility = View.VISIBLE
        findViewById<TextView>(R.id.log_terminal).text = vm.runLogs.joinToString("\n")
    }

    /** Renders ONLY the VM rows; it NEVER calls loadHistory (that would recurse). */
    private fun renderHistory(state: CloneState) {
        val rows = vm.historyRows
        val list = findViewById<ListView>(R.id.list_history)
        val adapter = list.adapter as? HistoryAdapter ?: HistoryAdapter(this) { entry ->
            vm.closeHistory()
            vm.startUpdate(entry)
        }.also { list.adapter = it }
        if (historyActionMode != null && lastHistoryRows != rows) {
            list.clearChoices()
            historyActionMode?.finish()
        }
        lastHistoryRows = rows
        adapter.submit(rows, vm.reinstallActive)
        list.setOnItemClickListener { _, _, position, _ ->
            if (list.checkedItemCount == 0 && rows[position].status == HistoryStatus.NotInstalled) {
                vm.reinstall(rows[position].entry)
            }
        }
        list.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        val empty = findViewById<TextView>(R.id.txt_history_empty)
        empty.text = getString(
            when {
                vm.historyLoading -> R.string.history_loading
                vm.allRows.isEmpty() -> R.string.history_empty
                else -> R.string.history_no_matches
            }
        )
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun confirmClearHistory() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.history_clear_confirm)
            .setMessage(R.string.history_clear_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.history_clear_action) { _, _ -> vm.clearHistory() }
            .show()
    }

    private fun bindProgress(pct: Int, stage: String, currentStep: Int) {
        findViewById<ProgressBar>(R.id.progress_bar).apply {
            isIndeterminate = false
            max = 100
            progress = pct
        }
        findViewById<TextView>(R.id.txt_stage).text = getString(R.string.stage_line, stage, pct)
        bindSteps(currentStep)
    }

    /** Task 11: done steps tint primary, current is bold on-surface, todo stays variant. */
    private fun bindSteps(currentStep: Int) {
        val labels = resources.getStringArray(R.array.pipeline_steps)
        val ids = intArrayOf(
            R.id.txt_step_0, R.id.txt_step_1, R.id.txt_step_2,
            R.id.txt_step_3, R.id.txt_step_4, R.id.txt_step_5,
        )
        ids.forEachIndexed { index, id ->
            findViewById<TextView>(id).apply {
                text = labels.getOrNull(index).orEmpty()
                setTextColor(
                    MaterialColors.getColor(
                        this,
                        when {
                            index < currentStep -> androidx.appcompat.R.attr.colorPrimary
                            index == currentStep -> com.google.android.material.R.attr.colorOnSurface
                            else -> com.google.android.material.R.attr.colorOnSurfaceVariant
                        },
                    ),
                )
                setTypeface(typeface, if (index == currentStep) Typeface.BOLD else Typeface.NORMAL)
            }
        }
    }

    private fun confirmForm() {
        val pkg = findViewById<EditText>(R.id.edt_package).text.toString().trim()
        val label = findViewById<EditText>(R.id.edt_label).text.toString().trim()
        val keep = findViewById<CompoundButton>(R.id.swt_keep_label).isChecked
        val message = formValidationMessage(pkg, PackageNameValidator::isValidClonePackage)
        if (message != null) {
            findViewById<TextView>(R.id.txt_form_error).text = message
            return
        }
        findViewById<TextView>(R.id.txt_form_error).text = ""
        vm.submit(pkg, label, keep)
    }

    private fun renderResult(state: CloneState) {
        val title = findViewById<TextView>(R.id.txt_result_title)
        val block = findViewById<TextView>(R.id.txt_result_block)
        val storage = findViewById<TextView>(R.id.txt_result_storage)
        val artifactView = findViewById<TextView>(R.id.txt_result_artifact)
        val installProgress = findViewById<View>(R.id.progress_install)
        val buttons = listOf(R.id.btn_install, R.id.btn_keep, R.id.btn_export).map { findViewById<Button>(it) }
        // Task 12: hero card holds ONLY title + icon; error lines stay outside with colorError.
        val banner = findViewById<MaterialCardView>(R.id.banner_result_state)
        val bannerAttr = resultBannerColor(state)
        // 0 (InstallPending) maps to the card default tone; the plain background setter kills the shape.
        banner.setCardBackgroundColor(
            ColorStateList.valueOf(
                MaterialColors.getColor(
                    banner,
                    if (bannerAttr == 0) com.google.android.material.R.attr.colorSurfaceContainer else bannerAttr,
                ),
            ),
        )
        val onBannerColor = MaterialColors.getColor(
            banner,
            when (bannerAttr) {
                com.google.android.material.R.attr.colorPrimaryContainer ->
                    com.google.android.material.R.attr.colorOnPrimaryContainer
                com.google.android.material.R.attr.colorErrorContainer ->
                    com.google.android.material.R.attr.colorOnErrorContainer
                else -> com.google.android.material.R.attr.colorOnSurface
            },
        )
        title.setTextColor(onBannerColor)
        findViewById<ImageView>(R.id.img_result_state).imageTintList = ColorStateList.valueOf(onBannerColor)
        installProgress.visibility = if (installProgressVisible(state)) View.VISIBLE else View.GONE
        block.visibility = View.GONE
        storage.visibility = View.GONE
        // Task 2: the Open CTA and hint reset on EVERY render; only the Done branch may show them.
        findViewById<Button>(R.id.btn_open).visibility = View.GONE
        findViewById<TextView>(R.id.txt_result_open_hint).visibility = View.GONE
        // F3: reset the terminal; only a result carrying a run trail shows it again.
        findViewById<View>(R.id.log_terminal_scroll).visibility = View.GONE
        fun codeText(code: ErrorCode) =
            errorCodeText(code.name, ::lookupErrorId) { id -> getString(id) }
        when (state) {
            is CloneState.InstallPending -> {
                title.setText(R.string.installing)
                buttons.forEach { it.visibility = View.VISIBLE; it.isEnabled = false }
                // Completion is outcome-driven only: render may LAUNCH the pending sender,
                // never invent events. A null sender (pre-outcome) just keeps rendering.
                // A4: the consumed flag lives in the retained VM, so rotation neither
                // relaunches a one-shot sender nor leaks a launch exception.
                installLaunchAction(vm.state, vm.installActionConsumed)?.let { sender ->
                    vm.markInstallActionLaunched()
                    runCatching { startIntentSenderForResult(sender, installRequestCode, null, 0, 0, 0) }
                        .onFailure { vm.installActionLaunchFailed() }
                }
            }
            is CloneState.Done -> {
                title.setText(R.string.result_ready)
                buttons.forEach { it.visibility = View.VISIBLE; it.isEnabled = true }
                // Task 2: Open + retry + hint derive from launch ground truth and the blocker.
                val openViews = openActionViews(vm.cloneLaunchState, state.installBlockedBy)
                findViewById<Button>(R.id.btn_install).visibility = openViews.install
                findViewById<Button>(R.id.btn_open).visibility = openViews.open
                findViewById<TextView>(R.id.txt_result_open_hint).visibility = openViews.noLauncherHint
                // B6: an export pick in flight keeps its control disabled until the callback.
                findViewById<Button>(R.id.btn_export).isEnabled = !vm.exportInFlight
                // A10: additive "(verified installed)" suffix; the 42 err_* strings are untouched.
                artifactView.text = doneArtifactLine(
                    artifactLine(state.artifact),
                    state.installReconciled,
                    getString(R.string.install_verified),
                )
                // A7/R3-6: a storage failure keeps Done and surfaces its typed code; the
                // install blocker renders on its own line so neither hides the other.
                val (installCode, storageCode) = doneBlockCodes(state.installBlockedBy, vm.storageError)
                installCode?.let {
                    block.text = installBlockText(it, state.installBlockDetail, ::codeText)
                    block.visibility = View.VISIBLE
                }
                storageCode?.let { storage.text = codeText(it); storage.visibility = View.VISIBLE }
                if (vm.runLogs.isNotEmpty()) bindResultRunLog()
            }
            is CloneState.Failed -> {
                title.setText(R.string.result_failed)
                buttons.forEach { it.visibility = View.GONE }
                artifactView.text = ""
                block.text = failedBlockText(state.code, state.member, state.detail, ::codeText)
                block.visibility = View.VISIBLE
                if (vm.runLogs.isNotEmpty()) bindResultRunLog()
            }
            else -> Unit
        }
    }

    /** Task 8: the ONLY getIdentifier site; a missing resource maps to null so the pure fallback applies. */
    private fun lookupErrorId(name: String): Int? =
        resources.getIdentifier(name, "string", packageName).takeIf { it != 0 }

    private fun artifactLine(artifact: CloneArtifact): String = when (artifact) {
        is CloneArtifact.SingleApk -> artifact.file.path
        is CloneArtifact.ApksArchive -> getString(R.string.apks_line, artifact.file.path, artifact.members.size)
    }

    /** One history entry path for the dock and recent strip rows. */
    private fun openHistory() {
        vm.showHistory = true
        vm.loadHistory()
    }

    /** D4: landing recent strip = up to three inflated row_recent bindings from loaded rows. */
    private fun renderLanding() {
        val strip = findViewById<LinearLayout>(R.id.strip_recent)
        strip.removeAllViews()
        strip.visibility = recentStripVisibility(vm.recentEntries)
        for (row in vm.recentEntries.take(CloneViewModel.RECENT_ENTRY_CAP)) {
            val item = layoutInflater.inflate(R.layout.row_recent, strip, false)
            val label = row.displayLabel +
                (row.sourceVersionCode?.let { getString(R.string.history_subtitle_version, it) } ?: "")
            item.findViewById<TextView>(R.id.txt_recent_label).text = label
            item.findViewById<TextView>(R.id.txt_recent_status).text = historyStatusText(this, row.status)
            val pm = packageManager
            item.findViewById<ImageView>(R.id.img_recent_icon).setImageDrawable(
                runCatching { pm.getApplicationIcon(row.entry.originalPackage) }
                    .getOrElse { pm.defaultActivityIcon },
            )
            item.setOnClickListener { openHistory() }
            strip.addView(item)
        }
    }

    /** D16: the dock never re-inflates, so its four routes bind once in wireShell(). */
    private fun wireLanding() {
        findViewById<Button>(R.id.btn_clone_file).setOnClickListener { vm.pickApkFile() }
    }

    /**
     * D17a: ONE rule for all four dock taps. While history is shown it closes first
     * and only then does the target apply; dock HISTORY short-circuits when history
     * is already shown, so a second tap never triggers a redundant loadHistory().
     */
    private fun wireDock() {
        fun route(target: HomeScreen?) { // null = dock HISTORY
            val historyShown = vm.shouldShowHistory(vm.state)
            if (target == null) {
                if (!historyShown) openHistory()
                return
            }
            if (historyShown) vm.closeHistory()
            vm.homeScreen = target
        }

        findViewById<View>(R.id.dock_home).setOnClickListener { route(HomeScreen.LANDING) }
        findViewById<View>(R.id.dock_clone).setOnClickListener { route(HomeScreen.PICKER) }
        findViewById<View>(R.id.dock_history).setOnClickListener { route(null) }
        findViewById<View>(R.id.dock_settings).setOnClickListener { route(HomeScreen.SETTINGS) }
    }

    /**
     * D17: fade the dock to the render target. The cached flag updates first, any
     * in-flight fade is canceled (its stale end re-check dropped), and the new
     * fade's onAnimationEnd re-checks the flag so a render() toggle mid-flight is
     * corrected instead of lost.
     */
    private fun syncDockVisibility(target: Boolean) {
        dockVisible = target
        if (dockOnScreen == target) return // already resting at, or fading toward, it
        dockOnScreen = target
        shellDock.animate().setListener(null).cancel()
        if (target) shellDock.visibility = View.VISIBLE
        shellDock.animate()
            .alpha(if (target) 1f else 0f)
            .setDuration(SHELL_ANIM_MS)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (dockVisible != dockOnScreen) syncDockVisibility(dockVisible)
                    else if (!target) shellDock.visibility = View.GONE
                }
            })
            .start()
    }

    /** D18: pill index and tints follow the render screen; -1 means the dock is hidden. */
    private fun syncDockPill(screen: Int) {
        val index = dockIndexFor(screen)
        val changed = index != dockPillIndex
        dockPillIndex = index
        if (index < 0) return
        tintDockItems(index)
        if (changed) moveDockIndicator(animate = true)
    }

    /**
     * D18: the indicator sits behind the items row, so width = itemsRow.width / 4 and
     * translationX = index * cellWidth. Both are computed POST-layout: the first dock
     * layout still has 0-width cells, and the shell's dock layout listener retries
     * whenever the dock moves or resizes (rotation, IME padding).
     */
    private fun moveDockIndicator(animate: Boolean) {
        val itemsRow = findViewById<View>(R.id.dock_items_row)
        val index = dockPillIndex
        if (index < 0 || itemsRow.width == 0) return
        val cellWidth = itemsRow.width / 4
        val params = shellIndicator.layoutParams
        if (params.width != cellWidth || params.height != itemsRow.height) {
            params.width = cellWidth
            params.height = itemsRow.height
            shellIndicator.layoutParams = params
        }
        val targetX = index * cellWidth
        if (animate) {
            shellIndicator.animate().translationX(targetX.toFloat()).setDuration(SHELL_ANIM_MS).start()
        } else {
            shellIndicator.animate().setListener(null).cancel()
            shellIndicator.translationX = targetX.toFloat()
        }
    }

    /** D18: label and icon tints switch instantly with the selection (the pill slides). */
    private fun tintDockItems(index: Int) {
        val active = resources.getColor(R.color.on_primary_container, theme)
        val inactive = resources.getColor(R.color.on_surface_variant, theme)
        val cells = intArrayOf(R.id.dock_home, R.id.dock_clone, R.id.dock_history, R.id.dock_settings)
        cells.forEachIndexed { position, id ->
            val cell = findViewById<ViewGroup>(id)
            val color = if (position == index) active else inactive
            (cell.getChildAt(0) as? ImageView)?.imageTintList = ColorStateList.valueOf(color)
            (cell.getChildAt(1) as? TextView)?.setTextColor(color)
        }
    }

    /** D14: settings holds the entries promoted out of the deleted overflow menu. */
    private fun wireSettings() {
        findViewById<View>(R.id.settings_output_folder).setOnClickListener { vm.chooseOutputFolder() }
        findViewById<View>(R.id.settings_key_backup).setOnClickListener { KeyBackupDialog.show(this, vm) }
    }

    private fun wirePicker() {
        val search = findViewById<TextInputEditText>(R.id.txt_search_picker)
        // Seed BEFORE attaching listeners so re-entry shows the home model query.
        search.setText(homeModel?.query.orEmpty())
        search.setSelection(search.text?.length ?: 0)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable?) {
                val model = homeModel ?: return
                model.query = text?.toString()?.trim().orEmpty()
                bindHomeList(model)
            }
        })
        val chips = findViewById<ChipGroup>(R.id.chip_group_source)
        chips.check(if (selectedHomeMode == HomeMode.Files) R.id.chip_mode_files else R.id.chip_mode_apps)
        chips.setOnCheckedStateChangeListener { _, checkedIds ->
            applyHomeMode(homeMode(checkedIds.firstOrNull() ?: R.id.chip_mode_apps))
        }
        // File cards launch the same SAF pick as the old pick-file button (all container kinds).
        for (id in listOf(R.id.card_apk, R.id.card_xapk, R.id.card_apkm, R.id.card_apks)) {
            findViewById<View>(id).setOnClickListener { vm.pickApkFile() }
        }
        val list = findViewById<ListView>(R.id.list_apps)
        // Reuse the held adapter so its lazy icon cache survives screen swaps.
        val adapter = homeAdapter ?: HomeAppsAdapter(this).also { homeAdapter = it }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            val entry = homeModel?.select(position) ?: return@setOnItemClickListener
            vm.chooseInstalled(entry)
        }
        applyHomeMode(selectedHomeMode)
        refreshHomeApps()
    }

    private fun applyHomeMode(mode: HomeMode) {
        selectedHomeMode = mode
        val apps = mode == HomeMode.Apps
        findViewById<View>(R.id.group_file_cards)?.visibility = if (apps) View.GONE else View.VISIBLE
        findViewById<View>(R.id.list_apps)?.visibility = if (apps) View.VISIBLE else View.GONE
        if (!apps) findViewById<View>(R.id.txt_picker_empty)?.visibility = View.GONE
        else bindHomeList(homeModel)
    }

    private fun bindHomeList(model: AppPickerModel?) {
        val visible = model?.visible().orEmpty()
        homeAdapter?.submit(visible)
        val apps = selectedHomeMode == HomeMode.Apps
        val list = findViewById<ListView>(R.id.list_apps) ?: return
        list.visibility = if (apps && visible.isNotEmpty()) View.VISIBLE else View.GONE
        val empty = findViewById<TextView>(R.id.txt_picker_empty) ?: return
        empty.text = getString(
            if (!model?.query.isNullOrBlank()) R.string.picker_empty else R.string.picker_empty_apps,
        )
        empty.visibility = if (apps && homeLoaded && visible.isEmpty()) View.VISIBLE else View.GONE
    }

    /** Off-main re-query via the VM io seam; rebuilds the model preserving query + selection. */
    private fun refreshHomeApps() {
        lifecycleScope.launch {
            val entries = withContext(vm.ioDispatcher) { vm.launchablePackages() }
            if (!homeRefreshActive(currentScreen)) return@launch
            val refreshed = refreshedHomeModel(homeModel, entries)
            homeModel = refreshed
            homeLoaded = true
            bindHomeList(refreshed)
        }
    }
}

/**
 * The ONE process-scoped install chain. A3: its probe and sinks hold only the
 * application context / main looper, so a destroyed Activity is never retained,
 * and recreation never registers a second status receiver.
 */
internal object AppInstallChain {
    @Volatile private var adapter: InstallAdapter? = null

    fun get(appContext: Context): InstallAdapter = adapter ?: synchronized(this) {
        adapter ?: build(appContext.applicationContext).also { adapter = it }
    }

    private fun build(appContext: Context): InstallAdapter = PreflightInstallAdapter(
        InstallPreflight(),
        { members, clonePackage -> preflightProbe(appContext, members, clonePackage) },
        AndroidInstallAdapter(appContext),
        PreflightSinks::offMain,
        PreflightSinks::onMain,
    )
}

/** A3: app-scoped preflight sinks; neither captures an Activity. */
private object PreflightSinks {
    private val main = Handler(Looper.getMainLooper())

    fun offMain(runnable: Runnable) {
        Thread(runnable, "install-preflight").apply { isDaemon = true }.start()
    }

    fun onMain(runnable: Runnable) {
        main.post(runnable)
    }
}

/**
 * Platform probe for PreflightInstallAdapter: base-member facts (T2
 * MemberInspector over the built members), free data bytes, and the
 * installed clone's version/signer match. A null probe (unreadable members)
 * fails closed in the adapter as a typed INPUT_UNREADABLE blocker.
 */
internal fun preflightProbe(context: Context, members: List<File>, clonePackage: String): PreflightProbe? = runCatching {
    // B5: EVERY platform surprise (empty signing history, a throwing PM stub,
    // StatFs) maps to the null probe the adapter types as INPUT_UNREADABLE;
    // nothing may kill the probe thread and leave InstallPending stuck.
    val inspector = MemberInspector()
    val base: MemberFacts? = try {
        members.asSequence().map { inspector.inspect(it) }.firstOrNull { it.splitName == null }
    } catch (e: CloneException) {
        null // the session's platform parse will type the real failure
    }
    probeFrom(
        base = base,
        deviceApi = Build.VERSION.SDK_INT,
        freeBytes = android.os.StatFs(android.os.Environment.getDataDirectory().path).availableBytes,
        installed = platformInstalledFacts(context, clonePackage),
    )
}.getOrNull()

/** B5/A6: installed facts for the preflight probe; null when the package is absent. */
internal fun platformInstalledFacts(context: Context, clonePackage: String): InstalledFacts? {
    val facts: InstalledPackageFacts = installedPackageFacts(context.packageManager, clonePackage) ?: return null
    return InstalledFacts(facts.versionCode, facts.signerKeyId, facts.hasMultipleSigners)
}

/**
 * The ONLY install launch path from render: returns the pending sender when a
 * not-yet-consumed InstallPending carries one, else null. Render never calls
 * installActionCompleted(); completion comes only from adapter outcomes
 * (onResult) and the launcher result.
 */
internal fun installLaunchAction(state: CloneState, consumed: Boolean): android.content.IntentSender? =
    if (state is CloneState.InstallPending && !consumed) state.intentSender else null

/** Task 10: inline form error text (mirrors R.string.invalid_package). */
internal const val INVALID_PACKAGE_MESSAGE =
    "Package must look like com.example.app (lowercase labels, digits, underscores)."

/** Task 10: pure inline validation; null means the clone package passes [validator]. */
internal fun formValidationMessage(pkg: String, validator: (String) -> Boolean): String? =
    if (validator(pkg.trim())) null else INVALID_PACKAGE_MESSAGE

/** Task 5: the install spinner shows ONLY in InstallPending; renderResult's single write goes through this. */
internal fun installProgressVisible(state: CloneState): Boolean = state is CloneState.InstallPending

/** Task 5: banner container attr by state (0 = transparent/absent); Done/Failed only. */
internal fun resultBannerColor(state: CloneState): Int = when (state) {
    is CloneState.Done -> com.google.android.material.R.attr.colorPrimaryContainer
    is CloneState.Failed -> com.google.android.material.R.attr.colorErrorContainer
    else -> 0
}

/** Task 2: result Open CTA visibilities (open, install, noLauncherHint); applied ONLY in renderResult's Done branch. */
internal data class OpenActionViews(val open: Int, val install: Int, val noLauncherHint: Int)

/** Task 2: a blocked install never loses the Install retry control (council beta). */
internal fun openActionViews(launch: CloneLaunchState, blockedBy: ErrorCode? = null): OpenActionViews = when {
    launch == CloneLaunchState.LAUNCHABLE && blockedBy == null ->
        OpenActionViews(View.VISIBLE, View.GONE, View.GONE)
    launch == CloneLaunchState.LAUNCHABLE ->
        OpenActionViews(View.VISIBLE, View.VISIBLE, View.GONE)
    launch == CloneLaunchState.INSTALLED_UNLAUNCHABLE ->
        OpenActionViews(View.GONE, View.VISIBLE, View.VISIBLE)
    else -> OpenActionViews(View.GONE, View.VISIBLE, View.GONE)
}

/** B5: installed-clone facts; [signerKeyId] null = unknown (empty history / multiple signers). */
internal data class InstalledFacts(val versionCode: Long?, val signerKeyId: String?, val hasMultipleSigners: Boolean)

/**
 * B5: pure probe assembly from already-gathered platform facts (JVM-testable).
 * A null [base] fails closed as the null probe; an absent package is a normal
 * probe with unknown signer/version.
 */
internal fun probeFrom(base: MemberFacts?, deviceApi: Int, freeBytes: Long, installed: InstalledFacts?): PreflightProbe? {
    val facts = base ?: return null
    val signerMatches = installed?.takeUnless { it.hasMultipleSigners }?.signerKeyId?.let { it == facts.signerCertSha256 }
    return PreflightProbe(
        facts = facts,
        deviceApi = deviceApi,
        freeBytes = freeBytes,
        installedSignerMatches = signerMatches,
        installedVersionCode = installed?.versionCode,
        newVersionCode = facts.versionCode,
        revisions = null, // the installed revisionCode is not publicly readable
    )
}

/** B1: unique per-run scratch under the cache dir; UUID names keep overlapping runs disjoint. */
internal fun newRunDir(cacheDir: File): File =
    File(cacheDir, "pipeline-run-" + UUID.randomUUID()).apply { mkdirs() }

/**
 * Task 8: user-facing text for [codeName] via its `err_<CODE>` resource.
 * A missing id (null or 0) degrades to the code name itself; [resolve]
 * (production `getString`) is never called with 0.
 */
internal fun errorCodeText(codeName: String, lookup: (String) -> Int?, resolve: (Int) -> String): String {
    val id = lookup("err_$codeName")
    return if (id == null || id == 0) codeName else resolve(id)
}

/** Task 1: pure activity-result routing; every result code maps to exactly one route. */
internal enum class RequestRoute { Install, KeyBackup, OutputTree, Export, PickApk, ReinstallConfirm, Unknown }

internal fun requestRoute(code: Int): RequestRoute = when (code) {
    MainActivity.installRequestCode -> RequestRoute.Install
    AndroidKeyBackupManager.REQUEST_PICK_BACKUP -> RequestRoute.KeyBackup
    AndroidOutputStore.REQUEST_TREE -> RequestRoute.OutputTree
    AndroidOutputStore.REQUEST_EXPORT -> RequestRoute.Export
    SafSourceAdapter.REQUEST_PICK_APK -> RequestRoute.PickApk
    MainActivity.reinstallRequestCode -> RequestRoute.ReinstallConfirm
    else -> RequestRoute.Unknown
}

/** v1.6: Idle home layout; PICKER is screen_picker, SETTINGS is screen_settings. */
internal fun homeScreenLayout(homeScreen: HomeScreen): Int = when (homeScreen) {
    HomeScreen.LANDING -> R.layout.screen_home
    HomeScreen.PICKER -> R.layout.screen_picker
    HomeScreen.SETTINGS -> R.layout.screen_settings
}

/** D17: the dock shows on the four dock screens; form/result are modal flow screens. */
internal fun dockVisibleFor(screen: Int): Boolean = when (screen) {
    R.layout.screen_home,
    R.layout.screen_picker,
    R.layout.screen_history,
    R.layout.screen_settings,
    -> true

    else -> false
}

/** D18: pill mapping HOME/CLONE/HISTORY/SETTINGS; -1 while the dock is hidden. */
internal fun dockIndexFor(screen: Int): Int = when (screen) {
    R.layout.screen_home -> 0
    R.layout.screen_picker -> 1
    R.layout.screen_history -> 2
    R.layout.screen_settings -> 3
    else -> -1
}

/** v1.6: both home screens refresh their listings on resume. */
internal fun homeRefreshActive(screen: Int): Boolean =
    screen == R.layout.screen_home || screen == R.layout.screen_picker

/** v1.7 Task 4: history rows reload on resume only while the history screen shows. */
internal fun historyReloadActive(screen: Int): Boolean = screen == R.layout.screen_history

/** v1.6 Task 2 (D4): recent strip is hidden when the loaded history list is empty. */
internal fun recentStripVisibility(rows: List<HistoryRowModel>): Int =
    if (rows.isEmpty()) View.GONE else View.VISIBLE

/** Task 9: home source mode chosen by the chip group. */
internal enum class HomeMode { Apps, Files }

/** v1.6: back priority is history, then picker or settings back to landing. */
internal enum class HomeBackAction { HistoryBack, PickerBack, SettingsBack, Default }

internal fun homeMode(chipId: Int): HomeMode =
    if (chipId == R.id.chip_mode_files) HomeMode.Files else HomeMode.Apps

internal fun homeBackAction(historyShown: Boolean, homeScreen: HomeScreen): HomeBackAction = when {
    historyShown -> HomeBackAction.HistoryBack
    homeScreen == HomeScreen.PICKER -> HomeBackAction.PickerBack
    homeScreen == HomeScreen.SETTINGS -> HomeBackAction.SettingsBack
    else -> HomeBackAction.Default
}

/** Task 9: rebuild the picker model from a fresh query, preserving the current query. */
internal fun refreshedHomeModel(previous: AppPickerModel?, entries: List<AppEntry>): AppPickerModel =
    AppPickerModel(entries).apply { query = previous?.query.orEmpty() }

/**
 * Task 9: inline home app rows. Preserves the deleted dialog RowAdapter pattern:
 * rows inflate lazily per position and icons load lazily, cached per package.
 */
internal class HomeAppsAdapter(private val context: Context) : BaseAdapter() {
    private var items: List<AppEntry> = emptyList()
    private val icons = mutableMapOf<String, Drawable>()

    fun submit(newItems: List<AppEntry>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): AppEntry = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.row_installed_app, parent, false)
        val entry = items[position]
        view.findViewById<TextView>(R.id.txt_app_label).text = entry.label
        view.findViewById<TextView>(R.id.txt_app_subtitle).text = entry.versionName?.let {
            context.getString(R.string.app_subtitle_versioned, entry.packageName, it)
        } ?: entry.packageName
        view.findViewById<View>(R.id.txt_app_split_badge).visibility =
            if (entry.isSplit) View.VISIBLE else View.GONE
        view.findViewById<ImageView>(R.id.img_app_icon).apply {
            if (background == null) {
                background = GradientDrawable().apply {
                    cornerRadius = 8 * context.resources.displayMetrics.density
                    setColor(MaterialColors.getColor(view, com.google.android.material.R.attr.colorSurfaceContainer))
                }
            }
            setImageDrawable(iconFor(entry.packageName))
        }
        return view
    }

    private fun iconFor(packageName: String): Drawable {
        icons[packageName]?.let { return it }
        val pm = context.packageManager
        val drawable = runCatching { pm.getApplicationIcon(packageName) }
            .getOrElse { pm.defaultActivityIcon }
        icons[packageName] = drawable
        return drawable
    }
}
