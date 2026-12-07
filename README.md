<h1 align="center">clonemyapp</h1>

<p align="center">
  <img src="logo/logo.jpeg" alt="clonemyapp logo" width="128">
</p>

<p align="center"><strong>Clone Android apps on-device, fully offline.</strong></p>

clonemyapp reads an app's APK or split-APK set, rewrites its manifest identity, rebuilds each member with correct alignment, re-signs everything with a persistent key, and hands you a installable clone under a new package name. No server, no account, no network.

## Features

- **Every common input**: plain APK, XAPK, APKM, flat `.apks`, bundletool `.apks` (variant selection), installed apps (including split installs)
- **Real cloning, not copying**: package name, label, authorities, permissions, task affinity and component names are rewritten through an allowlisted binary-manifest patcher; everything else is preserved byte-for-byte
- **Install-ready output**: every member is rebuilt (16 KiB `.so` / 4-byte `resources.arsc` alignment), signed (v2 + v3, plus v1 when needed), and verified before Install, Export or Keep is offered
- **Re-installable exports**: keep or export clones as flat `.apks` archives that reinstall unchanged (and install in [SAI](https://github.com/Aefyr/SAI))
- **Lightweight**: Kotlin + coroutines, zero AndroidX, only AOSP `apksig` and `apkzlib` on top of the standard library
- **Dark-only UI** with auto-suggested names (`com.foo` -> `com.foo2`, "Photos 2") and a keep-screen-on progress screen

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
adb shell appops set com.clonemyapp REQUEST_INSTALL_PACKAGES allow
adb shell am instrument -w com.clonemyapp.test/com.clonemyapp.CloneInstrumentationRunner
```

The instrumentation runner is owned (`CloneInstrumentationRunner` extends `android.app.Instrumentation`, no AndroidX test runner, no extra dependencies). It prints `PASS`/`FAIL` per device test: key round-trip, capture, install session protocol, typed failure mapping. SAI interop uses pinned SAI 4.5 (sha256 `632ce65cc6cde1fb5704375b18bccffd0bfa4d476385375ab8088bc21f5f8f11`, verified by `scripts/device-gate.sh` on every download).

The debug APK lands at `app/build/outputs/apk/debug/app-debug.apk`. Install it with `adb install -r` or any file manager, then grant **Install unknown apps** to clonemyapp in system settings.

> [!NOTE]
> Clones are valid, aligned, signed APKs. Whether a cloned app *runs* depends on the app: signature checks, Play Integrity or hardcoded package strings inside an app's code are beyond manifest-level cloning. Think of v1 as best-effort repackaging with a hard guarantee on artifact validity.

## Status

v1 delivered. Implemented: full clone pipeline (read, validate, patch, rebuild, sign, verify), Install / Export / Keep, installed-app and split cloning, `.apks` export verified against SAI 4.5, device gate + delivery evidence in `docs/notes/delivery-evidence.md`.

Not in v1: OBB expansion files, encrypted APKM, `permission-tree` apps, split merging, Play distribution, light theme, reinstall-from-saved (capability ships UNWIRED: no direct reinstaller test exists, `SavedArtifactReinstaller` hardcodes `InstallIntent.FreshInstall`, and it is not a frozen v1 action).
