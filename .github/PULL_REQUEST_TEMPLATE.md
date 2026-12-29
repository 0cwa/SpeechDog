## Summary

- What changed and why (keep PRs focused on one feature or fix):

## Verification

- [ ] `python3 -m unittest discover -s tooling/ci -p 'test_*.py' -v` passes (and collected > 0 tests)
- [ ] `cargo test --locked --manifest-path decoder/Cargo.toml` passes
- [ ] `./gradlew :app:testFdroidDebugUnitTest :app:lintFdroidDebug` passes
- [ ] `python3 tooling/ci/rebase_grade.py --base origin/main --head HEAD` reviewed (and hotspot comparison block included if required by `docs/SOFT-FORK-ARCHITECTURE.md`)
- [ ] Commits are signed (`git commit -S`)
