# 从 GitHub 拉取并启动 Docker 编排

仓库根目录的 `compose.yaml` 就是完整模板，包含 Java 后端及前端页面、MySQL 8.4 和 RabbitMQ 4.4。Docker 在构建阶段安装前端锁文件依赖、构建页面并用 JDK 17 编译后端，服务器无需单独安装 Java、Node.js 或下载本地发布包。

## 首次部署

服务器准备好 Git、Docker Engine 和 Compose 插件，在宝塔终端执行：

```sh
cd /www/server
git clone https://github.com/cuixin1997/new-crawler-system.git crawler
cd crawler
sh deploy/docker/init-env.sh
docker compose up -d --build
docker compose ps
```

已有运行中的 Git 源码编排时，直接使用下方的[一键更新](#后续更新)。首次部署命令用于新建整套服务。

初始化脚本仅在根目录不存在 `.env` 时生成三个独立随机密码，分别供 MySQL 应用账号、MySQL root 和 RabbitMQ 使用；已有 `.env` 会保留，不输出密码。文件不进入 Git，也不会进入镜像构建上下文。需要自己填写时可复制根 `.env.example` 后编辑。

服务默认发布 HTTP `8080`、WS `8081`；数据库和 AMQP 仅在容器网络互通。首次启动需从 Docker Hub 与 npm 下载镜像和前端依赖，并等待 MySQL／RabbitMQ 健康后启动应用。

服务器 `124.220.201.30` 的管理台地址：`http://124.220.201.30:8080/ui/`；手机服务端填 `http://124.220.201.30:8080`，WS 端口保持 `8081`。

新空库的管理员是 `admin / admin123`，首次登录立即改密码。先在云安全组限制 `8080/8081` 仅允许自己的 IP 或 VPN 访问，再完成初始化；正式客户端需能访问这两个端口。默认 HTTP／WS，可按原部署文档配置 HTTPS／WSS 或使用 VPN。

## 在宝塔粘贴编排模板

在 **Docker → 容器编排** 添加编排时，粘贴仓库根 `compose.yaml`，把 `crawler.build.context` 从 `.` 改成服务器源码的绝对路径 `/www/server/crawler`，`dockerfile` 保持 `deploy/docker/Dockerfile`。环境变量编辑器填入根 `.env` 的内容。面板会将模板放在其它目录，绝对构建路径确保它能找到源码。

终端直接启动与面板新建编排选择一种；保持项目名 `crawler-platform` 和卷名不变。通过终端启动后也可在宝塔 Docker 容器列表查看服务和日志。

## 后续更新

**日常只需一条命令。** 在宝塔的 Linux 终端运行。脚本使用 Bash、Git、Python 3、`flock` 和 Docker Compose 插件。源码装在其他目录时，请替换路径。

```sh
bash /www/server/crawler/deploy/docker/update.sh
```

较早部署的服务器需要先取得这个脚本。原源码仓库位于 `main` 分支时，**首次使用**可以在宝塔终端直接执行以下一行，以后使用上面的日常命令。

```sh
git -C /www/server/crawler pull --ff-only origin main && bash /www/server/crawler/deploy/docker/update.sh
```

建议在设备空闲时更新。替换 `crawler` 会短暂中断 HTTP 和 WebSocket 连接，有任务运行时可先暂停领单并等当前任务结束。脚本从 Git 快进更新源码，用原 Compose 项目重新编译前端和 Java 后端。构建期间旧容器继续运行，构建失败可修复后重跑。

构建成功后，脚本只更新 `crawler`，最多等待 180 秒。终端显示 `healthy` 后即可恢复领单。如果切换阶段报错，容器可能已经替换，可在宝塔原编排中查看 `crawler` 的日志，修复后重跑同一条命令。

更新沿用原来的环境配置和挂载。默认项目的数据库、队列和应用配置分别保存在 `crawler-platform_mysql-data`、`crawler-platform_rabbitmq-data`、`crawler-platform_crawler-data`。更新过程中，MySQL 和 RabbitMQ 继续运行。

**在宝塔面板创建的编排**也可以使用这个脚本。默认项目名是 `crawler-platform`。如果面板给编排用了别的名称，可先用 `docker compose ls` 查看，再把实际名称写进命令，例如 `COMPOSE_PROJECT_NAME=my-crawler bash /www/server/crawler/deploy/docker/update.sh`。脚本会定位原编排文件和环境文件。如果首次部署时只在终端临时导出了变量，更新时也要提供那些变量。

## 常用命令

```sh
docker compose logs --tail=100 crawler
docker compose exec crawler java -cp out release.HealthCheck
docker compose stop
docker compose start
```

RabbitMQ 管理页面只绑定服务器 `127.0.0.1:15672`。现有 MySQL、任务、已发布脚本及 RabbitMQ 消息不会从开发机自动迁入；迁移和原部署包方案见 [Docker 部署说明](Docker部署.md)。手机执行器及独立桌面入库工具继续在各自设备运行。

本机已验证的构建和测试范围以本次交付说明为准；本机未安装 Docker，源码构建文件不能代替 Linux 首次冷启动与持久卷重启验收。构建机制参考 [Docker 多阶段构建](https://docs.docker.com/build/building/multi-stage/)。
