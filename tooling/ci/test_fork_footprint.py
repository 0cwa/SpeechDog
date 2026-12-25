"""Focused tests for the SpeechDog fork footprint CLI."""

import importlib.util
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError


import sys
SCRIPT = Path(__file__).with_name("fork_footprint.py")
if str(SCRIPT.parent) not in sys.path:
    sys.path.insert(0, str(SCRIPT.parent))
spec = importlib.util.spec_from_file_location("fork_footprint", SCRIPT)
fp = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = fp
spec.loader.exec_module(fp)


class ForkFootprintTests(unittest.TestCase):
    @staticmethod
    def manifest_rows(out, parts):
        return [row for name in parts for row in json.loads((out / name).read_text())]

    class Response(io.BytesIO):
        def __init__(self, payload, headers=None):
            super().__init__(json.dumps(payload).encode())
            self.headers = headers or {}

        def __enter__(self):
            return self

        def __exit__(self, *args):
            self.close()

    def github_env(self):
        return patch.dict("os.environ", {"GITHUB_TOKEN": "test", "GITHUB_REPOSITORY": "owner/repo",
                                         "PR_NUMBER": "7"})

    def test_sticky_comment_checks_live_shas_and_updates_only_own_bot_comment(self):
        pr = {"head": {"sha": "head-full-sha"}, "base": {"sha": "base-full-sha"}}
        comments = [
            {"id": 1, "body": "<!-- speechdog-fork-footprint --> old", "user": {"type": "Bot", "login": "other[bot]"}},
            {"id": 2, "body": "<!-- speechdog-fork-footprint --> old", "user": {"type": "Bot", "login": "github-actions[bot]"}},
        ]
        requests = []

        def open_request(req, timeout):
            requests.append(req)
            if req.get_method() == "GET" and "/pulls/" in req.full_url:
                return self.Response(pr)
            if req.get_method() == "GET":
                return self.Response(comments)
            return self.Response({"id": 2})

        with self.github_env(), patch.object(fp, "urlopen", side_effect=open_request):
            result = fp.sticky_comment("full report", "base-full-sha", "head-full-sha")
        self.assertEqual(result["id"], 2)
        self.assertEqual([req.get_method() for req in requests], ["GET", "GET", "GET", "PATCH"])
        self.assertTrue(requests[-1].full_url.endswith("/issues/comments/2"))

    def test_sticky_comment_rechecks_revisions_immediately_before_write(self):
        current = {"head": {"sha": "head-full-sha"}, "base": {"sha": "base-full-sha"}}
        pull_reads = 0
        requests = []

        def open_request(req, timeout):
            nonlocal pull_reads
            requests.append(req)
            if "/pulls/" in req.full_url:
                pull_reads += 1
                if pull_reads == 2:
                    current["head"]["sha"] = "new-head"
                return self.Response(current)
            return self.Response([])

        with self.github_env(), patch.object(fp, "urlopen", side_effect=open_request):
            self.assertIsNone(fp.sticky_comment("report", "base-full-sha", "head-full-sha"))
        self.assertEqual([req.get_method() for req in requests], ["GET", "GET", "GET"])

    def test_sticky_comment_rejects_repo_and_pr_number_url_injection(self):
        for env, message in (({"GITHUB_REPOSITORY": "owner/repo?x=1"}, "owner/repository"),
                             ({"GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7/comments"}, "positive decimal")):
            values = {"GITHUB_TOKEN": "test", "GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7", **env}
            with patch.dict("os.environ", values):
                with self.assertRaisesRegex(ValueError, message):
                    fp.sticky_comment("body", "base", "head")

    def test_redirect_rejects_destinations_outside_github_api_origin(self):
        req = fp.Request("https://api.github.com/path", headers={"Authorization": "Bearer test"})
        handler = fp.GitHubApiRedirectHandler()
        for destination in ("https://attacker.invalid/collect", "http://api.github.com/path",
                            "https://api.github.com:8443/path", "https://user@api.github.com/path"):
            with self.subTest(destination=destination):
                self.assertIsNone(handler.redirect_request(req, None, 302, "Found", {}, destination))

    def test_redirect_keeps_credentials_for_same_origin(self):
        req = fp.Request("https://api.github.com/path", headers={"Authorization": "Bearer test"})
        redirected = fp.GitHubApiRedirectHandler().redirect_request(
            req, None, 302, "Found", {}, "https://api.github.com/next")
        self.assertEqual(redirected.headers.get("Authorization"), "Bearer test")

    def test_comment_is_bounded_and_paths_render_as_single_safe_code_spans(self):
        rendered = fp.inline_code("`\n<img src=x>" + "x" * 400)
        self.assertNotIn("\n", rendered)
        self.assertIn("<img src=x>", rendered)
        self.assertEqual(fp.inline_code("`path`"), "`` `path` ``")
        self.assertEqual(fp.inline_code("path`"), "`` path` ``")
        content = fp.bounded_comment("line\n" * 100_000)
        self.assertLessEqual(len(content.encode("utf-8")), fp.MAX_COMMENT_BYTES)
        self.assertIn("shortened to fit", content)

    def test_workflows_keep_read_only_producer_and_separate_privileged_commenter(self):
        root = SCRIPT.parent.parent.parent
        workflow = (root / ".github/workflows/fork-footprint.yml").read_text()
        consumer = (root / ".github/workflows/fork-footprint-comment.yml").read_text()
        self.assertIn("name: Fork footprint (advisory)", workflow)
        self.assertIn("  pull_request:", workflow)
        self.assertNotIn("pull_request_target", workflow + consumer)
        self.assertIn("permissions:\n  contents: read", workflow)
        self.assertNotIn("pull-requests: write", workflow)
        self.assertIn("repository: ${{ github.event.pull_request.base.repo.full_name }}", workflow)
        self.assertIn("ref: ${{ github.event.pull_request.base.sha }}", workflow)
        self.assertIn("persist-credentials: false", workflow)
        self.assertIn("actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1", workflow)
        self.assertIn("actions/setup-python@ece7cb06caefa5fff74198d8649806c4678c61a1", workflow)
        self.assertIn("git -c core.hooksPath=/dev/null -c core.fsmonitor=false fetch --no-tags --no-recurse-submodules", workflow)
        self.assertIn("refs/pull/$PR_NUMBER/head", workflow)
        self.assertIn("types: [opened, synchronize, reopened, ready_for_review, edited]", workflow)
        self.assertIn("github.event.changes.base != null", workflow)
        self.assertIn("tooling/ci/fork_footprint.py pr-report --base", workflow)
        self.assertIn("actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9", workflow)
        self.assertIn("name: Fork footprint comment", consumer)
        self.assertIn("workflow_run:", consumer)
        self.assertIn("actions/download-artifact@9000827ccba6bdab643e8b6fd33ac0654aef8333", consumer)
        self.assertIn("validate-run --event", consumer)
        self.assertIn("report_b64", consumer)
        self.assertIn("tooling/ci/fork_footprint.py post-report", consumer)
        self.assertIn("pull-requests: read", consumer)
        self.assertIn("pull-requests: write", consumer)
        self.assertEqual(consumer.count("persist-credentials: false"), 2)
        self.assertEqual(consumer.count("actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1"), 2)
        privileged = consumer.split("  comment:", 1)[1]
        self.assertNotIn("download-artifact", privileged)
        self.assertNotIn("git fetch", privileged)
        self.assertNotIn("refs/pull/", privileged)
        self.assertIn("ref: ${{ github.event.repository.default_branch }}", privileged)
        self.assertIn(
            """  group: >-
    fork-footprint-report-pr-${{ github.event.pull_request.number }}${{
      (github.run_attempt != '1' || (github.event.action == 'edited' && github.event.changes.base == null))
      && format('-isolated-{0}', github.run_id) || '' }}
  cancel-in-progress: true""",
            workflow,
        )
        self.assertIn("group: fork-footprint-comment-pr-${{ needs.validate.outputs.pr_number }}", consumer)
        self.assertNotIn("concurrency:", consumer.split("jobs:", 1)[0])
        self.assertIn('post-report --repository "$REPORTED_REPOSITORY" --pr "$PR_NUMBER" --base "$BASE_SHA" --head "$HEAD_SHA"', consumer)
        self.assertNotIn("--report-b64", consumer)
        self.assertEqual(consumer.count("group: fork-footprint-comment-pr-"), 1)
        self.assertIn("fetch-depth: 1", consumer.split("  comment:", 1)[0])
        self.assertIn("queue: max", consumer)
        build_workflow = (root / ".github/workflows/build.yml").read_text()
        self.assertIn("tooling-tests:", build_workflow)
        self.assertIn("python3 tooling/ci/verify_vendored.py", build_workflow)
        self.assertIn("python3 -m unittest discover -s tooling/ci -p 'test_*.py' -v", build_workflow)

    def test_conflict_paths_preserve_spaces_and_remove_status_suffix(self):
        section = "- app/src/main/kotlin/My Lock Manager.kt (both modified)\n- app/src/main/kotlin/Name (legacy).kt\n- file  (both modified)\n"
        self.assertEqual(fp.conflict_paths(section), {
            "app/src/main/kotlin/My Lock Manager.kt", "app/src/main/kotlin/Name (legacy).kt", "file "})

    def test_added_patch_lines_keep_content_starting_with_double_plus(self):
        patch = "diff --git a/file.kt b/file.kt\n--- a/file.kt\n+++ b/file.kt\n@@ -1 +1,4 @@\n+token\n++cryptoToken\n+++keyMaterial\n+value\u2028diff --git embedded\n"
        self.assertEqual(fp.added_patch_lines(patch), ["token", "+cryptoToken", "++keyMaterial", "value\u2028diff --git embedded"])

    def test_json_parts_bound_ascii_expanded_record_without_dropping_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            pointer, parts = fp.write_json_parts(out, "rows", [{"path": "雪" * 200, "label": "雲" * 200,
                                                                  "count": 1}], 80)
            self.assertTrue((out / pointer).exists())
            for name in parts:
                data = (out / name).read_bytes()
                self.assertLessEqual(len(data), 80)
                json.loads(data)
            rows = [row for name in parts for row in json.loads((out / name).read_text())]
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["count"], 1)
            self.assertIn("…", rows[0]["path"])
            self.assertIn("…", rows[0]["label"])

    def test_json_record_fitting_terminates_when_ellipsis_cannot_shrink(self):
        with self.assertRaisesRegex(ValueError, "cannot be shortened"):
            fp._fit_json_record({"path": "…"}, 1)

    def test_json_parts_try_compact_json_before_fitting_ascii_expansion(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            row = {"path": "ascii-" + "x" * 12 + "雪" * 8, "count": 1}
            pointer, parts = fp.write_json_parts(out, "compact", [row], 90)
            written = (out / parts[0]).read_bytes()
            self.assertLessEqual(len(written), 90)
            self.assertEqual(json.loads(written), [row])

    def test_json_parts_keep_pretty_json_when_each_split_part_fits(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            rows = [{"a": "b"}, {"c": "d"}]
            pointer, parts = fp.write_json_parts(out, "pretty", rows, 25)
            self.assertEqual(len(parts), 2)
            for name, row in zip(parts, rows):
                self.assertEqual((out / name).read_text(), json.dumps([row], indent=2) + "\n")

    def test_json_fitting_reduces_serialized_ascii_bytes_until_tiny_budget_fails(self):
        fitted = fp._fit_json_record({"a": "雪" * 10, "b": "x" * 10}, 40)
        self.assertLessEqual(len(json.dumps([fitted], ensure_ascii=True, separators=(",", ":")).encode("ascii")) + 1, 40)
        with self.assertRaisesRegex(ValueError, "cannot be shortened"):
            fp._fit_json_record({"path": "雪" * 100}, 12)

    def test_post_report_validates_identity_marker_head_and_bound(self):
        base = "b" * 40
        head = "a" * 40
        report = f"<!-- speechdog-fork-footprint -->\nBase: `{base}` · Head: `{head}`\n"
        encoded = fp.base64.b64encode(report.encode()).decode()
        with patch.dict("os.environ", {"GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7",
                                        "EXPECTED_REPOSITORY": "owner/repo", "EXPECTED_PR_NUMBER": "7",
                                        "EXPECTED_BASE_SHA": base, "EXPECTED_HEAD_SHA": head}), \
                patch.object(fp, "sticky_comment", return_value={"id": 1}) as post:
            self.assertEqual(fp.post_report("owner/repo", "7", base, head, encoded), {"id": 1})
            post.assert_called_once_with(report, base, head, config=fp.get_config())
            with self.assertRaisesRegex(ValueError, "repository, pull request number"):
                fp.post_report("other/repo", "7", base, head, encoded)
            with self.assertRaisesRegex(ValueError, "repository, pull request number"):
                fp.post_report("owner/repo", "8", base, head, encoded)
            with self.assertRaisesRegex(ValueError, "base or head SHA"):
                fp.post_report("owner/repo", "7", base, "c" * 40, encoded)
            with self.assertRaisesRegex(ValueError, "marker"):
                unmarked = f"Base: `{base}` · Head: `{head}`\n"
                fp.post_report("owner/repo", "7", base, head, fp.base64.b64encode(unmarked.encode()).decode())
            with patch.object(fp, "MAX_COMMENT_BYTES", 12):
                with self.assertRaisesRegex(ValueError, "size limit"):
                    fp.post_report("owner/repo", "7", base, head, encoded)

    def test_post_report_reads_encoded_payload_from_environment(self):
        base, head = "b" * 40, "a" * 40
        report = f"<!-- speechdog-fork-footprint -->\nBase: `{base}` · Head: `{head}`\n"
        encoded = fp.base64.b64encode(report.encode()).decode()
        env = {"GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7", "EXPECTED_REPOSITORY": "owner/repo",
               "EXPECTED_PR_NUMBER": "7", "EXPECTED_BASE_SHA": base, "EXPECTED_HEAD_SHA": head,
               "REPORT_B64": encoded}
        with patch.dict("os.environ", env), patch.object(fp, "sticky_comment", return_value={"id": 1}) as post:
            self.assertEqual(fp.main(["post-report", "--repository", "owner/repo", "--pr", "7",
                                      "--base", base, "--head", head]), 0)
        post.assert_called_once_with(report, base, head, config=fp.get_config())

    def test_workflow_run_fork_fallback_uses_encoded_head_and_validates_live_pr(self):
        sha = "a" * 40; base = "b" * 40; merge = "c" * 40
        run = {"event": "pull_request", "id": 12, "head_sha": sha, "head_branch": "feature/a b",
               "head_repository": {"full_name": "fork-owner/repo"}}
        pr = {"number": 7, "state": "open", "head": {"sha": sha, "repo": {"full_name": "fork-owner/repo"}},
              "base": {"sha": base, "repo": {"full_name": "owner/repo"}}}
        meta = {"run_id": 12, "run_head_sha": sha, "pr_number": 7, "base_sha": base,
                "head_sha": sha, "merge_sha": merge}
        responses = [self.Response([pr]), self.Response(pr)]
        requests = []

        def open_request(req, timeout):
            requests.append(req)
            return responses.pop(0)

        with patch.object(fp, "REPO", Path(".")), patch.object(fp, "urlopen", side_effect=open_request), \
                patch.object(fp, "git", return_value=b"true\n"), \
                patch.object(fp.subprocess, "run") as fetch, \
                patch.object(fp.subprocess, "check_output", side_effect=[merge + "\n", base + " " + sha]):
            result = fp.validate_workflow_run({"workflow_run": run, "pull_requests": []}, meta, "owner/repo", "token")
        self.assertEqual(result, {"pr_number": 7, "base_sha": base, "head_sha": sha})
        self.assertIn("head=fork-owner%3Afeature%2Fa+b", requests[0].full_url)
        self.assertEqual(len(requests), 2)
        fetch.assert_called_once()
        self.assertIn("--unshallow", fetch.call_args.args[0])
        stale = {**meta, "base_sha": "d" * 40}
        with patch.object(fp, "urlopen", return_value=self.Response([pr])), \
                patch.object(fp, "git") as shallow, patch.object(fp.subprocess, "run") as fetch:
            self.assertIsNone(fp.validate_workflow_run({"workflow_run": run}, stale, "owner/repo", "token"))
        shallow.assert_not_called()
        fetch.assert_not_called()

    def test_workflow_run_outputs_bounded_base64_report_after_validation(self):
        base, head = "b" * 40, "a" * 40
        full = f"Base: `{base}` · Head: `{head}`\n" + ("details\n" * 10000)
        bounded = fp.bounded_comment(full)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            event, meta, output, summary = (root / name for name in ("event.json", "meta.json", "output", "summary"))
            event.write_text("{}")
            meta.write_text("{}")
            env = {"GITHUB_OUTPUT": str(output), "GITHUB_REPOSITORY": "owner/repo",
                   "GITHUB_STEP_SUMMARY": str(summary), "GITHUB_TOKEN": "test"}
            with patch.dict("os.environ", env), \
                    patch.object(fp, "validate_workflow_run", return_value={"pr_number": 7, "base_sha": base,
                                                                              "head_sha": head}), \
                    patch.object(fp, "entanglement", return_value={}), \
                    patch.object(fp, "pr_markdown", return_value=full), \
                    patch.object(fp, "live_pr_revisions_match", return_value=True):
                self.assertEqual(fp.main(["validate-run", "--event", str(event), "--meta", str(meta)]), 0)
            values = dict(line.split("=", 1) for line in output.read_text().splitlines())
            self.assertEqual(values["should_comment"], "true")
            self.assertEqual(values["repository"], "owner/repo")
            self.assertEqual(values["pr_number"], "7")
            self.assertEqual(fp.base64.b64decode(values["report_b64"]).decode(), bounded)
            self.assertEqual(summary.read_text(), full)
            self.assertLess(len(bounded.encode()), len(full.encode()))

    def test_workflow_run_skips_comment_if_pr_moves_during_report_generation(self):
        base, head = "b" * 40, "a" * 40
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            event, meta, output, summary = (root / name for name in ("event.json", "meta.json", "output", "summary"))
            event.write_text("{}")
            meta.write_text("{}")
            env = {"GITHUB_OUTPUT": str(output), "GITHUB_REPOSITORY": "owner/repo", "GITHUB_TOKEN": "test",
                   "GITHUB_STEP_SUMMARY": str(summary)}
            with patch.dict("os.environ", env), \
                    patch.object(fp, "validate_workflow_run", return_value={"pr_number": 7, "base_sha": base,
                                                                              "head_sha": head}), \
                    patch.object(fp, "entanglement", return_value={}), \
                    patch.object(fp, "pr_markdown", return_value=f"<!-- speechdog-fork-footprint -->\nBase: `{base}` · Head: `{head}`\n"), \
                    patch.object(fp, "live_pr_revisions_match", return_value=False):
                self.assertEqual(fp.main(["validate-run", "--event", str(event), "--meta", str(meta)]), 0)
            self.assertEqual(output.read_text(), "should_comment=false\n")
            self.assertFalse(summary.exists())

    def test_workflow_run_validation_skips_ambiguous_or_mismatched_pr(self):
        sha = "a" * 40
        base = "b" * 40
        merge = "c" * 40
        run = {"event": "pull_request", "id": 12, "head_sha": sha, "head_branch": "feature",
               "head_repository": {"full_name": "fork/repo"}}
        matching = {"number": 7, "head": {"sha": sha, "repo": {"full_name": "fork/repo"}},
                    "base": {"repo": {"full_name": "owner/repo"}}}
        for prs in ([matching, matching], [dict(matching, number=8)], [],
                    [{"number": 7, "head": {"sha": sha, "repo": None}, "base": {"repo": {"full_name": "owner/repo"}}}]):
            with patch.object(fp, "urlopen", return_value=self.Response(prs)):
                self.assertIsNone(fp.validate_workflow_run({"workflow_run": run}, {"pr_number": 7},
                                                           "owner/repo", "token"))
        pr = {"number": 7, "head": {"sha": sha, "repo": {"full_name": "fork/repo"}},
              "base": {"sha": base, "repo": {"full_name": "owner/repo"}}}
        deleted_live_pr = {"number": 7, "head": {"sha": sha, "repo": None},
                           "base": {"sha": base, "repo": {"full_name": "owner/repo"}}}
        meta = {"run_id": 12, "run_head_sha": sha, "pr_number": 7, "base_sha": base,
                "head_sha": sha, "merge_sha": merge}
        with patch.object(fp, "REPO", Path(".")), \
                patch.object(fp, "urlopen", side_effect=[self.Response([pr]), self.Response(deleted_live_pr)]), \
                patch.object(fp, "git", return_value=b"false\n"), \
                patch.object(fp.subprocess, "run"), \
                patch.object(fp.subprocess, "check_output", side_effect=[merge + "\n", base + " " + sha]):
            self.assertIsNone(fp.validate_workflow_run({"workflow_run": run}, meta, "owner/repo", "token"))

    def test_sticky_comment_skips_when_live_pr_shas_changed(self):
        response = self.Response({"head": {"sha": "new-head"}, "base": {"sha": "base-full-sha"}})
        with self.github_env(), patch.object(fp, "urlopen", return_value=response) as open_request:
            self.assertIsNone(fp.sticky_comment("report", "base-full-sha", "head-full-sha"))
        open_request.assert_called_once()

    def test_sticky_comment_rejects_pagination_outside_github_api_origin(self):
        responses = [self.Response({"head": {"sha": "head-full-sha"}, "base": {"sha": "base-full-sha"}}),
                     self.Response([], {"Link": '<https://attacker.invalid/comments?page=2>; rel="next"'})]
        with self.github_env(), patch.object(fp, "urlopen", side_effect=responses) as open_request:
            with self.assertRaisesRegex(ValueError, "left api.github.com"):
                fp.sticky_comment("report", "base-full-sha", "head-full-sha")
        self.assertEqual(open_request.call_count, 2)

    def test_pr_report_writes_full_summary_before_graceful_403(self):
        with tempfile.TemporaryDirectory() as tmp:
            summary = Path(tmp) / "summary.md"
            error = HTTPError("https://api.github.com", 403, "forbidden", {}, None)
            with patch.dict("os.environ", {"GITHUB_STEP_SUMMARY": str(summary)}), \
                    patch.object(fp, "entanglement", return_value={"base": "base-full-sha", "head": "head-full-sha"}), \
                    patch.object(fp, "pr_markdown", return_value="## full report\n"), \
                    patch.object(fp, "sticky_comment", side_effect=error):
                self.assertEqual(fp.main(["pr-report", "--base", "base-full-sha", "--head", "head-full-sha", "--post-comment"]), 0)
            self.assertEqual(summary.read_text(), "## full report\n")

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_pr_markdown_reports_full_shas(self, _matches):
        report = {"base": "base-full-sha", "head": "head-full-sha", "upgrade_merges": [],
                  "upgrade_conflict_recurrence": [], "drift_intersection": [], "feature_collisions": []}
        with patch.object(fp, "baseline_upstreams", return_value={}), \
                patch.object(fp, "paths_between", return_value=[]), \
                patch.object(fp, "suspicious_upstream_trailers", return_value=[]), \
                patch.object(fp, "untrailered_upstream_merges", return_value=[]), \
                contextlib.redirect_stderr(io.StringIO()):
            body = fp.pr_markdown(report)
        self.assertIn("Base: `base-full-sha` · Head: `head-full-sha`", body)

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_all_flagged_files_precede_instructions_and_survive_before_details(self, _matches):
        import check_upstream_hotspots as busy
        rows = [busy.BusyFile(f"app/File{i}.kt", busy.Edit(7, 0, 8, 0, 0), 1, False, 6)
                for i in range(20)]
        pair = (busy.Edit(4, 2, 1, 0, 0), busy.Edit(11, 2, 9, 0, 0))
        revision = f"Base: `{'a'*40}` · Head: `{'b'*40}`"
        with patch.object(busy, "range_has_upstream_merge", return_value=False), \
                patch.object(busy, "busy_file_edits", return_value=("v1.0.0", rows)):
            body = "\n".join(fp.busy_upstream_lines("a"*40, "b"*40, {}, {rows[0].path: pair}, [revision]))
        table = body.partition("### Investigate")[0]
        self.assertEqual(table.count("| `app/"), 20)
        self.assertIn("**7 / 6** | 0 / 9 | 4 → 11 | Scattered edits, Existing changes", table)
        with patch.object(fp, "MAX_COMMENT_BYTES", 3000):
            short = fp.bounded_comment(body)
            self.assertLessEqual(len(short.encode()), 3000)
            self.assertIn(revision, short)
            self.assertIn("Actions summary", short)
            self.assertIn("### Verify", short)
            self.assertIn("Hotspot: path/to/file", short)
            self.assertEqual(fp.bounded_comment(short), short)

    def test_publisher_does_not_prescribe_a_different_target_policy(self):
        import check_upstream_hotspots as busy
        rows = [busy.BusyFile("Busy.kt", busy.Edit(7, 1, 0, 0, 0), 8, False)]
        with patch.object(fp, "ref_text", return_value="different policy") as read, \
                patch.object(busy, "range_has_upstream_merge", return_value=False), \
                patch.object(busy, "busy_file_edits", return_value=("v1.0.0", rows)):
            body = "\n".join(fp.busy_upstream_lines("target", "head", {}))
        read.assert_called_once_with("target", "tooling/ci/check_upstream_hotspots.py")
        self.assertIn("Advisory only", body)
        self.assertIn("Fork footprint", body)
        self.assertIn("Busy.kt", body)
        self.assertNotIn("Hotspot:", body)
        self.assertNotIn("--base target", body)

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_grader_fault_keeps_the_footprint_report(self, _matches):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            target = root / "app/src/main/kotlin/dev/notune/transcribe/App.kt"
            target.parent.mkdir(parents=True)
            target.write_text("class App\n")
            run("add", "."); run("commit", "-qm", "root")
            run("branch", "upstream")
            run("checkout", "-q", "upstream")
            (root / "upstream-only.txt").write_text("up\n")
            run("add", "."); run("commit", "-qm", "upstream commit")
            run("checkout", "-q", "-")
            run("merge", "--no-ff", "upstream", "-m", "Upstream v1\n\nUpstream: notune/android_transcribe_app v1")
            base = run("rev-parse", "HEAD")
            target.write_text("class App { val x = 1 }\n")
            run("add", "."); run("commit", "-qm", "pr"); head = run("rev-parse", "HEAD")

            import rebase_grade
            stderr = io.StringIO()
            with patch.object(rebase_grade, "analyze", side_effect=RuntimeError("boom\nFAKE")), \
                    contextlib.redirect_stderr(stderr):
                body = fp.pr_markdown(fp.entanglement(base, head, history_ref=base))
            self.assertIn("## Rebase burden: ? (advisory)", body)
            self.assertIn("Grade unavailable; see the log for the cause.", body)
            self.assertIn("Upstream files touched: **1**.", body)
            self.assertIn("boom\\nFAKE", stderr.getvalue())

    def test_domain_assignment_is_stable_and_covers_unknown_paths(self):
        self.assertEqual(fp.domain("app/src/main/kotlin/im/collie/speechdog/ipc/CallerTrust.kt")[0], "D1")
        self.assertEqual(fp.domain("app/src/main/aidl/im/collie/speechdog/worker/IEngineWorker.aidl")[0], "D1")
        self.assertEqual(fp.domain("decoder/src/lib.rs")[0], "D2")
        self.assertEqual(fp.domain("app/src/main/cpp/lock.cpp")[0], "D2")
        self.assertEqual(fp.domain("app/src/main/kotlin/dev/notune/transcribe/models/ModelStore.kt")[0], "D3")
        self.assertEqual(fp.domain("app/src/main/kotlin/dev/notune/transcribe/recognizer/RecognizerService.kt")[0], "D4")
        self.assertEqual(fp.domain("app/src/main/kotlin/dev/notune/transcribe/files/FileService.kt")[0], "D4")
        self.assertEqual(fp.domain("app/src/main/AndroidManifest.xml")[0], "D5")
        self.assertEqual(fp.domain("unknown/sample.txt")[0], "D6")

    def test_fork_vs_upstream_ownership_classification(self):
        upstream_tree = {
            "app/src/main/kotlin/dev/notune/transcribe/App.kt",
            "app/src/main/cpp/native.cpp",
            "app/src/main/cpp/lock.cpp",
            "app/src/main/res/values/strings.xml",
            "app/build.gradle.kts",
            "gradle.properties",
            "third_party/patches/transcribe.cpp.patch",
            "fastlane/metadata/android/en-US/title.txt",
            ".github/workflows/build.yml",
            "README.md",
        }
        fork_paths = (
            "app/src/main/aidl/im/collie/speechdog/ipc/v1/ITranscriptionService.aidl",
            "app/src/main/kotlin/im/collie/speechdog/ipc/CallerTrust.kt",
            "app/src/test/kotlin/im/collie/speechdog/ipc/CallerTrustTest.kt",
            "app/src/androidTest/kotlin/im/collie/speechdog/SpeechDogIsolatedTest.kt",
            "decoder/src/lib.rs",
            "fastlane/metadata/android/en-US/title.txt",
            "tooling/ci/fork_footprint.py",
            ".github/workflows/build.yml",
            "README.md",
            "NOTICE",
        )
        upstream_paths = (
            "app/src/main/kotlin/dev/notune/transcribe/App.kt",
            "app/src/main/cpp/native.cpp",
            "app/src/main/cpp/lock.cpp",
            "app/src/main/res/values/strings.xml",
            "app/build.gradle.kts",
            "gradle.properties",
            "third_party/patches/transcribe.cpp.patch",
        )
        for path in fork_paths:
            with self.subTest(fork=path):
                self.assertTrue(fp.is_fork_owned(path))
                self.assertFalse(fp.is_upstream_owned(path, upstream_tree))
        for path in upstream_paths:
            with self.subTest(upstream=path):
                self.assertFalse(fp.is_fork_owned(path))
                self.assertTrue(fp.is_upstream_owned(path, upstream_tree))
        self.assertTrue(fp.runtime_path("decoder/src/lib.rs"))
        self.assertFalse(fp.runtime_path("decoder/vendor/symphonia-format-isomp4/src/lib.rs"))

    def test_localized_string_detection_does_not_classify_build_properties(self):
        self.assertTrue(fp.is_string_path("app/src/main/res/values-fr/strings.xml"))
        self.assertTrue(fp.is_string_path("app/src/main/res/values-sv/strings2.xml"))
        self.assertTrue(fp.is_string_path("app/src/main/res/values/plurals.xml"))
        self.assertFalse(fp.is_string_path("app/src/main/res/values/colors.xml"))
        self.assertFalse(fp.is_string_path("app/src/main/resources/i18n/messages.properties"))
        self.assertFalse(fp.is_string_path("gradle.properties"))

    def test_chunks_respect_byte_budget_except_single_long_line(self):
        old = fp.MAX_PART_BYTES
        try:
            fp.MAX_PART_BYTES = 10
            parts = fp.chunks("abc\ndefgh\nijk\n")
            self.assertEqual("".join(parts), "abc\ndefgh\nijk\n")
            self.assertTrue(all(len(part.encode()) <= 10 for part in parts))
        finally:
            fp.MAX_PART_BYTES = old

    def test_git_diff_never_runs_external_diff_or_textconv(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fp.REPO = root

            def run(*args):
                subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

            run("init", "-q")
            run("config", "user.name", "Test")
            run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            marker = root / "external-called"
            external = root / "external-tool"
            external.write_text(f"#!/bin/sh\ntouch '{marker}'\n")
            external.chmod(0o755)
            run("config", "diff.external", str(external))
            run("config", "diff.unsafe.textconv", str(external))
            (root / ".gitattributes").write_text("*.txt diff=unsafe\n")
            (root / "sample.txt").write_text("first\n")
            run("add", ".")
            run("commit", "-qm", "first")
            first = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
            (root / "sample.txt").write_text("second\n")
            run("add", ".")
            run("commit", "-qm", "second")
            second = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
            fp.paths_between(first, second)
            fp.diff_text(first, second)
            self.assertFalse(marker.exists())

    def test_git_path_lists_are_nul_delimited_and_per_file_diffs_are_literal(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            names = ["line\nbreak.kt", ":(glob)other*.kt"]
            for i, name in enumerate(names):
                path = root / name; path.write_text(f"before-{i}\n")
            run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
            for i, name in enumerate(names):
                (root / name).write_text(f"after-{i}\n")
            run("add", "."); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")
            self.assertEqual(fp.paths_between(base, head), sorted(names))
            patch = fp.diff_text(base, head, [names[1]])
            self.assertIn("after-1", patch)
            self.assertNotIn("after-0", patch)

    def test_numstat_and_hunks_handle_quoted_unicode_and_non_utf8_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            names = ['quote " and 雪.kt', os.fsdecode(b"invalid-\xff.kt"),
                     "space b/ inside b/name.kt", "control-\x07-and-\x08.kt"]
            for i, name in enumerate(names):
                path = root / name; path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(f"before-{i}\n")
            localized = root / "app/src/main/res/values-fr/strings.xml"
            localized.parent.mkdir(parents=True); localized.write_text("<resources/>\n")
            binary = root / "binary.dat"; binary.write_bytes(b"\x00\xffbefore")
            run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
            for i, name in enumerate(names):
                (root / name).write_text(f"after-{i}\n")
            localized.write_text("<resources>texte</resources>\n")
            binary.write_bytes(b"\x00\xfeafter")
            run("add", "."); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")
            stat = fp.diff_numstat(base, head)
            self.assertEqual(stat[names[0]], (1, 1))
            self.assertEqual(stat[names[1]], (1, 1))
            self.assertEqual(stat[names[2]], (1, 1))
            self.assertEqual(stat[names[3]], (1, 1))
            self.assertEqual(stat["app/src/main/res/values-fr/strings.xml"], (1, 1))
            self.assertEqual(stat["binary.dat"], (0, 0))
            count, path_counts, spans = fp.diff_hunk_metadata(base, head, names)
            self.assertEqual(count, 4)
            self.assertEqual(path_counts, {name: 1 for name in names})
            self.assertEqual(set(spans), set(names))
            literal = "literal-\\xff.kt"
            raw_byte = os.fsdecode(b"raw-\xff.kt")
            safe = fp.json_safe({literal: literal, raw_byte: raw_byte})
            self.assertEqual(len(safe), 2)
            self.assertEqual(safe["literal-\\\\xff.kt"], "literal-\\\\xff.kt")
            self.assertEqual(safe[r"raw-\xff.kt"], r"raw-\xff.kt")
            self.assertIn(r"invalid-\xff.kt", fp.inline_code(names[1]))

    def test_tree_diff_respects_diff_attributes_and_attr_source_refs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            (root / ".gitattributes").write_text("sample.txt diff\n")
            (root / "sample.txt").write_text("before\n")
            run("add", "."); run("commit", "-qm", "text diff enabled")
            base = run("rev-parse", "HEAD").decode().strip()
            (root / ".gitattributes").write_text("sample.txt -diff\n")
            (root / "sample.txt").write_text("after\n")
            run("add", "."); run("commit", "-qm", "text diff disabled")
            head = run("rev-parse", "HEAD").decode().strip()

            def attr(source=None):
                args = ["check-attr", "-z"]
                if source:
                    args.extend(["--source", source])
                args.extend(["diff", "--", "sample.txt"])
                return run(*args).split(b"\0")

            self.assertEqual(attr(base), [b"sample.txt", b"diff", b"set", b""])
            self.assertEqual(attr(head), [b"sample.txt", b"diff", b"unset", b""])
            self.assertEqual(attr(), [b"sample.txt", b"diff", b"unset", b""])
            count, path_counts, spans = fp.diff_hunk_metadata(base, head, ["sample.txt"], attr_source=base)
            self.assertEqual(count, 1)
            self.assertEqual(path_counts, {"sample.txt": 1})
            self.assertEqual(spans["sample.txt"][0]["old_count"], 1)
            self.assertEqual(fp.diff_numstat(base, head, attr_source=base)["sample.txt"], (1, 1))
            self.assertIn("-before", fp.diff_text(base, head, ["sample.txt"], attr_source=base))
            default_count, _, _ = fp.diff_hunk_metadata(base, head, ["sample.txt"])
            self.assertEqual(default_count, 0)

    def test_hunks_for_file_replaced_by_directory_count_exact_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            (root / "node").write_text("old file\n")
            run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
            (root / "node").unlink()
            (root / "node").mkdir()
            (root / "node/child.kt").write_text("new child\n")
            run("add", "-A"); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")
            count, path_counts, spans = fp.diff_hunk_metadata(base, head, ["node", "node/child.kt"])
            self.assertEqual(count, 2)
            self.assertEqual(path_counts, {"node": 1, "node/child.kt": 1})
            self.assertEqual(spans["node"][0]["old_count"], 1)
            self.assertEqual(spans["node"][0]["new_count"], 0)

    def test_hunk_metadata_overrides_diff_noprefix_and_keeps_spans(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false"); run("config", "diff.noprefix", "true")
            source = root / "sample.kt"
            source.write_text("".join(f"line {number}\n" for number in range(1, 21)))
            run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
            lines = source.read_text().splitlines()
            lines[1] = "changed 2\u2028diff --git embedded"
            lines[17] = "changed 18"
            source.write_text("\n".join(lines) + "\n")
            run("add", "."); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")

            count, path_counts, spans = fp.diff_hunk_metadata(base, head, ["sample.kt"])

            self.assertEqual(count, 2)
            self.assertEqual(path_counts, {"sample.kt": 2})
            self.assertEqual(spans, {"sample.kt": [
                {"old_start": 1, "old_count": 5, "new_start": 1, "new_count": 5},
                {"old_start": 15, "old_count": 6, "new_start": 15, "new_count": 6},
            ]})

    def test_provenance_uses_upstream_contents_and_merge_evidence(self):
        head = {"local.kt": b"local", "upstream.kt": b"upstream", "edited.kt": b"speechdog", "seam.kt": b"resolution"}
        trees = {"upstream": {"upstream.kt": b"upstream", "edited.kt": b"upstream", "seam.kt": b"upstream"}}
        self.assertEqual(fp.provenance("local.kt", head, trees), "speechdog-original")
        self.assertEqual(fp.provenance("upstream.kt", head, trees), "upstream-inherited")
        self.assertEqual(fp.provenance("edited.kt", head, trees), "speechdog-modified")
        self.assertEqual(fp.provenance("seam.kt", head, trees, {"seam.kt": {b"resolution"}}), "upgrade-seam")

    def test_security_leads_read_codeql_reviews_from_requested_head(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            reviewed = root / ".github/codeql/reviewed-findings.json"
            reviewed.parent.mkdir(parents=True)
            reviewed.write_text('{"reviews":[{"id":"head-id","rule":"head-rule","disposition":"accepted","location":{"uri":"head.kt"}}]}\n')
            run("add", "."); run("commit", "-qm", "head sources")
            requested = run("rev-parse", "HEAD")
            reviewed.write_text('{"reviews":[{"id":"worktree-id"}]}\n')
            leads = fp.security_leads(requested, [])
            codeql = [lead for lead in leads if lead["kind"] == "reviewed-codeql"]
            self.assertEqual([lead["id"] for lead in codeql], ["head-id"])

    def test_feature_pattern_matching_matches_component_globs(self):
        self.assertTrue(fp.feature_matches("app/src/main/kotlin/a/B.kt".split("/"), "app/**/B.kt"))
        self.assertFalse(fp.feature_matches("app/src/main/kotlin/a/B.kt".split("/"), "app/*/B.kt"))

    def test_upstream_drift_is_limited_to_fork_modified_upstream_paths(self):
        p_modified = "app/src/main/kotlin/dev/notune/transcribe/App.kt"
        p_pristine = "app/src/main/kotlin/dev/notune/transcribe/HomeScreen.kt"
        p_reverted = "app/src/main/cpp/native.cpp"
        p_fork = "app/src/main/kotlin/im/collie/speechdog/ipc/CallerTrust.kt"
        upstream = {p_modified: b"up", p_pristine: b"up", p_reverted: b"up"}
        base = {p_modified: b"fork-v1", p_pristine: b"up", p_reverted: b"fork-v1", p_fork: b"fork"}
        head = {p_modified: b"fork-v2", p_pristine: b"fork-v1", p_reverted: b"up", p_fork: b"fork-v2"}
        self.assertEqual(fp.drift_paths({p_modified, p_pristine, p_reverted, p_fork}, upstream, base, head, single_upstream=True), [p_modified])
        self.assertEqual(fp.drift_paths({p_modified}, upstream, base, head, [{p_modified: b"fork-v2"}], single_upstream=True), [])

    def test_pr_markdown_separates_fork_owned_and_upstream_owned_changes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            up_file = root / "app/src/main/kotlin/dev/notune/transcribe/App.kt"
            up_file.parent.mkdir(parents=True)
            up_file.write_text("class App\n")
            fork_file = root / "app/src/main/kotlin/im/collie/speechdog/ipc/CallerTrust.kt"
            fork_file.parent.mkdir(parents=True)
            fork_file.write_text("object CallerTrust\n")
            fastlane = root / "fastlane/metadata/android/en-US/title.txt"
            fastlane.parent.mkdir(parents=True)
            fastlane.write_text("SpeechDog\n")
            run("add", "."); run("commit", "-qm", "root")
            run("branch", "upstream")
            run("checkout", "-q", "upstream")
            (root / "upstream-only.txt").write_text("up\n")
            run("add", "."); run("commit", "-qm", "upstream commit")
            run("checkout", "-q", "-")
            run("merge", "--no-ff", "upstream", "-m", "Upstream v1\n\nUpstream: notune/android_transcribe_app v1")
            base = run("rev-parse", "HEAD")

            up_file.write_text("class App { val x = 1 }\n")
            fork_file.write_text("object CallerTrust { val y = 2 }\n")
            fastlane.write_text("SpeechDog App\n")
            run("add", "."); run("commit", "-qm", "pr"); head = run("rev-parse", "HEAD")

            body = fp.pr_markdown(fp.entanglement(base, head, history_ref=base))
            self.assertIn("- Upstream files touched: **1**. Estimated changes: **1 hunk, 1 replaced, +0 inserted, -0 deleted, 0 decision lines**.", body)
            self.assertIn("`app/src/main/kotlin/dev/notune/transcribe/App.kt`", body)
            self.assertNotIn("`app/src/main/kotlin/im/collie/speechdog/ipc/CallerTrust.kt`", body)
            self.assertNotIn("`fastlane/metadata/android/en-US/title.txt`", body)

    def test_manifest_and_dossier_follow_requested_head(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q")
            run("config", "user.name", "Test")
            run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            (root / "base.txt").write_text("base\n")
            run("add", "base.txt"); run("commit", "-qm", "base")
            requested = run("rev-parse", "HEAD")
            report = fp.dossiers("HEAD", root / "dossier")
            self.assertEqual(report["head"], requested)
            self.assertEqual(set(report["domains"]), {f"D{i}" for i in range(1, 7)})
            self.assertEqual(set(report["provenance_counts"]), set(fp.provenance_classes(fp.get_config())))
            self.assertTrue((root / "dossier/index.json").is_file())
            self.assertTrue((root / "dossier/security-leads.json").is_file())

    def test_entanglement_uses_resolved_refs_and_localized_ratio(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid"); run("config", "commit.gpgsign", "false")
            (root / "code.kt").write_text("old\n")
            (root / "app/src/main/res/values-fr/strings.xml").parent.mkdir(parents=True)
            (root / "app/src/main/res/values-fr/strings.xml").write_text("<resources/>\n")
            run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
            (root / "code.kt").write_text("new\n")
            (root / "app/src/main/res/values-fr/strings.xml").write_text("<resources>text</resources>\n")
            run("add", "."); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")
            report = fp.entanglement(base, head)
            self.assertEqual(report["base"], base)
            self.assertEqual(report["head"], head)
            self.assertEqual(report["added_code_to_localized_string_ratio"]["code"], 1)
            self.assertEqual(report["added_code_to_localized_string_ratio"]["localized_strings"], 1)
            self.assertIn("## Fork entanglement", fp.markdown(report))
            self.assertEqual(fp.diff_text(base, head, []), "")
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                self.assertEqual(fp.main(["entanglement", "--base", base, "--head", head, "--json"]), 0)
            self.assertEqual(json.loads(output.getvalue())["head"], head)

    def test_pr_delta_uses_merge_base_and_feature_catalog_uses_trusted_base(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
            run("config", "commit.gpgsign", "false")
            source = root / "app/src/main/kotlin/Feature.kt"; source.parent.mkdir(parents=True)
            source.write_text("class Feature { val original = true }\n")
            catalog = root / "tooling/features.toml"; catalog.parent.mkdir(parents=True)
            catalog.write_text('[features.one]\npaths=["app/**"]\n[features.two]\npaths=["app/**"]\n')
            run("add", "."); run("commit", "-qm", "common"); common = run("rev-parse", "HEAD")
            run("checkout", "-qb", "target")
            (root / "target-only.kt").write_text("target\n"); run("add", "."); run("commit", "-qm", "target advance")
            base = run("rev-parse", "HEAD")
            run("checkout", "-q", common); run("checkout", "-qb", "pr")
            source.write_text("class Feature { val changed = true }\n")
            catalog.write_text('[features.one]\npaths=["app/**"]\n[features.two]\npaths=["app/**"]\n[features.three]\npaths=["app/**"]\n')
            run("add", "."); run("commit", "-qm", "PR change"); head = run("rev-parse", "HEAD")
            standalone = fp.entanglement(base, head)
            pr = fp.entanglement(base, head, history_ref=base)
            self.assertEqual(pr["base"], base)
            self.assertEqual(pr["delta_base"], common)
            self.assertEqual(pr["added_code_to_localized_string_ratio"]["code"], 3)
            self.assertEqual(standalone["feature_collisions"][0]["layers"], ["one", "three", "two"])
            self.assertEqual(pr["feature_collisions"], [])
            standalone_output = io.StringIO()
            with contextlib.redirect_stdout(standalone_output):
                self.assertEqual(fp.main(["entanglement", "--base", base, "--head", head, "--json"]), 0)
            self.assertEqual(json.loads(standalone_output.getvalue())["feature_collisions"], standalone["feature_collisions"])
            pr_output = io.StringIO()
            with contextlib.redirect_stdout(pr_output):
                self.assertEqual(fp.main(["pr-report", "--base", base, "--head", head, "--json"]), 0)
            self.assertEqual(json.loads(pr_output.getvalue())["feature_collisions"], [])

    def test_dossier_discovers_upstream_merge_and_security_lead_from_ref(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid"); run("config", "commit.gpgsign", "false")
            (root / "base.kt").write_text("base\n"); run("add", "."); run("commit", "-qm", "base")
            run("branch", "upstream")
            run("checkout", "-q", "upstream")
            target = root / "app/src/main/kotlin/dev/notune/transcribe/AppPermissions.kt"
            target.parent.mkdir(parents=True)
            target.write_text("class AppPermissions { val permission = true }\n")
            upstream_import = root / "app/src/main/kotlin/dev/notune/transcribe/UpstreamImport.kt"
            upstream_import.write_text("class UpstreamImport\n")
            run("add", "."); run("commit", "-qm", "upstream permission change")
            upstream_sha = run("rev-parse", "HEAD")
            run("checkout", "-q", "-")
            (root / "speechdog.kt").write_text("speechdog\n"); run("add", "."); run("commit", "-qm", "speechdog change")
            run("merge", "--no-ff", "upstream", "-m", "Upstream v1.0.1 update", "-m", "Upstream: notune/android_transcribe_app v1.0.1")
            head = run("rev-parse", "HEAD")
            report = fp.dossiers(head, root / "dossier")
            self.assertEqual(report["upstream_merges"][0]["upstream_parent"], upstream_sha)
            self.assertEqual(report["security_leads"], 1)
            all_rows = [row for domain in report["domains"].values()
                        for row in self.manifest_rows(root / "dossier", domain["manifest_parts"])]
            self.assertFalse(any(row["path"] == "app/src/main/kotlin/dev/notune/transcribe/UpstreamImport.kt" for row in all_rows))
            self.assertFalse(any(row["path"] == "app/src/main/kotlin/dev/notune/transcribe/AppPermissions.kt" for row in all_rows))
            self.assertFalse(list((root / "dossier").glob("d6-upstream-*.diff")))

    def test_nested_upgrade_merge_is_found_and_dossiers_are_runtime_only_and_bounded(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); fp.REPO = root

            def run(*args):
                return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout.decode().strip()

            run("init", "-q"); main_branch = run("branch", "--show-current"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid"); run("config", "commit.gpgsign", "false")
            runtime = root / "app/src/main/kotlin/dev/notune/transcribe/engine/Native.kt"; runtime.parent.mkdir(parents=True)
            runtime.write_text("class Native { val old = true }\n")
            run("add", "."); run("commit", "-qm", "base"); run("branch", "upstream"); run("checkout", "-q", "upstream")
            runtime.write_text("class Native { val upstream = true }\n")
            noise = root / "app/src/main/res/values-fr/strings.xml"; noise.parent.mkdir(parents=True); noise.write_text("<resources/>\n")
            run("add", "."); run("commit", "-qm", "upstream"); run("checkout", "-q", main_branch); run("checkout", "-q", "-b", "pr")
            upstream_sha = run("rev-parse", "upstream")
            ipc = root / "app/src/main/kotlin/im/collie/speechdog/ipc/CallerTrust.kt"
            ipc.parent.mkdir(parents=True)
            ipc.write_text("object CallerTrust\n")
            run("add", "."); run("commit", "-qm", "speechdog edit")
            run("merge", "--no-ff", "upstream", "-m", "Upstream upgrade", "-m", "Upstream: notune/android_transcribe_app v1.0.1")
            run("commit", "--amend", "-m", "Upstream upgrade", "-m", "Conflicts at merge time:\n- app/src/main/kotlin/dev/notune/transcribe/engine/Native.kt (both modified)\n\nUpstream: notune/android_transcribe_app v1.0.1")
            upgrade = run("rev-parse", "HEAD")
            run("checkout", "-q", main_branch)
            (root / "pr.txt").write_text("PR\n"); run("add", "."); run("commit", "-qm", "prepare PR")
            run("merge", "--no-ff", "pr", "-m", "Merge pull request")
            runtime.write_text("class Native { val speechdog = true }\n")
            run("add", "."); run("commit", "-qm", "Resolve conflict in Native")
            merges = fp.upstream_merges(fp.resolve("HEAD"))
            self.assertIn(upgrade, [m["commit"] for m in merges])
            report = fp.dossiers("HEAD", root / "dossier", max_kb=1)
            incremental = fp.dossiers("HEAD", root / "incremental", since_ref=upgrade, max_kb=1)
            self.assertTrue((root / "dossier/INDEX.md").is_file())
            self.assertEqual(incremental["upstream_merges"], [])
            self.assertTrue((root / "dossier/d1-files.json").is_file())
            all_files = [f for d in report["domains"].values()
                         for f in self.manifest_rows(root / "dossier", d["manifest_parts"])]
            self.assertTrue(any(f["path"] == "app/src/main/kotlin/dev/notune/transcribe/engine/Native.kt" and f["provenance"] == "speechdog-modified" for f in all_files))
            entangled = fp.entanglement(None, "HEAD")
            conflict_rows = {row["path"]: row["count"] for row in entangled["upgrade_conflict_recurrence"]}
            self.assertEqual(conflict_rows["app/src/main/kotlin/dev/notune/transcribe/engine/Native.kt"], 2)
            self.assertEqual(entangled["base"], upstream_sha)
            self.assertTrue(entangled["upgrade_hunk_scatter"][0]["spans"])
            self.assertFalse(any(f["path"] == "app/src/main/res/values-fr/strings.xml" for f in all_files))
            oversized = [(path.name, path.stat().st_size) for path in (root / "dossier").iterdir()
                         if path.is_file() and path.stat().st_size > 1024]
            self.assertFalse(oversized, f"outputs exceeded --max-kb: {oversized}")
            self.assertGreater(report["domains"]["D1"]["file_count"], 0)
            self.assertTrue(report["domains"]["D1"]["manifest_parts"])
            incremental_files = [f for d in incremental["domains"].values()
                                 for f in self.manifest_rows(root / "incremental", d["manifest_parts"])]
            self.assertTrue(any(f["path"] == "app/src/main/kotlin/dev/notune/transcribe/engine/Native.kt" for f in incremental_files))
            self.assertTrue(any("CallerTrust" in path.read_text()
                                for path in (root / "dossier").glob("d1-original-*.diff")))
            index_pointer = json.loads((root / "dossier/index.json").read_text())
            self.assertIn("runtime_file_rows", index_pointer)
            self.assertIn("provenance_counts", index_pointer)
            self.assertIn("security_leads", index_pointer)


if __name__ == "__main__":
    unittest.main()
