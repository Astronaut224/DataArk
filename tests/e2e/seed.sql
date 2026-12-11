-- E2E 造数：行数由 __TARGET_ROWS__ 占位符决定（run.sh 按 E2E_ROWS 替换）。
--
-- 用 6 个 digits 的笛卡尔积生成 1..1,000,000，避免 MySQL 的 cte_max_recursion_depth 限制；
-- 超过 100 万行的场景不在本脚本范围（百万级是本轮 B24 的验证目标）。
-- 覆盖小数精度（1.50）与跨天时间，供核对与补数断言使用。

CREATE TABLE IF NOT EXISTS orders (
    id         BIGINT PRIMARY KEY,
    order_no   VARCHAR(32)  NOT NULL,
    amount     DECIMAL(10,2) NOT NULL,
    created_at TIMESTAMP    NOT NULL
);

-- 表级映射（ADR-0060）用的第二张源表：表名与目标表**不同**（t_busiform → t_order_master），
-- 且把非主键列也改名（busi_name → order_name），用来证明列映射同样生效。
-- 行数走 __RENAME_ROWS__，默认 200，不拖慢主链路。
CREATE TABLE IF NOT EXISTS t_busiform (
    id         BIGINT PRIMARY KEY,
    busi_name  VARCHAR(64)  NOT NULL,
    amount     DECIMAL(10,2) NOT NULL,
    created_at TIMESTAMP    NOT NULL
);

CREATE TABLE IF NOT EXISTS digits (n INT);
TRUNCATE TABLE digits;
INSERT INTO digits (n) VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);

TRUNCATE TABLE orders;

INSERT INTO orders (id, order_no, amount, created_at)
SELECT seq,
       CONCAT('NO-', LPAD(seq, 8, '0')),
       ROUND(seq * 1.5, 2),
       TIMESTAMP '2026-11-01 00:00:00' + INTERVAL (seq * 137) SECOND
FROM (
    SELECT 1 + d1.n + d2.n * 10 + d3.n * 100 + d4.n * 1000
               + d5.n * 10000 + d6.n * 100000 AS seq
    FROM digits d1, digits d2, digits d3, digits d4, digits d5, digits d6
) t
WHERE seq <= __TARGET_ROWS__
ORDER BY seq;

TRUNCATE TABLE t_busiform;

INSERT INTO t_busiform (id, busi_name, amount, created_at)
SELECT seq,
       CONCAT('BUSI-', LPAD(seq, 6, '0')),
       ROUND(seq * 2.5, 2),
       TIMESTAMP '2026-11-02 00:00:00' + INTERVAL (seq * 61) SECOND
FROM (
    SELECT 1 + d1.n + d2.n * 10 + d3.n * 100 + d4.n * 1000
               + d5.n * 10000 + d6.n * 100000 AS seq
    FROM digits d1, digits d2, digits d3, digits d4, digits d5, digits d6
) t
WHERE seq <= __RENAME_ROWS__
ORDER BY seq;
