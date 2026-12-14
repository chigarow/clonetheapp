<h1 align="center">clonetheapp</h1>

<p align="center">
  <img src="logo/logo.png" alt="clonetheapp logo" width="128">
</p>

<p align="center"><strong>Clone Android apps on-device, fully offline.</strong></p>

## Screenshots

| | | |
|---|---|---|
| ![App picker](screenshots/app-picker.png) <br>App picker | ![App picker, landscape, 200% font](screenshots/app-picker-landscape-font200.png) <br>App picker, landscape, 200% font | ![Clone form](screenshots/form.png) <br>Clone form |
| ![Clone form, 200% font](screenshots/form-font200.png) <br>Clone form, 200% font | ![Cloning in progress](screenshots/form-running.png) <br>Cloning in progress | ![Cloning in progress, landscape](screenshots/form-running-landscape.png) <br>Cloning in progress, landscape |
| ![Sources](screenshots/sources.png) <br>Sources | ![Sources, 200% font](screenshots/sources-font200.png) <br>Sources, 200% font | ![Clone history](screenshots/history.png) <br>Clone history |
| ![History, empty state](screenshots/history-empty.png) <br>History, empty state | ![History, 200% font](screenshots/history-font200.png) <br>History, 200% font | ![Key backup](screenshots/key-backup.png) <br>Key backup |
| ![Key backup export](screenshots/key-backup-export.png) <br>Key backup export | ![Picker, no match](screenshots/picker-no-match.png) <br>Picker, no match | ![Result, success](screenshots/result-done.png) <br>Result, success |
| ![Result, failure](screenshots/result-failed.png) <br>Result, failure | ![Result, 200% font](screenshots/result-font200.png) <br>Result, 200% font | ![Installing](screenshots/result-installing.png) <br>Installing |

clonetheapp reads an app's APK or split-APK set, rewrites its manifest identity, rebuilds each member with correct alignment, re-signs everything with a persistent key, and hands you a installable clone under a new package name. No server, no account, no network.

## Features

- **Every common input**: plain APK, XAPK, APKM, flat `.apks`, bundletool `.apks` (variant selection), installed apps (including split installs)
- **Real cloning, not copying**: package name, label (application AND launcher entries), authorities, permissions, task affinity and component names are rewritten through an allowlisted binary-manifest patcher; everything else is preserved byte-for-byte
- **Clone history**: every finished clone is listed with its source, live update state and install outcome, so old clones stay manageable
- **One-touch update**: when a source app updates on the device, its clone is marked in the history screen and reinstalls with one tap, reusing the full pipeline and install preflight
- **Install-ready output**: every member is rebuilt (16 KiB `.so` / 4-byte `resources.arsc` alignment), signed (v2 + v3, plus v1 when needed), and verified before Install, Export or Keep is offered
- **Re-installable exports**: keep or export clones as flat `.apks` archives that reinstall unchanged (and install in [SAI](https://github.com/Aefyr/SAI))
- **Lightweight**: Kotlin + coroutines, Material Components `1.14.0` + AppCompat `1.8.0` with their required AndroidX closure, and AOSP `apksig` + `apkzlib` runtime closures only
- **Dark-only Material 3 UI**: completed M3 token styling (color, type, shapes, spacing), an install-pending spinner and a result status banner, verified at 200% font scale and in landscape; auto-suggested names (`com.foo` -> `com.foo2`, "Photos 2") and a keep-screen-on progress screen

## How it works

```
input -> container reader -> ApkSet validation
      -> manifest patch (allowlist) -> zip rebuild (aligned)
      -> sign -> verify -> .apk / .apks -> Install / Export / Keep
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

The instrumentation runner is owned (`CloneInstrumentationRunner` extends `android.app.Instrumentation`, no AndroidX test runner, no extra dependencies). It prints `PASS`/`FAIL` per device test: key round-trip, capture, install session protocol, typed failure mapping. SAI interop uses pinned SAI 4.5 (sha256 `632ce65cc6cde1fb5704375b18bccffd0bfa4d476385375ab8088bc21f5f8f11`) with a VERIFY-FIRST procedure: before any SAI reuse, pull the installed SAI's `base.apk` as root and compare its SHA-256 against the pin. Matching build: reuse it. SAI absent: install it. Different digest or unverifiable: stop and report; never blind-reinstall over an existing SAI.

The debug APK lands at `app/build/outputs/apk/debug/app-debug.apk`. Install it with `adb install -r` or any file manager, then grant **Install unknown apps** to clonetheapp in system settings.

> [!NOTE]
> Clones are valid, aligned, signed APKs. Whether a cloned app *runs* depends on the app: signature checks, Play Integrity or hardcoded package strings inside an app's code are beyond manifest-level cloning. Think of v1 as best-effort repackaging with a hard guarantee on artifact validity.
>
> Key migration: backups exported by the pre-rebrand build are NOT importable by the renamed app. The at-rest PKCS12 is protected by a fixed local-storage constant that changed with the rebrand (`clonetheapp-local-storage`); keys migrate by direct device transplant, not through backup files.

## Status

v1.4 (in delivery). Feature set: full clone pipeline (read, validate, patch, rebuild, sign, verify), Install / Export / Keep, installed-app and split cloning, `.apks` export verified against SAI 4.5, launcher-entry label rewriting (cloned apps show the custom name in the launcher, matching App info), clone history screen with real-time search (clear button, no-match state), sorting (recent / oldest / name A-Z / Z-A / install status), one-tap reinstall of uninstalled clones from stored private artifacts (PackageInstaller confirmation included, missing-file notice, accurate status refresh after install or cancel), multi-select deletion and clear-all with stored-file cleanup, dark-only Material 3 UI with status pills, install-pending spinner and result status banner, hardened key-backup rotation, device gate + delivery evidence.

Not implemented: OBB expansion files, encrypted APKM, `permission-tree` apps, split merging, Play distribution, light theme, history backfill for clones created before v1.1 (older clones appear in history only after their next run).
