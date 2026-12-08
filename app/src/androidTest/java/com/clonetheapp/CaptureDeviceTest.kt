package com.clonetheapp

import android.app.Instrumentation
import android.content.Context
import com.clonetheapp.adapters.PackageInstalledAppsAdapter
import com.clonetheapp.core.container.MemberInspector
import java.io.File

/**
 * Device test FILE (executed in T13). Bare framework pattern (no androidx.test,
 * see InstallAdapterDeviceTest): T13's CloneInstrumentationRunner invokes each
 * `run*` method with the instrumentation and target context.
 */
class CaptureDeviceTest {

    private fun check(name: String, ok: Boolean) {
        if (!ok) throw AssertionError("FAILED: $name")
    }

    /**
     * Capture of a real installed package: base + splits copied into the work
     * dir, post-copy re-stat passes (source did not change mid-copy), and the
     * copied base parses with the T2 MemberInspector.
     */
    fun runCaptureInstalledCopiesAndRestats(instrumentation: Instrumentation, context: Context) {
        val adapter = PackageInstalledAppsAdapter(context)
        val entries = adapter.listInstalled()
        check("QUERY_ALL_PACKAGES lists launcher packages", entries.isNotEmpty())
        // The app itself is always present as an installed package target for capture.
        val source = adapter.captureInstalled(context.packageName, File(context.cacheDir, "capture-test")) as com.clonetheapp.core.container.ApkSource.InstalledAppSource
        check("captured members are non-empty", source.files.isNotEmpty())
        check("capture keeps the source package name", source.packageName == context.packageName)
        val inspector = MemberInspector()
        val facts = inspector.inspect(source.files[0])
        check("captured base parses", facts.packageName == context.packageName)
        check("captured base carries a signer key id", facts.signerCertSha256?.length ?: 0 >= 8)
    }
}
