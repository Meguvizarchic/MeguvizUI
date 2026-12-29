# Copyright (c) 2026 jichuo1
# SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
#
# Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
# Access, use, training, evaluation, or feeding of this work by or into
# Anthropic, PBC or any Claude model/service is strictly prohibited under
# Part I of LICENSE. Part I controls absolutely over Part II.

"""Unit contracts for P2 host gate lint report validation."""
from __future__ import annotations

import os
from pathlib import Path
import tempfile
import time
import unittest

from p2_gates import check_lint_report


class P2LintReportContractTest(unittest.TestCase):
    def test_clean_or_informational_lint_report_passes(self):
        with tempfile.TemporaryDirectory() as directory:
            started = time.time()
            report = Path(directory) / "lint-results-debug.xml"
            report.write_text('<issues format="6" by="lint 9.4.1"></issues>\n', encoding="utf-8")
            self.assertIsNone(check_lint_report(report, started, "plan"))

            report.write_text(
                '<issues format="6"><issue id="InfoNote" severity="Information" message="note"/></issues>\n',
                encoding="utf-8",
            )
            self.assertIsNone(check_lint_report(report, started, "plan"))

    def test_warning_error_and_fatal_findings_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            started = time.time()
            report = Path(directory) / "lint-results-debug.xml"
            for severity in ("Warning", "Error", "Fatal"):
                report.write_text(
                    f'<issues format="6"><issue id="Check" severity="{severity}" message="bad"/></issues>\n',
                    encoding="utf-8",
                )
                error = check_lint_report(report, started, "recycler")
                self.assertIsNotNone(error)
                self.assertIn("Lint findings: recycler", error)

    def test_missing_stale_or_malformed_lint_report_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            now = time.time()
            missing = Path(directory) / "missing.xml"
            self.assertIn("Missing or stale lint report: text", check_lint_report(missing, now, "text") or "")

            stale = Path(directory) / "stale.xml"
            stale.write_text("<issues/>", encoding="utf-8")
            os.utime(stale, (now - 100, now - 100))
            self.assertIn("Missing or stale lint report: text", check_lint_report(stale, now, "text") or "")

            malformed = Path(directory) / "malformed.xml"
            malformed.write_text("<issues><unclosed>", encoding="utf-8")
            self.assertIn("Invalid lint report: layouts", check_lint_report(malformed, now, "layouts") or "")

            wrong_root = Path(directory) / "wrong-root.xml"
            wrong_root.write_text("<report/>", encoding="utf-8")
            self.assertIn("Invalid lint report: prewarm", check_lint_report(wrong_root, now, "prewarm") or "")


if __name__ == "__main__":
    unittest.main()
