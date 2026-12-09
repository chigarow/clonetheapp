package com.clonetheapp.ui

import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import com.clonetheapp.R
import com.clonetheapp.adapters.AndroidInstallAdapter
import com.clonetheapp.adapters.AndroidKeyBackupManager
import com.clonetheapp.adapters.AndroidOutputStore
import com.clonetheapp.adapters.PackageInstalledAppsAdapter
import com.clonetheapp.adapters.SafSourceAdapter
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.container.DeviceProfile
import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.container.MemberInspector
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.keys.CloneKeyHandle
import com.clonetheapp.core.keys.CloneKeyStore
import com.clonetheapp.core.pipeline.ClonePipeline
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.preflight.InstallPreflight
import com.clonetheapp.preflight.PreflightInstallAdapter
import com.clonetheapp.preflight.PreflightProbe
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.PackageNameValidator
import com.clonetheapp.domain.SourceSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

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
    private val realSaf by lazy {
        SafSourceAdapter(
            this,
            DeviceProfile(Build.SUPPORTED_ABIS.toList(), Build.VERSION.SDK_INT, resources.displayMetrics.densityDpi),
        )
    }
    private val realInstalled by lazy { PackageInstalledAppsAdapter(applicationContext) }
    private val realInstall by lazy { AndroidInstallAdapter(applicationContext) }
    private val output by lazy { AndroidOutputStore(this) }
    private val keys by lazy { AndroidKeyBackupManager(this) }
    private val installAdapter by lazy {
        PreflightInstallAdapter(InstallPreflight(), ::preflightProbe, realInstall, ::runOffMain) { runOnMain(it) }
    }

    // The pipeline source decided by the shell: a staged SAF pick wins over the
    // chosen installed app, which is race-checked-captured at run time.
    // @Volatile: the pick delivery now binds these from the VM's io worker (F2, round 2).
    @Volatile private var pipelineSource: ApkSource? = null
    @Volatile private var pipelineInstalledPkg: String? = null

    private val pipeline = ClonePipeline(keyStore = { CloneKeyStore.loadOrCreate(keysDir()) })

    // ponytail: the pipeline exposes no progress callback; wiring reports one
    // stage boundary before the run. Upgrade = a progress seam in ClonePipeline.
    private val realRun: suspend (CloneSpec, onProgress: (String, Int) -> Unit) -> CloneArtifact = { spec, onProgress ->
        withContext(Dispatchers.Default) {
            onProgress(getString(R.string.stage_cloning), 15)
            // B1: every run owns a unique scratch dir; two runs can never overwrite
            // each other's staged members. The dir dies with the run (any terminal).
            val scratch = newRunDir(cacheDir)
            try {
                val source = pipelineSource
                    ?: pipelineInstalledPkg?.let { pkg -> realInstalled.captureInstalled(pkg, scratch) }
                    ?: throw CloneException(ErrorCode.INPUT_UNREADABLE, member = "source", detail = "no clone source picked")
                pipeline.run(
                    source,
                    spec,
                    scratch,
                    output.clonesDir(),
                    DeviceProfile(Build.SUPPORTED_ABIS.toList(), Build.VERSION.SDK_INT, resources.displayMetrics.densityDpi),
                )
            } finally {
                scratch.deleteRecursively()
            }
        }
    }

    private lateinit var vm: CloneViewModel
    private var currentScreen = 0
    private var boundSummary: SourceSummary? = null
    private var launchedInstallAction = false

    private val installRequestCode = 4001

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
        )
        // B1: a recreated Activity adopts the live VM (state + running pipeline +
        // pending install survive) and rebinds the Activity-bound seams to itself.
        if (retained != null) retained.rebind(realSaf, output, realRun)
        bindSinks()
        render()
    }

    @Suppress("DEPRECATION")
    override fun onRetainCustomNonConfigurationInstance(): Any = vm

    private fun bindSinks() {
        vm.onUpdate = { runOnUiThread { render() } }
        // The VM marshals this to main; the store fires it from the io worker.
        vm.onOutputRevoked = { AndroidOutputStore.revokedPrompt(this, output) }
        // Round 2, F2 + round 4, A3: the delivered pick binds ITS OWN staged file; no shared adapter state.
        vm.onFilePicked = { staged ->
            pipelineSource = ApkSource.FileSource(staged)
            pipelineInstalledPkg = null
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            AndroidKeyBackupManager.REQUEST_PICK_BACKUP -> keys.onPicked(data?.data)
            AndroidOutputStore.REQUEST_EXPORT -> output.onExportPicked(data?.data)
            AndroidOutputStore.REQUEST_TREE -> output.onTreePicked(data?.data)
            SafSourceAdapter.REQUEST_PICK_APK -> {
                // F2 (round 2): only routing here; staging + mining run on the VM's io dispatcher.
                vm.onPickDelivered(data?.data)
            }
            // Install sender result (OK/cancel) carries NO install truth: the
            // typed outcome comes only from the adapter's status callback (T12).
        }
    }

    private fun keysDir(): File = File(applicationContext.filesDir, "keys")

    private fun runOffMain(runnable: Runnable) {
        Thread(runnable, "install-preflight").apply { isDaemon = true }.start()
    }

    private fun runOnMain(runnable: Runnable) {
        runOnUiThread(runnable)
    }

    /**
     * Platform probe for PreflightInstallAdapter: base-member facts (T2
     * MemberInspector over the built members), free data bytes, and the
     * installed clone's version/signer match. A null probe (unreadable members)
     * fails closed in the adapter as a typed INPUT_UNREADABLE blocker.
     */
    private fun preflightProbe(members: List<File>, clonePackage: String): PreflightProbe? = runCatching {
        // B5: EVERY platform surprise (empty signing history, a throwing PM stub,
        // StatFs) maps to the null probe the adapter types as INPUT_UNREADABLE;
        // nothing may kill the probe thread and leave InstallPending stuck.
        val inspector = MemberInspector()
        val base = try {
            members.asSequence().map { inspector.inspect(it) }.firstOrNull { it.splitName == null }
        } catch (e: CloneException) {
            null // the session's platform parse will type the real failure
        }
        probeFrom(
            base = base,
            deviceApi = Build.VERSION.SDK_INT,
            freeBytes = android.os.StatFs(android.os.Environment.getDataDirectory().path).availableBytes,
            installed = installedFacts(clonePackage),
        )
    }.getOrNull()

    /** The installed clone's version/signer facts; null when the package is absent. */
    private fun installedFacts(clonePackage: String): InstalledFacts? = try {
        val pm = packageManager
        val info = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(clonePackage, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(clonePackage, PackageManager.GET_SIGNATURES)
        }
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        if (Build.VERSION.SDK_INT >= 28) {
            val signing = info.signingInfo
            InstalledFacts(
                versionCode = versionCode,
                signerKeyId = if (signing == null || signing.hasMultipleSigners()) {
                    null
                } else {
                    // B5: an empty history is "unknown", never an index crash.
                    signing.signingCertificateHistory.firstOrNull()?.let(::certKeyId)
                },
                hasMultipleSigners = signing?.hasMultipleSigners() ?: false,
            )
        } else {
            @Suppress("DEPRECATION")
            InstalledFacts(versionCode, info.signatures?.firstOrNull()?.let(::certKeyId), hasMultipleSigners = false)
        }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun certKeyId(signature: android.content.pm.Signature): String? = try {
        CloneKeyHandle.keyId(
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(signature.toByteArray())) as X509Certificate,
        )
    } catch (e: Exception) {
        null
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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + maxOf(bars.bottom, ime.bottom),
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
                // B6: an export pick in flight keeps its control disabled until the callback.
                findViewById<Button>(R.id.btn_export).isEnabled = !vm.exportInFlight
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
        InstalledAppPicker(this, vm.listInstalled()) { entry ->
            pipelineInstalledPkg = entry.packageName
            pipelineSource = null
            vm.chooseInstalled(entry)
        }.show()
    }

    private fun showOverflow(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(getString(R.string.key_backup)).setOnMenuItemClickListener {
                KeyBackupDialog.show(this@MainActivity, keys)
                true
            }
            // Council B3: first-use output-folder affordance, mirroring the key-backup entry.
            menu.add(getString(R.string.output_folder)).setOnMenuItemClickListener {
                vm.chooseOutputFolder()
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
    File(cacheDir, "pipeline-run-" + java.util.UUID.randomUUID()).apply { mkdirs() }

private fun CloneArtifact.outermostFile(): File = when (this) {
    is CloneArtifact.SingleApk -> file
    is CloneArtifact.ApksArchive -> file
}
