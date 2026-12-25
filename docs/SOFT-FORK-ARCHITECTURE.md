# Soft-fork architecture

SpeechDog (`im.collie.speechdog`) is a soft fork of [Offline Voice Input](https://github.com/notune/android_transcribe_app) (`notune/android_transcribe_app`, package `dev.notune.transcribe`). Keep product additions, isolated workers, and IPC contracts cleanly separated from upstream code so future upstream releases remain easy to merge and review.

## Ownership boundary

`tooling/ci/fork_grader.toml` configures the vendored canonical fork grader from `0cwa/collie-release-engineering` (`tools/fork-grader/`). `fork_owned_prefixes` and `fork_owned_paths` define the boundary between SpeechDog-owned and upstream-owned files, and `tooling/ci/verify_vendored.py` verifies the vendored scripts' SHA-256 hashes in CI.

- **SpeechDog-owned (`im.collie.speechdog`):**
  - `app/src/main/aidl/im/collie/`, `app/src/main/kotlin/im/collie/`, `app/src/test/kotlin/im/collie/`, `app/src/androidTest/kotlin/im/collie/` — Collie AIDL v1 IPC service, caller certificate pinning, isolated worker orchestration, and tests.
  - `decoder/` and `rust/` — pure-Rust AAC/M4A Symphonia decoder and helpers.
  - `fastlane/`, `tooling/`, `.github/`, `README.md`, `NOTICE`.
- **Upstream-owned (`dev.notune.transcribe` and shared build/native code):**
  - `app/src/main/kotlin/dev/notune/transcribe/` (and matching test/debug trees).
  - `app/src/main/cpp/`, `app/src/main/res/`, `app/src/main/assets/`.
  - `gradle/`, `speechmodel/`, `third_party/`, `tools/`, `design/`, `docs/`.
  - Shared build and manifest files such as `app/build.gradle.kts`, `app/proguard-rules.pro`, `app/src/main/AndroidManifest.xml`, `build.gradle.kts`, `settings.gradle.kts`, and `gradle.properties`.

Keep SpeechDog-only logic in SpeechDog-owned packages (`im.collie.speechdog` or `decoder/`) and call into it with small hooks from upstream files. Keep SpeechDog-only strings in dedicated resource files rather than editing upstream `values*/strings.xml` unless an upstream resource must change in place.

## Keep recurring upstream edits small

When editing an upstream file, aim for a narrow hook rather than a broad rewrite or copy-and-paste fork. **Implement the best overall option**: compare correctness, user experience, maintainability, and upstream compatibility. A larger upstream change can be the right choice when it preserves behavior or avoids a fragile abstraction; when quality is comparable, prefer the option closest to upstream.

`tooling/ci/check_upstream_hotspots.py` measures pull request edits to upstream files using zero-context Git hunks. Within each hunk, replacing four lines with seven counts as four replacements and three insertions. Pure insertions and deletions still count toward the edit limit.

| Files | Separate edits | Replaced lines |
| --- | ---: | ---: |
| Files that conflicted in the latest upstream merge or changed in at least 6 upstream commits in the preceding 180 days | 3 | 9 |
| Other source files (`.kt`, `.java`, `.kts`, `.cpp`, `.cc`, `.c`, `.h`, `.hpp`, `.rs`) in the upstream baseline tree | 6 | 9 |

Generated paths and pull requests containing an upstream merge commit are exempt. The hotspot checker anchors its 180-day churn window to the latest recorded `Upstream:` merge commit on the base branch (`v1.0.2` on `main`, recorded at `8ecd4c7` with upstream parent `3dfcb4d3`), skipping when no recorded merge commit exists because `fork_bases` is intentionally empty.

For each file over budget, add a comparison block to the PR description with one line per field and at least 20 characters per field, with distinct answers across the four fields (no unfilled `<...>` placeholders):

```text
Hotspot: app/src/main/kotlin/dev/notune/transcribe/ui/Setup.kt
Choice: Add a single guard before opening the overlay settings screen.
Alternative: Wrapping the caller in a helper requires passing state across two composables.
Compatibility: Keeps the upstream composable signature and isolates the check to one line.
Evidence: SubtitleTest verifies the guard triggers only when the overlay permission is missing.
```

You can run the check locally after committing changes:

```sh
python3 tooling/ci/check_upstream_hotspots.py --base origin/main --head HEAD
```

Set `SPEECHDOG_PR_BODY` to test PR description comparison blocks locally.

## Rebase burden grader (`shadow-v1`)

Every pull request receives an advisory **Rebase burden** grade from `.github/workflows/fork-footprint.yml` and `.github/workflows/fork-footprint-comment.yml`, powered by:

- `tooling/ci/fork_grader.toml` — repository-specific configuration for the canonical vendored grader (single upstream `notune/android_transcribe_app`, `v1.0.0` in `pins`, empty `fork_bases`, path ownership, suffixes, localization regex, and pinned `[vendor.files]` SHA-256 hashes).
- `tooling/ci/verify_vendored.py` — standalone SHA-256 verifier run in `.github/workflows/build.yml` (`tooling-tests` job).
- `tooling/ci/rebase_grade.py` — computes the `shadow-v1` grade using strict ceilings (a high-cost file cannot be averaged away by clean files). It also accepts repeatable `--waiting-upstream LINEAGE=REF@SHA` flags (or `FORK_GRADER_WAITING_UPSTREAM`) for advisory live conflict replay and reports an ungraded `owned_coupling` summary without altering the `shadow-v1` grade.
- `tooling/ci/rebase_baselines.py` — reads reviewed historical upstream release pins and `fork_bases` from `fork_grader.toml`.
- `tooling/ci/check_upstream_hotspots.py` — counts hunks, replacements, deletions, decision lines, and upstream churn.
- `tooling/ci/backtest_rebase_grade.py` — inspects recorded upstream merge resolutions (`--integrations`) and replays past PRs against later upstream upgrades.

Grades run from **S** (no measured added upstream edits) to **F** (extensive upstream implementation changes), with **A+** for SpeechDog-owned runtime edits, generated files, or tiny upstream edits. Restoring an upstream file back toward upstream is not penalized as new debt. Localization edits matching `(?:^|/)res/values[^/]*/(?:strings|plurals)[0-9]*\.xml$` are tracked separately from source rewrites. For non-code text paths configured in `fork_grader.toml` (`README.md`, `fastlane/`, `docs/`), the grader suggests keeping fork text in one block instead of extracting code.

### Recorded baseline and unverified pins

SpeechDog tracks a single upstream (`notune/android_transcribe_app`). Commit `c7472bd` ported `v1.0.1` linearly, `5fab747` (merged in PR #5) records the two-parent ancestry join for `v1.0.1@7f919ed2a0dce90618c308ef85bcf9759f37a286`, and `8ecd4c7` (merged in PR #6) records the two-parent merge for `v1.0.2` (`3dfcb4d3075280d037f5c62c5be80f1171731e51`). All pull requests targeting `main` now have a `"recorded_merge"` baseline (`evidence_status == "full"`), with `confidence: low` until 3 recorded upgrades accumulate.

For older histories with no recorded merge commit, `fork_grader.toml` keeps `v1.0.0` only in `pins` as `"reachable_release"` and leaves `fork_bases` empty (because `c7472bd` sits linearly between `v1.0.0` and `5fab747`). Only `"full"` and `"fork_base"` baselines emit authoritative `S`–`F` grades; `"recovered"` (`reachable_release`) pins degrade to `?` with an `estimated_grade` floor of `A` and are excluded from track records, `summarize()`, and `outcome_table()`. Shallow clones or histories without a verified ancestor baseline degrade to `?` (`unavailable`).

## Recording future upstream merges

Merge future releases of `notune/android_transcribe_app` with a two-parent merge commit so `fork_footprint.py`, `check_upstream_hotspots.py`, `rebase_grade.py`, and `backtest_rebase_grade.py` can discover the exact upstream parent automatically:

```sh
git fetch https://github.com/notune/android_transcribe_app.git <tag>
git merge --no-ff FETCH_HEAD
```

Include the `Upstream:` trailer in the merge commit message, and list any merge-time conflict paths when conflicts occurred:

```text
Merge upstream notune/android_transcribe_app <tag>

Conflicts at merge time:
- app/src/main/kotlin/dev/notune/transcribe/ui/Setup.kt (both modified)

Upstream: notune/android_transcribe_app <tag>@<sha>
```

Keep pull requests containing an upstream merge commit separate from unrelated feature work. The grader does not assign an `S`–`F` grade to upgrade PRs; instead it prints a runnable command to inspect the merge resolution against an automatic `git merge-tree` replay:

```sh
python3 tooling/ci/backtest_rebase_grade.py --integrations --history <base>..<head>
```

## Regenerating `rebase_outcomes.json`

`tooling/ci/rebase_outcomes.json` is optional and intentionally absent until real recorded `Upstream:` merge upgrades accumulate. When absent, the grader silently omits track-record lines. When present, track-record lines appear only for grades backed by recorded merge baselines (never recovered pins) under the current `shadow-v1` rubric, with at least 10 earlier PRs at that grade.

Once enough recorded upstream merge upgrades exist on a trusted full-history checkout, generate the table with:

```sh
python3 tooling/ci/backtest_rebase_grade.py --history origin/main \
  --per-window 500 --windows 10 --magnitude > replay.jsonl
python3 tooling/ci/backtest_rebase_grade.py --history origin/main \
  --outcomes-from replay.jsonl > tooling/ci/rebase_outcomes.json
```

Commit only `tooling/ci/rebase_outcomes.json`, not `replay.jsonl`.
