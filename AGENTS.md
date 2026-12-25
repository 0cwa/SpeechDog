# SpeechDog agent notes

SpeechDog (`im.collie.speechdog`) is a downstream soft fork of [`notune/android_transcribe_app`](https://github.com/notune/android_transcribe_app) (`dev.notune.transcribe`).

- Keep changes small, isolated (`im.collie.speechdog` vs `dev.notune.transcribe`, Rust decoder under `decoder/`), and mergeable (see [docs/SOFT-FORK-ARCHITECTURE.md](docs/SOFT-FORK-ARCHITECTURE.md)).
- Default branch is `main`. Sign commits when configured. Land upstream merges as two-parent merge commits (never squash or rebase) carrying `Upstream: notune/android_transcribe_app <ref>@<sha>`.
- Checks:
  - `python3 -m unittest discover -s tooling/ci -p 'test_*.py' -v`
  - `cargo test --locked --manifest-path decoder/Cargo.toml`
  - `./gradlew :app:testFdroidDebugUnitTest :app:lintFdroidDebug`
  - A test run that collected 0 tests failed.
- Before pushing, fetch `origin main`, then run `python3 tooling/ci/rebase_grade.py --base origin/main --head HEAD`. `?` means not graded (not passed). If upstream burden is high, try one structural reduction; if the hook must stay, explain why in the PR rather than chasing a target grade.
- **Public repo:** name only projects with a public repo, or Collie Pack; describe anything else generically.
