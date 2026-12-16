<h1 align="center">clonetheapp</h1>

<p align="center">
  <img src="logo/logo.png" alt="clonetheapp logo" width="128">
</p>

<p align="center"><strong>Clone Android apps on-device, fully offline.</strong></p>

## Screenshots

| | | |
|---|---|---|
| ![Home landing](screenshots/home.png) <br>Home landing | ![App picker, installed apps](screenshots/picker-apps.png) <br>App picker, installed apps | ![App picker, search](screenshots/picker-query.png) <br>App picker, search |
| ![App picker, file cards](screenshots/picker-files.png) <br>App picker, file cards | ![Clone form](screenshots/form.png) <br>Clone form | ![Cloning in progress](screenshots/form-running.png) <br>Cloning in progress |
| ![Clone result](screenshots/clone-flow-result.png) <br>Clone result | ![Result, success](screenshots/result-done.png) <br>Result, success | ![Result, failure](screenshots/result-failed.png) <br>Result, failure |
| ![Installing](screenshots/result-installing.png) <br>Installing | ![Clone history](screenshots/history.png) <br>Clone history | ![History, selection](screenshots/history-selected.png) <br>History, selection |
| ![History, empty state](screenshots/history-empty.png) <br>History, empty state | ![Key backup](screenshots/key-backup.png) <br>Key backup | ![Key backup export](screenshots/key-backup-export.png) <br>Key backup export |
| ![Home, 200% font](screenshots/home-font200.png) <br>Home, 200% font | ![App picker, 200% font](screenshots/picker-font200.png) <br>App picker, 200% font | ![Clone form, 200% font](screenshots/form-font200.png) <br>Clone form, 200% font |
| ![Result, 200% font](screenshots/result-font200.png) <br>Result, 200% font | ![History, 200% font](screenshots/history-font200.png) <br>History, 200% font | ![Key backup, 200% font](screenshots/key-backup-font200.png) <br>Key backup, 200% font |
| ![Home, landscape](screenshots/home-landscape.png) <br>Home, landscape | ![App picker, landscape](screenshots/picker-landscape.png) <br>App picker, landscape | ![Clone form, landscape](screenshots/form-landscape.png) <br>Clone form, landscape |
| ![History, landscape](screenshots/history-landscape.png) <br>History, landscape | ![Result, landscape](screenshots/result-landscape.png) <br>Result, landscape | ![From APK file, system picker](screenshots/saf-entry.png) <br>From APK file, system picker |
| ![Result, Open action](screenshots/result-open.png) <br>Result, Open action | ![Result Open, 200% font](screenshots/result-open-font200.png) <br>Result Open, 200% font | ![Result Open, landscape](screenshots/result-open-landscape.png) <br>Result Open, landscape |
| ![Settings](screenshots/settings.png) <br>Settings | ![History reinstall with Open action](screenshots/history-reinstall-open.png) <br>History reinstall, Open action | |

clonetheapp reads an app's APK or split-APK set, rewrites its manifest identity, rebuilds each member with correct alignment, re-signs everything with a persistent key, and hands you a installable clone under a new package name. No server, no account, no network.

## Features

- **Every common input**: plain APK, XAPK, APKM, flat `.apks`, bundletool `.apks` (variant selection), installed apps (including split installs)
- **Real cloning, not copying**: package name, label (application AND launcher entries), authorities, permissions, task affinity and component names are rewritten through an allowlisted binary-manifest patcher; everything else is preserved byte-for-byte
- **Clone history**: every finished clone is listed with its source, live update state and install outcome, so old clones stay manageable
- **One-touch update**: when a source app updates on the device, its clone is marked in the history screen and reinstalls with one tap, reusing the full pipeline and install preflight
- **Install-ready output**: every member is rebuilt (16 KiB `.so` / 4-byte `resources.arsc` alignment), signed (v2 + v3, plus v1 when needed), and verified before Install, Export or Keep is offered
- **Re-installable exports**: keep or export clones as flat `.apks` archives that reinstall unchanged (and install in [SAI](https://github.com/Aefyr/SAI))
- **Lightweight**: Kotlin + coroutines, Material Components `1.14.0` + AppCompat `1.8.0` with their required AndroidX closure, and AOSP `apksig` + `apkzlib` runtime closures only
- **Home landing and dedicated picker (v1.6)**: the home screen is a landing page with the app name, a hero, Clone an app / From APK file / History actions and the three most recent clones; Clone an app opens a picker that lists launchable apps only with a plain search field (clear button), mode chips and file cards, and system components no longer appear in the list
- **Persistent bottom dock (v1.6)**: Home / Clone / History / Settings live in a persistent bottom dock with an animated selection pill on the landing, picker, history and Settings screens (hidden on the clone form and result); the dock is the chrome on those screens, so their toolbars are title-only with no back arrow, and the Settings screen carries the output folder and key backup entries
- **Post-install Open action (v1.7)**: a primary Open CTA on the result screen after a successful install, and an Open action on the history reinstall snackbar, both launching the clone through the non-rooted launcher intent with `FLAG_ACTIVITY_NEW_TASK`; the CTA hides with an explanatory hint when the clone has no launchable screen, installs stay visible for retry, same-package double taps are debounced while distinct clones open independently, and `onResume` re-syncs installed/launchable ground truth so external uninstalls never leave stale buttons
- **Dark-only Material 3 UI**: v1.6 landing and picker, plus the v1.5 clone-form summary card with auto-suggested names and inline validation, truthful six-step pipeline visualization, tonal result and structured error cards, history rows with status pills for install and update states (plain-text labels when there is nothing to act on), and security-card key backup; verified at 200% font scale and in landscape, and property-checked by five gated Tear models

## How it works

```mermaid
%%{init: {"theme": "base", "themeVariables": {"primaryColor": "#0B0F14", "primaryTextColor": "#E6EDF3", "primaryBorderColor": "#2DD4BE", "lineColor": "#475569"}, "flowchart": {"wrappingWidth": 300}}}%%
flowchart TD
    IN("Input<br/>APK · XAPK · APKM<br/>.apks · installed app") --> READ("Container reader")
    READ --> VALID("ApkSet validation")
    VALID --> PATCH("Manifest patch (allowlist)")
    PATCH --> REBUILD("ZIP rebuild (aligned)")
    REBUILD --> SIGN("Sign")
    SIGN --> VERIFY("Verify")
    VERIFY --> OUT("Clone output<br/>.apk / .apks")
    OUT --> INSTALL(["Install"])
    OUT --> EXPORT(["Export"])
    OUT --> KEEP(["Keep"])

    classDef io fill:#1B0630,stroke:#A855F7,color:#E9D5FF,stroke-width:1.5px;
    classDef step fill:#0B0F14,stroke:#2DD4BE,color:#E6EDF3,stroke-width:1.5px;
    classDef action fill:#2DD4BE,stroke:#2DD4BE,color:#0B0F14,font-weight:bold;
    class IN,OUT io;
    class READ,VALID,PATCH,REBUILD,SIGN,VERIFY step;
    class INSTALL,EXPORT,KEEP action;
```

Each failure is a typed error code with a human message: unsupported inputs (OBB payloads, encrypted APKM, `sharedUserId`) are rejected precisely, never silently.

## Build

Prerequisites: JDK 21, Android SDK (platform 36, build-tools 36).

```bash
./gradlew :app:assembleDebug     # debug APK
./gradlew :core:test             # JVM pipeline test suite
```

Full verification (unit + oracle + APK): 

```bash
./gradlew :core:test :app:testDebugUnitTest :core:verifyClonesWithHostTools :app:assembleDebug
```

Add `-PoracleRequired=true` to fail closed: the oracle gate then refuses to pass when the host-tools verification cannot run, instead of reporting success.

Device gate (rooted device over adb TLS, MI 5 / Android 15 used for delivery):

```bash
./gradlew :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell appops set com.clonetheapp REQUEST_INSTALL_PACKAGES allow
adb shell am instrument -w com.clonetheapp.test/com.clonetheapp.CloneInstrumentationRunner
```

The instrumentation runner is owned (`CloneInstrumentationRunner` extends `android.app.Instrumentation`, no AndroidX test runner, no extra dependencies). It prints `PASS`/`FAIL` per device test: key round-trip, capture, install session protocol, typed failure mapping, launch intent resolution. SAI interop uses pinned SAI 4.5 (sha256 `632ce65cc6cde1fb5704375b18bccffd0bfa4d476385375ab8088bc21f5f8f11`) with a VERIFY-FIRST procedure: before any SAI reuse, pull the installed SAI's `base.apk` as root and compare its SHA-256 against the pin. Matching build: reuse it. SAI absent: install it. Different digest or unverifiable: stop and report; never blind-reinstall over an existing SAI.

The debug APK lands at `app/build/outputs/apk/debug/app-debug.apk`. Install it with `adb install -r` or any file manager, then grant **Install unknown apps** to clonetheapp in system settings.

> [!NOTE]
> Clones are valid, aligned, signed APKs. Whether a cloned app *runs* depends on the app: signature checks, Play Integrity or hardcoded package strings inside an app's code are beyond manifest-level cloning. Think of v1 as best-effort repackaging with a hard guarantee on artifact validity.
>
> Key migration: backups exported by the pre-rebrand build are NOT importable by the renamed app. The at-rest PKCS12 is protected by a fixed local-storage constant that changed with the rebrand (`clonetheapp-local-storage`); keys migrate by direct device transplant, not through backup files.

## Status

v1.7. Feature set: full clone pipeline (read, validate, patch, rebuild, sign, verify), Install / Export / Keep, post-install Open on the result screen and the history reinstall snackbar (launchable-only CTA with an unlaunchable hint, resume re-sync against external uninstalls, debounced double-tap), installed-app and split cloning, `.apks` export verified against SAI 4.5, launcher-entry label rewriting (cloned apps show the custom name in the launcher, matching App info), clone history screen with real-time search (clear button, no-match state), sorting (recent / oldest / name A-Z / Z-A / install status), one-tap reinstall of uninstalled clones from stored private artifacts (PackageInstaller confirmation included, missing-file notice, accurate status refresh after install or cancel), multi-select deletion and clear-all with stored-file cleanup, dark-only Material 3 UI screens (home landing with recent strip, dedicated picker with launchable-only listing and plain search, chip source modes, app cards with live refresh, form summary card with output directory and inline validation, six-step pipeline visualization, tonal result hero and structured error cards, history status pills, security-card key backup), uniquely named stored artifacts (same-label clones can no longer overwrite each other), hardened key-backup rotation, device gate + delivery evidence.

QA: app 475 (490 gated) / core 226 unit tests, 0 failures; `:app:lint` 0 errors; host oracle PASS; instrumentation suite 5/5 on device (launch-intent gate added); five gated Tear models PASS (new launch-flow model with a planted-bug proof); Mi 5 v1.7 device drive: clone Calculator with Open CTA launch verified on top of the stack, uninstall + history reinstall with snackbar Open relaunch (FLAG_ACTIVITY_NEW_TASK confirmed in logcat), install-cancel and unlaunchable-clone policy checks (hint text, no stale Open), external uninstall + resume re-sync, two same-source clones under distinct packages, 200% font and landscape renders of the Open state, no FATAL exceptions. APK: clonetheapp-v1.7.apk, SHA-256 3c94075518c78b1735da27d30025ff9a2d463c423caded138a8da620e49ddaa5.

Not implemented: OBB expansion files, encrypted APKM, `permission-tree` apps, split merging, Play distribution, light theme, history backfill for clones created before v1.1 (older clones appear in history only after their next run).
