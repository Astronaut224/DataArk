# 本机 Doris 3.1.4（L1 压测用）

`docs/PERF.md` §5.8 的配套资产：在**开发机 Docker** 里起一套与生产同版本的单 BE Doris，
用 B34 的 L1（平台侧 5M 能力验证）。**不是生产部署方案**，只用于把"平台能不能扛 5M"测出来。

## 为什么需要它

- B34 的 L2（对外产能承诺）确实要 3BE+replica3+安静主机；
- 但 L1（平台会不会崩/假死/内存失控）**不需要**——一套单 BE 的本地集群足够，
  前提是结论必须带上"单 BE / 单副本 / 开发机"的环境声明（PRD §8.1）。

## 起集群

```bash
docker network create --subnet=172.30.0.0/24 doris-net
docker volume create doris-fe-meta; docker volume create doris-fe-log; docker volume create doris-be-data

docker run -d --name doris-fe --network doris-net --ip 172.30.0.2 \
  -p 8030:8030 -p 9030:9030 \
  -e FE_SERVERS="fe1:172.30.0.2:9010" -e FE_ID=1 \
  -v doris-fe-meta:/opt/apache-doris/fe/doris-meta \
  -v doris-fe-log:/opt/apache-doris/fe/log \
  -v "$PWD/tests/perf/doris-local/fe.conf:/opt/apache-doris/fe/conf/fe.conf" \
  apache/doris:fe-3.1.4

docker run -d --name doris-be --network doris-net --ip 172.30.0.3 \
  -e FE_SERVERS="fe1:172.30.0.2:9010" -e BE_ADDR="172.30.0.3:9050" \
  -v doris-be-data:/opt/apache-doris/be/storage \
  -v "$PWD/tests/perf/doris-local/be.conf:/opt/apache-doris/be/conf/be.conf" \
  apache/doris:be-3.1.4
```

FE 约 3.5 GB / BE 约 8.5 GB 镜像；起集群约 1.5 分钟。

> ⚠️ **设了 root 口令之后，BE 容器必须带 `-e MYSQL_PWD=<口令>`**。
> 镜像自带的 `check_be_status` 用 `mysql -uroot`（**不带 `-p`**）查 `SHOW BACKENDS`，
> 认证失败会被 `2>/dev/null` 吞掉，entrypoint 于是判定「BE node failed to start」直接退出——
> 现象是 BE 反复起不来、`SHOW BACKENDS` 里 `Alive: false` + `NoRouteToHostException`。
> 用环境变量 `MYSQL_PWD` 让 mysql 客户端自动带口令即可。

**root 必须设非空口令**（空口令时 Stream Load 直接 `[NOT_AUTHORIZED]`）：

```bash
printf "SET PASSWORD FOR 'root'@'%%' = PASSWORD('你的口令');\n" > /tmp/setpwd.sql
docker cp /tmp/setpwd.sql doris-fe:/tmp/setpwd.sql
docker exec doris-fe bash -c 'mysql -h127.0.0.1 -P9030 -uroot < /tmp/setpwd.sql'
```

## 这两份 conf 改了什么、为什么

| 文件 | 改动 | 原因 |
|---|---|---|
| `fe.conf` | `JAVA_OPTS_FOR_JDK_17` 里 `-Xmx8192m` → `-Xmx2048m`，并加 **`-XX:-UseContainerSupport`** | 镜像自带 JDK 在 Docker Desktop 的 cgroup 布局下，BerkeleyDB 初始化抛 `NPE: CgroupInfo.getMountPoint() ... anyController is null`，FE 直接起不来。关掉容器探测即绕过；降堆是因为要和 BE 共用 15.5 GB |
| `fe.conf` | `priority_networks = 172.30.0.0/24` | 不设会选错网卡，FE 报 `current node ... is not added to the cluster, will exit` |
| `be.conf` | `mem_limit = 8G` | 写成 `6GB` 会被解析成"极小值"→ 连 13 字节都分配失败（`MEM_LIMIT_EXCEEDED`）。**必须用 `8G` 或 `80%` 这类写法** |
| `be.conf` | `max_compaction_concurrency = 2` | 开发机同时要跑平台与 MySQL，降低 compaction 抢占 |

## 验证

```bash
docker exec doris-fe bash -c 'mysql -h127.0.0.1 -P9030 -uroot -p<口令> -N -e "SHOW BACKENDS"' | awk '{print $2,$11}'
# 期望：172.30.0.3 <心跳时间>  （Alive=true）

# Stream Load 必须直连 BE 或加 --location-trusted：
# FE 会 307 到 BE，而 curl -L 跨主机不重发 Authorization，会误报 NOT_AUTHORIZED
```

## 停止与重启（保留数据）

```bash
docker stop doris-fe doris-be          # 保留命名卷，数据都在
docker start doris-fe doris-be         # 再起（FE 先起，BE 会自动重连）
```

镜像与命名卷合计约 12 GB；确认不再需要时再 `docker rm -f doris-fe doris-be` + `docker volume rm doris-fe-meta doris-fe-log doris-be-data`。

## 已知限制

1. **宿主（Windows）到不了 `172.30.0.0/24`**：平台若在宿主跑，跟随 307 时会连不上 BE 的
   `172.30.0.3:8040`。所以压测时要把**平台与 MySQL 一起放进 `doris-net`**（做法同 `tests/e2e-browser`）。
2. 单 BE、`replication_num=1`：结论只能当下限，不能对外承诺（PRD §8.1 的 L1/L2 之分）。
3. 镜像约 12 GB，数据落在命名卷里，不用时 `docker rm -f doris-fe doris-be` + `docker volume rm` 回收。
