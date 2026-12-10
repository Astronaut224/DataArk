# 统一登录（SSO）真机联调工具

这两个脚本用于**对着真实身份源**做联调，与 `tests/auth-smoke/`（假身份源、可进 CI）分工不同：

| 脚本 | 阶段 | 作用 |
|---|---|---|
| `capture-callback.py` | 0（零部署） | 只记录身份源回调里的 `ticket`，**不消费**它。用于在部署任何东西之前先弄清对方到底返回什么 |
| `serve-spa.py` | 1（部署） | 把前端静态资源与 `/api` 反代放在**同一个源**上（后端不托管静态资源，SPA 也依赖同源） |

## 阶段 0：先拿真实 claims（不部署）

```bash
# 测试服上
python3 capture-callback.py --port 18101 --log /tmp/sso-callback.log
# 另开一个终端
tail -f /tmp/sso-callback.log
```

在身份源里注册一条接入：`home_url` 指到 `http://<本机>:18101`，回调路径随意（脚本对任意路径都记），
然后点入口。日志里会出现 `>>> TICKET = ... <<<`。**趁票据还没过期**，用它调一次验票接口：

```bash
curl -sS -X POST "http://<身份源>/api/sso/verify" \
  -H "Authorization: Bearer <PSK>" -H 'Content-Type: application/json' \
  -d '{"ticket":"<TICKET>"}'
```

这一步能一次问清：claims 到底有哪些字段、有没有稳定主体 id、票据是否单次、错误语义是什么。
2026-12-09 的实测结论见 [docs/SSO-INTEGRATION-PLAN.md](../../docs/SSO-INTEGRATION-PLAN.md) §1.4。

> 为什么值得单独做这一步：接收器**不去调验票接口**，所以票据不会被消费；拿到真实 schemas 之后，
> 账号映射与白名单的设计才算有据，而不是按文档猜。

## 阶段 1：完整免登链路

```bash
# 后端（容器；宿主没有 JDK 也能跑，镜像内有 JRE）
docker run -d --name dataark-sso-test -p 18100:8080 \
  -v /opt/sso-live/dataark-server.jar:/app/dataark-server.jar:ro \
  -v /opt/sso-live/data:/var/lib/dataark \
  -e DATAARK_ADMIN_USERNAME=admin -e DATAARK_ADMIN_PASSWORD='<临时密码>' \
  -e DATAARK_SSO_ENABLED=true \
  -e DATAARK_SSO_VERIFY_URL=http://<身份源>/api/sso/verify \
  -e DATAARK_SSO_SHARED_SECRET='<PSK>' \
  dataark/dataark-server:<tag>

# 前端静态 + /api 同源反代
python3 serve-spa.py --dist /opt/sso-live/dist --listen 18102 --backend http://127.0.0.1:18100
```

然后把身份源条目的 `home_url` 改成 `http://<本机>:18102`、回调路径改成 `/sso/landing`，点入口。

**两个必须注意的点**（都是实测踩出来的）：

- 镜像以 uid/gid `10001` 运行，宿主数据目录要先 `chown -R 10001:10001`；
- `serve-spa.py` 的 `--dist` 在 Windows 上支持 MSYS 形态路径（`/d/...`），但不支持符号链接之外的花样，
  路径不存在时会直接报错退出，不会静默 404。

## 安全

- PSK 与临时管理员密码**只通过环境变量/命令行传入**，不要写进本目录任何文件；
- 联调结束后：在身份源**重新生成共享密钥**、删掉测试容器与 `/opt/sso-live/data`。
