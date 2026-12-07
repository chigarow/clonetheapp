# Task 2 report

Status: DONE

Base recorded before the first change: `git rev-parse --short HEAD` returned `a861968`.

## Changes by file

- `core/src/main/kotlin/com/clonemyapp/core/error/ErrorCode.kt`: exact 41 section-6 enum ids, stable `id`, user-facing English messages. Cancellation is not an error code.
- `core/src/main/kotlin/com/clonemyapp/core/error/CloneException.kt`: typed exception with nullable member/detail and exact null-aware `CODE: detail (member)` rendering.
- `core/src/main/kotlin/com/clonemyapp/core/container/MemberFacts.kt`: all 14 inspection fields and documentation of the future MemberInspector target-SDK fallback contract.
- `core/src/main/kotlin/com/clonemyapp/core/container/ContainerKind.kt`: seven required container kinds.
- `core/src/main/kotlin/com/clonemyapp/core/container/ApkSource.kt`: sealed file, directory, and installed-app source variants.
- `core/src/main/kotlin/com/clonemyapp/core/container/ApkSet.kt`: aligned members/facts, container kind, base/splits accessors, unique-split and exactly-one-base guards. KDoc explicitly prohibits untrusted constructor input and identifies IllegalArgumentException as programmer error.
- `core/src/main/kotlin/com/clonemyapp/core/container/Artifact.kt`: sealed SingleApk and ApksArchive variants. KDoc explicitly excludes the outer archive from install inputs.
- `core/src/test/kotlin/com/clonemyapp/core/error/ErrorCodeTest.kt`: taxonomy completeness, named stable ids, member/detail retention and all rendering permutations, including empty versus null values.
- `core/src/test/kotlin/com/clonemyapp/core/container/ApkSetTest.kt`: synthetic base/config/feature facts, happy sets, reordered base access, duplicate split, missing/multiple/empty bases, mismatched member/fact counts, source variants, exact container kinds.
- `core/src/test/kotlin/com/clonemyapp/core/container/ArtifactTest.kt`: exhaustive sealed-type install-input selection; archive members, not the outer archive.

## TDD evidence

Each group was written before its production types, and its failing compile was observed before implementation. The controller explicitly permits missing-class compilation errors as RED evidence.

Every run used `sh /tmp/run_task2.sh`, a temporary wrapper containing:

```sh
./gradlew :core:test > /tmp/agent_task.log 2>&1
result=$?
tail -n 25 /tmp/agent_task.log
exit "$result"
```

This preserves the actual Gradle exit code while obeying bounded-log and short-shell-command requirements.

### Group 1: ErrorCodeTest

- RED command: `sh /tmp/run_task2.sh` (underlying command above).
- Observed expected failure: exit 1, `:core:compileTestKotlin FAILED`, unresolved references `ErrorCode` and `CloneException`; `BUILD FAILED in 23s`.
- Implemented ErrorCode and CloneException only after this failure.
- GREEN command: `sh /tmp/run_task2.sh`.
- Result: exit 0, `BUILD SUCCESSFUL in 11s`; all three new error tests and all three existing probes passed.

### Group 2: ApkSetTest

- RED command: `sh /tmp/run_task2.sh`.
- Observed expected failure: exit 1, `:core:compileTestKotlin FAILED`, unresolved domain types including `ApkSet`, `MemberFacts`, `ContainerKind`, and `ApkSource` (with downstream inference errors); `BUILD FAILED in 6s`.
- Implemented the four set/source production files only after this failure.
- GREEN command: `sh /tmp/run_task2.sh`.
- Result: exit 0, `BUILD SUCCESSFUL in 24s`.

### Group 3: ArtifactTest

- RED command: `sh /tmp/run_task2.sh`.
- Observed expected failure: exit 1, `:core:compileTestKotlin FAILED`, unresolved reference `CloneArtifact` (and dependent members); `BUILD FAILED in 22s`.
- Implemented Artifact.kt only after this failure.
- Final GREEN command: `sh /tmp/run_task2.sh`.
- Result: exit 0, `BUILD SUCCESSFUL in 30s`, four actionable tasks executed. All 13 tests passed: 3 existing probes, 3 ErrorCodeTest cases, 6 ApkSetTest cases, 1 ArtifactTest case.

## Decisions, deviations, and skips

- No dependencies added; existing probes and build configuration untouched. No helpers or reviewers dispatched.
- The brief did not pin ApkSet's member representation or constructor argument order. Chose `ApkSet(members: List<File>, facts: List<MemberFacts>, kind: ContainerKind)` with positional correspondence, documented in KDoc, plus a member-count guard. Copies outer lists on construction. Base is the member whose facts have null splitName; no ordering assumption.
- Source and artifact variants are nested under their sealed interfaces. No redundant top-level aliases or installer abstraction added.
- Synthetic manifest facts are direct records, not parsed manifests: MemberInspector belongs to a later task. No SDK derivation logic or untrusted-input reader validation was added here.
- Codegraph was attempted first but reported no project index; used direct file lookup as instructed by that tool. Did not create an index.
- Only the assigned `:core:test` suite was run. Android builds, device checks, and unrelated validation were not run.
- Existing build warning: Gradle 8.13 deprecation warning from the Kotlin Gradle plugin. Not changed because toolchain updates are outside this task.
