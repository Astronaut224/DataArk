#!/usr/bin/env python3
"""发布验证报告与放行判定（纯函数，不执行任何外部命令）。

判定原则：
- 缺步骤 / 步骤 FAIL / 阻塞环境 => NOT_READY，绝不把“未执行”写成通过；
- 任何 24h/72h 之外的短时 soak 都显示真实小时数，必须由发布负责人签核覆盖；
- 真实生产环境不在本地脚本可证明范围内，因此始终要求一份发布签核；
- 签核文件是 waiver.json，必须由有权限的人填写，不由脚本代签。
"""
from __future__ import annotations

import json
from datetime import date
from pathlib import Path
from typing import Any


def _load_json(path: Path) -> Any:
    with path.open(encoding="utf-8") as handle:
        return json.load(handle)


def load_steps(path: Path) -> dict[str, dict]:
    """同一步骤多次运行时，以最后一条为准。"""
    steps: dict[str, dict] = {}
    if not path.exists():
        return steps
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            if isinstance(row, dict) and row.get("id"):
                steps[str(row["id"])] = row
    return steps


def _non_empty_str(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip()) and not (
        value.strip().startswith("<") and value.strip().endswith(">")
    )


def validate_signoff(signoff: Any, soak_required: bool) -> tuple[bool, list[str]]:
    """校验发布负责人签核；不通过时返回可读原因。"""
    issues: list[str] = []
    if not isinstance(signoff, dict):
        return False, ["缺少 waiver.json"]
    if signoff.get("_parse_error"):
        return False, [f"waiver.json 解析失败：{signoff['_parse_error']}"]

    for key in ("owner", "role", "approvedAt", "reviewBy", "scope", "reason"):
        if not _non_empty_str(signoff.get(key)):
            issues.append(f"字段 {key} 为空或仍是占位符")
    for key in ("missingEvidence", "residualRisks", "compensatingControls"):
        value = signoff.get(key)
        if not isinstance(value, list) or not value or any(
            not _non_empty_str(item) for item in value
        ):
            issues.append(f"字段 {key} 必须是非空数组")

    covers = signoff.get("covers")
    if not isinstance(covers, list):
        issues.append("字段 covers 必须是数组")
        covers = []
    if "production-env" not in covers:
        issues.append("covers 必须包含 production-env")
    if soak_required and "soak" not in covers:
        issues.append("covers 必须包含 soak（当前长稳不足 72h）")

    parsed: dict[str, date] = {}
    for key in ("approvedAt", "reviewBy"):
        raw = signoff.get(key)
        if not _non_empty_str(raw):
            continue
        try:
            parsed[key] = date.fromisoformat(str(raw))
        except ValueError:
            issues.append(f"字段 {key} 不是 YYYY-MM-DD 日期")
    if "approvedAt" in parsed and "reviewBy" in parsed and parsed["reviewBy"] < parsed["approvedAt"]:
        issues.append("reviewBy 不能早于 approvedAt")
    return len(issues) == 0, issues


def _evaluate_phase(phase: str, config: dict, steps: dict[str, dict]) -> dict:
    required = list(config.get("required") or [])
    missing = [step for step in required if step not in steps]
    failed = [
        step for step in required
        if step in steps and steps[step].get("status") != "PASS"
    ]
    return {
        "title": config.get("title", phase),
        "required": required,
        "missing": missing,
        "failed": failed,
        "passed": not missing and not failed,
    }


def build_report_from_parts(
    manifest: dict,
    steps: dict[str, dict],
    soak_report: dict | None,
    signoff: Any,
    gates: dict,
) -> dict:
    phases = {
        phase: _evaluate_phase(phase, config, steps)
        for phase, config in (gates.get("phases") or {}).items()
    }

    git = manifest.get("git") or {}
    dirty = bool(git.get("dirty"))

    soak = {"present": isinstance(soak_report, dict), "requiredHours": gates.get("soak", {}).get(
        "requiredContinuousHours", 72), "state": "MISSING", "hours": 0.0, "verdict": None}
    if isinstance(soak_report, dict):
        try:
            soak["hours"] = float(soak_report.get("effectiveContinuousHours") or 0)
        except (TypeError, ValueError):
            soak["hours"] = 0.0
        soak["verdict"] = soak_report.get("verdict")
        soak["report"] = soak_report
        if soak["hours"] >= soak["requiredHours"] and soak["verdict"] == "通过":
            soak["state"] = "PASS"
        else:
            soak["state"] = "INSUFFICIENT"

    soak_required = soak["state"] != "PASS"
    signoff_valid, signoff_issues = validate_signoff(signoff, soak_required)

    blockers: list[str] = []
    if gates.get("candidate", {}).get("cleanGitRequired") and dirty:
        blockers.append(
            "工作区不干净（有未提交变更）；正式发布候选必须是干净提交，"
            "请提交后重新运行并生成报告"
        )
    for phase, result in phases.items():
        if not result["passed"]:
            detail: list[str] = []
            if result["missing"]:
                detail.append("缺少步骤 " + "、".join(result["missing"]))
            if result["failed"]:
                detail.append("未通过步骤 " + "、".join(result["failed"]))
            blockers.append(f"阶段 {phase} 未通过：" + "；".join(detail))
    covered_by_owner = (
        isinstance(signoff, dict)
        and isinstance(signoff.get("covers"), list)
        and "soak" in signoff["covers"]
    )
    if soak_required and not covered_by_owner:
        if soak["state"] == "MISSING":
            blockers.append(
                f"缺少长稳证据（{gates.get('soak', {}).get('legacyGate', '长稳')}）："
                f"需有效连续 {soak['requiredHours']}h，或由发布负责人签核覆盖"
            )
        else:
            blockers.append(
                f"长稳未达门禁：有效连续 {soak['hours']}h < {soak['requiredHours']}h"
                f"（报告结论：{soak['verdict']}）；需继续运行或由发布负责人签核覆盖"
            )
    if not signoff_valid:
        blockers.append("发布签核缺失或无效：" + "；".join(signoff_issues))

    verdict = "READY_FOR_RELEASE_SIGNOFF" if not blockers else "NOT_READY"
    return {
        "runId": manifest.get("runId"),
        "generatedAt": manifest.get("generatedAt"),
        "verdict": verdict,
        "blockers": blockers,
        "candidate": {
            "cleanGitRequired": bool(gates.get("candidate", {}).get("cleanGitRequired")),
            "git": git,
        },
        "phases": phases,
        "steps": steps,
        "soak": soak,
        "signoff": {
            "present": signoff is not None,
            "valid": signoff_valid,
            "issues": signoff_issues,
            "data": signoff if isinstance(signoff, dict) else None,
        },
        "production": gates.get("production") or {},
        "limitations": [
            "本报告由本地参考栈生成，不代表真实生产环境已完成容量/HA 验证。",
            "短于 72h 的 soak 只作为有界抽检证据，不被折算为 72h 连续运行。",
            "验证使用仓库中已有的真实环境套件；不包含未列入 required 的额外套件。",
        ],
    }


def build_report(run_dir: Path, gates: dict) -> dict:
    manifest_path = run_dir / "manifest.json"
    manifest = _load_json(manifest_path) if manifest_path.exists() else {"runId": run_dir.name}
    steps = load_steps(run_dir / "steps.jsonl")

    soak_report = None
    soak_path = run_dir / "soak-report.json"
    if soak_path.exists():
        try:
            soak_report = _load_json(soak_path)
        except (OSError, json.JSONDecodeError):
            soak_report = None

    signoff = None
    waiver_path = run_dir / "waiver.json"
    if waiver_path.exists():
        try:
            signoff = _load_json(waiver_path)
        except (OSError, json.JSONDecodeError) as exc:
            signoff = {"_parse_error": f"{type(exc).__name__}: {exc}"}

    return build_report_from_parts(manifest, steps, soak_report, signoff, gates)


def render_markdown(report: dict) -> str:
    lines: list[str] = []
    lines.append(f"# 发布验证报告：{report.get('runId') or 'unknown'}")
    lines.append("")
    lines.append(f"- 判定：**{report['verdict']}**")
    lines.append(f"- 生成时间：{report.get('generatedAt') or '-'}")
    git = (report.get("candidate") or {}).get("git") or {}
    lines.append(
        f"- 候选：`{git.get('head', 'unknown')}` / 分支 `{git.get('branch', 'unknown')}`"
        f" / 工作区{'有未提交变更' if git.get('dirty') else '干净'}"
    )
    lines.append("")
    lines.append("## 阶段")
    lines.append("")
    lines.append("| 阶段 | 状态 | 缺失步骤 | 未通过步骤 |")
    lines.append("|---|---|---|---|")
    for phase, result in report.get("phases", {}).items():
        lines.append(
            f"| {phase}：{result.get('title', '')} | {'通过' if result['passed'] else '未通过'}"
            f" | {'、'.join(result['missing']) or '-'} | {'、'.join(result['failed']) or '-'} |"
        )
    lines.append("")
    lines.append("## 步骤")
    lines.append("")
    lines.append("| 步骤 | 状态 | 耗时(s) | 日志 | 备注 |")
    lines.append("|---|---|---|---|---|")
    for step in (report.get("steps") or {}).values():
        lines.append(
            f"| {step.get('id')} | {step.get('status')} | {step.get('durationSeconds', '-')}"
            f" | {step.get('log', '-')} | {step.get('note', '') or '-'} |"
        )
    lines.append("")
    soak = report.get("soak") or {}
    lines.append("## 长稳")
    lines.append("")
    lines.append(
        f"- 状态：{soak.get('state')}；有效连续 {soak.get('hours', 0)}h；"
        f"门禁要求 {soak.get('requiredHours')}h；报告结论：{soak.get('verdict') or '-'}"
    )
    if soak.get("report"):
        lines.append(
            f"- 采样：{soak['report'].get('samples')} 条；一致 "
            f"{soak['report'].get('consistentRounds')}；不一致 "
            f"{len(soak['report'].get('inconsistentRounds') or [])}；"
            f"checkpoint 失败累计 {soak['report'].get('checkpoints', {}).get('failedSum')}"
        )
    lines.append("")
    signoff = report.get("signoff") or {}
    lines.append("## 发布签核（waiver）")
    lines.append("")
    if signoff.get("valid"):
        data = signoff.get("data") or {}
        lines.append(
            f"- 已签核：{data.get('owner')}（{data.get('role')}）；"
            f"签核日 {data.get('approvedAt')}；复核日 {data.get('reviewBy')}"
        )
        lines.append(f"- 覆盖项：{'、'.join(data.get('covers') or [])}")
    else:
        lines.append("- 未签核或签核无效：" + "；".join(signoff.get("issues") or []))
    lines.append("")
    lines.append("## 阻断项")
    lines.append("")
    blockers = report.get("blockers") or []
    if blockers:
        lines.extend(f"- {item}" for item in blockers)
    else:
        lines.append("- 无")
    lines.append("")
    lines.append("## 边界")
    lines.append("")
    lines.extend(f"- {item}" for item in report.get("limitations") or [])
    lines.append("")
    return "\n".join(lines)
