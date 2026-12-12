#!/bin/sh
# S2 内存专项 · 容器侧单次采样（通过 stdin 传入，避免宿主路径改写命令行参数）
# 输出一行 JSON：RSS / cgroup anon / 线程数 / GC 后堆 used·committed / GC 次数 / 运行时长
GCLOG=${S2_GC_LOG:-/data/s2-gc/gc.log}
heap_used=""
heap_committed=""
gc_count=""
last_gc_age=""
if [ -f "$GCLOG" ]; then
  # G1 的暂停行形如：GC(12) Pause Young (Normal) ... 2048M->345M(4096M) 12.3ms
  # 取 **最后一条** 暂停行 → 该次 GC 结束时（即存活集之后）的 used/committed
  line=$(grep -a 'Pause' "$GCLOG" | tail -1)
  if [ -n "$line" ]; then
    heap_committed=$(printf '%s' "$line" | sed -n 's/.*->[0-9.]*[KMG]*(\([0-9.]*[KMG]\)).*/\1/p')
    heap_used=$(printf '%s' "$line" | sed -n 's/.*->\([0-9.]*[KMG]\)(.*/\1/p')
    gc_count=$(printf '%s' "$line" | sed -n 's/.*GC(\([0-9]*\)).*/\1/p')
    last_gc_age=$(printf '%s' "$line" | sed -n 's/^\[[^]]*\]\[\([0-9.]*\)s\].*/\1/p')
  fi
fi
rss_kb=$(awk '/^VmRSS/ {print $2}' /proc/1/status 2>/dev/null)
threads=$(awk '/^Threads/ {print $2}' /proc/1/status 2>/dev/null)
anon=$(awk '/^anon / {print $2}' /sys/fs/cgroup/memory.stat 2>/dev/null)
cg_current=$(cat /sys/fs/cgroup/memory.current 2>/dev/null)
cg_max=$(cat /sys/fs/cgroup/memory.max 2>/dev/null)
printf '{"rss_kb":%s,"threads":%s,"anon_bytes":%s,"cg_current":%s,"cg_max":"%s","heap_used":"%s","heap_committed":"%s","gc_count":"%s","gc_age_s":"%s"}\n' \
  "${rss_kb:-0}" "${threads:-0}" "${anon:-0}" "${cg_current:-0}" "${cg_max:-max}" \
  "${heap_used:-}" "${heap_committed:-}" "${gc_count:-}" "${last_gc_age:-}"
