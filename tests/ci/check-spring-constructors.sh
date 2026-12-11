#!/usr/bin/env bash
#
# 门禁：Spring 组件「多构造器未标注 @Autowired」
#
# 拦什么：一个 Spring 管理的类（@Component / @Service / @Configuration /
# @Controller / @RestController / @Repository / @ControllerAdvice /
# @RestControllerAdvice / @SpringBootApplication）声明了**多个构造器**，却没有在
# 任何一个构造器上标注 @Autowired。此时 Spring 选不出注入构造器：
#   - 多个构造器且存在可用的无参构造 → Spring **静默**选中无参构造，依赖字段全为
#     null；编译通过，`new` 出来的直连单测全绿，只有真实 ApplicationContext 启动后
#     调用该 bean 才会 500 / NPE；
#   - 多个构造器且没有无参构造       → 上下文启动直接失败（Spring 报
#     "No default constructor found"，文案有误导性，实际是「选不出构造器」）。
#
# 这不是假想：本仓库已**两次**因同一原因让完整 Spring 上下文整体启动失败
# （TaskSpecAssembler、BackfillService），见 docs/DEVELOPMENT-PROGRESS.md
# 与 docs/ETL-HANDOFF.md §9 第 8 条。
#
# 判定规则（比 Spring 的隐式规则更严，与本仓库约定一致）：
#   构造器数量 > 1 且没有任何构造器标注 @Autowired  → FAIL
#   ——字段注入（@Autowired 标在字段上）救不了「选错构造器」，不算通过。
#
# 不做的事：不解析泛型、不跟踪继承的构造器、不处理 Lombok 生成的构造器
# （@RequiredArgsConstructor 只生成一个 → 单构造器，本来就安全）。
#
# 用法：
#   bash tests/ci/check-spring-constructors.sh               # 检查本仓库
#   bash tests/ci/check-spring-constructors.sh <仓库根目录>   # 检查指定目录（如干净克隆）
#   SPRING_CTOR_VERBOSE=1 bash tests/ci/check-spring-constructors.sh
#                                                           # 额外打印每个被扫描类的构造器明细
#
# 退出码：0 = 通过；1 = 有违规；2 = 环境问题（源码根不存在 / 扫描器执行失败）。
set -uo pipefail

if [ $# -gt 0 ]; then
  ROOT_DIR="$(cd "$1" && pwd)" || exit 2
else
  ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)" || exit 2
fi
cd "$ROOT_DIR" || exit 2

# 被扫描的源码根（相对仓库根）。只扫 main：测试里手写 new 出来的对象不受
# Spring 构造器选择规则约束，扫进来只会制造噪音。
SOURCE_ROOTS=(
  backend/dataark-server/src/main/java
  backend/dataark-engine/src/main/java
)

echo "[SPRING-CTOR] Spring 组件构造器门禁（多构造器必须 @Autowired）"

# ---------------------------------------------------------------- 收集 Java 源
java_files=()
for root in "${SOURCE_ROOTS[@]}"; do
  if [ ! -d "$ROOT_DIR/$root" ]; then
    echo "[SPRING-CTOR] 环境问题：源码根不存在：$root" >&2
    exit 2
  fi
  while IFS= read -r f; do
    [ -n "$f" ] && java_files+=("$f")
  done < <(find "$root" -type f -name '*.java' | sort)
done

if [ "${#java_files[@]}" -eq 0 ]; then
  echo "[SPRING-CTOR] 环境问题：源码根下没找到任何 .java 文件" >&2
  exit 2
fi

# ---------------------------------------------------------------- 静态扫描
# 注释里的 @Service 不算数，所以先做去注释（并跳过字符串字面量，避免
# "http://..." 之类被当成行注释）。
# Windows 上本仓库混用 LF/CRLF（当前 22 个文件是 CRLF），先去掉 \r，
# 否则行尾锚点 / 行首注解匹配会失效。
AWK_PROG='
function stereotype(s,    tail) {
  if (s !~ /^[ \t]*@/) return 0
  if (!match(s, /@([A-Za-z0-9_$.]+\.)?(SpringBootApplication|RestControllerAdvice|ControllerAdvice|RestController|Configuration|Repository|Controller|Component|Service)/)) return 0
  tail = substr(s, RSTART + RLENGTH, 1)
  if (tail ~ /[A-Za-z0-9_$]/) return 0
  return 1
}
function strip_comments(    i, j, s, out, c, inq, esc, inblock) {
  inblock = 0
  for (i = 1; i <= nlines; i++) {
    s = clean[i]
    out = ""; inq = 0; esc = 0
    for (j = 1; j <= length(s); j++) {
      c = substr(s, j, 1)
      if (inblock) {
        if (c == "*" && substr(s, j + 1, 1) == "/") { inblock = 0; j++ }
        continue
      }
      if (inq) {
        if (esc) { esc = 0; out = out c; continue }
        if (c == "\\") { esc = 1; out = out c; continue }
        if (c == "\"") inq = 0
        out = out c
        continue
      }
      if (c == "\"") { inq = 1; out = out c; continue }
      if (c == "/" && substr(s, j + 1, 1) == "*") { inblock = 1; j++; continue }
      if (c == "/" && substr(s, j + 1, 1) == "/") break
      out = out c
    }
    clean[i] = out
  }
}
# 构造器声明：行首（可带修饰符）直接是类名 + "("。
# 因此 `new Foo(`、`foo(`、`this(`、`super(` 都不会命中。
function is_ctor(s, name) {
  return s ~ ("^[ \t]*((public|protected|private|static|final|abstract)[ \t]+)*" name "[ \t]*\\(")
}
function count_args(buf,    n, parts) {
  gsub(/[ \t\r]+/, "", buf)
  gsub(/@[A-Za-z0-9_.]+(\([^)]*\))?/, "", buf)
  if (buf == "") return 0
  n = split(buf, parts, ",")
  return n
}
# 构造器参数可能跨多行：从声明行起拼到配对右括号
function args_of(i, name,    j, line, buf, depth, ch, c, started) {
  buf = ""; depth = 0; started = 0
  for (j = i; j <= nlines; j++) {
    line = clean[j]
    if (!started) { sub(/^[^(]*\(/, "", line); started = 1; depth = 1 }
    for (ch = 1; ch <= length(line); ch++) {
      c = substr(line, ch, 1)
      if (c == "(") depth++
      else if (c == ")") { depth--; if (depth == 0) return count_args(buf) }
      else if (depth == 1) buf = buf c
    }
    buf = buf " "
  }
  return count_args(buf)
}
# @Autowired 在本行（允许与类名同行）或上方紧邻的注解行上
function has_autowired(i,    b, line) {
  if (clean[i] ~ /@([A-Za-z0-9_$.]+\.)?Autowired([^A-Za-z0-9_$]|$)/) return 1
  for (b = i - 1; b >= 1 && b >= i - 8; b--) {
    line = clean[b]
    if (line ~ /^[ \t]*@([A-Za-z0-9_$.]+\.)?Autowired([^A-Za-z0-9_$]|$)/) return 1
    if (line ~ /^[ \t]*$/) continue
    if (line ~ /^[ \t]*@/) continue
    break
  }
  return 0
}
function flush(    i, k, pending, name, line, cnt, autow, locs, det, ac, mod) {
  if (nlines == 0) return
  strip_comments()

  # 逐行识别「注解 → 类型声明」：只有**真被 Spring 注解**的类型才算组件。
  # 普通内部类（如 private record、静态异常类）不参与判定，避免误报。
  ntypes = 0; pending = 0
  for (i = 1; i <= nlines; i++) {
    line = clean[i]
    if (stereotype(line)) { pending = 1; continue }
    if (line ~ /^[ \t]*@/) continue
    if (line ~ /^[ \t]*$/) continue
    if (match(line, /(class|interface|enum|record)[ \t]+[A-Za-z_$][A-Za-z0-9_$]*/)) {
      name = substr(line, RSTART, RLENGTH)
      sub(/^(class|interface|enum|record)[ \t]+/, "", name)
      ntypes++
      tname[ntypes] = name
      tspring[ntypes] = pending
      tline[ntypes] = i
      pending = 0
      continue
    }
    pending = 0
  }

  for (k = 1; k <= ntypes; k++) {
    if (!tspring[k]) continue
    name = tname[k]
    cnt = 0; autow = 0; locs = ""; det = ""
    for (i = tline[k]; i <= nlines; i++) {
      if (!is_ctor(clean[i], name)) continue
      cnt++
      locs = locs (locs == "" ? "" : ",") i
      if (has_autowired(i)) autow = 1
      ac = args_of(i, name)
      mod = "package"
      if (clean[i] ~ /^[ \t]*public[ \t]/) mod = "public"
      else if (clean[i] ~ /^[ \t]*protected[ \t]/) mod = "protected"
      else if (clean[i] ~ /^[ \t]*private[ \t]/) mod = "private"
      det = det (det == "" ? "" : ",") "L" i "(" mod "/" ac ")"
    }
    classes++
    # 注意：awk 的 printf 不走 UTF-8（Windows 上 gawk 会按 ANSI 代码页转码），
    # 所以扫描器只输出 ASCII，中文说明一律放在 bash 里。
    if (verbose)
      printf "[SPRING-CTOR] INFO class=%s file=%s ctors=%d autowired=%s ctorLines=%s details=%s\n", \
        name, outname, cnt, (autow ? "yes" : "no"), (locs == "" ? "-" : locs), (det == "" ? "-" : det)
    if (cnt > 1 && !autow) {
      printf "[SPRING-CTOR] FAIL %s: %d constructors (lines %s), none annotated @Autowired\n", outname, cnt, locs
      printf "[SPRING-CTOR]      class %s declared at line %d\n", name, tline[k]
      violations++
    }
  }
}
FNR == 1 {
  if (nlines > 0) flush()
  outname = FILENAME
  nlines = 0
  split("", clean); split("", tname); split("", tspring); split("", tline)
}
{
  nlines = FNR
  clean[FNR] = $0
  gsub(/\r/, "", clean[FNR])
}
END {
  flush()
  printf "[SPRING-CTOR] STATS %d\n", classes
}
'

if [ -n "${SPRING_CTOR_VERBOSE:-}" ]; then
  verbose_flag=1
else
  verbose_flag=0
fi

raw_out="$(mktemp)"
err_out="$(mktemp)"
cleanup() { rm -f "$raw_out" "$err_out"; }
trap cleanup EXIT

awk -v verbose="$verbose_flag" "$AWK_PROG" "${java_files[@]}" >"$raw_out" 2>"$err_out"
awk_exit=$?

if [ "$awk_exit" -ne 0 ]; then
  echo "[SPRING-CTOR] 环境问题：扫描器执行失败（awk 退出码 ${awk_exit}）" >&2
  sed 's/^/    /' "$err_out" >&2
  exit 2
fi

# 明细与违规行原样输出（STATS 只用于汇总，不对外展示）
grep -v '^\[SPRING-CTOR\] STATS ' "$raw_out" || true

scanned_classes="$(grep -m1 '^\[SPRING-CTOR\] STATS ' "$raw_out" | awk '{print $NF}')"
[ -n "$scanned_classes" ] || scanned_classes=0
violation_lines="$(grep -c '^\[SPRING-CTOR\] FAIL ' "$raw_out")"
[ -n "$violation_lines" ] || violation_lines=0
scanned_files="${#java_files[@]}"

echo
if [ "$violation_lines" -eq 0 ]; then
  echo "[SPRING-CTOR] OK：扫描 ${scanned_classes} 个 Spring 组件 / ${scanned_files} 个源文件，没有「多构造器且未标注 @Autowired」的类"
  exit 0
fi
echo "[SPRING-CTOR] FAIL：${violation_lines} 处（多构造器且未标注 @Autowired）"
echo "            修法：在真正用于注入的那个构造器上加 @Autowired"
echo "                  （import org.springframework.beans.factory.annotation.Autowired），"
echo "                  或删掉多余构造器、只保留一个。"
echo "            为什么：Spring 选不出构造器时，若有可用的无参构造会静默选中它"
echo "                  （依赖字段为 null），没有则整个上下文启动失败。"
echo "            参考：docs/DEVELOPMENT-PROGRESS.md、docs/ETL-HANDOFF.md §9 第 8 条。"
exit 1
