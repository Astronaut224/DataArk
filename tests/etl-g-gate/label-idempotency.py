#!/usr/bin/env python3
"""真机验证：同一 label 的第二次 Stream Load 不会重复写入（"超时但已提交"的安全基础）。

为什么必须验这个：补数的幂等承诺完全建立在"重试复用同一 label、Doris 按 label 去重"之上。
如果 Doris 实际会接受第二次并追加行，那么任何一次"客户端超时但服务端已提交"都会**写重**，
而 s6（同一 job 重试后行数不变）验不到这一点——它只重跑失败分片，成功分片根本不重发。

实现说明（踩过的坑，写下来省下一次排查）：
- FE 对 Stream Load 回 **307**，Location 指向 **BE 的内部地址**（如 172.31.0.11:8040）。
  宿主机不可达 ⇒ 这个验证必须在 docker 网络内做，所以脚本用 `docker exec <fe> curl -L`。
- 测试栈里的 Doris root **免密**；在宿主机侧带密码反而 401。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/label-idempotency.py
"""
from __future__ import annotations

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
COLUMNS = "id,qty,amount,s1,status,ver,updated_at,c_amount,c_qty_big,c_upper"
# 平台用的 Doris 账号是 dataark（不是免密 root）；Stream Load 需要认证，mysql 客户端才免密
DORIS_USER = "dataark"


def stream_load(label: str, rows: str) -> str:
    """在 FE 容器内发一次 Stream Load（-L 跟随 307 到 BE），返回响应体。"""
    # 数据通过 stdin 传给 curl，避免在命令行里拼引号
    command = (
        # --location-trusted 必不可少：FE 回 307 指向 BE 的**内部地址**（跨主机），
        # curl 默认在跨主机重定向时剥掉 Authorization → Doris 回
        # [NOT_AUTHORIZED] no valid Basic authorization（实测踩过）。
        # 平台客户端不受影响：它每次重定向都重建 Authorization 头。
        f"curl -sS --location-trusted --max-redirs 4 -X PUT "
        f"-H 'label: {label}' -H 'format: csv' -H 'column_separator: ,' "
        f"-H 'expect: 100-continue' -H 'columns: {COLUMNS}' "
        f"-u {DORIS_USER}:{p3.SECRETS['DATAARK_LOOP_DORIS_PASSWORD']} --data-binary @- "
        f"'http://127.0.0.1:8030/api/{DB}/p3_orders/_stream_load'"
    )
    # 数据用 printf 内嵌（内容里没有单引号，安全）；driver.run 不支持 stdin
    escaped = rows.replace("'", "'\\''")
    full = f"printf '%s' '{escaped}' | {command}"
    return p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", full], timeout=60)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()

    p3.log("label 幂等：同一 label 的第二次 Stream Load 不得重复写入")
    p3.reset_sink()

    label = "dataark_bf_labeltest_1"
    payload = ("910001,3,12.5000,la,LBL,1,2026-01-01 00:00:00,6.250000,9,LA\n"
               "910002,4,20.0000,lb,LBL,1,2026-01-01 00:00:00,10.000000,16,LB\n")

    body1 = stream_load(label, payload)
    print(f"    第 1 次响应：{body1[:200]}")
    p3.check("第 1 次导入成功（Status=Success）", '"Status": "Success"' in body1, True)
    p3.check("第 1 次写入 2 行", '"NumberLoadedRows": 2' in body1, True)
    rows1 = p3.doris_root(f"SELECT COUNT(*) FROM {DB}.p3_orders").strip()
    p3.check("第 1 次后目标行数", rows1, "2")

    # 关键：完全相同的第二次（模拟"客户端超时后重试"，服务端其实已经提交过）
    body2 = stream_load(label, payload)
    print(f"    第 2 次响应：{body2[:200]}")
    p3.check("第 2 次返回 Label Already Exists", '"Label Already Exists"' in body2, True)

    rows2 = p3.doris_root(f"SELECT COUNT(*) FROM {DB}.p3_orders").strip()
    p3.check("第 2 次后目标行数不变（没有写重）", rows2, "2")

    # 平台客户端把这种响应当成"已写入"（单测已覆盖解析），这里确认状态串与代码一致
    p3.check("响应状态串与客户端判定一致", "Label Already Exists" in body2, True)

    print("\n==> 结论：重试复用同一 label 是安全的；这正是平台"
          "\"客户端超时但服务端已提交\"场景下的防重依据。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
