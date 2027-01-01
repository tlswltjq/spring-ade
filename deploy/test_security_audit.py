import io
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch

import security_audit as audit


class AuditTest(unittest.TestCase):
    def setUp(self):
        self.data = {
            "": {"id": 42, "visibility": "public", "default_branch": "a/b"},
            "/collaborators?per_page=100&page=1": [{"role_name": "admin", "login": "PRIVATE"}],
            "/branches/a%2Fb": {"protected": False},
            "/rules/branches/a%2Fb?per_page=100&page=1": [],
            "/interaction-limits": {},
            "/actions/permissions/workflow": {"default_workflow_permissions": "read",
                                               "can_approve_pull_request_reviews": False},
            "/actions/permissions/fork-pr-contributor-approval": {"approval_policy": "all_external_contributors"},
        }

    def report(self, project="42 READY TRIAGE REVIEW 0 DOCUMENTS"):
        def fetch(path):
            result = self.data[path]
            if isinstance(result, Exception):
                raise result
            return result

        output = io.StringIO()
        with redirect_stdout(output):
            audit.report(fetch, project)
        text = output.getvalue()
        self.assertNotIn("PRIVATE", text)
        return text

    def test_empty_rules_and_partial_failure(self):
        self.data["/interaction-limits"] = audit.Unknown("HTTP 403")
        text = self.report()
        for expected in ("규칙 세트 적용 규칙", "없음", "미확인", "HTTP 403", "admin 1명",
                         "TRIAGE", "REVIEW", "all_external_contributors", "UTC"):
            self.assertIn(expected, text)

    def test_denied_rules_are_not_empty_rules(self):
        self.data["/rules/branches/a%2Fb?per_page=100&page=1"] = audit.Unknown("HTTP 403")
        self.assertIn("규칙 세트 적용 규칙 — 미확인", self.report())

    def test_classic_and_ruleset_checks(self):
        self.data["/branches/a%2Fb"]["protected"] = True
        self.data["/branches/a%2Fb/protection"] = {"required_status_checks": {"contexts": ["ci"]}}
        self.data["/rules/branches/a%2Fb?per_page=100&page=1"] = [
            {"type": "required_status_checks", "parameters": {"required_status_checks": [{"context": "test"}]}}]
        text = self.report("42 READY AUTO MERGE 1 DOCUMENTS")
        for expected in ("ci", "test", "목표만", "AUTO"):
            self.assertIn(expected, text)

    def test_pagination(self):
        self.data["/collaborators?per_page=100&page=1"] *= 100
        self.data["/collaborators?per_page=100&page=2"] = [{"role_name": "read"}]
        self.assertIn("read 1명", self.report())

    def test_repository_mismatch_and_missing_project(self):
        for row in ("43 READY AUTO MERGE 0 DOCUMENTS", None):
            text = self.report(row)
            self.assertNotIn("MERGE", text)
            self.assertIn("미확인", text)

    def test_metadata_unavailable_keeps_independent_settings(self):
        self.data[""] = audit.Unknown("HTTP 404")
        text = self.report()
        self.assertIn("all_external_contributors", text)
        self.assertIn("HTTP 404", text)

    def test_no_admin_no_report(self):
        with patch("os.geteuid", return_value=1000), patch("security_audit.report") as report:
            with self.assertRaises(SystemExit):
                audit.main(["owner/repo"])
            report.assert_not_called()

    def test_invalid_repository(self):
        with patch("os.geteuid", return_value=0):
            for name in ("../test", "owner/repo?token", "x/y/z", "x/'"):
                with self.assertRaises(SystemExit):
                    audit.main([name])

    def test_http_error_never_echoes_body_or_follows_redirect(self):
        self.assertIsNone(audit.NoRedirect().redirect_request(None, None, 302, "", {}, "https://example.com"))
        with patch("security_audit.build_opener") as factory:
            client = factory.return_value
            for status in (302, 403, 429, 503):
                client.open.side_effect = audit.HTTPError("url", status, "PRIVATE", {}, io.BytesIO(b"PRIVATE"))
                with self.assertRaises(audit.Unknown) as caught:
                    audit.github("a/b", "PRIVATE")("")
                self.assertNotIn("PRIVATE", str(caught.exception))
            self.assertEqual(4, client.open.call_count)
            for call in client.open.call_args_list:
                self.assertEqual("GET", call.args[0].get_method())

    def test_secret_input_not_in_arguments_or_report(self):
        with patch("os.geteuid", return_value=0), patch("getpass.getpass", return_value="PRIVATE"), \
                patch("security_audit.github", return_value=self.data.__getitem__), \
                patch("subprocess.run") as run, redirect_stdout(io.StringIO()) as output:
            run.return_value.stdout = "42 READY OFF OFF 0 DOCUMENTS"
            audit.main(["owner/repo", "--token"])
            self.assertNotIn("PRIVATE", output.getvalue())
            self.assertNotIn("PRIVATE", str(run.call_args))
            self.assertIn("라벨 요청 꺼짐", output.getvalue())
            self.assertTrue(run.call_args.args[0][-1].strip().startswith("select "))

    def test_missing_fields_and_unprintable_data(self):
        self.data["/actions/permissions/workflow"] = {}
        self.data["/collaborators?per_page=100&page=1"] = [{"role_name": "PRIVATE\n"}]
        self.assertIn("Actions 기본 토큰 — 미확인", self.report())

    def test_non_ready_and_ambiguous_projects(self):
        for row in ("42 PAUSED AUTO MERGE 0 DOCUMENTS", "42 READY OFF OFF 0 DOCUMENTS\n41 READY AUTO MERGE 0 DOCUMENTS"):
            self.assertIn("구현 요청 — 미확인", self.report(row))

    def test_protected_without_detail_is_not_unprotected(self):
        self.data["/branches/a%2Fb"]["protected"] = True
        self.data["/branches/a%2Fb/protection"] = audit.Unknown("HTTP 403")
        text = self.report()
        self.assertIn("보호 켜짐", text)
        self.assertNotIn("보호 꺼짐", text)
        self.assertIn("HTTP 403", text)

    def test_goal_only_reviews_external_prs(self):
        text = self.report("42 READY AUTO MERGE 1 DOCUMENTS")
        self.assertIn("외부 PR 리뷰 — REVIEW", text)
        self.assertIn("목표만", text)

    def test_second_page_and_unavailable_page(self):
        path = "/rules/branches/a%2Fb?per_page=100&page="
        self.data[path + "1"] = [{"type": "pull_request"}] * 100
        self.data[path + "2"] = [
            {"type": "required_status_checks", "parameters": {"required_status_checks": [{"context": "late-check"}]}}]
        self.assertIn("late-check", self.report())
        self.data[path + "2"] = audit.Unknown("HTTP 403")
        self.assertIn("규칙 세트 적용 규칙 — 미확인", self.report())

    def test_protection_advice_includes_rulesets(self):
        self.assertIn("규칙 세트와 함께", self.report())

    def test_halted_is_distinct_from_disabled(self):
        self.assertIn("자동 병합 — 중단됨", self.report("42 READY AUTO HALTED 0 DOCUMENTS"))

    def test_incomplete_list_never_returns_partial_count(self):
        with self.assertRaises(audit.Unknown):
            list(audit.pages(lambda _: [None] * 100, "/rules"))
