# Linux / 宝塔：直接运行 Java 17 发布包

需要使用 Docker 完整编排（包含 MySQL、RabbitMQ）时，改用 [Docker／宝塔部署步骤](Docker部署.md)，并打包 `--mode docker`。本文继续对应原 native Java 发布包。

服务器安装 Java 17，上传已编译发布包、配置数据库后即可运行。前端已构建，服务器无需 Node，也无需重新编译后端。Android 执行器继续在手机运行。

版本和源码提交以包根 `RELEASE.json` 为准；目标 Linux 服务器尚未实测，文件构建通过不等于远程部署或真实采集验收。

## 1. 上传与校验

发布包名为 `crawler-server-native-日期-提交号.zip`，也提供 `.tar.gz`。压缩包带同名顶层目录；解压后将该目录放置为 `/www/server/crawler`，确保 `backend` 直接位于该目录下，保持以下结构：

```text
/www/server/crawler/
├── backend/{out,api,framework,App.java,data/db.example.json}
├── frontend/dist/
├── shared/
├── deploy/linux/{start.sh,crawler.service.example,HealthCheck.java,README.md}
├── docs/Linux宝塔部署.md
├── RELEASE.json
└── SHA256SUMS
```

`backend/api/*.java` 必须保留：程序运行时按这些源文件名发现接口。启动工作目录必须为 `backend/`，前端从其上一级的 `frontend/dist` 读取。

先安装系统可用的 JRE / JDK 17，再校验发布文件并核对 Java：

```sh
cd /www/server/crawler
sha256sum -c SHA256SUMS
java -version
command -v java
```

确认版本输出为 `17`，并记录 Java 实际路径；宝塔安装的 Java 路径可能与系统不同，后续服务模板应使用实际路径。压缩包旁的 `.sha256` 可用于上传前后核对压缩文件，包内 `SHA256SUMS` 用于核对解压内容。

## 2. 数据库和运行配置

用户、权限、任务、设备 / 业务绑定、脚本草稿及已发布脚本版本在 MySQL。源码示例和数据库配置文件都不等于数据库备份；迁移现有平台须保留或完整迁移原库，并核对账号、任务与发布版本。

在 `backend/data/db.json` 填写实际连接信息，格式参考同目录 `db.example.json`。已存在真实配置时保留原文件；首次配置才复制模板：

```sh
test -f backend/data/db.json || cp backend/data/db.example.json backend/data/db.json
```

通过安全编辑器填写 host、port、user、password、database，不把真实口令写进命令或本文。MySQL 在同一服务器时可用 `127.0.0.1`；当前客户端不支持 MySQL TLS，远程数据库须通过受控私网或安全隧道访问。

若原平台已配置采集 / MQ，单独安全迁移 `backend/data/collector.json` 并核对连接目标。现有 RabbitMQ 消息和数据卷、独立采集业务库及手机 captures 不在发布包内，须分别保留或迁移；不要重建空实例代替原数据。

创建专用运行账号并设置权限，以下命令从发布包根执行：

```sh
id crawler >/dev/null 2>&1 || sudo useradd --system --user-group --no-create-home --shell /usr/sbin/nologin crawler
sudo chown -R crawler:crawler /www/server/crawler
sudo chmod 700 backend/data
sudo chmod 600 backend/data/db.json
test ! -f backend/data/collector.json || sudo chmod 600 backend/data/collector.json
```

## 3. 切换与前台启动

迁移前备份原数据库和私有配置，记录手机服务器地址、任务及设备运行状态。在约定窗口暂停自动领取，等待当前任务完成并确认 `running=0`，再停止旧后端、完成最终数据迁移后启动新端。若必须中断，单独记录实际任务和状态，不清空或重置它们。

同一任务库只运行一个后端；不同主机或不同 data 目录的文件锁不能阻止双调度。不要同时用前台命令和系统服务启动。

```sh
cd /www/server/crawler
sudo -u crawler sh deploy/linux/start.sh 8080 8081
```

该命令在前台运行，终端关闭会影响进程；按 `Ctrl+C` 停止。启动器使用已编译 class，不生成凭据、不迁移数据库。常驻运行使用下一节的系统服务。

## 4. systemd 常驻与开机自启

前台检查完成后先按 `Ctrl+C` 退出，再安装服务模板：

```sh
cd /www/server/crawler
sudo install -m 644 deploy/linux/crawler.service.example /etc/systemd/system/crawler.service
```

编辑 `/etc/systemd/system/crawler.service`，核对 `User/Group=crawler`、`WorkingDirectory=/www/server/crawler/backend` 和 `ExecStart` 中 Java 的绝对路径。修改安装目录时同步调整模板里的所有相关路径。

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now crawler.service
sudo systemctl status crawler.service --no-pager
sudo journalctl -u crawler.service -n 100 --no-pager
```

停止用 `sudo systemctl stop crawler.service`；需要取消开机启动时用 `sudo systemctl disable crawler.service`。后续重启前仍应确认没有运行任务，再执行 `sudo systemctl restart crawler.service`。

程序某些初始化失败会说明错误后以退出码 `0` 返回，因此模板使用 `Restart=always`、间隔 `5` 秒、`60` 秒最多启动 `3` 次。达到限制后先查日志并修复，再执行 `sudo systemctl reset-failed crawler.service` 和 `sudo systemctl start crawler.service`；主动 `systemctl stop` 不会被自动重启。行为见 [systemd 服务说明](https://www.freedesktop.org/software/systemd/man/latest/systemd.service.html) 与 [启动限频说明](https://www.freedesktop.org/software/systemd/man/latest/systemd.unit.html)。

## 5. 访问和验收

本方案直接提供 HTTP / WS 明文服务。公网正式使用应通过受控专网、VPN 等保护链路；不要把明文凭据流量当作已加密连接。云安全组和系统防火墙只向实际客户端地址或 VPN 网段开放 TCP `8080`、`8081`，无需为此公开数据库端口。

```sh
curl --fail --silent --show-error http://127.0.0.1:8080/docs > /dev/null
curl --fail --silent --show-error http://127.0.0.1:8080/ui/ > /dev/null
```

将下列 `SERVER_IP` 换成服务器的实际可达地址：管理台 `http://SERVER_IP:8080/ui/`，文档 `http://SERVER_IP:8080/docs`；手机服务器地址填写 `http://SERVER_IP:8080`，状态 / 调试通道连接同一主机的 WS `8081`。

空库首次初始化时先仅允许本机访问。可通过 `ssh -L 18080:127.0.0.1:8080 DEPLOY_USER@SERVER_HOST` 后，在电脑打开 `http://127.0.0.1:18080/ui/`，立即修改初始管理员口令，再开放受控客户端访问；不使用默认管理员口令上线。

登录后核对原账号、任务、业务、设备绑定和已发布脚本版本；确认管理台及静态资源正常、APP 在线、状态和远程调试连接正常。重启使内存会话失效，网页与手机需重登；服务器地址改变后等待手机完整获取对应作用域的脚本，保留 captures。

按切换前记录恢复设备原运行状态。只使用系统已有且已获授权的任务验收，等待平台最终状态与上传确认；设备在线或收到任务不等于完成采集。

## 6. 排错、升级与回滚

- 启动失败：先查 `journalctl`，核对 Java 17、端口占用、data 目录权限和数据库连接；部分初始化失败退出码为 `0`，不能只凭退出码判断成功。
- 页面提示未构建或资源 404：检查 `frontend/dist` 是否完整、工作目录是否为 `backend/`。HTTP 200 还应确认页面实际显示正式管理台。
- APP 连接失败：检查填写的地址与 `8080/8081` 两端口的可达性、账号和业务授权。未登录任务接口返回 `ret=401` 属正常鉴权。
- 锁文件存在不代表实例在线；不要删除 `backend.lock` 绕过单实例保护，也不要清空任务数据排错。
- 升级前暂停设备、确认无运行任务、备份 MySQL 与私有配置并停旧进程，再替换发布文件；保留原 `backend/data`，不以模板覆盖真实配置。
- 回滚先停新进程，再评估旧程序与当前数据库是否兼容。启动可能演进表结构，不能承诺 schema 可降级；代码回滚不会自动撤销数据库变化或回滚 MQ / 已入库结果。

## 7. 在开发机重新打包

在源码仓库根执行 `python tools/build_server_release.py`，默认从已提交的 `HEAD` 构建 native Java 发布包，输出到 `releases/`。该命令在开发机使用 JDK 17 与前端构建环境；上传生成的包后，服务器仍只需 Java 17 和真实运行配置。
