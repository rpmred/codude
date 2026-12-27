# 电脑成员

在仓库根目录运行 `./gradlew :companions:worker:installDist`。启动程序为 `companions/worker/build/install/worker/bin/worker`。需要 JDK 17、POSIX 文件系统、/usr/bin/python3 和 /usr/bin/wc。

1. 选择专用工作目录，只放允许该任务读取的资料。选择该目录外的私有目录保存凭据。通过环境设置 SWARM_URL（HTTPS 服务地址）、SWARM_ID、SWARM_LABEL、SWARM_CREDENTIALS（未创建的文件路径）和 SWARM_INVITE。用一次性邀请运行 `worker pair`，清除 SWARM_INVITE。按返回的设备 ID 分配成员。
2. 设置 SWARM_FOLDER、MODEL_URL（兼容 Chat Completions 的 HTTPS 基础地址）、MODEL_NAMES（逗号分隔，首项为默认值）及 MODEL_KEY。SWARM_PAGES 可按行列出允许读取的完整 HTTPS 地址。凭据使用受保护的进程环境传入。不要写入任务目录。
3. 前台运行 `worker run`，按 Ctrl+C 退出。未提交的回合要等数据库租约过期才能接管。设备丢失时请在协调端撤销，随后重新配对。

程序只读 64 KiB 以内的普通文件，逐级拒绝符号链接，拒绝多重硬链接。命令仅允许用固定的 wc 参数统计行、词和字节。子进程不继承密钥。网页只读取授权地址，禁止重定向。不会执行模型给出的 shell 或控制桌面。文件内容可能送到配置的模型，结果发往协作服务。建议仅授权单个任务必需的数据。

在一次性 PostgreSQL 测试库运行 tools/check-swarm.sh，可验证安装后的程序配对、读取随机文件、运行命令和提交结果。模型使用本地 HTTPS 脚本服务。
