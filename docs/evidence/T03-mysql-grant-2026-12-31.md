# T03 真实 MySQL 多库授权验证（#31，2026-12-31）

## 结论

**已验证（MySQL 8.0.46，一次性 Docker 实例）**：平台 `MysqlCdcReadiness.evaluate` 生成的完整
`grantScript`，由 root 只执行一次（2 条可执行语句，未手工追加任何库级/表级 GRANT）后，
原先只对默认库单表有 SELECT 的受限账号可以：

- `SHOW DATABASES` 看到第二个合成库；
- 读取原先被拒绝的第二个库表；
- 执行 `SHOW MASTER STATUS`、`SHOW BINLOG EVENTS`；
- 在一次性实例上执行 `FLUSH TABLES WITH READ LOCK` / `UNLOCK TABLES`；
- 重新预检时全局基线已满足，不再生成 GRANT 脚本。

## 环境与入口

- 入口：`bash tests/datasource-grant/run.sh`（Git Bash 4.4.23）；
- MySQL：`mysql:8.0.46` 镜像，容器内实际版本 `8.0.46`；
  镜像 digest `sha256:7dcddc01f13bab2f15cde676d44d01f61fc9f99fe7785e86196dfc07d358ae2b`；
- 运行环境：Windows 宿主、JDK 21.0.11、Maven 3.8.8；
- 合成账号：`dataark_grant_probe@%`（仅测试账号，口令运行时随机生成且未写入证据）；
- 合成库：`grant_demo_a`、`grant_demo_b`；测试结束由测试清理，容器由脚本 trap 移除。

## 实际结果

- `MysqlGrantScriptLiveTest`：`Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`；
- 生成的加锁脚本 SHA-256：`A3A40140BE0123714F10199E20D81F679BAAB420D1E039A163D8153D65529A35`；
- 原始输出：[t03-mysql-grant-2026-12-31.txt](t03-mysql-grant-2026-12-31.txt)
  （137 行，SHA-256 `376ECF806DB990FFCD6E297D437377A621A23AED03526814D16ABCAD41C7215E`）；
- 原始输出中的端口是本次一次性容器的临时映射端口，不是固定环境地址。

## 覆盖与边界

- 已验证：授权前第二个库不可见、跨库 SELECT 被拒绝；完整脚本一次执行后的可见性/读取/复制权限/RELOAD；
  快照不加锁脚本不含 `RELOAD` / `FLUSH_TABLES`；重新预检不再生成脚本。
- **未验证**：MySQL 8.4.x 未运行本入口；本轮没有连接或修改任何生产库；
  前端结果面板由 Vitest 组件测试覆盖，本轮未做真实浏览器走查。
- 脚本只在一次性实例上验证了 `FLUSH TABLES WITH READ LOCK`；生产源库的「测试连接」预检不会执行该语句。
