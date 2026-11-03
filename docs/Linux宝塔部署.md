# Linux / 宝塔部署

本说明适用于发布包中的 Java 后端与 Web 管理台。Android 执行器继续在手机运行；现有 MySQL、RabbitMQ 和入库工具分别管理，不包含在本次后端 Compose 服务中。

发布版本、源码提交与构建信息以包根 `RELEASE.json` 为准。当前交付是发布文件和配置模板，尚未在目标 Linux / 宝塔服务器启动或完成业务验收。

## 1. 部署方式与端口

推荐在 Docker 容器运行 JDK 17 后端，由宿主机宝塔 Nginx 处理 TLS：

| 用途 | 公网入口 | 宿主机回环映射 | 容器内部 |
| --- | --- | --- | --- |
| API、管理台、MCP | `https://crawler.example.com:443` | `127.0.0.1:18080` | HTTP `8080` |
| 执行器状态与远程调试 | `wss://crawler.example.com:8081/` | `127.0.0.1:18081` | WebSocket `8081` |

本文的 `crawler.example.com` 是示例域名，必须替换为自己的域名并配置有效证书。推荐使用 Docker Engine 28 或更新版本和 Compose v2；模板中的 `host-gateway` 至少要求 Docker 20.10。宿主机 Nginx 通过回环端口访问容器；如果 Nginx 本身也在容器中，应按实际容器网络改代理地址，不能直接照搬宿主机回环地址。

后端把自身 WebSocket 监听端口直接下发为 `wsPort`、`progressWsPort` 和 `controlWsPort`。APP 使用 API 地址的主机名，并在 API 为 HTTPS 时，以 WSS 连接该公告端口。因此本方案必须同时提供公网 `443` 和 `8081` 两个 TLS 入口，容器内部仍保持 `8081`。只配置网站 HTTPS、将 WebSocket 改到其他公网端口，或只在 `443` 增加 `/ws` 路由，均不满足当前 APP 的地址生成方式。

服务器安全组和系统防火墙按需开放公网 `443`、`8081`；`80` 仅在证书签发或 HTTP 跳转需要时开放。`18080`、`18081` 保持回环绑定。不要另外把容器 `8080`、`8081` 发布到宿主机公网。Docker 的回环发布行为与版本有关，具体见 [Docker 端口发布说明](https://docs.docker.com/engine/network/port-publishing/)。

如使用 CDN 或其他代理，先确认它允许此域名的 `8081` WSS；不满足时使用能够直达该端口的域名解析方式。

## 2. 发布包与持久化目录

解压后保留以下相对结构：

```text
发布包根/
├── backend/
│   ├── out/                  # 已编译 class，含健康检查类
│   ├── api/                  # 运行时接口发现需要保留 .java
│   ├── framework/
│   ├── App.java
│   └── data/db.example.json  # 无真实凭据的模板
├── frontend/dist/            # 已构建 Web 管理台
├── shared/
├── deploy/linux/
│   ├── Dockerfile
│   ├── Dockerfile.dockerignore
│   ├── HealthCheck.java
│   ├── compose.yaml
│   ├── .env.example
│   ├── nginx.conf.example
│   └── start.sh
├── docs/Linux宝塔部署.md
├── RELEASE.json
└── SHA256SUMS
```

容器工作目录固定为 `/opt/crawler/backend`。后端从当前目录扫描 `api/*.java`，并从 `../frontend/dist` 托管前端；不能只复制 `App.class`、随意移动目录或把包改成仅含 JAR 的布局。`shared` 保留 SDK 契约和维护资料。

宿主机私有运行目录固定在发布目录外，例如 `/www/server/crawler-data`；Compose 将它挂载到容器 `/opt/crawler/backend/data`。其中的 `db.json`、`collector.json` 和锁文件不随版本包替换。容器以 UID/GID `10001:10001` 运行，宿主机目录需允许此身份读写。

Compose 项目名固定为 `crawler-platform`，服务名固定为 `crawler`。不同发布目录继续使用该项目名；不要在宝塔中另外创建第二个项目来连接同一任务库。

发布包不携带真实 `db.json`、`collector.json`、数据库备份、消息数据、Android APK 或本机 MCP 凭据。真实配置通过安全渠道单独迁移，不放进网站根目录或镜像构建上下文。

## 3. 上线前准备

1. 在宝塔安装或确认 Docker、Compose v2、宿主机 Nginx。生产服务器只运行已编译产物，不需要安装 Node 或给 Java 后端引入 Maven / Gradle。
2. 为业务域名准备完整有效的 TLS 证书，确认 `443` 和 `8081` 都能使用该域名和证书。
3. 记录旧后台版本、启动方式、手机服务器地址、设备采集运行状态，以及现有 MySQL / MQ 连接目标。设备和任务状态应以切换时的实时查询为准。
4. 备份现有数据库、私有配置与 MQ 运维配置；备份完成和恢复路径确认后再安排切换窗口。
5. 本系统按单个后端实例运行。相同 `data` 目录的文件锁只能防止该目录被重复启动，不能阻止另一台主机或另一目录里的后端同时连接同一任务库。

### MySQL 与已发布脚本

用户、权限组、设备和业务绑定、任务、日志、脚本包、草稿及已发布脚本版本主要保存在 MySQL。源码包里的示例脚本不等于线上发布内容；复制 `db.json` 也不等于迁移数据库。

沿用现有 MySQL 时，配置新容器能够访问的原数据库地址；迁移 MySQL 时，应在切换窗口停止旧端写入后，完成一致性备份和还原，并核对账号、任务、业务、设备绑定及发布脚本版本。若任务库与采集业务库分开，分别确认各自的迁移范围，不把后端任务库当作全部采集数据。

当前零依赖 MySQL 客户端支持 `mysql_native_password` 与 `caching_sha2_password`，不支持 MySQL SSL/TLS。数据库必须通过同机受控网络、私网或安全隧道访问，不能为连接方便把数据库直接暴露到公网或取消公网数据库的 TLS 要求。

容器内 `db.json.host = 127.0.0.1` 指向容器自己，不能连接宿主机宝塔 MySQL。模板提供 `host.docker.internal` 到宿主机网关的映射，但 MySQL 若只监听宿主机 `127.0.0.1`，仍然无法从容器连接。应使用实际可达的宿主机桥接接口或私网地址，并为专用数据库账号配置对应来源权限和必要的库权限；不要使用全网 root 授权。已有 MySQL 容器可通过明确加入其现有网络后使用服务名或网络别名，调整前先核对网络与数据卷，不新建另一套空库冒充迁移。

### RabbitMQ 与手机采集数据

RabbitMQ 消息保存在现有 broker 的数据目录 / 数据卷中，不在后端任务数据库或本发布包内。保留现有 broker、账号、虚拟主机、交换机 / 队列 / 绑定、插件、数据卷和消息；本次 Compose 不创建 RabbitMQ。不要通过新建同名空实例、删除卷或重置 broker 完成“迁移”。

需要迁移 broker 时应另行安排消息和消费者切换方案。后端 `collector.json` 只保存连接及采集运行配置，不包含队列消息；迁移后应确认 AMQP 地址、管理 API 地址和端口各自正确。手机私有目录中的 captures 也不随服务器发布包迁移。

## 4. 上传、校验与配置

将压缩包与同名 `.sha256` 文件上传到 `/www/server/crawler/releases/`。在宝塔文件管理中解压 ZIP，或使用下面的 TAR 命令；把 `RELEASE_ID` 替换为实际包名（不含 `.tar.gz`）：

```sh
cd /www/server/crawler/releases
sha256sum -c RELEASE_ID.tar.gz.sha256
tar -xzf RELEASE_ID.tar.gz
```

压缩包自带一层 `RELEASE_ID/` 目录，不要重复手工嵌套。进入解压后的包根，再检查内部文件：

```sh
cd /www/server/crawler/releases/RELEASE_ID
sha256sum -c SHA256SUMS
docker version
docker compose version
```

先完成完整性校验，再创建独立的私有运行目录：

```sh
sudo install -d -o 10001 -g 10001 -m 700 /www/server/crawler-data
cp deploy/linux/.env.example deploy/linux/.env
```

编辑 `deploy/linux/.env`，确认唯一配置项：

```dotenv
CRAWLER_DATA_DIR=/www/server/crawler-data
```

通过宝塔安全文件管理或受控终端在该目录准备 `db.json`。首次配置可参考 `backend/data/db.example.json`，填入实际可达的数据库地址、专用账号和数据库名；已有配置则保留原文件，不用模板覆盖。如果原平台已配置采集 / MQ，安全迁移原 `collector.json`，并核对云端连接目标。

```sh
sudo chown 10001:10001 /www/server/crawler-data/db.json
sudo chmod 600 /www/server/crawler-data/db.json
```

若存在 `collector.json`，也设为 `10001:10001`、权限 `600`。不要把口令填在命令参数、公开文档、工单或聊天日志里。

校验 Compose 配置：

```sh
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml config --quiet
```

此步骤只校验编排配置，不能代替数据库连接、镜像构建或服务就绪检查。首次镜像构建需要拉取 JDK 基础镜像。

## 5. 切换与首次启动

### 迁移现有平台

1. 进入双方确认的切换窗口，暂停手机自动领取，等待当前任务完成，并核对平台运行任务数为 `0`。若必须中断，单独记录任务编号和原状态；不要清空、重置或新建任务制造验证结果。
2. 停止旧后端，确认旧调度不再运行。旧后端停止后再执行最终数据库备份 / 还原，或让新端接入原库。
3. 核对新端配置、数据库和原已发布脚本版本，保持手机停止，再启动新后端。

```sh
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml up -d --build crawler
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml ps
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml logs --tail=100 crawler
```

容器启动不等于应用已就绪。Compose 配有基于 Java 的 HTTP 健康检查；检查 `healthy`、实际页面与数据库结果，不只看容器 `running`。相关行为见 [Docker Compose 就绪与启动顺序说明](https://docs.docker.com/compose/how-tos/startup-order/)。

### 空库首次初始化

若使用全新数据库，后端会初始化权限数据。此时只保留回环入口，不启用公网 Nginx 代理；通过 SSH 本地端口转发访问后台：

```sh
ssh -L 18080:127.0.0.1:18080 DEPLOY_USER@SERVER_HOST
```

在自己的电脑访问 `http://127.0.0.1:18080/ui/`，完成管理员初始化检查、立即修改管理员密码，并为执行器准备独立账号和所需业务授权。确认后再开放公网入口。不要使用项目默认管理员口令部署公网，也不要把管理员账号作为手机长期执行账号。

迁移已有数据库时同样在启用公网入口前确认管理员已更换初始化口令；不因沿用旧库而跳过此项。

## 6. 宝塔 Nginx 与 TLS

在宝塔为业务域名创建站点并配置完整证书。将 `deploy/linux/nginx.conf.example` 中的域名、证书和私钥路径改为服务器实际值，合并进该站点配置：

- HTTPS `443` 的 API、`/ui/`、`/mcp` 等请求代理到 `http://127.0.0.1:18080`。
- TLS `8081` 的 WebSocket 请求代理到 `http://127.0.0.1:18081`，保留 `/` 路径。
- WebSocket 代理显式使用 HTTP/1.1、转发 `Upgrade` / `Connection` 并设置连接超时。
- 保留模板的请求体上限，避免合法采集上传先被 Nginx 以 `413` 拦截；后端仍有独立业务大小校验。

WebSocket 升级头不会自动透传，且代理空闲超时会影响长连接，见 [Nginx WebSocket 代理文档](https://nginx.org/en/docs/http/websocket.html)。不要将 `map` 指令粘贴到不允许它的 `server` / `location` 层级，也不要重复占用宝塔已经生成的同域名 `443` 配置；以模板注释和当前站点配置为准。

保留宝塔证书续签需要的验证路径配置。模板中的 `80` 入口只演示 HTTPS 跳转，应与面板现有证书验证配置合并，不直接覆盖。

先运行宝塔 Nginx 配置检查，检查成功后再在面板重载 Nginx。若从终端操作，使用服务器实际 Nginx 可执行文件和配置位置，不混用系统与宝塔的另一套 Nginx。

宝塔菜单和界面随版本不同，容器编排与证书入口可参考 [宝塔 Docker 网站部署文档](https://docs.bt.cn/user-guide/docker/website/docker-website-tutorial)。本项目采用已有 class 入口与固定目录结构，不需要创建 Spring Boot / Tomcat JAR 项目。

## 7. 上线验收

先在服务器本机检查：

```sh
curl --fail --silent --show-error http://127.0.0.1:18080/docs > /dev/null
curl --fail --silent --show-error http://127.0.0.1:18080/ui/ > /dev/null
```

再从外部网络检查 `https://crawler.example.com/docs` 和 `https://crawler.example.com/ui/`，确认页面及 JavaScript 资源正常加载，显示的是正式管理台而非“前端尚未构建”提示。未登录访问任务接口返回 `ret=401` 是预期鉴权结果。

可用下面的 TLS 检查验证 `8081` 证书和端口；域名应替换为实际值：

```sh
openssl s_client -connect crawler.example.com:8081 -servername crawler.example.com -verify_return_error < /dev/null
```

证书验证成功仅证明 TLS 入口，不等于 WebSocket 协议、执行器鉴权或任务完成。随后按顺序验收：

1. 登录后台，核对原账号、业务、任务、设备绑定和已发布脚本版本。后端重启会使内存会话失效，网页与手机需重新登录。
2. 将手机服务器地址改为 `https://crawler.example.com`，确认执行器账号授权正确；检查设备在线、状态连接及远程调试 WSS 均正常。
3. 服务器地址 / 账号改变会形成新的脚本缓存作用域，等待手机完整获取已发布脚本，并核对版本；不要为此清除手机数据或 captures。
4. 核对采集 / MQ 配置，再按照切换前记录恢复设备原运行状态。
5. 只使用系统已有、可执行且已获授权的任务验证，等待平台记录最终成功和上传确认。设备在线、收到任务、队列计数变化都只能作为局部证据，不代替真实任务完成。

## 8. 日常操作与诊断

以下命令都在当前发布包根执行，并使用同一 Compose 配置：

```sh
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml ps
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml logs --tail=200 crawler
docker compose --env-file deploy/linux/.env -f deploy/linux/compose.yaml stop crawler
```

| 现象 | 优先检查 |
| --- | --- |
| 容器退出或反复重启 | `db.json` 是否存在、容器 UID 能否读写 data、数据库可达性 / 账号来源权限、是否已有同目录实例 |
| 数据库连接失败 | 容器中的 `127.0.0.1` 用法、宿主机 MySQL 监听地址、Docker 网络和防火墙、账号权限、是否要求当前客户端不支持的 TLS |
| Nginx `502` | 容器是否健康、回环 `18080` / `18081` 是否监听、Nginx 是否实际在宿主机 |
| 管理台正常但 APP 状态 / 调试断开 | 公网 `8081` 的安全组、防火墙、TLS、WSS 代理升级头及同域名证书；不要只检查 `443` |
| 管理台显示未构建或资源 `404` | 包内 `frontend/dist` 完整性、容器目录结构和 `/ui/` 请求路径 |
| 上传 `413` | Nginx 请求体上限及后端业务大小校验，勿通过关闭所有限制排查 |
| 重启后网页登录失效 | 正常重新登录；不要将其判断为数据库账号丢失 |

`backend.lock` 文件存在不代表进程仍在运行；程序通过文件锁判断占用。不要通过删除锁文件绕过单实例约束。日志、数据库备份和配置在对外提供前应先移除凭据、Token 和原始业务正文。

## 9. 升级与回滚

升级继续沿用同一个私有 data 目录和现有 MySQL / MQ。先暂停设备并确认无运行任务，备份数据库与私有配置，再停止旧容器、部署新版本。每次都核对 `RELEASE.json` 和 `SHA256SUMS`；不要在生产目录直接混入本地未提交源码。

代码回滚时，在设备停止、新容器已停止且旧版本与当前数据库结构兼容的前提下，切回已保存的旧发布包，指向同一私有 data 目录，并以原方式启动，再完成健康与业务检查。不要让新旧版本同时运行。

数据库回滚必须单独评估：程序启动会执行必要的表结构初始化 / 演进，替换旧代码不能自动撤销结构或数据变化。不承诺数据库 schema 能降级。若必须恢复数据库备份，应明确恢复时间点和可能丢失的新写入，并同时处理后端任务状态、手机状态与 MQ / 消费者一致性；只恢复数据库不等于回滚消息和已入库采集结果。

在新端已处理任务或产生消息后，不要直接重开旧端并重放旧备份。先保存故障证据、停止两端调度，再确定恢复边界。回滚后同样需要重新登录并按记录恢复原设备运行状态。

## 10. 不使用 Docker 的备用启动

`deploy/linux/start.sh [HTTP_PORT] [WS_PORT]` 使用系统 `java`，要求 JDK / JRE 17。脚本检查 Java 命令、端口和发布目录后，在 `backend/` 工作目录前台 `exec` Java；运行前自行用 `java -version` 核对版本，并准备 `backend/data/db.json` 和运行用户权限。此脚本不创建凭据、不迁移数据库、不放到后台，也不配置系统服务。

```sh
bash deploy/linux/start.sh 8080 8081
```

直接在宿主机运行时，Java 若占用 `8081`，同一宿主机 Nginx 就不能再在同端口提供 TLS。更改 Java 监听到 `18081` 又会让当前 APP 收到 `18081` 公告端口。因此备用启动适合受控网络或已另行设计入口的部署；不能直接替换本文的 Docker + 双 TLS 方案。

后端部分启动异常会打印说明后正常返回，仅配置 `Restart=on-failure` 不能保证重新拉起。若自行接入 systemd / Supervisor，应另行设计重启退避和实际应用健康检查，并避免形成持续失败循环。

## 11. 在开发机重新生成发布包

开发机需要 JDK 17、Python 3.11+、Git，以及前端要求的 Node.js / npm；先在 `frontend/` 按锁文件准备依赖。生产服务器不需要这些构建工具。

在仓库根目录执行：

```powershell
python -X utf8 tools/build_server_release.py
```

脚本只取指定 Git 提交（默认 `HEAD`）中的白名单源码，忽略工作区未提交改动，独立编译 Java 17 class、运行前端44项回归并构建生产页面。它复用当前 `frontend/node_modules` 并检查依赖，首次需先执行 `npm.cmd ci`；不下载或写入真实配置，不启动后端、设备或业务任务。

输出位于 `releases/crawler-server-日期-提交号/` 及同名 ZIP / TAR.GZ，包旁附压缩包校验值，包内附 `RELEASE.json` 和逐文件 `SHA256SUMS`。已有同名产物会拒绝覆盖；需要再次构建时可指定新的 `--output-root`。服务端包不包含 APK、数据库备份、队列消息或完整前端源码。

本机验证不等于 Linux 实机验收；本轮环境没有 Docker / Linux 运行环境，镜像构建、目标服务器 `nginx -t`、数据库迁移和手机真实任务仍按本文上线流程分别核验。
