# Task 3 report

## Outcome

Implemented the self-contained JVM AXML codec, golden fixtures, mutation API and APK-based aapt2 oracle helper. No dependencies, Android framework classes, or error codes were added. Codec failures use only `CloneException(ErrorCode.MALFORMED_AXML)`.

BASE recorded before the first change: `git rev-parse --short HEAD` returned `12374f2` on main.

## Changes by file

- `core/src/main/kotlin/com/clonemyapp/core/axml/AxmlDocument.kt`: bounded chunk parsing, balanced namespace/element structure, package lookup, typed chunk lists and child lists, isolated string mutation, attribute addition/removal, child-element insertion, resource-name/map insertion, and encoding with mechanical validation.
- `.../axml/StringPool.kt`: UTF-8 and UTF-16 decoding/encoding, strict encoding and length validation, extended lengths, stable index ordering, original-byte reuse when untouched, explicit shared-index replacement versus isolated interning, opaque style preservation on rebuild.
- `.../axml/AxmlChunks.kt`: typed Res_value bits, attributes, resource map, namespace/start/end element chunks, unknown-chunk preservation, bounds-checked binary helpers. Attribute extension bytes/order and one-based id/class/style positions survive encoding/removal.
- `core/src/test/kotlin/com/clonemyapp/core/axml/GoldenManifestTest.kt`: golden model assertions and mandatory re-encoded-manifest APK oracle.
- `.../StringPoolTest.kt`: both encodings, sorted/unsorted flags, empty/non-ASCII/supplementary strings, 127/128 and 255/256 lengths, UTF-16 32768 boundary, style preservation and pool rebuilding.
- `.../AxmlRoundTripTest.kt`: five independently written manifests, exact byte roundtrips, namespaces/map/unknown chunks/order, typed bits including null/reference/int/hex/boolean/float/dimension/fraction/color, shared-string isolation, structural edits and resource-map insertion.
- `.../MalformedAxmlTest.kt`: truncated header, oversized chunk, offsets past end, bad string index, and every truncation of the golden manifest.
- `.../TestAxmlWriter.kt`: independent binary writer, not built on production encoding.
- `.../Aapt2DumpOracle.kt`: requested APK-based aapt2 invocation, explicit skip log only if ANDROID_HOME is absent, bounded failure diagnostics.
- `scripts/gen-golden-manifest.sh`: SDK 36 aapt2 link from committed source, binary extraction, deliberately retains golden.apk.
- `core/src/test/resources/golden/{AndroidManifest.xml,manifest.xml,golden.apk}`: committed source and generated fixtures.

## TDD evidence

All runs used a temporary shell wrapper executing exactly:

```sh
./gradlew :core:test > /tmp/agent_task.log 2>&1
status=$?
tail -n 25 /tmp/agent_task.log
exit "$status"
```

The wrapper was invoked as `sh scripts/task3-check.sh` to keep terminal commands short, then removed after verification.

Each required group was written and run before implementation:

1. GoldenManifestTest: first run failed compilation because `AxmlDocument` was absent.
2. StringPoolTest: next run failed compilation with unresolved `StringPool`.
3. AxmlRoundTripTest: next run failed compilation with the missing document/chunk/mutation APIs.
4. MalformedAxmlTest: next run failed compilation with unresolved `AxmlDocument`.

To obtain runtime RED rather than treating compilation failures as sufficient, API-only TODO stubs were then added and the suite was run again. Result: **21 tests, 8 failures**, all new tests failed with `kotlin.NotImplementedError`:

- GoldenManifestTest.goldenModelAndApkOracle at line 13.
- StringPoolTest.encodingsLengthsAndEdits at line 11; stylesSurvivePoolRebuild at line 28.
- AxmlRoundTripTest.fiveWriterManifestsAreByteStable at line 10; isolatedSharedStringsAndStructuralEdits at line 19; allTypedValuesRetainBitsAndRawReferences at line 37.
- MalformedAxmlTest.truncatedHeadersSizesOffsetsAndIndices and everyTruncationIsMechanicalFailure at line 10.

Only after these watched failures were the parser/encoder/mutations implemented.

Follow-up resource-map insertion test: first failed compilation on absent `ensureResourceId`; with a TODO stub, **22 tests, 1 failure**, the new test failed with NotImplementedError. Implemented dedicated resource-name index insertion without moving existing pool indices, reran GREEN.

## Debugging and GREEN evidence

- Initial implementation had two Kotlin compile issues (nullable end-marker search and nullable pool access); corrected before tests could execute.
- First executable implementation run: 21 tests, 1 failure. Golden, roundtrips/mutations and malformed groups passed. The remaining failure exposed a test-writer defect: the UTF-16 extended-length high word wrote an incorrect low byte. Corrected the independent test writer and limited its UTF-8 upper boundary to the format's representable 32767 rather than 32768. Production code was not weakened to accept invalid fixtures.
- Next run: **BUILD SUCCESSFUL** (21 tests).
- Final run after resource-map insertion: **BUILD SUCCESSFUL in 5s**, **22 tests total, 0 failures, 0 skips**. The AXML group has 9 tests: golden 1, pools 2, roundtrip/mutations 4, malformed 2.
- `core/build/test-results/test/TEST-com.clonemyapp.core.axml.GoldenManifestTest.xml` records: `PASS aapt2 APK xmltree oracle: AndroidManifest.xml`.
- Oracle path: parse committed binary, encode, replace AndroidManifest.xml in a temporary copy of retained golden.apk, run `$ANDROID_HOME/build-tools/36.0.0/aapt2 dump xmltree <copy>.apk --file AndroidManifest.xml`. The copy is deleted afterwards. Oracle actually ran, it was not skipped.

## Fixture provenance and constants

Generated locally with `sh scripts/gen-golden-manifest.sh`, using the installed Android SDK build-tools 36.0.0 and platforms/android-36/android.jar. Source is a six-element manifest with package `com.clonemyapp.golden`, versionCode 7, label `Clône 🌍`, activity, service and provider. Golden APK is intentionally retained for Tasks 4/10.

Observed binary chunks: document type 0x0003/header 8; string pool 0x0001/header 28; resource map 0x0180/header 8; namespace start/end 0x0100/0x0101/header 16; element start/end 0x0102/0x0103/header 16. These were checked against the generated fixture; assertions also verify versionCode type 0x10/data 7 and framework resource-map ID 0x0101021b at its attribute-name pool index. Context7 official Android tooling documentation was consulted for the aapt2 link flags.

SHA-256:

- AndroidManifest.xml (605 bytes): `cd3cd65da7c99955472da02cb663648c6c3391dcf14f7757bff4a91ef258763b`
- manifest.xml (1864 bytes): `2ae24deb41cb6a4954c1078388a66749d8f59f4974fe142cd8aa65e7598ed397`
- golden.apk (971 bytes): `84a462c8e051a2a0c4c4816557ae60a47c21fd5fff4a0f3f7c77b35c7439f1b6`

## Mutation contract for Task 4

- `doc.setString(attribute, text)` isolates an attribute edit by interning a plain string and updating its typed and existing raw reference. Other users of the old index remain unchanged.
- `doc.stringPool.replace(index, text)` explicitly edits the shared index in place; all users intentionally see the new string. Unchanged indices/order remain stable. Styled spans are preserved, not interpreted or classified.
- `doc.ensureResourceId(name, id)` returns an existing matching resource-name index or appends a dedicated index plus resource-map entry, avoiding reclassification of a shared ordinary string.
- `addAttribute`, `removeAttribute`, and `addElement(parent, name)` support insertion/removal without reordering existing attributes. Names/namespaces use pool indices; typed values retain exact type/data bits.
- Semantic allowlisting, styled-value rewrite decisions, and non-mechanical error classification remain entirely Task 4's responsibility.

## Deviations / limitations / skips

- Initial RED attempts were compile-time failures; runtime RED was subsequently established for every group using API-only stubs, before implementation.
- Added one small resource-map insertion mutation/test to make absent-attribute insertion mechanically usable by Task 4 without index shifting.
- No external helpers/subagents were dispatched. Codegraph lookup reported the repo is unindexed, so local file reads were used; no index was created.
- Only the assigned core suite and golden APK oracle were run. App builds, device tests and patched-golden semantic oracle are outside Task 3 and were not run. No required check was skipped.
- No third-party codec was imported. This is an in-tree self-contained implementation using JVM standard-library facilities.
