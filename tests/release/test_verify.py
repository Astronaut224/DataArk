#!/usr/bin/env python3
"""发布验证编排器的纯逻辑测试（不启动 Docker / 不执行真实套件）。"""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import verify  # noqa: E402


class LifecycleEvidenceTest(unittest.TestCase):
    def _write(self, data: dict) -> Path:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        path = Path(tmp.name) / "lifecycle.json"
        path.write_text(json.dumps(data), encoding="utf-8")
        return path

    def test_twenty_clean_rounds_pass(self) -> None:
        rounds = [
            {
                "round": i,
                "steps": {"submit": "RUNNING", "stop_graceful": "STOPPED"},
                "orphan_ok": True,
                "clusters_after_submit": 1,
                "procs_after_submit": 2,
            }
            for i in range(1, 21)
        ]
        data = {
            "perRound": rounds,
            "metaspace_growth_mib": 0.04,
        }
        ok, note = verify._validate_lifecycle(self._write(data), 20)
        self.assertTrue(ok)
        self.assertIn("20 轮", note)

    def test_orphan_round_fails(self) -> None:
        rounds = [
            {
                "round": i,
                "steps": {"submit": "RUNNING", "stop_graceful": "STOPPED"},
                "orphan_ok": True,
                "clusters_after_submit": 1,
                "procs_after_submit": 2,
            }
            for i in range(1, 21)
        ]
        rounds[-1]["orphan_ok"] = False
        ok, note = verify._validate_lifecycle(self._write({"perRound": rounds}), 20)
        self.assertFalse(ok)
        self.assertIn("20", note)

    def test_skipped_run_fails(self) -> None:
        ok, note = verify._validate_lifecycle(
            self._write({"skipped": True, "reason": "专属集群未开启"}), 20
        )
        self.assertFalse(ok)
        self.assertIn("跳过", note)

    def test_short_run_fails(self) -> None:
        ok, _ = verify._validate_lifecycle(
            self._write({"perRound": [{
                "round": 1,
                "steps": {"submit": "RUNNING", "stop_graceful": "STOPPED"},
                "orphan_ok": True,
                "clusters_after_submit": 1,
                "procs_after_submit": 2,
            }]}), 20
        )
        self.assertFalse(ok)

    def test_failed_run_with_orphan_ok_still_fails(self) -> None:
        """提交直接 FAILED 时 resource 自然为 0，不能据此判生命周期通过。"""
        rounds = [
            {
                "round": i,
                "steps": {"submit": "FAILED", "stop_graceful": "FAILED"},
                "orphan_ok": True,
                "clusters_after_submit": 0,
                "procs_after_submit": 1,
            }
            for i in range(1, 21)
        ]
        ok, note = verify._validate_lifecycle(self._write({"perRound": rounds}), 20)
        self.assertFalse(ok)
        self.assertIn("FAILED", note)

    def test_graceful_stop_timeout_fails(self) -> None:
        rounds = [
            {
                "round": i,
                "steps": {"submit": "RUNNING", "stop_graceful": "CANCELED"},
                "stop_timeout": True,
                "orphan_ok": True,
                "clusters_after_submit": 1,
                "procs_after_submit": 2,
            }
            for i in range(1, 21)
        ]
        ok, note = verify._validate_lifecycle(self._write({"perRound": rounds}), 20)
        self.assertFalse(ok)
        self.assertIn("超时", note)


if __name__ == "__main__":
    unittest.main()
