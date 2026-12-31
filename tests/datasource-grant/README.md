# 真实 MySQL 多库授权验证（T03 / #31）

本入口用**一次性 MySQL 8.0.46 容器**证明：平台生成的完整授权脚本，
由 root 只执行一次后，原先只能读默认库单表的受限账号可以看到并读取另一个库，
同时具备 CDC 所需的复制权限与快照加锁所需 RELOAD。

## 前置条件

- Docker 可用；默认镜像 `mysql:8.0.46`，可用 `DATAARK_GRANT_TEST_MYSQL_IMAGE` 覆盖；
- JDK 21 + Maven 3.8+；
- Git Bash（Windows）或 bash（Linux/macOS）。

脚本不读取任何业务库/生产库地址与凭据；容器端口、root 口令与合成测试账号口令
在每次运行时随机生成，且只存在于当前进程环境变量中。测试结束会删除合成库与账号并移除容器。

## 运行

在仓库根目录执行：

```bash
bash tests/datasource-grant/run.sh
```

Windows 可用 Git Bash 的绝对路径执行，例如：

```powershell
& 'C:\Program Files\Git\bin\bash.exe' tests/datasource-grant/run.sh
```

## 验证内容

1. 测试前以受限账号确认：`SHOW DATABASES` 看不到第二个合成库 `grant_demo_b`，
   读取 `grant_demo_b.t_b` 被拒绝；
2. 通过平台 `DriverManagerJdbcProbe` 采集事实，再由 `MysqlCdcReadiness.evaluate`
   生成 `grantScript`；同时检查快照不加锁脚本不含 `RELOAD` / `FLUSH_TABLES`；
3. root 仅执行 `grantScript` 中的可执行语句一次，**不手工追加任何库级/表级 GRANT**；
4. 授权后用同一受限账号确认：
   - `SHOW DATABASES` 能看到两个合成库；
   - 可读取原先无权限的 `grant_demo_b.t_b`；
   - `SHOW MASTER STATUS`、`SHOW BINLOG EVENTS` 可用；
   - `SHOW GRANTS` 含全局 SELECT / SHOW DATABASES / 复制权限 / RELOAD；
   - 在一次性容器上 `FLUSH TABLES WITH READ LOCK` / `UNLOCK TABLES` 可用
     （仅测试环境验证锁能力，生产源库预检不会执行该语句）；
5. 重新预检确认全局基线已满足，不再生成 GRANT 脚本。

## 证据

脱敏后的实际运行输出见 [docs/evidence/t03-mysql-grant-2026-12-31.txt](../../docs/evidence/t03-mysql-grant-2026-12-31.txt)。
证据只覆盖本次实际运行的 MySQL 8.0.46；其它版本（含 8.4.x）未由本入口验证。
