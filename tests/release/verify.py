#!/usr/bin/env python3
"""DataArk 发布候选的真实环境验证编排器。

它只做三件事：
1. 按固定顺序调用仓库里**已经存在**的真实环境测试套件，不复制/不伪造测试逻辑；
2. 每个步骤写日志和状态到 `.loop/release/<run-id>/`，缺环境记为 BLOCKED；
3. 生成 Markdown/JSON 报告，并按 gates.json 判定是否达到“可提交发布签核”的条件。

为什么不是 CI 的替代品：CI 证明提交可构建；本流程额外启动真实 MySQL/Flink CDC/Doris
参考栈（2 个 TaskManager、独立集群、1024m Metaspace），并在候选 JAR 上跑真实数据链路。
长稳与真实生产环境不在本地脚本能证明的范围内，报告会显式列为残余风险，必须由
发布负责人在 waiver.json 中签核，而不是由脚本代签。
"""
from __future__ import annotations

import argparse
import glob
import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path
from typing import Any, Callable

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
RUNS_DIR = ROOT / ".loop" / "release"
SOAK_STATE_DIR = ROOT / ".loop" / "soak"
GATES_PATH = HERE / "gates.json"

sys.path.insert(0, str(HERE))
import report as report_lib  # noqa: E402


def now_iso() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def load_gates() -> dict:
    return json.loads(GATES_PATH.read_text(encoding="utf-8"))


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def git_output(*args: str) -> str:
    try:
        proc = subprocess.run(
            ["git", "-C", str(ROOT), *args],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60,
        )
    except (OSError, subprocess.TimeoutExpired):
        return ""
    return proc.stdout.strip() if proc.returncode == 0 else ""


def git_info() -> dict:
    status = git_output("status", "--porcelain")
    lines = [line for line in status.splitlines() if line.strip()]
    head = git_output("rev-parse", "HEAD") or "unknown"
    branch = git_output("rev-parse", "--abbrev-ref", "HEAD") or "unknown"
    return {"head": head, "branch": branch, "dirty": bool(lines), "dirtyCount": len(lines)}


def _run_version(cmd: list[str]) -> str:
    try:
        proc = subprocess.run(
            cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        return ""
    return (proc.stdout or "") + (proc.stderr or "")


def _java_major(java_home: str | None) -> int | None:
    if not java_home:
        return None
    exe = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
    text = _run_version([str(exe), "-version"])
    match = re.search(r'version "(\d+)', text) or re.search(r"(?:openjdk|java)\s+(\d+)", text)
    return int(match.group(1)) if match else None


def find_java_home() -> str | None:
    candidates: list[str] = []
    for key in ("DATAARK_JAVA_HOME", "JAVA_HOME"):
        value = os.environ.get(key)
        if value:
            candidates.append(value)
    if os.name == "nt":
        candidates.extend([
            r"C:\Users\WYH\scoop\apps\temurin21-jdk\current",
            r"C:\Program Files\Java\jdk-21",
            r"C:\Program Files\Eclipse Adoptium",
        ])
        for pattern in (
            r"C:\Program Files\Java\jdk-21*",
            r"C:\Program Files\Eclipse Adoptium\jdk-21*",
            r"C:\Users\WYH\.jdks\temurin-21*",
        ):
            candidates.extend(glob.glob(pattern))
    which_java = shutil.which("java")
    if which_java:
        candidates.append(str(Path(which_java).resolve().parent.parent))
    for candidate in candidates:
        if not candidate:
            continue
        path = Path(candidate)
        if path.is_file() and path.name.lower() in ("java", "java.exe"):
            path = path.parent.parent
        if path.is_dir() and _java_major(str(path)) == 21:
            return str(path)
    return None


def _which_any(names: list[str]) -> str | None:
    for name in names:
        found = shutil.which(name)
        if found:
            return found
    return None


def find_maven() -> str | None:
    explicit = os.environ.get("DATAARK_MVN")
    if explicit and Path(explicit).exists():
        return explicit
    found = _which_any(["mvn.cmd", "mvn"] if os.name == "nt" else ["mvn"])
    if found:
        return found
    candidates = [
        r"D:\workspace\apache-maven-3.8.8\bin\mvn.cmd",
        r"C:\Program Files\Apache\maven\bin\mvn.cmd",
        "/usr/bin/mvn",
        "/usr/local/bin/mvn",
    ]
    for candidate in candidates:
        if Path(candidate).exists():
            return candidate
    return None


def find_maven_repo() -> str | None:
    explicit = os.environ.get("DATAARK_MAVEN_REPO")
    if explicit:
        return explicit if Path(explicit).exists() else None
    for candidate in (r"D:\opt\maven-repository", str(Path.home() / ".m2" / "repository")):
        if Path(candidate).is_dir():
            return candidate
    return None


def find_node() -> str | None:
    explicit = os.environ.get("DATAARK_NODE")
    if explicit and Path(explicit).exists():
        return explicit
    return _which_any(["node.exe", "node"] if os.name == "nt" else ["node"])


def find_pnpm() -> str | None:
    explicit = os.environ.get("DATAARK_PNPM")
    if explicit and Path(explicit).exists():
        return explicit
    found = _which_any(["pnpm.cmd", "pnpm.exe", "pnpm"] if os.name == "nt" else ["pnpm"])
    if found:
        return found
    node = find_node()
    if node:
        same_dir = Path(node).resolve().parent
        for name in ("pnpm.cmd", "pnpm.exe", "pnpm"):
            if (same_dir / name).exists():
                return str(same_dir / name)
    return None


def find_bash() -> str | None:
    explicit = os.environ.get("DATAARK_BASH")
    if explicit and Path(explicit).exists():
        return explicit
    if os.name == "nt":
        for candidate in (
            r"C:\Program Files\Git\bin\bash.exe",
            r"C:\Program Files\Git\usr\bin\bash.exe",
        ):
            if Path(candidate).exists():
                return candidate
    return _which_any(["bash"])


def find_docker() -> str | None:
    explicit = os.environ.get("DATAARK_DOCKER")
    if explicit and Path(explicit).exists():
        return explicit
    return _which_any(["docker.exe", "docker"] if os.name == "nt" else ["docker"])


def wrap_cmd(exe: str, *args: str) -> list[str]:
    suffix = Path(exe).suffix.lower()
    if os.name == "nt" and suffix in (".cmd", ".bat"):
        return ["cmd", "/c", exe, *args]
    if os.name == "nt" and suffix == ".ps1":
        return [
            "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", exe, *args
        ]
    return [exe, *args]


def detect_toolchain() -> dict:
    java_home = find_java_home()
    node = find_node()
    pnpm = find_pnpm()
    return {
        "python": sys.executable,
        "pythonVersion": platform.python_version(),
        "javaHome": java_home,
        "javaMajor": _java_major(java_home),
        "maven": find_maven(),
        "mavenRepo": find_maven_repo(),
        "node": node,
        "nodeVersion": _run_version([node, "--version"]).strip() if node else None,
        "pnpm": pnpm,
        "pnpmVersion": _run_version(wrap_cmd(pnpm, "--version")).strip() if pnpm else None,
        "bash": find_bash(),
        "docker": find_docker(),
    }


def tool_env(tools: dict) -> dict:
    env = os.environ.copy()
    env["PYTHONUTF8"] = "1"
    env["PYTHONIOENCODING"] = "utf-8"
    if tools.get("javaHome"):
        env["JAVA_HOME"] = tools["javaHome"]
    return env


def read_env_file(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip().strip('"').strip("'")
    return values


def manifest_path(run_dir: Path) -> Path:
    return run_dir / "manifest.json"


def load_manifest(run_dir: Path) -> dict:
    path = manifest_path(run_dir)
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}


def save_manifest(run_dir: Path, manifest: dict) -> None:
    path = manifest_path(run_dir)
    path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def ensure_manifest(run_dir: Path) -> dict:
    """只在首次创建时钉住 git 状态；后续阶段不得换候选而不换 run。"""
    manifest = load_manifest(run_dir)
    if not manifest:
        manifest = {
            "runId": run_dir.name,
            "createdAt": now_iso(),
            "git": git_info(),
            "target": "local-reference-stack",
        }
    manifest["updatedAt"] = now_iso()
    manifest["toolchain"] = detect_toolchain()
    manifest["platform"] = {
        "system": platform.system(),
        "release": platform.release(),
        "machine": platform.machine(),
    }
    save_manifest(run_dir, manifest)
    return manifest


def candidate_stable(manifest: dict) -> tuple[bool, str]:
    pinned = manifest.get("git") or {}
    current = git_info()
    if pinned.get("head") != current.get("head"):
        return False, (
            f"候选提交已变化：run 固定在 {pinned.get('head')}，当前是 {current.get('head')}；"
            "请为新的候选创建新的 run"
        )
    if bool(pinned.get("dirty")) != bool(current.get("dirty")):
        return False, "工作区干净状态已变化；请在新候选上创建新的 run 后重新验证"
    return True, ""


def artifact_info() -> dict:
    jar = ROOT / "backend" / "dataark-server" / "target" / "dataark-server.jar"
    package_files = sorted((ROOT / "dist").glob("dataark-etl-*")) if (ROOT / "dist").exists() else []
    return {
        "jar": {
            "path": str(jar.relative_to(ROOT)) if jar.exists() else None,
            "sha256": sha256_file(jar) if jar.exists() else None,
        },
        "packages": [str(path.relative_to(ROOT)) for path in package_files],
    }


def record_step(
    run_dir: Path,
    step_id: str,
    phase: str,
    title: str,
    status: str,
    started_at: str | None = None,
    duration_seconds: float = 0.0,
    exit_code: int | None = None,
    log: str | None = None,
    note: str = "",
) -> dict:
    record = {
        "id": step_id,
        "phase": phase,
        "title": title,
        "status": status,
        "startedAt": started_at or now_iso(),
        "durationSeconds": round(duration_seconds, 2),
        "exitCode": exit_code,
        "log": log,
        "note": note,
    }
    with (run_dir / "steps.jsonl").open("a", encoding="utf-8", newline="\n") as handle:
        handle.write(json.dumps(record, ensure_ascii=False) + "\n")
    return record


def _tail(path: Path, lines: int = 30) -> str:
    if not path.exists():
        return ""
    content = path.read_text(encoding="utf-8", errors="replace").splitlines()
    return "\n".join(content[-lines:])


def run_command(
    run_dir: Path,
    step_id: str,
    phase: str,
    title: str,
    cmd: list[str],
    *,
    cwd: Path = ROOT,
    env: dict | None = None,
    timeout: int = 1800,
    validator: Callable[[], tuple[bool, str]] | None = None,
    pass_note: str = "",
) -> dict:
    """运行一个真实命令并记录证据；超时和 OSError 都按 FAIL 记，不吞掉。"""
    started_at = now_iso()
    started = time.monotonic()
    log_dir = run_dir / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_path = log_dir / f"{step_id}.log"
    print(f"\n[{phase}] {title}")
    print(f"  log: {log_path}")
    status = "FAIL"
    note = ""
    exit_code: int | None = None
    try:
        with log_path.open("wb") as log_handle:
            proc = subprocess.run(
                cmd,
                cwd=str(cwd),
                env=env,
                stdout=log_handle,
                stderr=subprocess.STDOUT,
                timeout=timeout,
            )
        exit_code = proc.returncode
        status = "PASS" if exit_code == 0 else "FAIL"
        if exit_code != 0:
            note = f"退出码 {exit_code}"
    except subprocess.TimeoutExpired:
        exit_code = 124
        status = "FAIL"
        note = f"超时（{timeout}s）"
        with log_path.open("a", encoding="utf-8") as handle:
            handle.write(f"\n[TIMEOUT] 超过 {timeout}s，已终止\n")
    except OSError as exc:
        exit_code = 127
        status = "FAIL"
        note = f"无法启动：{exc}"
        with log_path.open("a", encoding="utf-8") as handle:
            handle.write(f"\n[OSERROR] {exc}\n")

    if status == "PASS" and validator is not None:
        try:
            ok, validation_note = validator()
        except Exception as exc:  # noqa: BLE001
            ok, validation_note = False, f"证据校验异常：{type(exc).__name__}: {exc}"
        if ok:
            note = validation_note or note
        else:
            status = "FAIL"
            note = validation_note or "证据校验失败"
    elif status == "PASS" and pass_note:
        note = pass_note

    duration = time.monotonic() - started
    record = record_step(
        run_dir, step_id, phase, title, status,
        started_at=started_at, duration_seconds=duration, exit_code=exit_code,
        log=str(log_path.relative_to(run_dir)), note=note,
    )
    print(f"  -> {status}（{duration:.1f}s）{('：' + note) if note else ''}")
    if status != "PASS":
        tail = _tail(log_path)
        if tail:
            print("  ---- 日志末尾 ----")
            print("\n".join("  " + line for line in tail.splitlines()))
    return record


def record_hand_step(
    run_dir: Path,
    step_id: str,
    phase: str,
    title: str,
    status: str,
    note: str = "",
) -> dict:
    record = record_step(run_dir, step_id, phase, title, status, note=note)
    print(f"\n[{phase}] {title}\n  -> {status}{('：' + note) if note else ''}")
    return record


def phase_steps(run_dir: Path) -> dict[str, dict]:
    return report_lib.load_steps(run_dir / "steps.jsonl")


def phase_passed(run_dir: Path, gates: dict, phase: str) -> bool:
    steps = phase_steps(run_dir)
    required = gates["phases"][phase]["required"]
    return all(steps.get(step, {}).get("status") == "PASS" for step in required)


def _static_preflight(run_dir: Path, manifest: dict, tools: dict) -> bool:
    stable, reason = candidate_stable(manifest)
    issues: list[str] = []
    if not stable:
        issues.append(reason)
    if not tools.get("javaHome") or tools.get("javaMajor") != 21:
        issues.append("需要 JDK 21（可用 DATAARK_JAVA_HOME 指定）")
    if not tools.get("maven"):
        issues.append("找不到 Maven（可用 DATAARK_MVN 指定）")
    if not tools.get("node"):
        issues.append("找不到 Node")
    if not tools.get("pnpm"):
        issues.append("找不到 pnpm")
    if not tools.get("bash"):
        issues.append("找不到 Bash（Windows 请安装 Git Bash 或设置 DATAARK_BASH）")
    if issues:
        record_hand_step(
            run_dir, "static.preflight", "static", "构建与静态门禁前置检查",
            "BLOCKED", "；".join(issues),
        )
        return False
    record_hand_step(
        run_dir, "static.preflight", "static", "构建与静态门禁前置检查", "PASS",
        f"Java {tools['javaMajor']}；Node {tools.get('nodeVersion')}；Maven {tools['maven']}",
    )
    return True


def run_static(run_dir: Path, manifest: dict) -> int:
    tools = detect_toolchain()
    if not _static_preflight(run_dir, manifest, tools):
        return 2
    env = tool_env(tools)
    gates = load_gates()
    if not phase_passed(run_dir, gates, "static"):
        # 允许重跑 static；旧步骤仍保留在 steps.jsonl，报告取最后一条。
        pass

    run_command(
        run_dir, "static.release_self_test", "static",
        "发布验证判定逻辑自测（不依赖 Docker）",
        [sys.executable, "-m", "unittest", "discover", "-s", str(HERE), "-p", "test_*.py"],
        env=env, timeout=300,
    )

    mvn_args = ["-B", "-f", str(ROOT / "backend" / "pom.xml"), "clean", "verify"]
    if os.environ.get("DATAARK_MVN_OFFLINE", "1") != "0":
        mvn_args.insert(0, "-o")
    if tools.get("mavenRepo"):
        mvn_args[1:1] = [f"-Dmaven.repo.local={tools['mavenRepo']}"]
    run_command(
        run_dir, "static.backend_verify", "static",
        "后端 clean verify（单元/集成测试 + 打包）",
        wrap_cmd(tools["maven"], *mvn_args), env=env, timeout=3600,
    )

    pnpm = tools["pnpm"]
    for step_id, title, script in (
        ("static.frontend_typecheck", "前端类型检查", "typecheck"),
        ("static.frontend_test", "前端单元测试", "test"),
        ("static.frontend_build", "前端生产构建", "build"),
    ):
        run_command(
            run_dir, step_id, "static", title,
            wrap_cmd(pnpm, script), cwd=ROOT / "frontend", env=env, timeout=1800,
        )

    for step_id, title, script in (
        ("static.spring_constructors", "Spring 构造器门禁", "check-spring-constructors.sh"),
        ("static.ui_guardrails", "UI 门禁", "check-ui-guardrails.sh"),
    ):
        run_command(
            run_dir, step_id, "static", title,
            [tools["bash"], str(ROOT / "tests" / "ci" / script)], env=env, timeout=600,
        )

    run_command(
        run_dir, "static.package", "static", "生成交付包（含候选 JAR 与前端产物）",
        [tools["bash"], str(ROOT / "deploy" / "scripts" / "package.sh")], env=env, timeout=900,
    )

    manifest["artifacts"] = artifact_info()
    manifest["updatedAt"] = now_iso()
    save_manifest(run_dir, manifest)

    return 0 if phase_passed(run_dir, gates, "static") else 1


def _docker_daemon(docker: str) -> tuple[bool, str]:
    proc = subprocess.run(
        [docker, "version", "--format", "{{.Server.Version}}"],
        capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=30,
    )
    if proc.returncode == 0:
        return True, (proc.stdout or "").strip()
    return False, ((proc.stdout or "") + (proc.stderr or "")).strip()[:300]


def _common_runtime_preflight(
    run_dir: Path, manifest: dict, tools: dict, phase: str, prefix: str
) -> bool:
    issues: list[str] = []
    stable, reason = candidate_stable(manifest)
    if not stable:
        issues.append(reason)
    if not tools.get("docker"):
        issues.append("找不到 docker")
    else:
        ok, detail = _docker_daemon(tools["docker"])
        if not ok:
            issues.append("Docker 守护进程不可用：" + detail)
    if not tools.get("bash"):
        issues.append("找不到 Bash（Windows 请安装 Git Bash）")
    jar = ROOT / "backend" / "dataark-server" / "target" / "dataark-server.jar"
    if not jar.exists():
        issues.append("缺少候选 JAR：先执行 static 阶段构建 backend/dataark-server/target/dataark-server.jar")
    if issues:
        record_hand_step(
            run_dir, f"{phase}.preflight", phase, f"{prefix}前置检查", "BLOCKED", "；".join(issues),
        )
        return False
    manifest["artifacts"] = artifact_info()
    manifest["updatedAt"] = now_iso()
    save_manifest(run_dir, manifest)
    record_hand_step(
        run_dir, f"{phase}.preflight", phase, f"{prefix}前置检查", "PASS",
        f"Docker 可用；候选 JAR sha256={manifest['artifacts']['jar']['sha256'][:12]}…",
    )
    return True


def _loop_env(tools: dict, dedicated: bool) -> dict:
    env = tool_env(tools)
    env.update({
        "DATAARK_ETL_ENABLED": "true",
        "DATAARK_ETL_L4_MODE": "required",
        "DATAARK_LOOP_SLOTS": "4",
        "DATAARK_LOOP_SLOTS_PER_TM": "2",
        "DATAARK_LOOP_TM_MEM_MB": "4096",
        "DATAARK_LOOP_JM_METASPACE_MB": "1024",
        "DATAARK_LOOP_TM_METASPACE_MB": "1024",
        "DATAARK_ENGINE_MIN_JM_METASPACE_HEADROOM_MB": "128",
        "DATAARK_LOOP_MIN_FREE_MEMORY_MB": "0",
        "DATAARK_LOOP_DEDICATED_ENABLED": "true" if dedicated else "false",
        "DATAARK_LOOP_DEDICATED_MAX_CLUSTERS": "4",
        "DATAARK_LOOP_DEDICATED_MEMORY_BUDGET_MB": "8192",
        "DATAARK_LOOP_DEDICATED_JM_MEMORY_MB": "1024",
        "DATAARK_LOOP_DEDICATED_TM_MEMORY_MB": "1024",
        # 专属集群是“每作业一组新 JVM”，Metaspace 用现有验证过的 256m；
        # 设到 512m 会把 TM 的 Total Flink Memory 挤到 320m，反而起不来。
        "DATAARK_LOOP_DEDICATED_JM_METASPACE_MB": "256",
        "DATAARK_LOOP_DEDICATED_TM_METASPACE_MB": "256",
        "P3_API": f"http://127.0.0.1:{os.environ.get('DATAARK_LOOP_SERVER_PORT', '8081')}",
        "P3_FLINK": f"http://127.0.0.1:{os.environ.get('DATAARK_LOOP_FLINK_PORT', '18081')}",
        "P3_FLINK_REST": f"http://127.0.0.1:{os.environ.get('DATAARK_LOOP_FLINK_PORT', '18081')}",
    })
    return env


def _stack_step(run_dir: Path, phase: str, tools: dict, dedicated: bool) -> dict:
    step_id = (
        "functional.stack_shared" if phase == "functional"
        else "reliability.stack_dedicated" if phase == "reliability"
        else "soak.stack_dedicated"
    )
    title = (
        "启动共享参考栈（2 TM / JM+TM Metaspace 1024m / ETL 开启）" if phase == "functional"
        else "启动独立集群参考栈（2 TM / 独立集群 / 共享 JM 1024m Metaspace）"
    )
    return run_command(
        run_dir, step_id, phase, title,
        [
            tools["bash"], str(ROOT / "deploy" / "scripts" / "loop-stack.sh"),
            "up", "--slots", "4", "--per-tm", "2", "--tm-mem", "4096",
        ],
        env=_loop_env(tools, dedicated=dedicated), timeout=3600,
        pass_note=(
            "共享集群；ETL=true；L4=required；2 TM；JM/TM Metaspace=1024m；JM 余量下限=128m"
            if phase == "functional"
            else "专属集群开启；最多 4 套；2 TM；每集群 JM/TM 1024m（Metaspace 256m）"
        ),
    )


def run_functional(run_dir: Path, manifest: dict) -> int:
    tools = detect_toolchain()
    if not _common_runtime_preflight(run_dir, manifest, tools, "functional", "真实功能验证"):
        return 2
    gates = load_gates()
    env = _loop_env(tools, dedicated=False)
    stack = _stack_step(run_dir, "functional", tools, dedicated=False)
    if stack["status"] != "PASS":
        return 1

    def python_step(step_id: str, title: str, script: str, scenario: str, timeout: int) -> None:
        run_command(
            run_dir, step_id, "functional", title,
            [sys.executable, str(ROOT / script), scenario],
            env=env, timeout=timeout,
        )

    python_step("functional.etl_gl1", "GL1 三路口径一致（实时/补数/核对）",
                "tests/etl-g-gate/driver.py", "gl1", 2400)
    python_step("functional.etl_gl2", "GL2/GL3 故障注入（多 TM、断网、恢复）",
                "tests/etl-g-gate/driver.py", "gl2", 3000)
    python_step("functional.etl_gl5", "GL5 组合语义（部分列 × sequence × DELETE）",
                "tests/etl-g-gate/driver.py", "gl5", 2400)

    run_command(
        run_dir, "functional.gl5_matrix", "functional",
        "GL5 回归矩阵 12 项（含多 TM 故障恢复）",
        [sys.executable, str(ROOT / "tests" / "etl-g-gate" / "gl5-matrix.py")],
        env=env, timeout=5400,
    )

    secrets = read_env_file(ROOT / ".loop" / "secrets.env")
    e2e_env = env.copy()
    missing = [
        key for key in ("DATAARK_LOOP_MYSQL_APP_PASSWORD", "DATAARK_LOOP_DORIS_PASSWORD")
        if not secrets.get(key)
    ]
    jar = ROOT / "backend" / "dataark-server" / "target" / "dataark-server.jar"
    if missing:
        record_hand_step(
            run_dir, "functional.etl_sql_e2e", "functional",
            "ETL SQL 模式真实 E2E（MySQL → Flink CDC → Doris）", "BLOCKED",
            "缺少 .loop/secrets.env 中的 " + "、".join(missing),
        )
    else:
        e2e_env.update({
            "E2E_ENGINE_SOURCE_CONTAINER": "dataark-loop-dataark-server-1",
            "E2E_MYSQL_CONTAINER": "dataark-loop-mysql-1",
            "E2E_DORIS_CONTAINER": "dataark-loop-doris-fe-1",
            "E2E_MYSQL_APP_PASSWORD": secrets["DATAARK_LOOP_MYSQL_APP_PASSWORD"],
            "E2E_DORIS_APP_PASSWORD": secrets["DATAARK_LOOP_DORIS_PASSWORD"],
            "E2E_PLATFORM_JAR": jar.as_posix(),
            "E2E_API_PORT": "18299",
            "E2E_MIN_FREE_MEMORY_MB": "0",
        })
        run_command(
            run_dir, "functional.etl_sql_e2e", "functional",
            "ETL SQL 模式真实 E2E（MySQL → Flink CDC → Doris）",
            [tools["bash"], str(ROOT / "tests" / "e2e-sql" / "run.sh")],
            env=e2e_env, timeout=1800,
        )

    return 0 if phase_passed(run_dir, gates, "functional") else 1


def _validate_lifecycle(path: Path, rounds: int) -> tuple[bool, str]:
    data = json.loads(path.read_text(encoding="utf-8"))
    if data.get("skipped"):
        return False, "生命周期测试被跳过：" + str(data.get("reason") or "未知原因")
    per_round = data.get("perRound") or []
    if len(per_round) != rounds:
        return False, f"只完成 {len(per_round)}/{rounds} 轮"
    bad: list[object] = []
    reasons: list[str] = []
    for row in per_round:
        steps = row.get("steps") or {}
        problems: list[str] = []
        if row.get("error"):
            problems.append("轮次异常")
        # 仅检查 orphan_ok 会把“提交直接 FAILED、资源自然为 0”的轮次误判为通过；
        # 必须先证明任务真的 RUNNING，再证明保存点优雅停止成功。
        if steps.get("submit") != "RUNNING":
            problems.append(f"submit={steps.get('submit')}")
        if steps.get("stop_graceful") != "STOPPED":
            problems.append(f"stop_graceful={steps.get('stop_graceful')}")
        if row.get("stop_timeout") is True:
            problems.append("优雅停止超时")
        if row.get("orphan_ok") is not True:
            problems.append(f"orphan_ok={row.get('orphan_ok')}")
        if row.get("clusters_after_submit") is not None and int(row.get("clusters_after_submit")) < 1:
            problems.append(f"clusters_after_submit={row.get('clusters_after_submit')}")
        if row.get("procs_after_submit") is not None and int(row.get("procs_after_submit")) < 2:
            problems.append(f"procs_after_submit={row.get('procs_after_submit')}")
        if problems:
            bad.append(row.get("round"))
            reasons.append(f"第{row.get('round')}轮({'、'.join(problems)})")
    if bad:
        return False, f"未真正完成运行/优雅停止或资源未回收的轮次：{bad}；" + "；".join(reasons[:5])
    return True, (
        f"{rounds} 轮全部 RUNNING → STOPPED 且资源回收；metaspace_growth_mib="
        f"{data.get('metaspace_growth_mib')}"
    )


def run_reliability(run_dir: Path, manifest: dict) -> int:
    tools = detect_toolchain()
    if not _common_runtime_preflight(run_dir, manifest, tools, "reliability", "可靠性验证"):
        return 2
    gates = load_gates()
    env = _loop_env(tools, dedicated=True)
    stack = _stack_step(run_dir, "reliability", tools, dedicated=True)
    if stack["status"] != "PASS":
        return 1

    run_command(
        run_dir, "reliability.s1_e2e", "reliability",
        "S1 专属集群 E2E（创建/提交/写入/取消/销毁/孤儿清理）",
        [sys.executable, str(ROOT / "tests" / "etl-s1-cluster" / "e2e.py")],
        env=env, timeout=2400,
    )

    evidence_dir = run_dir / "evidence"
    evidence_dir.mkdir(parents=True, exist_ok=True)
    lifecycle_out = evidence_dir / "s1-lifecycle-dedicated.json"
    run_command(
        run_dir, "reliability.s1_lifecycle20", "reliability",
        "S1 专属集群 20 轮生命周期（每轮检查资源回收）",
        [
            sys.executable, str(ROOT / "tests" / "etl-s1-cluster" / "lifecycle-20.py"),
            "--mode", "dedicated", "--rounds", "20", "--out", lifecycle_out.as_posix(),
        ],
        env=env, timeout=7200,
        validator=lambda: _validate_lifecycle(lifecycle_out, 20),
    )
    return 0 if phase_passed(run_dir, gates, "reliability") else 1


def _soak_current_run() -> str | None:
    current = SOAK_STATE_DIR / "CURRENT"
    if current.exists():
        value = current.read_text(encoding="utf-8").strip()
        if value:
            return value
    runs = sorted(path.name for path in SOAK_STATE_DIR.glob("soak-*") if path.is_dir())
    return runs[-1] if runs else None


def _collect_soak_report(run_dir: Path, tools: dict, env: dict) -> int:
    if not tools.get("bash"):
        record_hand_step(
            run_dir, "soak.collect", "soak", "收集已完成的长稳报告", "BLOCKED",
            "找不到 Bash",
        )
        return 2
    status = subprocess.run(
        [tools["bash"], str(ROOT / "tests" / "etl-soak" / "soak-ctl.sh"), "status"],
        cwd=str(ROOT), env=env, capture_output=True, text=True,
        encoding="utf-8", errors="replace", timeout=60,
    )
    status_text = (status.stdout or "") + (status.stderr or "")
    if "进程存活: 是" in status_text:
        record_hand_step(
            run_dir, "soak.collect", "soak", "收集已完成的长稳报告", "BLOCKED",
            "长稳采样仍在运行；等待完成后再 collect，或使用 --wait",
        )
        return 2
    report_cmd = subprocess.run(
        [tools["bash"], str(ROOT / "tests" / "etl-soak" / "soak-ctl.sh"), "report"],
        cwd=str(ROOT), env=env, capture_output=True, text=True,
        encoding="utf-8", errors="replace", timeout=300,
    )
    ok = report_cmd.returncode == 0
    record_step(
        run_dir, "soak.collect", "soak", "收集已完成的长稳报告",
        "PASS" if ok else "FAIL",
        note=((report_cmd.stdout or "") + (report_cmd.stderr or "")).strip()[-500:],
    )
    print(f"\n[soak] 收集已完成的长稳报告\n  -> {'PASS' if ok else 'FAIL'}")
    soak_run = _soak_current_run()
    if soak_run:
        source = SOAK_STATE_DIR / soak_run / "report.json"
        if source.exists():
            shutil.copyfile(source, run_dir / "soak-report.json")
    return 0 if ok else 1


def run_soak(
    run_dir: Path, manifest: dict, hours: float, interval: int, wait: bool,
    collect_only: bool = False,
) -> int:
    if collect_only:
        collect_tools = detect_toolchain()
        return _collect_soak_report(run_dir, collect_tools, tool_env(collect_tools))
    tools = detect_toolchain()
    if not _common_runtime_preflight(run_dir, manifest, tools, "soak", "长稳验证"):
        return 2
    if hours <= 0:
        record_hand_step(run_dir, "soak.start", "soak", "启动长稳采样", "FAIL", "hours 必须大于 0")
        return 1
    env = _loop_env(tools, dedicated=True)
    stack = _stack_step(run_dir, "soak", tools, dedicated=True)
    if stack["status"] != "PASS":
        return 1

    started = run_command(
        run_dir, "soak.start", "soak",
        f"启动有界长稳采样（计划 {hours}h，间隔 {interval}s）",
        [
            tools["bash"], str(ROOT / "tests" / "etl-soak" / "soak-ctl.sh"),
            "start", "--hours", str(hours), "--interval", str(interval), "--label", run_dir.name,
        ],
        env=env, timeout=180,
    )
    if started["status"] != "PASS":
        return 1
    if not wait:
        print("\n长稳采样已后台启动；结束后执行 soak 报告命令并重新生成报告。")
        return 0

    deadline = time.monotonic() + hours * 3600 + 3600
    while time.monotonic() < deadline:
        status = subprocess.run(
            [tools["bash"], str(ROOT / "tests" / "etl-soak" / "soak-ctl.sh"), "status"],
            cwd=str(ROOT), env=env, capture_output=True, text=True,
            encoding="utf-8", errors="replace", timeout=60,
        )
        if "进程存活: 否" in (status.stdout or "") or "没有正在跑的长稳" in (status.stdout or ""):
            break
        time.sleep(30)
    else:
        record_hand_step(run_dir, "soak.report", "soak", "等待并生成长稳报告", "FAIL", "等待超时")
        return 1

    report_cmd = subprocess.run(
        [tools["bash"], str(ROOT / "tests" / "etl-soak" / "soak-ctl.sh"), "report"],
        cwd=str(ROOT), env=env, capture_output=True, text=True,
        encoding="utf-8", errors="replace", timeout=300,
    )
    report_step_status = "PASS" if report_cmd.returncode == 0 else "FAIL"
    record_step(
        run_dir, "soak.report", "soak", "等待并生成长稳报告",
        report_step_status, note=(report_cmd.stdout or report_cmd.stderr or "").strip()[-500:],
    )
    print(f"\n[soak] 等待并生成长稳报告\n  -> {report_step_status}")
    soak_run = _soak_current_run()
    if soak_run:
        source = SOAK_STATE_DIR / soak_run / "report.json"
        if source.exists():
            shutil.copyfile(source, run_dir / "soak-report.json")
    return 0 if report_step_status == "PASS" else 1


def generate_report(run_dir: Path, waiver: Path | None = None) -> int:
    manifest = load_manifest(run_dir)
    if not manifest:
        print(f"run 不存在或未生成 manifest：{run_dir}")
        return 2
    if waiver is not None:
        shutil.copyfile(waiver, run_dir / "waiver.json")
    manifest["generatedAt"] = now_iso()
    save_manifest(run_dir, manifest)
    gates = load_gates()
    result = report_lib.build_report(run_dir, gates)
    (run_dir / "report.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    (run_dir / "report.md").write_text(
        report_lib.render_markdown(result), encoding="utf-8"
    )
    print(f"\n报告：{run_dir / 'report.md'}")
    print(f"判定：{result['verdict']}")
    if result["blockers"]:
        print("阻断项：")
        for blocker in result["blockers"]:
            print(f"  - {blocker}")
    return 0 if result["verdict"] == "READY_FOR_RELEASE_SIGNOFF" else 1


def new_run_id() -> str:
    # 文件系统安全的 runId；同一秒重复调用时加序号。
    base = datetime.now().strftime("rel-%Y%m%d-%H%M%S")
    candidate = base
    index = 1
    while (RUNS_DIR / candidate).exists():
        index += 1
        candidate = f"{base}-{index}"
    return candidate


def resolve_run_dir(run_id: str | None, *, create: bool) -> Path:
    if run_id is None:
        if not create:
            current = RUNS_DIR / "CURRENT"
            if current.exists():
                run_id = current.read_text(encoding="utf-8").strip()
            if not run_id:
                runs = sorted(path.name for path in RUNS_DIR.glob("rel-*") if path.is_dir())
                if not runs:
                    raise SystemExit("没有可用的 release run；请先运行 static/functional/reliability")
                run_id = runs[-1]
        else:
            run_id = new_run_id()
    if not re.fullmatch(r"[A-Za-z0-9._-]+", run_id):
        raise SystemExit(f"非法 run-id：{run_id}")
    run_dir = RUNS_DIR / run_id
    if create:
        run_dir.mkdir(parents=True, exist_ok=True)
        (RUNS_DIR / "CURRENT").write_text(run_id + "\n", encoding="utf-8")
    elif not run_dir.is_dir():
        raise SystemExit(f"run 不存在：{run_dir}")
    return run_dir


def main() -> int:
    parser = argparse.ArgumentParser(
        description="DataArk 发布候选真实环境验证编排器（结果只认步骤证据，不认口头结论）"
    )
    sub = parser.add_subparsers(dest="command", required=True)
    for name, help_text in (
        ("static", "构建 + 单元/集成测试 + 静态门禁（不需要 Docker）"),
        ("functional", "真实 ETL 功能套件（需要 Docker 与候选 JAR）"),
        ("reliability", "专属集群与 20 轮生命周期（需要 Docker 与候选 JAR）"),
        ("all", "依次 static → functional → reliability，并生成报告"),
        ("soak", "启动有界长稳采样（可用 --wait 等待完成）"),
        ("report", "根据已有 run 生成放行报告"),
    ):
        command = sub.add_parser(name, help=help_text)
        command.add_argument("--run-id", help="复用已有 run（report 缺省取 CURRENT/最新）")
        if name in ("static", "functional", "reliability", "all", "soak", "report"):
            command.add_argument("--waiver", help="发布负责人签核文件的路径（仅 report/all 生效）")
        if name == "soak":
            command.add_argument("--hours", type=float, default=2.0)
            command.add_argument("--interval", type=int, default=300)
            command.add_argument("--wait", action="store_true")
            command.add_argument("--collect", action="store_true",
                                 help="不启动新采样，只收集已结束的长稳结果到当前 run")
    args = parser.parse_args()

    if args.command == "report":
        run_dir = resolve_run_dir(args.run_id, create=False)
        return generate_report(run_dir, Path(args.waiver) if args.waiver else None)

    # soak 通常追加在已有发布验证 run 上；没有指定 run-id 时优先复用 CURRENT，
    # 否则会得到一个只含 soak 的孤立 run，报告看不到前面的功能/可靠性证据。
    if args.command == "soak" and args.run_id is None:
        current = RUNS_DIR / "CURRENT"
        if current.exists():
            args.run_id = current.read_text(encoding="utf-8").strip() or None

    run_dir = resolve_run_dir(args.run_id, create=True)
    manifest = ensure_manifest(run_dir)
    gates = load_gates()

    if args.command == "static":
        rc = run_static(run_dir, manifest)
        generate_report(run_dir)
        return rc
    if args.command == "functional":
        rc = run_functional(run_dir, manifest)
        generate_report(run_dir)
        return rc
    if args.command == "reliability":
        rc = run_reliability(run_dir, manifest)
        generate_report(run_dir)
        return rc
    if args.command == "soak":
        rc = run_soak(
            run_dir, manifest, args.hours, args.interval, args.wait,
            collect_only=args.collect,
        )
        generate_report(run_dir, Path(args.waiver) if args.waiver else None)
        return rc

    # all：前一个阶段没有全绿，就不再启动后面的真实环境运行；仍生成报告说明缺什么。
    rc = run_static(run_dir, manifest)
    if rc == 0:
        rc = run_functional(run_dir, manifest)
    if rc == 0:
        rc = run_reliability(run_dir, manifest)
    report_rc = generate_report(
        run_dir, Path(args.waiver) if getattr(args, "waiver", None) else None
    )
    return rc if rc != 0 else report_rc


if __name__ == "__main__":
    sys.exit(main())
