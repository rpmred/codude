# 私有协作服务

需要 Go（版本见 go.mod）、独立的 PostgreSQL 17 数据库和客户端信任的 TLS 证书。服务启动时执行内嵌的 migrations/001.sql。首次启动前让专用数据库角色拥有空的目标 schema。只给服务进程设置 DATABASE_URL。通过受保护的环境文件提供连接信息，避免在命令行中传递密码。

```sh
umask 077
go build -o swarm .
./swarm -bootstrap >owner.credentials
TLS_CERT=/run/secrets/fullchain.pem TLS_KEY=/run/secrets/key.pem ./swarm -listen 127.0.0.1:8443
```

首次配置才运行 bootstrap。将 owner.credentials 保存在密钥管理系统，移除本地副本，勿提交到版本库。监听地址默认仅本机。多实例使用同一个库，入口需保留 TLS 和 WebSocket。不得在代理访问日志中记录头或正文。设备使用 X-Device-Key，数据库只保存密钥摘要。创建协作后，由协调设备签发十分钟内有效的一次性邀请码。按返回的 node 标识设备，同名设备不能互换。撤销设备后它的密钥在整个服务失效。

POST /v1/swarm 处理 JSON 操作。GET /v1/socket?swarm=ID&after=N 推送最新序号。GET /v1/changes?swarm=ID&after=N 长轮询最多等待 20 秒。断线后从最后已读位置调用 read 补齐正文。日志通知不推进已读位置。

## 备份与恢复

使用与服务器匹配的 pg_dump 和 pg_restore。运行 `./backup.sh /private/swarm.dump`，保存到权限受限的加密卷。用 RESTORE_DATABASE_URL 指向另一个空库，再执行 `./restore.sh /private/swarm.dump`。恢复使用单事务，失败回滚。切换前停止旧实例，核对消息、使用量和设备撤销情况。备份时仍有效的密钥和邀请可能已被撤销，恢复后应重新核实再开放访问。

在仓库根目录为 SWARM_TEST_DATABASE 指定测试库，运行 tools/check-swarm.sh。脚本新建独立 schema，运行 Go 竞态测试和 Kotlin 双存储契约，结束后删除测试 schema。不要使用生产库。
