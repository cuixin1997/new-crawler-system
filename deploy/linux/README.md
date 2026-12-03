# Linux 服务端发布包

Docker 全栈方案见 [Docker／宝塔部署步骤](../../docs/Docker部署.md)：在开发机执行 `python tools/build_server_release.py --mode docker`，生成包含前端、后端、MySQL、RabbitMQ 编排的发布包，默认使用 `compose.stack.yaml`。原 `compose.yaml` 仅包含后端，适用于外部数据库与宿主 Nginx；两份编排选择其一。

以下为原 native Java 包的使用方法，默认 `python tools/build_server_release.py` 仍保留此模式。Docker 包不含 native 启动器和 systemd 模板。

完整步骤见 [Linux 宝塔部署说明](../../docs/Linux宝塔部署.md)。发布包已经包含 Java 17 编译产物和前端页面，服务器安装 JRE/JDK 17 后即可运行。

解压后保留 `backend/`、`frontend/`、`shared/`、`deploy/` 的相对位置。运行目录必须是 `backend/`；其中 `api/*.java` 的文件名用于接口发现，不能只保留 class 或将整个包改成单个 JAR。

先在 `backend/data/db.json` 配置实际数据库，在需要采集投递时配置 `backend/data/collector.json`。真实配置和数据库内容由部署人员单独迁移；发布包不含这些数据。运行账号必须能读取配置并写入整个 `backend/data/` 目录，配置文件推荐权限 `600`、数据目录推荐权限 `700`。

从发布包根目录前台运行：

```sh
java -version
sh deploy/linux/start.sh
```

默认 HTTP 为 `8080`、执行器 WebSocket 为 `8081`，可传入两个不同端口：

```sh
sh deploy/linux/start.sh 8080 8081
```

启动器先检查编译产物、前端和配置，再通过 `exec java` 前台运行。它不会生成真实配置、迁移数据库、创建后台进程或停止其他 Java 程序。使用 `http://服务器地址:8080/ui/` 打开管理台；APP 的服务端地址填写 `http://服务器地址:8080`，并确保手机能访问同一服务器的 `8081` 端口。

需要开机启动和进程托管时，使用 `crawler.service.example`。先建立专用 `crawler` 用户及同名组，保证它能读取发布文件并读写数据目录；将模板复制为 `/etc/systemd/system/crawler.service`，按实际位置修改 `WorkingDirectory` 和 `ExecStart` 中的 Java 路径。模板使用 `/www/server/crawler/backend`、`/usr/bin/java`，以 UTF-8 和北京时间运行，日志交给 journal；60 秒内最多尝试启动 3 次，退出后等待 5 秒再试。

```sh
systemctl daemon-reload
systemctl enable --now crawler.service
systemctl status crawler.service --no-pager
journalctl -u crawler.service -n 100 --no-pager
```

服务状态显示运行后，仍应检查 `/docs`、`/ui/` 和两个端口。已有采集任务的切换、数据库备份与回退步骤按完整部署说明执行，避免两套后端同时调度同一数据库。

官方参考：[systemd 服务配置](https://www.freedesktop.org/software/systemd/man/latest/systemd.service.html)、[systemd 启动频率限制](https://www.freedesktop.org/software/systemd/man/latest/systemd.unit.html)。
