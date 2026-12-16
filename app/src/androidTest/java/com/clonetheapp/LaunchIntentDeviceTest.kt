package com.clonetheapp

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import com.clonetheapp.adapters.PackageInstalledAppsAdapter

/**
 * Device test FILE (T13-style bare framework pattern, no androidx.test):
 * CloneInstrumentationRunner invokes each `run*` method with the instrumentation
 * and target context. Task 6 gate for the v1.7 launch seam: the real PM answers
 * for this app (which HAS a LAUNCHER activity) and for an absent package.
 */
class LaunchIntentDeviceTest {

    private fun check(name: String, ok: Boolean) {
        if (!ok) throw AssertionError("FAILED: $name")
    }

    /**
     * Ground truth behind the Open control: clonetheapp itself resolves to a
     * real Intent carrying FLAG_ACTIVITY_NEW_TASK; a package that does not
     * exist resolves to null (never a throw across the seam).
     */
    fun runLaunchIntentResolvesLauncherAndFlags(runner: Instrumentation, target: Context) {
        val adapter = PackageInstalledAppsAdapter(target)
        val intent = adapter.launchIntent(target.packageName)
        check("own package launch intent is non-null", intent != null)
        check("launch intent is an Intent", intent is Intent)
        check(
            "launch intent carries FLAG_ACTIVITY_NEW_TASK",
            (intent as Intent).flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0
        )
        check(
            "absent package launch intent is null",
            adapter.launchIntent("com.clonetheapp.does.not.exist") == null
        )
    }
}
