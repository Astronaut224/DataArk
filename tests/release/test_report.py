#!/usr/bin/env python3
"""发布验证判定逻辑的自动化测试（不连接真实环境）。"""
from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import report  # noqa: E402

GATES = json.loads((HERE / "gates.json").read_text(encoding="utf-8"))


def passing_steps() -> dict[str, dict]:
    return {
        step: {"id": step, "status": "PASS", "durationSeconds": 1}
        for config in GATES["phases"].values()
        for step in config["required"]
    }


def clean_manifest() -> dict:
    return {
        "runId": "test-run",
        "generatedAt": "2026-12-30T00:00:00+08:00",
        "git": {"head": "abc123", "branch": "main", "dirty": False},
    }


def valid_signoff(covers: list[str] | None = None) -> dict:
    return {
        "owner": "release-owner",
        "role": "release-manager",
        "approvedAt": "2026-12-30",
        "reviewBy": "2027-01-30",
        "scope": "DataArk ETL 正式发布",
        "covers": ["soak", "production-env"] if covers is None else covers,
        "reason": "发布窗口内无法完成长稳",
        "missingEvidence": ["GL14 24h/72h 连续长稳", "真实生产环境容量/HA 验证"],
        "residualRisks": ["长周期漂移未被覆盖"],
        "compensatingControls": ["生产默认使用独立集群", "发布后人工巡检"],
    }


class ReportTest(unittest.TestCase):
    def test_all_steps_and_signoff_are_ready(self) -> None:
        result = report.build_report_from_parts(
            clean_manifest(), passing_steps(), None, valid_signoff(), GATES
        )
        self.assertEqual(result["verdict"], "READY_FOR_RELEASE_SIGNOFF")
        self.assertFalse(result["soak"]["state"] == "PASS")
        self.assertTrue(result["signoff"]["valid"])

    def test_missing_signoff_blocks_release(self) -> None:
        result = report.build_report_from_parts(
            clean_manifest(), passing_steps(), None, None, GATES
        )
        self.assertEqual(result["verdict"], "NOT_READY")
        self.assertTrue(any("发布签核" in item for item in result["blockers"]))

    def test_dirty_git_blocks_release(self) -> None:
        manifest = clean_manifest()
        manifest["git"]["dirty"] = True
        result = report.build_report_from_parts(
            manifest, passing_steps(), None, valid_signoff(), GATES
        )
        self.assertEqual(result["verdict"], "NOT_READY")
        self.assertTrue(any("工作区不干净" in item for item in result["blockers"]))

    def test_failed_step_blocks_release(self) -> None:
        steps = passing_steps()
        steps["functional.etl_gl1"]["status"] = "FAIL"
        result = report.build_report_from_parts(
            clean_manifest(), steps, None, valid_signoff(), GATES
        )
        self.assertEqual(result["verdict"], "NOT_READY")
        self.assertIn("functional.etl_gl1", result["phases"]["functional"]["failed"])

    def test_missing_step_blocks_release(self) -> None:
        steps = passing_steps()
        del steps["reliability.s1_lifecycle20"]
        result = report.build_report_from_parts(
            clean_manifest(), steps, None, valid_signoff(), GATES
        )
        self.assertEqual(result["verdict"], "NOT_READY")
        self.assertIn(
            "reliability.s1_lifecycle20", result["phases"]["reliability"]["missing"]
        )

    def test_short_soak_requires_soak_coverage(self) -> None:
        soak = {"effectiveContinuousHours": 2.0, "verdict": "通过"}
        signoff = valid_signoff(["production-env"])
        result = report.build_report_from_parts(
            clean_manifest(), passing_steps(), soak, signoff, GATES
        )
        self.assertEqual(result["verdict"], "NOT_READY")
        self.assertTrue(any("covers 必须包含 soak" in item for item in result["signoff"]["issues"]))

    def test_72h_soak_satisfies_soak_gate(self) -> None:
        soak = {"effectiveContinuousHours": 72.0, "verdict": "通过"}
        signoff = valid_signoff(["production-env"])
        result = report.build_report_from_parts(
            clean_manifest(), passing_steps(), soak, signoff, GATES
        )
        self.assertEqual(result["verdict"], "READY_FOR_RELEASE_SIGNOFF")
        self.assertEqual(result["soak"]["state"], "PASS")

    def test_invalid_signoff_is_rejected(self) -> None:
        signoff = valid_signoff()
        signoff["owner"] = "<release owner>"
        result = report.build_report_from_parts(
            clean_manifest(), passing_steps(), None, signoff, GATES
        )
        self.assertEqual(result["verdict"], "NOT_READY")
        self.assertFalse(result["signoff"]["valid"])

    def test_invalid_waiver_json_is_reported(self) -> None:
        result = report.build_report_from_parts(
            clean_manifest(), passing_steps(), None,
            {"_parse_error": "JSONDecodeError: Expecting value"}, GATES,
        )
        self.assertEqual(result["verdict"], "NOT_READY")
        self.assertTrue(any("解析失败" in item for item in result["signoff"]["issues"]))

    def test_steps_use_last_record(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "steps.jsonl"
            path.write_text(
                '{"id":"static.preflight","status":"FAIL"}\n'
                '{"id":"static.preflight","status":"PASS"}\n',
                encoding="utf-8",
            )
            steps = report.load_steps(path)
        self.assertEqual(steps["static.preflight"]["status"], "PASS")


if __name__ == "__main__":
    unittest.main()
