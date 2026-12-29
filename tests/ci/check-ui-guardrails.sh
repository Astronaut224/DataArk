#!/usr/bin/env bash
#
# 门禁：前端界面约束（可机检部分）
#
# 拦什么：
#   1) frontend/src/**/*.vue 的样式里写死十六进制颜色（颜色只能来自 base.css 的 token）；
#   2) 覆盖 Element Plus 的选择器优先级 < (0,2,0)（必须双类，或「父类 + 子类」）；
#   3) 主导航不是固定的五个一级入口 / 出现侧边栏；
#   4) 组件样式没加 scoped / src 里出现 base.css 之外的全局样式入口；
#   5) tests/ci/ui-token-baseline.txt 里的 --da-* token 被改名或删除。
#
# 依据：docs/UI-GUIDELINES.md §2 / §3.2 / §4.1 / §7.0；本脚本就是 §15 提交前门禁的机检实现。
#
# 用法：
#   bash tests/ci/check-ui-guardrails.sh              # 检查本仓库
#   bash tests/ci/check-ui-guardrails.sh <仓库根目录>  # 检查指定目录（如干净克隆）
#
# 退出码：0 = 通过；1 = 有违规；2 = 环境问题（缺 frontend/src、缺 python3 等）。
set -uo pipefail
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ $# -gt 0 ]; then
  ROOT_DIR="$(cd "$1" && pwd)" || exit 2
else
  ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)" || exit 2
fi
cd "$ROOT_DIR" || exit 2
[ -d frontend/src ] || { echo "找不到 frontend/src（$ROOT_DIR）" >&2; exit 2; }
command -v python3 >/dev/null 2>&1 || { echo "需要 python3 运行界面门禁" >&2; exit 2; }

python3 - <<'PY'
from __future__ import annotations

import pathlib
import re
import sys

root = pathlib.Path.cwd()
src = root / "frontend" / "src"
errors: list[str] = []

# ---------- 1) vue 样式里写死十六进制颜色 ----------
COLOR_DECL = re.compile(
    r"(?:^|[;{])\s*"
    r"(?P<prop>background(?:-color|-image)?|color|border[a-z-]*|fill|stroke|box-shadow)\s*:"
    r"(?P<value>[^;{}]*)",
    re.M,
)


def style_blocks(text: str):
    for m in re.finditer(r"<style[^>]*>(.*?)</style>", text, re.S):
        yield m.group(1)
    for m in re.finditer(r'style="([^"]*)"', text):
        yield m.group(1)
    for m in re.finditer(r':style="([^"]*)"', text):
        yield m.group(1)


for path in sorted(src.rglob("*.vue")):
    text = path.read_text(encoding="utf-8")
    rel = path.relative_to(root)
    for block in style_blocks(text):
        block = re.sub(r"/\*.*?\*/", "", block, flags=re.S)
        for m in COLOR_DECL.finditer(block):
            value = m.group("value")
            if "var(--" in value:  # 允许 var() 的回退值
                continue
            if re.search(r"#[0-9a-fA-F]{3,8}\b", value):
                errors.append(
                    f"{rel}: 样式里写死了十六进制颜色（改用 --da-* token）: "
                    f"{m.group(0).strip()[:100]}"
                )


# ---------- 2) EP 覆盖选择器优先级 >= (0,2,0) ----------
def css_selectors(css_text: str):
    css_text = re.sub(r"/\*.*?\*/", "", css_text, flags=re.S)
    buf: list[str] = []
    for ch in css_text:
        if ch == "{":
            selector = "".join(buf).strip()
            buf = []
            if selector and not selector.startswith("@"):
                yield selector
        elif ch in ";}":
            buf = []
        else:
            buf.append(ch)


def specificity(selector: str) -> tuple[int, int, int]:
    s = selector.replace(":deep(", " ").replace(":global(", " ")
    s = s.replace("(", " ").replace(")", " ")
    ids = len(re.findall(r"#[A-Za-z_][\w-]*", s))
    s = re.sub(r"::[A-Za-z-]+", " ", s)  # 伪元素不计入
    attrs = re.findall(r"\[[^\]]+\]", s)
    s = re.sub(r"\[[^\]]+\]", " ", s)
    classes = re.findall(r"\.[A-Za-z_][\w-]*", s) + attrs
    s = re.sub(r"\.[A-Za-z_][\w-]*", " ", s)
    pseudo_classes = re.findall(r"(?<!:):(?!:)[A-Za-z-]+", s)
    s = re.sub(r":(?!:)[A-Za-z-]+", " ", s)
    s = re.sub(r"[>+~*,]", " ", s)
    types = [t for t in s.split() if re.fullmatch(r"[A-Za-z][\w-]*", t)]
    return ids, len(classes) + len(pseudo_classes), len(types)


for path in sorted(list(src.rglob("*.css")) + list(src.rglob("*.vue"))):
    text = path.read_text(encoding="utf-8")
    rel = path.relative_to(root)
    blocks: list[str]
    if path.suffix == ".css":
        blocks = [text]
    else:
        blocks = [m.group(1) for m in re.finditer(r"<style[^>]*>(.*?)</style>", text, re.S)]
    for block in blocks:
        for selector_list in css_selectors(block):
            for selector in selector_list.split(","):
                selector = selector.strip()
                if ".el-" not in selector:
                    continue
                ids, cls, _types = specificity(selector)
                if ids == 0 and cls < 2:
                    errors.append(
                        f"{rel}: 覆盖 Element Plus 的选择器优先级 < (0,2,0)（要双类或 父类+子类）: {selector}"
                    )

# ---------- 3) 主导航：固定五个一级入口，顶栏，不是侧边栏 ----------
EXPECTED_NAV = [
    ("/overview", "运行总览"),
    ("/tasks", "同步任务"),
    ("/datasources", "数据源"),
    ("/migration", "Kettle 迁移"),
    ("/ops/environment", "运维中心"),
]
app = src / "App.vue"
if not app.exists():
    errors.append("缺少 frontend/src/App.vue")
else:
    template = re.search(r"<template>(.*)</template>", app.read_text(encoding="utf-8"), re.S)
    body = template.group(1) if template else ""
    if re.search(r"<aside\b|el-aside", body):
        errors.append("App.vue 模板出现侧边栏（aside / el-aside）；导航必须是一级顶栏")
    navs = re.findall(r"<nav\b[^>]*>(.*?)</nav>", body, re.S)
    if len(navs) != 1:
        errors.append(f"主导航 <nav> 数量应为 1，实际 {len(navs)}")
    else:
        links = re.findall(r"<router-link\b([^>]*)>(.*?)</router-link>", navs[0], re.S)
        got = []
        for attrs, inner in links:
            m = re.search(r'(?:^|\s)to="([^"]+)"', attrs)
            label = re.sub(r"<!--.*?-->", "", inner, flags=re.S)
            label = " ".join(re.sub(r"<[^>]+>", " ", label).split())
            got.append((m.group(1) if m else "?", label))
        if got != EXPECTED_NAV:
            errors.append(f"主导航必须固定为五个一级入口（顺序一致），实际: {got}")

# ---------- 4) 唯一全局样式入口：base.css，组件样式必须 scoped ----------
for path in sorted(src.rglob("*.vue")):
    text = path.read_text(encoding="utf-8")
    rel = path.relative_to(root)
    for m in re.finditer(r"<style\b([^>]*)>", text):
        if not re.search(r"\bscoped\b", m.group(1)):
            errors.append(
                f"{rel}: <style> 没有 scoped（组件样式必须是局部样式，全局样式只进 base.css）"
            )

ALLOWED_CSS_IMPORTS = {
    "./styles/base.css",
    "@/styles/base.css",
    "/src/styles/base.css",
    "element-plus/theme-chalk/dark/css-vars.css",
}
for path in sorted(list(src.rglob("*.ts")) + list(src.rglob("*.js"))):
    rel = path.relative_to(root)
    for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not re.match(r"\s*import\b", line):
            continue
        for spec in re.findall(r"""['"]([^'"]+\.css)['"]""", line):
            if spec not in ALLOWED_CSS_IMPORTS:
                errors.append(
                    f"{rel}:{lineno}: 新增了全局样式入口 {spec!r}（base.css 是唯一入口）"
                )

styles_dir = src / "styles"
for extra in sorted(styles_dir.glob("*.css")):
    if extra.name != "base.css":
        errors.append(
            f"frontend/src/styles/{extra.name}: 不能新增全局样式文件（base.css 是唯一入口）"
        )

# ---------- 5) --da-* token 只增不改名 ----------
baseline_path = root / "tests" / "ci" / "ui-token-baseline.txt"
if not baseline_path.exists():
    print("找不到 tests/ci/ui-token-baseline.txt（token 改名检测需要它）", file=sys.stderr)
    sys.exit(2)
base_css = re.sub(
    r"/\*.*?\*/", "", (styles_dir / "base.css").read_text(encoding="utf-8"), flags=re.S
)
defined_tokens = set(re.findall(r"(--da-[a-z0-9-]+)\s*:", base_css))
baseline_tokens = [
    line.strip()
    for line in baseline_path.read_text(encoding="utf-8").splitlines()
    if line.strip() and not line.lstrip().startswith("#")
]
for name in baseline_tokens:
    if name not in defined_tokens:
        errors.append(
            f"--da-* token 被改名或删除: {name}"
            "（要改语义就新增 token；确需改名请同步更新 tests/ci/ui-token-baseline.txt）"
        )

if errors:
    print(f"界面门禁失败（{len(errors)} 项）：")
    for e in errors:
        print("  - " + e)
    sys.exit(1)
print(
    "界面门禁通过（硬编码颜色 / EP 覆盖优先级 / 五项顶部导航 / "
    "唯一全局样式入口 / token 不改名）"
)
PY
