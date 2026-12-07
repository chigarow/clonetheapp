# Task 5 implementation report

BASE: `1569eca` on `main`, recorded before the first change. The untracked partial test directory left by four prior failed attempts (`core/src/test/kotlin/com/clonemyapp/core/zip/`, two files) was deleted unread before any work, as instructed.

## Scope and files

- `core/src/main/kotlin/com/clonemyapp/core/zip/RebuildLimits.kt`: contract data class with the specified defaults (10,000 entries; 1 GiB per entry; 4 GiB - 1 MiB aggregate, below the ZIP32 ceiling; expansion ratio 100).
- `core/src/main/kotlin/com/clonemyapp/core/zip/StreamLimiter.kt`: package-internal limiter enforcing count, per-entry, aggregate and ratio limits against bytes ACTUALLY streamed through the copy pump, never header claims; every breach is `ARCHIVE_LIMIT_EXCEEDED` with member attribution. Reusable by extraction later.
- `core/src/main/kotlin/com/clonemyapp/core/zip/ApkRebuilder.kt`: `rebuild(input, output, replacementManifest = null)`. Guava-free recipe from `docs/notes/toolchain-probes.md`: native `ZipFile`/`ZipOutputStream` copy preserving each entry's method (STORED keeps declared size/crc); `resources.arsc` forced STORED (buffered once to learn size/crc); apkzlib `ZFile` with `compose(constantForSuffix(".so", 16384), constant(4))`, replacement manifest via `StoredEntry.delete()` + `ZFile.add(..., false)`, then `realign()`. v1 signature files (`META-INF/MANIFEST.MF`, `*.SF`, `*.RSA`, `*.DSA`, `*.EC`, case-insensitive extensions, no subdirectories) are skipped during the copy; v2/v3 signing blocks are absent because the output is a fresh ZIP32 write. Output cap: the final central-directory end offset must stay under an injected ceiling (default `0xFFFFFFFF - 64 KiB`); breach is `ARCHIVE_LIMIT_EXCEEDED` and the failed output is deleted. Unsafe paths (`..` segments, leading `/`) and duplicate names are rejected up front with member attribution. ZIP64 input is read through the JDK reader; output is always ZIP32.
- `core/src/test/kotlin/com/clonemyapp/core/zip/TestApkBuilder.kt`: method-preserving synthetic APK writer, pseudo-random payload helper, local-header method reader (walks the central directory for the LFH offset, then reads the LOCAL header bytes and verifies both signatures), v1+v2+v3 apksig signer with a disposable keytool keystore, hand-written ZIP64 fixture (zip64 extra fields, zip64 EOCD + locator), hand-written duplicate-name fixture (the JDK writer refuses to produce duplicates).
- `core/src/test/kotlin/com/clonemyapp/core/zip/ApkRebuilderTest.kt`: 17 tests covering all brief steps.

## TDD evidence

All runs used `./gradlew :core:test > /tmp/agent_task.log 2>&1; tail -n 25` through `run_task.sh` (exit status preserved). The final run used `--rerun-tasks` because a warning-only edit left the test task UP-TO-DATE.

1. Group 1 (compression preservation). RED: `:core:compileTestKotlin` FAILED, `Unresolved reference 'ApkRebuilder'`. Implemented the native copy. GREEN. One intermediate failure was a test bug (`String.toList()` produced chars, not bytes), fixed in the test.
2. Group 2 (arsc rule). RED: `stored resources arsc stays stored and four aligned` failed with offset `%4 == 2` (fixture engineered so the native copy leaves arsc unaligned); `deflated resources arsc ...` failed with method 8 vs expected 0. Implemented arsc force-STORED plus apkzlib realign with `constant(4)`. GREEN.
3. Group 3 (native lib rule). RED: `.so` offset `%16384` was 60 under the constants-only rule. Added `constantForSuffix(".so", 16384)`. `deflated native libraries stay deflated` passed on first run (method preservation landed with cycle 1), recorded as a regression confirmation rather than a watched failure. GREEN.
4. Group 4 (replacement manifest). RED: output manifest still held the original bytes. Implemented `StoredEntry.delete()` + `ZFile.add(..., false)` before `realign()`. GREEN.
5. Group 5 (signature strip). RED: both tests failed with `META-INF/MANIFEST.MF` present in output; the signing-block-absence assertion passed already because a fresh `ZipOutputStream` write never carries a block. Implemented the META-INF skip list. GREEN.
6. Group 6 (bounds + safety). First RED attempt hit a missing `ErrorCode` import (compile failure); after fixing the import: 7 watched failures, all "expected CloneException ..., rebuild succeeded instead" for unsafe paths, duplicates, count, per-entry, aggregate, ratio and injected output ceiling. `zip64 input is readable and rebuilds to zip32` passed on first run (the JDK reader has handled zip64 since cycle 1), recorded as a regression confirmation. Two RED findings fixed in fixtures, not policy: (a) `ZipOutputStream` rejects duplicate names, so the duplicate fixture is hand-written bytes; (b) several early DEFLATED fixtures compressed >100x and legitimately tripped the ratio policy, so fixtures now use pseudo-random payloads. Implemented `StreamLimiter`, path/duplicate checks, ratio check and the output-ceiling guard. GREEN.
7. Group 7 (content fidelity). First run failed for a real reason: the local-header reader read the method at the data offset instead of the local header start. Rewrote the reader to locate the LFH through the central directory and read the local header itself. GREEN: 25-entry fixture, 20 sampled entries byte-identical with methods confirmed in local headers, arsc STORED %4, `.so` %16384.

## Final checks

- Final `./gradlew :core:test --rerun-tasks`: BUILD SUCCESSFUL, 50 tests, 50 PASSED, 0 FAILED (33 pre-existing including aapt2 oracle and probe tests, plus 17 new). Existing tests stayed green throughout; no validation skipped.
- Compiler warnings on new code: only the pre-existing deprecated Gradle version notice and the apksig `SignerConfig.Builder` three-argument constructor deprecation already documented and used by the Task 1 probe.
- `git status --short`: only the three new main/test Kotlin files plus this report before staging; `run_task.sh` removed after the final run.
- No pipeline wiring (Task 8), no dependency changes, no subagents, no unrelated validation.

## Decisions and deviations

- Ratio semantics: per entry, streamed uncompressed bytes vs the input entry's compressed size, breach above `maxExpansionRatio` (ratio exactly 100 allowed). `compressedSize <= 0` with streamed bytes breaches (lying headers). Overflow-safe cap computation.
- Entry count counts entries actually streamed (signature files are skipped before counting); the dup/path checks run over the full input enumeration first.
- The output-ceiling guard runs after close (EOCD scan window 22 + 65535 bytes), then deletes the failed output; `rebuild` also deletes `output` on any failure and wraps `FileNotFoundException` as `INPUT_UNREADABLE`, other `IOException` as `CORRUPT_ARCHIVE`, both attributed to the input.
- Observed policy note for the plan owner: with `maxExpansionRatio = 100`, a legitimately repetitive payload (for example 5,000 bytes of one repeated token compressing to ~41 bytes) is rejected. The policy is exactly as specified and was kept; only test fixtures changed.
- Manifest replacement writes the replacement STORED (recipe behavior) and leaves the archive unsigned; if the input lacks `AndroidManifest.xml` and a replacement is supplied, the manifest is added rather than rejected.

## Fix round 1: close Windows-form unsafe-path bypasses

Reviewer verdict: Needs fixes, 1 Important finding. Minor findings (boundary-exact injected-ceiling cases, arsc buffering heap profile, ratio denominator using declared compressedSize, output FileNotFoundException attribution) are DEFERRED per the review instruction.

- RED first: added `windows separators drive letters and unc forms are rejected` covering `..\evil`, `foo\..\evil`, `C:\evil` and UNC `\\server\share\x`, each in its own fixture, each asserting `UNSAFE_ARCHIVE_PATH` with the entry name as member. Command: `sh run_task.sh` (wrapping `./gradlew :core:test > /tmp/agent_task.log 2>&1; tail -n 25 /tmp/agent_task.log`, exit status preserved). Watched failure: BUILD FAILED, `ApkRebuilderTest > windows separators drive letters and unc forms are rejected FAILED`, `AssertionError: expected CloneException UNSAFE_ARCHIVE_PATH` (the first hostile entry was accepted and rebuilt).
- Change (`ApkRebuilder.checkPath`): normalize backslashes to forward slashes before segment analysis; reject normalized paths that start with `/` (also covers UNC `//server/share/x`); reject drive-letter forms where position 0 is a letter and position 1 is `:` (covers `C:\evil`, `C:/evil`, `C:evil`); then apply the existing `..` segment test on the normalized path. The exception keeps the original entry name as member. All four reviewer-named forms now breach; POSIX behavior is unchanged.
- Covering runs: after the fix, `sh run_task.sh --rerun-tasks` (same command shape as above with `--rerun-tasks` because the previous warning-only run had left the test task UP-TO-DATE): BUILD SUCCESSFUL, 51 tests, 51 PASSED, 0 FAILED, including the new test and the full pre-existing suite.
- Scope: one production method plus one test. No limit, ratio, ceiling, buffering or attribution changes; deferred findings untouched.
