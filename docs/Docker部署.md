# Docker 全栈部署与宝塔操作步骤

直接从 GitHub 拉取源码部署，使用根目录 `compose.yaml` 和 [Git 拉取部署步骤](Git拉取部署.md)。下面继续说明本地已编译发布包的上传方式。

一套 Compose 同时运行 Java 后端（内含前端页面）、MySQL 和 RabbitMQ。Android 执行器继续在手机上运行。服务器只需 Docker Engine 和 Compose 插件，无需安装 Java、Node.js 或编译工具。

默认文件是 `deploy/linux/compose.stack.yaml`。镜像为 Temurin Java 17、MySQL 8.4、RabbitMQ 4.4 management；数据库和 AMQP 只通过容器网络互通。三个命名卷分别保存数据库、队列和应用配置，更新应用容器会继续使用原卷。

本包包含已提交源码的编译结果，版本见 `RELEASE.json`。不包含现有平台的数据库、已发布脚本、真实口令、手机数据和 APK；新建空库部署后需要在后台添加业务、发布脚本并配置设备。

## 1. 宝塔安装环境、上传发布包

在宝塔左侧进入 **Docker**，先安装或开启 Docker 服务。在服务器终端确认：

```sh
docker version
docker compose version
```

需要支持 Compose 插件命令 `docker compose`。服务器须能拉取 Docker Hub 基础镜像；国内网络拉取失败时在宝塔 Docker 设置中配置自己可信的镜像加速或代理后重试。

在宝塔「文件」中上传 `crawler-server-docker-日期-提交号.zip` 到 `/www/server/`，解压后将发布目录命名为 `/www/server/crawler`。保持完整目录结构，不能只上传 YAML 或 backend：

```text
/www/server/crawler/
├── backend/{out,api,framework,data/db.example.json}
├── frontend/dist/
├── shared/
├── deploy/linux/{Dockerfile,Dockerfile.dockerignore,compose.stack.yaml,.env.example,...}
├── docs/Docker部署.md
├── RELEASE.json
└── SHA256SUMS
```

文件管理器可能隐藏 `.env.example`，可用终端检查。上传后先校验：

```sh
cd /www/server/crawler
sha256sum -c SHA256SUMS
cd deploy/linux
test -f .env || cp .env.example .env
chmod 600 .env
```

## 2. 填写首次初始化参数

在宝塔文件编辑器打开 `/www/server/crawler/deploy/linux/.env`，填写三个不同的强密码，不能留空：

```dotenv
MYSQL_DATABASE=crawler
MYSQL_USER=crawler
MYSQL_PASSWORD=填写数据库应用账号密码
MYSQL_ROOT_PASSWORD=填写数据库root密码
RABBITMQ_USER=crawler
RABBITMQ_PASSWORD=填写消息队列密码
RABBITMQ_VHOST=crawler
CRAWLER_BIND_IP=127.0.0.1
CRAWLER_HTTP_PORT=8080
```

这里的中文是占位说明，请替换为实际值。密码包含 `$`、`#` 等字符时，在 `.env` 中用单引号包住完整值；不要把真实 `.env` 提交 Git 或发进聊天。`CRAWLER_DATA_DIR` 是旧外部数据库方案参数，完整编排不使用。

应用首次启动会在配置卷生成 `db.json` 和 `collector.json`，内部地址分别是 `mysql:3306` 和 `rabbitmq:5672`，默认按 APP／URL 自动建交换机和队列。应用以 UID/GID `10001` 运行，根文件系统只读，配置卷可写；MQ 配置仍可从后台「采集调度」修改，重建容器不会覆盖已有配置。

数据库、MQ 的默认账号及应用连接文件均只在首次初始化时写入。已有卷时修改 `.env` 不会自动修改库内账号或覆盖配置文件；改密须同步修改实际账号和应用连接配置，不能靠删卷解决。

## 3. 启动并完成管理员初始化

在同一目录执行：

```sh
cd /www/server/crawler/deploy/linux
docker compose -f compose.stack.yaml config --quiet
docker compose -f compose.stack.yaml up -d --build
docker compose -f compose.stack.yaml ps
docker compose -f compose.stack.yaml logs --tail=100 crawler
```

MySQL 和 RabbitMQ 健康后才启动后端，首次初始化可能需要数分钟。三个服务均应运行且健康；后端探针检查文档、正式前端及其 JS 资源，不登录、不执行任务。

默认只向服务器回环地址发布 HTTP `8080` 和 WS `8081`，先在电脑终端建立 SSH 转发（替换账号与 SSH 端口）：

```sh
ssh -p SSH端口 -L 18080:127.0.0.1:8080 SSH账号@124.220.201.30
```

在电脑打开 `http://127.0.0.1:18080/ui/`，空库初始管理员为项目默认 `admin / admin123`，先修改密码再开放客户端访问。若迁移原库，沿用原账号。

在宝塔编辑 `.env`，将 `CRAWLER_BIND_IP` 改为 `0.0.0.0`，再次执行：

```sh
docker compose -f compose.stack.yaml up -d
```

在云服务器安全组与宝塔防火墙放行 TCP `8080`、`8081` 给实际客户端或 VPN 网段。Docker 端口发布规则也会影响宿主防火墙行为，应同时核对云安全组；MySQL `3306`、RabbitMQ `5672` 不需要开放到公网。

服务器为 `124.220.201.30` 时：

| 用途 | 地址 |
| --- | --- |
| 管理台 | `http://124.220.201.30:8080/ui/` |
| 接口文档 | `http://124.220.201.30:8080/docs` |
| 手机服务端地址 | `http://124.220.201.30:8080` |
| 手机 WS 状态／调试连接 | 同一主机 `8081`，APP 自动连接 |

这一入口使用 HTTP／WS，正式公网使用可通过 VPN 保护，或配置域名与 HTTPS／WSS。容器 WS 及宿主 WS 保持 `8081`；只改成 `18081` 会破坏现有 APP 按公告端口连接的规则。HTTP 若改成其它端口，管理台和手机 URL 也应同步改变。

## 4. 在宝塔管理这套编排

部署后的服务可以在宝塔 **Docker → 容器** 中查看状态、日志和重启。若要直接通过 **Docker → 容器编排 → 添加容器编排** 创建，在 YAML 编辑器中粘贴 `compose.stack.yaml`，并在环境变量编辑器填写自己的 `.env`。

**面板另建编排目录时，先把 YAML 中 `crawler.build.context: ../..` 改成 `/www/server/crawler`，`dockerfile` 保持 `deploy/linux/Dockerfile`。** 相对路径根据编排文件位置解析；否则面板找不到编译产物。保持项目名 `crawler-platform`，不要在面板和终端分别创建两套同名或不同名实例。面板界面创建与上面的终端启动选择一种即可。

MySQL、RabbitMQ 和应用数据卷依次为 `crawler-platform_mysql-data`、`crawler-platform_rabbitmq-data`、`crawler-platform_crawler-data`。保存好 `.env`，更新时保持项目名与卷名不变。容器健康和业务成功分别验收：登录后检查业务、设备绑定、脚本版本，再用已有授权任务检查采集与 MQ 确认。

RabbitMQ 管理页面仅映射服务器 `127.0.0.1:15672`，需要时用 SSH 转发访问；用户名、密码来自 `.env`。此编排不自动运行桌面「小红书解析入库工具」，采集正文先进入 RabbitMQ；后续消费入库继续使用该独立工具并按需提供受控的连接通道。

## 5. 从旧平台迁移

先备份旧 MySQL、应用私有配置和 MQ。当前业务、用户、设备、任务、脚本版本均在数据库，重新发布示例包不能代替迁移。先暂停旧设备领取，等待运行任务结束，再停旧后端；同一任务库只运行一套后端。

新 MySQL 8.4 使用新命名卷，旧 MySQL 5.7 的数据目录不能直接挂进去；应逻辑导出、检查兼容性后导入。先只启动依赖服务完成导入，再启动 crawler，避免空库初始化或提前调度：

```sh
docker compose -f compose.stack.yaml up -d mysql rabbitmq
```

已有 RabbitMQ 3.13 的数据卷也不能直接交给 4.4 启动；按 RabbitMQ 官方升级／迁移路径处理原消息。本编排用于新实例，未携带旧服务的延迟插件；当前平台的直接发布／按 URL 路由不依赖该插件。手机 captures 保留在手机，发布包不含这些文件。

若迁移原 `collector.json`，需要保留通知和限流设置，再把 MQ 主机、账号和虚拟主机改为此编排的内部地址；默认首次初始化逻辑不会覆盖该文件。迁移后重新核对任务、脚本和设备状态，不自动恢复未确认的运行任务。

## 6. 查看日志、更新和备份

以下命令均在 `/www/server/crawler/deploy/linux` 执行：

```sh
docker compose -f compose.stack.yaml ps
docker compose -f compose.stack.yaml logs --tail=100 crawler mysql rabbitmq
docker compose -f compose.stack.yaml exec crawler java -cp out release.HealthCheck
docker compose -f compose.stack.yaml stop
docker compose -f compose.stack.yaml start
```

更新前暂停执行器并等待任务结束，备份 MySQL、RabbitMQ 和应用配置卷，停止旧 crawler 后替换发布文件，保留 `.env` 与命名卷，再执行 `docker compose -f compose.stack.yaml up -d --build crawler`。勿执行 `down -v`、删除宝塔数据卷或用卷清理命令排错。代码回滚不会回滚数据库结构、队列消息和采集结果。

启动失败时先检查日志、密码是否填齐、宿主 `8080/8081/15672` 是否被占用。`Permission denied` 检查配置卷属主和权限；`COPY ... not found` 检查是否上传 Docker 发布包及构建上下文。`unhealthy` 不会单独触发 Docker 自动重启；修复配置后重启 crawler，`unless-stopped` 负责进程退出和宿主重启后的恢复。

## 7. 开发机重新打包与验证范围

在源码仓库执行 `python tools/build_server_release.py --mode docker`。构建只取已提交的 Git 快照，原有未提交功能不进入发布包；Java 使用 `--release 17`，前端检查现有依赖并构建。默认不传 `--mode` 仍生成原 native Java 包。

本机验证编译、配置生成、发布白名单／归档、前端回归与生产构建；本机无 Docker，未执行镜像构建、Compose 实际启动或服务器业务验收。首次上传后按本文启动并确认实际状态。

参考：[宝塔容器编排](https://docs.bt.cn/user-guide/docker/compose)、[Docker 环境变量](https://docs.docker.com/compose/how-tos/environment-variables/variable-interpolation/)、[依赖健康与启动顺序](https://docs.docker.com/compose/how-tos/startup-order/)、[MySQL 官方镜像](https://hub.docker.com/_/mysql)、[RabbitMQ 安装与镜像](https://www.rabbitmq.com/docs/download)。
