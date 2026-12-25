"""Grade ceilings, single-upstream pinned baseline, and Git replay tests for SpeechDog."""
from contextlib import redirect_stderr, redirect_stdout
from dataclasses import replace
import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import backtest_rebase_grade as backtest
import check_upstream_hotspots as hot
import fork_footprint as fp
import fork_grader_config as fg_config
import rebase_baselines as baselines
import rebase_grade as grade
import verify_vendored


def with_upstream(cfg, *, pins=None, fork_bases=None):
    upstream = cfg.upstreams["upstream"]
    updated = replace(
        upstream,
        pins=upstream.pins if pins is None else tuple(pins),
        fork_bases=upstream.fork_bases if fork_bases is None else frozenset(fork_bases),
    )
    return replace(cfg, upstreams={**cfg.upstreams, "upstream": updated})


def row(**changes):
    return {**dict(path="A.kt", restored=False, generated=False, localization=False, hunks=1,
                   lines=2, replaced=0, deleted=0, churn=0, prior_conflicts=0, opaque=False,
                   copied=False, deleted_file=False, restoration=None, text_delta=None), **changes}


class GradeCeilings(unittest.TestCase):
    def test_strict_ceiling_not_average(self):
        self.assertEqual(grade.grade_rows([])["grade"], "S")
        self.assertEqual(grade.grade_rows([row()])["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(churn=6)])["grade"], "B")
        self.assertEqual(grade.grade_rows([row(prior_conflicts=2)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(opaque=True)])["grade"], "D")
        self.assertEqual(grade.grade_rows([row(lines=600)])["grade"], "F")
        self.assertEqual(grade.grade_rows([row(lines=600)] + [row(restored=True)] * 100)["grade"], "F")

    def test_breadth_and_generated(self):
        self.assertEqual(grade.grade_rows([row()] * 10)["grade"], "C")
        self.assertEqual(grade.grade_rows([row(generated=True)], generated=1)["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(localization=True, lines=700)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(localization=True, hunks=50, lines=700)])["grade"], "D")
        owned = grade.grade_rows([], owned_runtime=1)
        self.assertEqual(owned["grade"], "A+")
        self.assertIn("SpeechDog-owned", owned["reasons"][0])
        self.assertEqual(grade.grade_rows([row(copied=True)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(deleted_file=True)])["grade"], "D")

    def test_vendored_hashes(self):
        config_path = Path(__file__).with_name("fork_grader.toml")
        self.assertEqual(verify_vendored.verify(config_path), [])

    def test_localization_regex_and_source_suffixes(self):
        cfg = fg_config.load_config()
        self.assertTrue(cfg.paths.localization_re.search("app/src/main/res/values-sv/strings2.xml"))
        self.assertTrue(cfg.paths.localization_re.search("app/src/main/res/values/plurals.xml"))
        self.assertFalse(cfg.paths.localization_re.search("app/src/main/res/values/colors.xml"))
        self.assertEqual(cfg.hotspot.source_suffixes, (".kt", ".java", ".kts", ".cpp", ".cc", ".c", ".h", ".hpp", ".rs"))

    def test_pinned_fork_base_matches_fork_footprint(self):
        cfg = fg_config.load_config()
        upstream = cfg.upstreams["upstream"]
        self.assertEqual(upstream.pins, (fg_config.UpstreamPin(ref="v1.0.0", commit="2e1239814d187845d907996437c5879f6b594d86"),))
        self.assertEqual(upstream.fork_bases, frozenset())
        self.assertEqual(upstream.repository, "notune/android_transcribe_app")
        self.assertEqual(cfg.lineage_keys, ("upstream",))
        self.assertEqual(cfg.comment_marker, "<!-- speechdog-fork-footprint -->")
        self.assertEqual(cfg.user_agent, "speechdog-fork-footprint")
        self.assertEqual(cfg.reasons_env, "SPEECHDOG_PR_BODY")

    def test_non_code_text_advice_precedes_code_extraction(self):
        for path in ("README.md", "fastlane/metadata/android/en-US/full_description.txt",
                     "docs/releasing.md"):
            advice = grade.path_advice([row(path=path, churn=10, prior_conflicts=2)])
            self.assertEqual(advice, "keep fork text in one block; don't extract code.")
            rendered = grade.driver_lines(
                {"drivers": [{"path": path, "grade": "C", "hunks": 1, "churn": 10, "prior_conflicts": 2}],
                 "rows": {"upstream": [row(path=path, churn=10, prior_conflicts=2)]}},
                fp.inline_code,
            )
            self.assertIn("Suggestion: keep fork text in one block; don't extract code.", rendered[0])
            self.assertNotIn("keep the logic in a SpeechDog-owned file", rendered[0])
        self.assertEqual(
            grade.path_advice([row(path="app/src/main/kotlin/dev/notune/transcribe/App.kt", churn=10)]),
            "upstream changes this file often; keep the logic in a SpeechDog-owned file and only a small hook here",
        )
        self.assertEqual(
            grade.path_advice([row(path="fastlane/metadata/android/en-US/images/icon.png", opaque=True, churn=10)]),
            "keep fork text in one block; don't extract code.",
        )
        self.assertEqual(
            grade.path_advice([row(path="app/src/main/res/drawable/icon.png", opaque=True, churn=10)]),
            "Git cannot show this change as text, so check it by hand",
        )

    def test_restoration_is_not_new_debt(self):
        self.assertEqual(grade.grade_rows([row(restored=True, lines=1000, prior_conflicts=4)])["grade"], "S")
        self.assertEqual(grade.grade_rows([row(restored=True), row(prior_conflicts=2)])["grade"], "C")

    def test_localization_spread_is_not_called_a_rewrite(self):
        result = grade.grade_rows([row(localization=True, lines=10)] * 20)
        self.assertEqual((result["grade"], result["reasons"]), ("D", [grade.LOCALIZATION_SPREAD]))
        result = grade.grade_rows([row(localization=True, lines=10)] * 20 + [row()])
        self.assertEqual((result["grade"], result["reasons"]), ("D", [grade.COMBINED_SPREAD]))
        result = grade.grade_rows([row()] * 20)
        self.assertEqual((result["grade"], result["reasons"]), ("D", ["Broad integration surface or rewrite"]))


class GitFixture(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        self.addCleanup(patch.stopall)
        patch.object(fp, "REPO", self.repo).start()
        patch.object(hot, "REPO_DIR", self.repo).start()
        self.git("init", "-b", "main")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.write("A.kt", "one\ntwo\nthree\n")
        self.write("B.kt", "alpha\nbeta\n")
        self.write("native.cpp", "int main() { return 0; }\n")
        root = self.commit("root")
        self.git("branch", "upstream", root)
        self.git("switch", "upstream")
        self.write("UpstreamOnly.kt", "class UpstreamOnly {}\n")
        self.upstream_v1 = self.commit("upstream v1")
        self.git("switch", "main")
        self.write("fork-init.txt", "speechdog\n")
        self.commit("fork init")
        self.git("merge", "--no-ff", "upstream", "-m", "Upstream v1\n\nUpstream: notune/android_transcribe_app v1")
        self.base = self.git("rev-parse", "HEAD")

    def git(self, *args):
        return subprocess.run(
            ["git", *args], cwd=self.repo, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        ).stdout.decode().strip()

    def write(self, path, text):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)

    def commit(self, message):
        self.git("add", "-A")
        self.git("commit", "-m", message)
        return self.git("rev-parse", "HEAD")

    def test_reachable_release_degrades_and_fork_base_is_authoritative(self):
        # Simulate a history with no recorded merge commits against a pinned base.
        self.git("switch", "-c", "no-merges", self.upstream_v1)
        self.write("Own.kt", "class Own {}\n")
        base_no_merge = self.commit("speechdog fork")
        self.write("README.md", "# Docs\n")
        docs_head = self.commit("docs only")
        self.git("switch", "-c", "edit-upstream", base_no_merge)
        self.write("A.kt", "one\nhook\ntwo\nthree\n")
        edit_head = self.commit("tiny upstream edit")
        self.git("switch", "-c", "edit-cpp", base_no_merge)
        self.write("native.cpp", "int main() { return 1; }\n")
        cpp_head = self.commit("native edit")

        recovered_cfg = with_upstream(
            fg_config.load_config(),
            pins=(fg_config.UpstreamPin(ref="v1.0.0", commit=self.upstream_v1),),
            fork_bases=(),
        )
        with patch.object(fg_config, "load_config", return_value=recovered_cfg):
            docs_result = grade.analyze(fp, base_no_merge, docs_head)
            edit_result = grade.analyze(fp, base_no_merge, edit_head)
            cpp_result = grade.analyze(fp, base_no_merge, cpp_head)

        self.assertEqual(docs_result["grade"], "?")
        self.assertEqual(docs_result["observed_grade"], "S")
        self.assertEqual(docs_result["estimated_grade"], "A")
        self.assertEqual(docs_result["evidence_status"], "recovered")
        self.assertEqual(docs_result["confidence"], "low")
        self.assertEqual(docs_result["reason"], "Reachable release pin is not a verified exact fork base")
        self.assertIn("Upstream release v1.0.0 is a reachable snapshot, not an exact recorded integration",
                      docs_result["confidence_notes"])
        self.assertIn("0 recorded Upstream upgrades, 3 needed", docs_result["confidence_notes"])

        rendered_recovered = "\n".join(grade.render(edit_result, fp.inline_code))
        self.assertEqual(edit_result["grade"], "?")
        self.assertEqual(edit_result["estimated_grade"], "A")
        self.assertIn("## Rebase burden: ~A or worse (estimate, advisory)", rendered_recovered)
        self.assertIn("Upstream v1.0.0: **A+**", rendered_recovered)

        self.assertEqual(cpp_result["grade"], "?")
        self.assertEqual(cpp_result["observed_grade"], "A")
        self.assertEqual(cpp_result["lineages"]["upstream"]["grade"], "A")

        exact_cfg = with_upstream(
            recovered_cfg,
            fork_bases=(self.upstream_v1,),
        )
        with patch.object(fg_config, "load_config", return_value=exact_cfg):
            exact_edit = grade.analyze(fp, base_no_merge, edit_head)
        self.assertEqual(exact_edit["grade"], "A+")
        self.assertEqual(exact_edit["evidence_status"], "fork_base")
        self.assertNotIn("estimated_grade", exact_edit)
        self.assertIn("Upstream release v1.0.0 is a verified exact fork base, not a recorded merge commit",
                      exact_edit["confidence_notes"])

    def test_missing_baseline_and_shallow_history_degrade_to_unknown(self):
        empty_cfg = with_upstream(fg_config.load_config(), pins=(), fork_bases=())
        with patch.object(fg_config, "load_config", return_value=empty_cfg):
            result = grade.analyze(fp, self.upstream_v1, self.upstream_v1)
        self.assertEqual(result["grade"], "?")
        self.assertEqual(result["evidence_status"], "unavailable")
        self.assertEqual(result["reason"], "No verified reachable upstream baseline")

        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "clone", "-q", "--depth=1", self.repo.as_uri(), tmp], check=True)
            with patch.object(fp, "REPO", Path(tmp)):
                result = grade.analyze(fp, "HEAD", "HEAD")
        self.assertEqual(result["grade"], "?")
        self.assertIn("git fetch --unshallow", result["reason"])

    def test_recorded_merge_emits_full_status_and_low_confidence_under_three_upgrades(self):
        self.write("Own.kt", "class Own {}\n")
        head = self.commit("own")
        result = grade.analyze(fp, self.base, head)
        self.assertEqual(result["grade"], "A+")
        self.assertEqual(result["evidence_status"], "full")
        self.assertEqual(result["confidence"], "low")
        self.assertEqual(result["confidence_notes"], ["1 recorded Upstream upgrade, 3 needed"])
        with patch.object(grade, "MIN_CONFIDENT_UPGRADES", 1):
            self.assertEqual(grade.analyze(fp, self.base, head)["confidence"], "moderate")

        self.git("switch", "-c", "ahead", self.base)
        self.write("Other.kt", "class Other {}\n")
        self.assertIn("branch is behind its target", grade.analyze(fp, self.commit("target moved"), head)["confidence_notes"])

    def test_track_record_silent_when_absent_and_resilient_when_malformed(self):
        self.write("A.kt", "one\nhook\ntwo\nthree\n")
        result = grade.analyze(fp, self.base, self.commit("hook"))
        missing = self.repo / "missing-outcomes.json"
        with patch.object(grade, "OUTCOMES_PATH", missing):
            err = io.StringIO()
            with redirect_stderr(err):
                text = "\n".join(grade.render(result, fp.inline_code))
        self.assertEqual(err.getvalue(), "")
        self.assertNotIn("track record", text)

        table = {"rubric": grade.RUBRIC, "lineages": {
            "upstream": {"upgrades": 4, "grades": {"A+": {"measured": 20, "more_work": 2, "unknown": 0}}}}}
        path = self.repo / "outcomes.json"
        with patch.object(grade, "OUTCOMES_PATH", path):
            path.write_text(json.dumps(table))
            text = "\n".join(grade.render(result, fp.inline_code))
            self.assertIn("2 of 20 earlier PRs graded A+ added conflict work at the next upgrade (4 upgrades checked)", text)
            self.assertIn("2 of 20 earlier PRs graded A+ added conflict work at the next upgrade (4 upgrades checked)",
                          "\n".join(grade.render({**result, "evidence_status": "fork_base"})))
            self.assertNotIn("track record", "\n".join(grade.render({**result, "evidence_status": "recovered"})))
            path.write_text(json.dumps({**table, "rubric": "older"}))
            self.assertNotIn("track record", "\n".join(grade.render(result)))
            for broken in ("broken", json.dumps(table).replace("20", "1e309")):
                path.write_text(broken)
                with redirect_stderr(io.StringIO()):
                    text = "\n".join(grade.render(result, fp.inline_code))
                self.assertIn("Rebase burden: A+", text)
                self.assertNotIn("track record", text)

    def test_removing_one_of_several_fork_edits_is_credited_but_shorter_rewrite_is_not(self):
        lines = [f"line {n}\n" for n in range(20)]
        self.git("switch", "upstream")
        self.write("Seam.kt", "".join(lines))
        up = self.commit("seam")
        self.git("switch", "main")
        self.git("merge", "--no-ff", up, "-m", "Upstream v2\n\nUpstream: notune/android_transcribe_app v2")
        self.write("Seam.kt", "".join(lines[:5] + ["hook a\n", "hook b\n"] + lines[5:15] + ["hook c\n"] + lines[15:]))
        hooked = self.commit("two hooks")
        self.write("Seam.kt", "".join(lines[:5] + ["hook a\n", "hook b\n"] + lines[5:]))
        result = grade.analyze(fp, hooked, self.commit("remove one hook"))
        self.assertEqual(result["grade"], "S")
        self.assertEqual(result["rows"]["upstream"][0]["restoration"], "partial")
        self.write("Seam.kt", "".join(lines[:5] + ["hook ab\n"] + lines[5:]))
        result = grade.analyze(fp, hooked, self.commit("shorter rewrite"))
        self.assertNotEqual(result["grade"], "S")
        self.assertIsNone(result["rows"]["upstream"][0]["restoration"])

    def test_mode_or_binary_changes_are_not_credited(self):
        self.write("A.kt", "one\nhook\ntwo\nthree\n")
        hooked = self.commit("hook")
        self.git("update-index", "--chmod=+x", "A.kt")
        self.git("commit", "-m", "mode")
        self.assertEqual(grade.analyze(fp, hooked, "HEAD")["grade"], "D")
        self.write("A.kt", "one\0two\n")
        self.assertEqual(grade.analyze(fp, hooked, self.commit("binary"))["grade"], "D")

    def test_upgrade_comment_prints_runnable_integrations_command_supporting_range(self):
        self.git("switch", "upstream")
        self.write("A.kt", "upstream\ntwo\nthree\n")
        self.commit("upstream v2")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "-X", "ours", "upstream", "-m", "Upstream v2\n\nUpstream: notune/android_transcribe_app v2")
        reason = grade.analyze(fp, self.base, "HEAD")["reason"]
        command = reason.split("`")[1].split()
        self.assertEqual(command[:4], ["python3", "tooling/ci/backtest_rebase_grade.py", "--integrations", "--history"])
        self.assertIn("..", command[4])
        out = io.StringIO()
        with redirect_stdout(out):
            self.assertEqual(backtest.main(command[2:]), 0)
        merges = [json.loads(line)["merge"] for line in out.getvalue().splitlines()]
        self.assertEqual([(m["kind"], m["ref"]) for m in merges], [("upstream", "v2")])

    def test_outcome_table_and_summary_skip_recovered_baseline_rows(self):
        def row_entry(pr, status, grade_value="A"):
            return {"pr": pr, "lineage": "upstream", "upgrade": "u1", "grade": grade_value,
                    "lineage_grade": grade_value, "evidence_status": status,
                    "added": [], "shared_regions_changed": [], "shared_regions_unknown": [],
                    "magnitude": {"totals": {"new_paths": 0, "unknown_paths": 0}, "paths": []}}

        rows = [
            row_entry(1, "recovered", "A"),
            row_entry(2, "full", "A"),
            row_entry(3, "fork_base", "A"),
        ]
        table = backtest.outcome_table(rows, "a" * 40)
        self.assertEqual(table["lineages"]["upstream"]["grades"]["A"]["measured"], 2)
        summary = backtest.summarize(rows)
        self.assertEqual(summary["ungraded"], 1)
        self.assertEqual(summary["by_lineage_grade"]["A"]["pairs"], 2)

    def test_ref_at_sha_trailer_parses_cleanly(self):
        self.git("switch", "upstream")
        self.write("UpstreamOnly.kt", "class UpstreamOnly { val v = 2 }\n")
        up2 = self.commit("upstream v1.0.1")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "-s", "ours", up2,
                 "-m", f"Record upstream v1.0.1\n\nUpstream: notune/android_transcribe_app v1.0.1@{up2}")
        merges = fp.upstream_merges("HEAD")
        self.assertEqual(merges[0]["ref"], f"v1.0.1@{up2}")
        self.assertEqual(merges[0]["upstream_parent"], up2)
        self.assertEqual(hot.latest_upstream_release("HEAD")[:2], (up2, f"v1.0.1@{up2}"))
        self.assertEqual(
            grade.release({"baseline_evidence": {"upstream": {"ref": f"v1.0.1@{up2}"}}}, "upstream"),
            " v1.0.1",
        )
        self.assertEqual(
            grade.release({"baseline_evidence": {"upstream": {"ref": up2}}}, "upstream"),
            f" {up2[:12]}",
        )

    def test_backtest_single_upstream_replay_and_failure(self):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            status = backtest.main(["--history", self.base])
        self.assertEqual((status, out.getvalue()), (1, ""))
        self.assertIn("not a pass", err.getvalue())

        self.git("switch", "-c", "feature")
        self.write("B.kt", "fork\n")
        self.commit("feature")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "feature", "-m", "Merge pull request #7 from fork/feature")
        self.git("switch", "upstream")
        self.write("B.kt", "upstream\n")
        self.commit("upstream v2")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "-X", "ours", "upstream", "-m", "Upstream v2\n\nUpstream: notune/android_transcribe_app v2")
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            status = backtest.main(["--history", "main"])
        results = [json.loads(line) for line in out.getvalue().splitlines()]
        self.assertEqual(status, 0)
        self.assertEqual([(r["pr"], r["lineage"], r["added"]) for r in results], [(7, "upstream", ["B.kt"])])
        self.assertIn('"added_conflicts": 1', err.getvalue())

    def test_hotspots_checker_uses_verified_fork_base_and_enforces_budget(self):
        self.git("switch", "-c", "no-merges", self.upstream_v1)
        self.write("native.cpp", "\n".join(f"int line{i}() {{ return {i}; }}" for i in range(15)) + "\n")
        base_v1 = self.commit("baseline")
        self.write("native.cpp", "\n".join(f"int line{i}() {{ return {i + 100}; }}" for i in range(15)) + "\n")
        head_v1 = self.commit("rewrite cpp")
        # With SpeechDog's empty fork_bases, an unmerged history skips instead of guessing.
        self.assertEqual(hot.busy_file_edits(base_v1, head_v1), (None, []))
        fork_base_cfg = with_upstream(fg_config.load_config(), fork_bases=(self.upstream_v1,))
        with patch.object(fg_config, "load_config", return_value=fork_base_cfg):
            release, rows = hot.busy_file_edits(base_v1, head_v1)
            self.assertEqual(release, f"fork-base@{self.upstream_v1[:12]}")
            self.assertEqual(rows[0].path, "native.cpp")
            self.assertTrue(rows[0].over_budget())
            out = io.StringIO()
            self.assertFalse(hot.check(base_v1, head_v1, "", 180, 6, 3, out=out))
            self.assertIn("Hotspot: native.cpp", out.getvalue())
            reason = (
                "Hotspot: native.cpp\n"
                "Choice: Rewrite the native entry points to return the updated offsets.\n"
                "Alternative: Keep the old offsets and add a wrapper function in a new file.\n"
                "Compatibility: Both keep the exported function signatures unchanged for callers.\n"
                "Evidence: Unit tests verify each updated return value matches the new protocol.\n"
            )
            self.assertTrue(hot.check(base_v1, head_v1, reason, 180, 6, 3, out=io.StringIO()))
            with patch.dict("os.environ", {"SPEECHDOG_PR_BODY": ""}), redirect_stdout(io.StringIO()):
                self.assertEqual(hot.main(["--base", base_v1, "--head", head_v1]), 1)
            with patch.dict("os.environ", {"SPEECHDOG_PR_BODY": reason}), redirect_stdout(io.StringIO()):
                self.assertEqual(hot.main(["--base", base_v1, "--head", head_v1]), 0)


if __name__ == "__main__":
    unittest.main()
