# 小红书 MQ 解析入库工具

独立 Python/Tkinter 桌面程序，从 RabbitMQ 读取平台消息，按消息业务编号解析并事务化写入现有小红书七张表。默认入口为小红书专用界面；打开窗口、读取统计、解析预览均不会启动消费。

使用 Python 3.10+、Tkinter，以及已有的 Pika、PyMySQL，不依赖 Java 后端或安卓执行器。此目录可单独复制运行。

## 启动

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe main.py
```

也可运行 `Start-Ingestor.ps1`，优先使用本目录 `.venv`。离线演示无需连接服务：

```powershell
python main.py --demo
```

原有通用字段映射保留为 `python main.py --generic` / `Start-Ingestor.ps1 -Generic`，见 [README.generic.md](README.generic.md)。两种模式使用不同工具收据表，不应对同一批正式消息混用。

## 首次使用

1. 在“连接与预检”填写 RabbitMQ 和目标 MySQL。AMQP 与管理端口分别填写；目标库及七张业务表须已存在。密码旁的“显示/隐藏”可切换可见性。
2. 业务无需配置映射。解析消息后，“业务自动识别”显示每个 `bizCode/sourceBizCode → search_category` 的对应结果；例如消息编号 `A0002` 自动关联 `A0002`，历史 `xhs_sofa` 保留自身编号。
3. 点击“初始化工具表”。确认后只创建 `_xhs_ingest_inbox` 和 `_xhs_ingest_state`，不创建、改造或清理七张业务表。初始化账号需CREATE权限；运行账号需工具表及目标表相应读写权限。
4. 刷新队列，打开本地信封JSON，或明确点击“取一条样本后回队”。取样可能改变投递顺序；读取队列统计不取消息。
5. 检查“七表解析预览”，再执行当前配置的只读预检，核对InnoDB引擎、业务唯一键、工具收据字段及容量。
6. 多选队列并点击“开始”，此时才消费并写库。连接或业务规则变化会使旧样本、预检及迟到异步结果失效；运行期间锁定关键配置。
7. “停止”结束后续取消息，并等待当前事务结束。事务在提交前检查停止请求和120秒消息预算；已经完成的提交仍按收据去重。

顶部“保存”直接写入 `%LOCALAPPDATA%\CrawlerMqIngestor\xhs-settings.json`，不再弹出另存为；下次正常启动自动恢复连接、密码及入库约定，不自动连接服务或开始消费。密码使用 Windows 当前账户 DPAPI 加密，配置保存失败时保留旧文件；更换 Windows 账户或电脑需重新填写密码。离线演示不读取或覆盖本机配置。

“导入配置…”用于载入原有无密码模板，仍忽略模板中的明文密码；导入后填写密码并点击“保存”即可记住。`settings.example.json` 继续作为无密码模板。不要将实际配置和真实消息正文提交到Git。

## 消息解析和目标表

支持 schemaVersion=1、targetApp=com.xingin.xhs，按 sourceEndpoint 分发六类接口：

| 接口 | 输出 |
|---|---|
| search/notes、note/user/posted | xhs_note、有效xhs_user、xhs_note_source |
| note/imagefeed、note/detailfeed | xhs_note、完整内容对应的xhs_note_detail、有效xhs_user及内嵌评论 |
| note/comment/list | xhs_note_comment、xhs_note_sub_comment、有效xhs_user |
| user/info | xhs_user、xhs_user_detail |

真实搜索形状为 `data.data.items[].note.id`，也兼容note_card/noteCard等已识别变体。广告/非笔记项会过滤，重复卡片合并；整页capture资源不能当笔记ID。列表项数、实体数与实际数据库变更行数分别统计。

评论缺少note_id时，从正文或明确的 `capture:note:<noteId>:<hash>` 恢复；无法恢复就失败。子评论携带对应父评论ID。接口失败、路径缺失、类型错误不当作成功空包；成功响应中实际存在的空数组可提交零行成功收据。

## 业务分类和来源

- 默认直接将bizCode或每个来源项sourceBizCode原样写入search_category，platform_code=xhs。不需要填写业务规则或查询线上任务库；新业务编号同样自动识别。
- 当前消息没有权威的demand_category和node_id；自动模式省略这两列，旧来源保留已有值，新来源使用目标库默认值。不会根据关键词、业务名称或历史多数值猜分类，也不会将xhs_sofa自动归并到A0002。
- 需要沿用不同历史分类时，可展开“高级：历史分类覆盖…”添加可选覆盖；已有设置中的business_rules继续作为覆盖生效，表格明确标注“历史分类覆盖”。恢复自动识别可删除该覆盖。空business_rules就是默认自动模式，不影响预览或启动。修改已使用的覆盖仍受成功收据指纹保护。
- 搜索/用户列表中的每个有效笔记与各明确来源建立关系，sources与items不按下标配对。task_id使用sourceTaskId，keyword使用对应sourceWord。
- 新任务编码为 `<source_id>:<sourceTaskId>`，例如crawler_v2:633。source_id为稳定来源系统标识，不是登录账号或业务编号；不同来源系统分别配置，不为绕过去重随意更改。
- 笔记已存在时仍补本次来源。同一(note_id,task_id)若对应不同任务编码、关键词或业务，整条消息回滚并保留旧关系，不擅自归并旧、新任务ID。
- 详情和评论不会伪造搜索来源。首版以明确列表消息建立来源；平台后补且未生成新MQ消息的关系不自动同步。sourcesTruncated=true会失败暂停该队列，留待完整来源补齐。

## 更新、事务和恢复

```text
取一条未确认消息
 → 校验协议和接口、自动识别业务编号并解析
 → 同一MySQL事务：业务表 + 字段版本状态 + 成功收据
 → COMMIT成功
 → ACK
```

按业务唯一键写入，所有值参数绑定。只产生实际存在的字段，缺失字段不填默认零/空串；显式零值正常更新。完整详情优先保护正文和图片，交互计数按消息发布时间更新；较旧详情仍可补齐较新列表未提供的完整字段。字段版本存在工具表，不修改业务表结构。当前createdAt是后端发布预约时间，尚不能识别手机暂存后晚上传的实际旧捕获内容；此保护不等于按真实捕获时间全局排序。

收据以(source_id,messageId)幂等，核对规范化正文哈希和实际使用的解析规则指纹。提交后ACK丢失，重投只确认、不重复写业务；同ID正文变化或成功后规则改变会报告冲突，需要明确回放方案。新增无关业务规则不改变本消息指纹。

暂时数据库故障按同一消息ID最多尝试3次；MQ连接故障有界重连。永久解析、映射或字段错误会回滚，尽力保存失败收据，请求原消息回队并暂停该队列，其他所选队列可继续。失败收据不是自动死信队列；原消息仍在MQ，保存诊断失败也不确认丢弃。

AMQP事件循环与串行数据库执行分离，处理期间维护心跳，ACK在AMQP线程执行。120秒预算在记录边界检查，不承诺立即取消已发送SQL；连接和网络另有超时。

“收据与重试”提供筛选、分页、载入原文预览和按当前规则重试。重试成功后原MQ副本可能仍存在，下次按成功收据去重。成功消息的版本冲突不被静默重做。

## 时间、图片和诊断

- 首版固定+08:00，并设置MySQL会话时区；秒/毫秒时间戳转换为秒精度DATETIME。
- 旧image_urls格式尚未确认，默认“保留”不写该列；图片完整结构写images_list_json，支持的raw_json保留原始对象。明确格式后可选择JSON数组或换行分隔。
- 写入前校验长度、数值、JSON和UTF-8文本字节容量，超长不静默截断；空用户ID不生成用户记录，但有效评论保留。
- click_score按目标DECIMAL(10,8)四舍五入至8位小数，原始值仍保留于raw_json及消息收据。原值或舍入后超出可存范围仍明确失败；price等金额字段继续严格校验精度。
- 预览/日志隐藏令牌、密码、授权和原始JSON字段。数据库收据正文用于恢复，含原始业务数据，需按业务要求管理权限、备份和保留周期。
- 正式启用前确认目标库max_allowed_packet能承载完整消息；超限失败不会默认确认。

## 验证

```powershell
python -B -X utf8 -m unittest discover -s tests -v
```

测试只使用合成数据、内存SQLite、假AMQP和本地Tk，不读凭据、不连接真实数据库或队列。SQLite覆盖逻辑原子性和重投，不能代替真实InnoDB锁、RabbitMQ断链及生产入库验收。开发验证不自动消费积压，真实入库由界面手动启动。
