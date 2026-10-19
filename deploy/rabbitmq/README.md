# RabbitMQ 3.13.6 / 宝塔 Docker 编排

`compose.yaml` 基于现有编排，仅明确设置消息大小并给端口映射加引号。继续使用服务器原 `.env`；不在仓库保存密码或重建数据卷。镜像版本、延迟插件、端口、数据/日志/插件挂载和网络保持现有设置。

RabbitMQ 3.13 默认 `max_message_size=134217728`（128 MiB），本次显式保持此值。项目业务 JSON 仍严格限制20 MiB，HTTP表单和MQ编码信封允许有界放大；没有把业务上限提高为128 MiB。

新增的环境变量：

```yaml
RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS: "-rabbit max_message_size 134217728"
```

可在宝塔原应用中合并这一行后重新部署该服务，继续引用原数据目录和 `.env`。更新编排文件后仅重启旧容器不一定应用新的环境变量，应由原编排工具更新该服务。此文件未在远程服务器执行。

读取运行中的实际设置（将实际容器名填入）：

```sh
docker exec <实际容器名> rabbitmqctl eval 'application:get_env(rabbit, max_message_size).'
```

预期为 `{ok,134217728}` 或已有的更大值；现有自定义配置需以此运行值为准。连接认证成功不替代大消息发布、确认和消费者验收。

依据：[RabbitMQ 3.13 配置](https://www.rabbitmq.com/docs/3.13/configure)。
