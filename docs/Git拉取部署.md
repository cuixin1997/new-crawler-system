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

如果目标目录已是本仓库，直接进入目录执行 `git pull --ff-only`，然后执行最后三个命令。已有部署数据时先按下文更新流程停止领取和备份；不要覆盖其它项目目录或再起第二套连接同一任务库的后端。

初始化脚本仅在根目录不存在 `.env` 时生成三个独立随机密码，分别供 MySQL 应用账号、MySQL root 和 RabbitMQ 使用；已有 `.env` 会保留，不输出密码。文件不进入 Git，也不会进入镜像构建上下文。需要自己填写时可复制根 `.env.example` 后编辑。

服务默认发布 HTTP `8080`、WS `8081`；数据库和 AMQP 仅在容器网络互通。首次启动需从 Docker Hub 与 npm 下载镜像和前端依赖，并等待 MySQL／RabbitMQ 健康后启动应用。

服务器 `124.220.201.30` 的管理台地址：`http://124.220.201.30:8080/ui/`；手机服务端填 `http://124.220.201.30:8080`，WS 端口保持 `8081`。

新空库的管理员是 `admin / admin123`，首次登录立即改密码。先在云安全组限制 `8080/8081` 仅允许自己的 IP 或 VPN 访问，再完成初始化；正式客户端需能访问这两个端口。默认 HTTP／WS，可按原部署文档配置 HTTPS／WSS 或使用 VPN。

## 在宝塔粘贴编排模板

在 **Docker → 容器编排** 添加编排时，粘贴仓库根 `compose.yaml`，把 `crawler.build.context` 从 `.` 改成服务器源码的绝对路径 `/www/server/crawler`，`dockerfile` 保持 `deploy/docker/Dockerfile`。环境变量编辑器填入根 `.env` 的内容。面板会将模板放在其它目录，绝对构建路径确保它能找到源码。

终端直接启动与面板新建编排选择一种；保持项目名 `crawler-platform` 和卷名不变。通过终端启动后也可在宝塔 Docker 容器列表查看服务和日志。

## 后续更新

先暂停设备领取，等待运行任务完成，备份数据库、MQ 和应用配置。进入原仓库目录执行：

```sh
cd /www/server/crawler
git pull --ff-only
docker compose stop crawler
docker compose up -d --build crawler
docker compose ps
```

保留原 `.env` 和三个命名卷：`crawler-platform_mysql-data`、`crawler-platform_rabbitmq-data`、`crawler-platform_crawler-data`。不要执行 `down -v` 或清理这些卷。更新只替换应用镜像，原数据库账号及后台修改的配置继续保留；修改 `.env` 不会自动轮换已有账号密码。

## 常用命令

```sh
docker compose logs --tail=100 crawler
docker compose exec crawler java -cp out release.HealthCheck
docker compose stop
docker compose start
```

RabbitMQ 管理页面只绑定服务器 `127.0.0.1:15672`。现有 MySQL、任务、已发布脚本及 RabbitMQ 消息不会从开发机自动迁入；迁移和原部署包方案见 [Docker 部署说明](Docker部署.md)。手机执行器及独立桌面入库工具继续在各自设备运行。

本机已验证的构建和测试范围以本次交付说明为准；本机未安装 Docker，源码构建文件不能代替 Linux 首次冷启动与持久卷重启验收。构建机制参考 [Docker 多阶段构建](https://docs.docker.com/build/building/multi-stage/)。
