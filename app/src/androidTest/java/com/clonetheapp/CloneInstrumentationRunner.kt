package com.clonetheapp

import android.app.Instrumentation
import android.os.Bundle

/**
 * Owned instrumentation runner (T13): a bare android.app.Instrumentation with
 * NO AndroidX test runner and no extra dependencies. onCreate calls start(),
 * which spawns the framework's "InstrumentationThread"; the thread enters
 * [onStart], where the suite runs OFF MAIN and [finish] reports the results.
 *
 * That off-main invocation is the pinned contract the device tests rely on:
 * AndroidInstallAdapter marshals outcomes to the main looper, so calling the
 * run* methods on main would deadlock InstallAdapterDeviceTest's
 * instrumentationMain. Each test throws AssertionError on failure and returns
 * normally on success.
 */
class CloneInstrumentationRunner : Instrumentation() {

    private class Case(val name: String, val run: () -> Unit)

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val runner = this
        val target = targetContext
        val cases = listOf(
            Case("KeyProviderDeviceTest.runKeyRoundTrip") {
                KeyProviderDeviceTest().runKeyRoundTrip(runner, target)
            },
            Case("CaptureDeviceTest.runCaptureInstalledCopiesAndRestats") {
                CaptureDeviceTest().runCaptureInstalledCopiesAndRestats(runner, target)
            },
            Case("InstallAdapterDeviceTest.runPendingUserActionAndRefresh") {
                InstallAdapterDeviceTest().runPendingUserActionAndRefresh(runner, target)
            },
            Case("InstallAdapterDeviceTest.runFailureMappingIsTyped") {
                InstallAdapterDeviceTest().runFailureMappingIsTyped(runner, target)
            },
            Case("LaunchIntentDeviceTest.runLaunchIntentResolvesLauncherAndFlags") {
                LaunchIntentDeviceTest().runLaunchIntentResolvesLauncherAndFlags(runner, target)
            },
        )
        val stream = StringBuilder("clonetheapp device gate: ${cases.size} tests\n")
        var failures = 0
        for (case in cases) {
            println("CloneInstrumentationRunner: START ${case.name}")
            try {
                case.run()
                stream.append("PASS ${case.name}\n")
                println("CloneInstrumentationRunner: PASS ${case.name}")
            } catch (t: Throwable) {
                failures++
                stream.append("FAIL ${case.name}\n${t.stackTraceToString()}\n")
                println("CloneInstrumentationRunner: FAIL ${case.name}: $t")
            }
        }
        val results = Bundle()
        results.putString("stream", stream.toString())
        results.putInt("numtests", cases.size)
        results.putInt("failures", failures)
        finish(if (failures == 0) 0 else -1, results)
    }
}
