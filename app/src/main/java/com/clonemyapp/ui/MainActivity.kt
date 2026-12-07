package com.clonemyapp.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import com.clonemyapp.R
import com.clonemyapp.adapters.AppEntry
import com.clonemyapp.adapters.InstallAdapter
import com.clonemyapp.adapters.InstallIntent
import com.clonemyapp.adapters.InstallOutcome
import com.clonemyapp.adapters.InstalledAppsAdapter
import com.clonemyapp.adapters.KeyBackupManager
import com.clonemyapp.adapters.OutputStore
import com.clonemyapp.adapters.SafAdapter
import com.clonemyapp.core.container.CloneArtifact
import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.pipeline.CloneSpec
import com.clonemyapp.domain.CloneState
import com.clonemyapp.domain.PackageNameValidator
import com.clonemyapp.domain.SourceSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Dark XML-Views shell. Renders one pinned screen per state family: sources
 * (Idle), form (SourceReady/FormConfirmed/Running), result (InstallPending/
 * Done/Failed). Adapters are fakes until Task 12 wires the real ones.
 */
class MainActivity : Activity() {

    private val fakeSaf = object : SafAdapter {
        override fun openApk(onPicked: (SourceSummary) -> Unit) {
            onPicked(SourceSummary("com.example.golden", "Golden", resolvedLabel = "Golden"))
        }
    }

    private val fakeInstalled = object : InstalledAppsAdapter {
        override fun listInstalled() = listOf(
            AppEntry("Golden", "com.example.golden", isSplit = false, versionName = "1.0"),
            AppEntry("Gallery", "com.example.gallery", isSplit = true, versionName = "2.3"),
        )
    }

    private val fakeInstall = object : InstallAdapter {
        var outcome: InstallOutcome = InstallOutcome.Success
        override fun install(
            members: List<File>,
            clonePackage: String,
            intent: InstallIntent,
            onResult: (InstallOutcome) -> Unit,
        ) = onResult(outcome)
    }

    private val fakeOutput = object : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(artifact.outermostFile())
        override fun export(artifact: CloneArtifact, onResult: (Result<Unit>) -> Unit) {
            onResult(Result.success(Unit))
        }
    }

    private val fakeKeys = object : KeyBackupManager {
        override fun export(passphrase: String, onResult: (Result<Unit>) -> Unit) = onResult(Result.success(Unit))
        override fun import(passphrase: String, onResult: (Result<Unit>) -> Unit) = onResult(Result.success(Unit))
    }

    // ponytail: fake pipeline with coarse stage reports until T12 wires ClonePipeline.run.
    private val fakeRun: suspend (CloneSpec, onProgress: (String, Int) -> Unit) -> CloneArtifact =
        { spec, onProgress ->
        withContext(Dispatchers.Default) {
            onProgress("Reading source", 20)
            delay(400)
            onProgress("Signing", 70)
            delay(300)
            CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
        }
    }

    private lateinit var vm: CloneViewModel
    private var currentScreen = 0
    private var boundSummary: SourceSummary? = null
    private var launchedInstallAction = false

    private val installRequestCode = 4001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm = CloneViewModel(
            saf = fakeSaf,
            installedApps = fakeInstalled,
            installAdapter = fakeInstall,
            output = fakeOutput,
            runPipeline = fakeRun,
        )
        vm.onUpdate = { runOnUiThread { render() } }
        render()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == installRequestCode) vm.installActionCompleted()
    }

    private fun screenFor(state: CloneState): Int = when (state) {
        is CloneState.Idle -> R.layout.screen_sources
        is CloneState.SourceReady, is CloneState.FormConfirmed, is CloneState.Running -> R.layout.screen_form
        is CloneState.InstallPending, is CloneState.Done, is CloneState.Failed -> R.layout.screen_result
    }

    private fun render() {
        val state = vm.state
        val screen = screenFor(state)
        if (screen != currentScreen) {
            // FIX 4: any screen change drops the form binding, so re-picking the same
            // source (or an installed set that changed in between) rebinds suggestions.
            boundSummary = null
            currentScreen = screen
            setContentView(screen)
            wire(screen)
        }
        if (vm.state !is CloneState.InstallPending) launchedInstallAction = false
        when (screen) {
            R.layout.screen_sources -> Unit
            R.layout.screen_form -> renderForm(state)
            else -> renderResult(state)
        }
        if (vm.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun wire(screen: Int) {
        when (screen) {
            R.layout.screen_sources -> {
                findViewById<Button>(R.id.btn_pick_file).setOnClickListener { vm.pickApkFile() }
                findViewById<Button>(R.id.btn_choose_app).setOnClickListener { showInstalledApps() }
                findViewById<View>(R.id.btn_overflow).setOnClickListener { anchor -> showOverflow(anchor) }
            }
            R.layout.screen_form -> {
                findViewById<Button>(R.id.btn_confirm).setOnClickListener { confirmForm() }
                findViewById<Button>(R.id.btn_cancel).setOnClickListener { vm.cancel() }
                findViewById<Button>(R.id.btn_cancel_run).setOnClickListener { vm.cancel() }
            }
            else -> {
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
                if (boundSummary != state.summary) {
                    boundSummary = state.summary
                    findViewById<TextView>(R.id.txt_source_name).text = state.summary.labelBase
                    findViewById<TextView>(R.id.txt_source_pkg).text = state.summary.originalPackage
                    findViewById<EditText>(R.id.edt_package).setText(state.suggestedPackage)
                    findViewById<EditText>(R.id.edt_label).setText(state.suggestedLabel)
                    findViewById<CheckBox>(R.id.chk_keep_label).isChecked = false
                }
            }
            is CloneState.FormConfirmed -> {
                form.visibility = View.GONE
                progress.visibility = View.VISIBLE
                bindProgress(0, getString(R.string.running))
            }
            is CloneState.Running -> {
                form.visibility = View.GONE
                progress.visibility = View.VISIBLE
                bindProgress(state.progressPct, state.stage)
            }
            else -> Unit
        }
    }

    private fun bindProgress(pct: Int, stage: String) {
        findViewById<ProgressBar>(R.id.progress_bar).apply {
            isIndeterminate = false
            max = 100
            progress = pct
        }
        findViewById<TextView>(R.id.txt_stage).text = getString(R.string.stage_line, stage, pct)
    }

    private fun confirmForm() {
        val pkg = findViewById<EditText>(R.id.edt_package).text.toString().trim()
        val label = findViewById<EditText>(R.id.edt_label).text.toString().trim()
        val keep = findViewById<CheckBox>(R.id.chk_keep_label).isChecked
        if (!PackageNameValidator.isValid(pkg)) {
            findViewById<TextView>(R.id.txt_form_error).text = getString(R.string.invalid_package)
            return
        }
        findViewById<TextView>(R.id.txt_form_error).text = ""
        vm.submit(pkg, label, keep)
    }

    private fun renderResult(state: CloneState) {
        val title = findViewById<TextView>(R.id.txt_result_title)
        val block = findViewById<TextView>(R.id.txt_result_block)
        val artifactView = findViewById<TextView>(R.id.txt_result_artifact)
        val installProgress = findViewById<View>(R.id.progress_install)
        val buttons = listOf(R.id.btn_install, R.id.btn_keep, R.id.btn_export).map { findViewById<Button>(it) }
        installProgress.visibility = View.GONE
        block.visibility = View.GONE
        when (state) {
            is CloneState.InstallPending -> {
                title.setText(R.string.installing)
                buttons.forEach { it.visibility = View.VISIBLE; it.isEnabled = false }
                // Completion is outcome-driven only: render may LAUNCH the pending sender,
                // never invent events. A null sender (pre-outcome) just keeps rendering.
                installLaunchAction(vm.state, launchedInstallAction)?.let { sender ->
                    launchedInstallAction = true
                    startIntentSenderForResult(sender, installRequestCode, null, 0, 0, 0)
                }
            }
            is CloneState.Done -> {
                title.setText(R.string.result_ready)
                buttons.forEach { it.visibility = View.VISIBLE; it.isEnabled = true }
                artifactView.text = artifactLine(state.artifact)
                state.installBlockedBy?.let { code ->
                    // ponytail: getIdentifier over a generated 42-entry string map; a
                    // static when-map is only worth it if lint ever flags this site.
                    block.text = getString(resources.getIdentifier("err_${code.name}", "string", packageName))
                    block.visibility = View.VISIBLE
                }
            }
            is CloneState.Failed -> {
                title.setText(R.string.result_failed)
                buttons.forEach { it.visibility = View.GONE }
                artifactView.text = ""
                block.text = listOf(getString(resources.getIdentifier("err_${state.code.name}", "string", packageName)), state.member?.let { "($it)" } ?: "")
                    .joinToString(" ")
                    .trim()
                block.visibility = View.VISIBLE
            }
            else -> Unit
        }
    }

    private fun artifactLine(artifact: CloneArtifact): String = when (artifact) {
        is CloneArtifact.SingleApk -> artifact.file.path
        is CloneArtifact.ApksArchive -> getString(R.string.apks_line, artifact.file.path, artifact.members.size)
    }

    private fun showInstalledApps() {
        val entries = vm.listInstalled()
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_installed)
            .setItems(entries.map { "${it.label} (${it.packageName})" }.toTypedArray()) { _, which ->
                vm.chooseInstalled(entries[which])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showOverflow(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(getString(R.string.key_backup)).setOnMenuItemClickListener {
                KeyBackupDialog.show(this@MainActivity, fakeKeys)
                true
            }
            show()
        }
    }
}

/**
 * The ONLY install launch path from render: returns the pending sender when a
 * not-yet-launched InstallPending carries one, else null. Render never calls
 * installActionCompleted(); completion comes only from adapter outcomes
 * (onResult) and the launcher result.
 */
internal fun installLaunchAction(state: CloneState, alreadyLaunched: Boolean): android.content.IntentSender? =
    if (state is CloneState.InstallPending && !alreadyLaunched) state.intentSender else null

private fun CloneArtifact.outermostFile(): File = when (this) {
    is CloneArtifact.SingleApk -> file
    is CloneArtifact.ApksArchive -> file
}
