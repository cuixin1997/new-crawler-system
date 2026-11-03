# Linux 发布资产

完整步骤见 [Linux 宝塔部署说明](../../docs/Linux宝塔部署.md)。本目录不包含真实数据库或 RabbitMQ 配置，也不会创建、迁移或清空这些服务。

- `Dockerfile`：运行发布包中已编译的 Java 17 class，保留 API 源文件、前端及共享 SDK 的相对目录。
- `Dockerfile.dockerignore`：构建上下文白名单；真实 `backend/data`、日志及本机文件不发送到 Docker 构建端。
- `compose.yaml`：固定项目名 `crawler-platform`，服务名 `crawler`；只映射宿主回环 `18080/18081`，数据绑定到独立的宿主目录。
- `.env.example`：只配置宿主持久化目录路径。复制为 `.env` 后，填写已有的绝对路径。
- `nginx.conf.example`：宝塔 Nginx 的 HTTPS 443 与 WSS 8081 模板，应用前替换域名及证书路径，并合并既有站点配置。
- `start.sh`：备用前台启动器，执行 `sh deploy/linux/start.sh [HTTP_PORT] [WS_PORT]`；不自动填写配置、不迁移数据库、不后台启动。

容器固定以 UID/GID `10001:10001` 运行。宿主数据目录必须预先建立并允许该 UID 读写；推荐目录权限 `700`、真实配置文件权限 `600`。不要把数据目录设为整个发布目录，或把同一数据库同时交给两套后端调度。

从发布包根目录检查及启动：

```sh
cp deploy/linux/.env.example deploy/linux/.env
# 编辑 .env，准备独立数据目录和真实配置后执行：
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml config --quiet
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml up -d --build crawler
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml ps
```

Compose 不定义 MySQL 或 RabbitMQ。容器中的 `127.0.0.1` 是容器自身；连接宿主可使用 `host.docker.internal`（需要 Docker 20.10+ 的 `host-gateway` 支持），前提是数据库监听可达的私网/宿主桥接接口并授权相应来源。仅监听宿主回环的数据库不能通过此别名访问。

官方参考：[Docker 构建上下文](https://docs.docker.com/build/concepts/context/)、[Compose 服务配置](https://docs.docker.com/reference/compose-file/services/)、[Temurin 官方镜像](https://hub.docker.com/_/eclipse-temurin)、[Nginx WebSocket 代理](https://nginx.org/en/docs/http/websocket.html)。
