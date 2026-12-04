package framework;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 执行器 WS 协议文档数据：/wsproto 端点与 /docs 页「执行器 WS 协议」分组的单一数据源。
 * 文案与报文示例在此声明；一切数值（超时/上限/心跳/端口）取自 TaskManager / WsServer
 * 的实现常量——调整协议先改实现常量，文档自动跟随，不维护第二份。
 */
public final class WsProtocol {

    private WsProtocol() {
    }

    /** 本机局域网 IPv4（配置二维码用——手机扫码必须访问局域网 IP，localhost 对手机无效） */
    private static String lanIp() {
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) return addr.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 完整协议文档（Json.write 后即 /wsproto 响应） */
    public static Map<String, Object> doc() {
        Map<String, Object> engine = TaskManager.engineFacts();
        Map<String, Object> keepAlive = WsServer.keepAliveFacts();

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("flow", List.of(
                "HTTP 调 Auth.Login 拿 token（给执行器用专用账号——平台单点在线，同账号再登录会互踢）",
                "WebSocket 连接 ws://主机:" + engine.get("wsPort") + "，" + engine.get("helloTimeoutSec")
                        + " 秒内发 hello 完成注册（设备首次自动建档，无需后台预建）",
                "收到 welcome 后，管理员在「业务管理 → 绑定设备」授权业务。在设备列表的「已绑定业务」列可核对结果。收到 bye 时按 reason 修正后重连",
                "等服务端派 run：执行爬虫逻辑，过程中随时发 log 流式上报，结束必发 status（success/fail）",
                "需要下级任务时发 spawn，收到 spawned 回执（taskId=0 表示被拒，看 message）",
                "（可选）管理页「接入新设备」可生成配置二维码，安卓执行器扫码即得 api/ws/账号配置，token 过期后凭密码自行重新登录",
                "（可选）拉模式：不维持长连接的执行器按任务编号轮询 HTTP 接口——Task.Pull 拉单 → Task.Spawn/AddLog/Report，"
                        + "与推送模式共用同一套调度与防双抢；子任务用 Task.Children 列出后逐个拉取"));
        d.put("lanIp", lanIp());
        d.put("keepAlive", keepAlive);
        d.put("engine", engine);
        d.put("limits", limits(engine, keepAlive));
        d.put("messages", messages(engine));
        d.put("deviceControl", Map.of("protocolVersion",1,"channel","device_control",
                "connectInfo","DeviceDebug.ConnectInfo(device)","maxMessageKB",64,
                "resultUpload","DeviceDebug.Upload (authenticated executor POST, JSON <=4MiB)",
                "operations",List.of("snapshot","screenshot","ui_tree","ui_query","ui_action","app_state","app_open","app_stop","app_restart","ocr","find_image","template_register","hook_status","debug_acquire","debug_release"),
                "rules",List.of("Independent from task_progress and worker registration; no task lease refresh",
                        "Every command binds requestId/nonce/connectionEpoch/deadlineAt; reconnect never replays commands",
                        "UI/APP mutation requires cloud and local idle arbitration lease; Task.Pause only stops future claims",
                        "Large screenshot results use bounded HTTP Upload, never a larger global WS frame")));

        return d;
    }

    // ---------------- 限制速查（数值全部来自实现常量） ----------------

    private static List<Map<String, Object>> limits(Map<String, Object> e, Map<String, Object> k) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(row("hello 时限", "连接后 " + e.get("helloTimeoutSec") + " 秒内发出，否则被断开"));
        out.add(row("心跳保活", "空闲超 " + k.get("pingAfterIdleSec") + " 秒发协议级 Ping，"
                + k.get("dropAfterSilentSec") + " 秒无任何入站帧断开（巡检 " + k.get("sweepSec") + " 秒一轮）"));
        out.add(row("单条 WS 消息上限", k.get("maxMessageKB") + " KB"));
        out.add(row("单设备并发任务", String.valueOf(e.get("maxPerDevice"))));
        out.add(row("调度周期 / 单轮派单", e.get("tickSeconds") + " 秒 / " + e.get("dispatchBatch") + " 个"));
        out.add(row("任务超时缺省", e.get("defaultTimeoutSec") + " 秒（超时判 fail，迟到回报忽略）"));
        out.add(row("设备名 / types", "名 ≤" + e.get("nameMaxLen") + " 字（全局唯一）；types ≤" + e.get("typesMax")
                + " 项，每项 ≤" + e.get("typeMaxLen") + " 字。省略或传空数组时，按已绑定业务和调度条件派单"));
        out.add(row("log", "单条 ≤" + e.get("logLineMaxLen") + " 字，单消息 ≤" + e.get("logBatchMax")
                + " 条，每任务保留最近 " + e.get("logKeepPerTask") + " 行"));
        out.add(row("status message", "≤" + e.get("statusMsgMaxLen") + " 字"));
        out.add(row("spawn", "name ≤" + e.get("spawnNameMaxLen") + " 字；params ≤" + e.get("spawnParamsMaxLen")
                + " 字；间隔 ≥" + e.get("minIntervalSec") + " 秒；超时继承父任务（下限 " + e.get("minTimeoutSec") + " 秒）"));
        out.add(row("任务层级", "0跟 → 1一级 → " + e.get("maxLevel") + "级（到此为止）"));
        out.add(row("spawn 数量", "不设单父任务子任务数或全库任务总数的创建上限"));
        out.add(row("安卓任务状态", "独立task_progress通道：每5秒询问；有效计数推进才续期；60秒未回复判失联；HTTP领取和回报不变"));
        return out;
    }

    private static Map<String, Object> row(String k, String v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("k", k);
        m.put("v", v);
        return m;
    }

    // ---------------- 报文定义 ----------------

    private static List<Map<String, Object>> messages(Map<String, Object> e) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(msg("hello", "up", "注册认证", "连接后第一条消息，完成设备注册",
                """
                        {"action":"hello","token":"a1b2c3d4e5","name":"crawl-sh-01","types":["demo_list","demo_detail"]}""",
                List.of(
                        field("token", "string", true, "Auth.Login 所得登录凭证；无效/过期会收到 bye"),
                        field("name", "string", false, "设备名，全局唯一；缺省自动命名 device-<连接号>。同名新连接会顶替旧连接（半开自愈），旧连接执行中的任务判失败——多台执行器务必配置不同 name"),
                        field("types", "array", false, "执行器可声明自己能处理的业务编码。服务端在已绑定业务中筛选，省略或传空数组时可接受所有已绑定且符合条件的业务。")),
                List.of(
                        "必须在连接后 " + e.get("helloTimeoutSec") + " 秒内发出，且只发一次；成功收 welcome，被拒收 bye 并断开")));
        out.add(msg("log", "up", "上报运行日志", "执行过程中随时批量上报，页面任务详情实时可见",
                """
                        {"action":"log","taskId":9,"runCount":1,"lines":["开始抓取第 1 页","共 40 条"]}""",
                List.of(
                        field("taskId", "long", true, "必须是派给自己的任务"),
                        field("runCount", "int", true, "原样回传run轮次，缺少或过期拒绝"),
                        field("lines", "array", true, "字符串数组；单条超长截断；空串跳过")),
                List.of(
                        "单条消息最多 " + e.get("logBatchMax") + " 条生效，每任务保留最近 " + e.get("logKeepPerTask") + " 行")));
        out.add(msg("status", "up", "任务结束回报", "每个 run 最终必须回报一次，成功失败都要回",
                """
                        {"action":"status","taskId":9,"runCount":1,"status":"success","message":"共抓取 40 条"}""",
                List.of(
                        field("taskId", "long", true, "同 run 的 taskId"),
                        field("runCount", "int", true, "原样回传run轮次"),
                        field("status", "string", true, "只接受 success / fail，其他值忽略"),
                        field("message", "string", false, "结果说明；失败时写明原因便于排查")),
                List.of(
                        "超过任务 timeoutSeconds 未回报会被服务端判 fail，迟到的回报自动忽略",
                        "只结算派给本设备的任务（防串报），重复回报忽略")));
        out.add(msg("spawn", "up", "申报下级任务", "跑完「列表」后把发现的「详情」登记为下级任务",
                """
                        {"action":"spawn","parentTaskId":9,"runCount":1,"name":"详情-1001","bizCode":"demo_detail",
                         "params":{"url":"https://example.com/item/1001"},"intervalSeconds":0}""",
                List.of(
                        field("parentTaskId", "long", true, "父任务 id（当前正在执行的 run 的 taskId）"),
                        field("runCount", "int", true, "父任务当前run轮次"),
                        field("name", "string", false, "子任务名；缺省为 父任务名-L<级别>"),
                        field("bizCode", "string", false, "业务编码；缺省继承父任务"),
                        field("params", "object", false, "JSON 对象或 JSON 字符串（必须为合法对象，可为空）"),
                        field("intervalSeconds", "long", false, "0/缺省 = 一次性；≥最小间隔则周期重复")),
                List.of(
                        "级别 = 父 + 1，最多到 " + e.get("maxLevel") + " 级；超时继承父任务",
                        "params 超长截断、intervalSeconds 低于下限强制抬升",
                        "不设单父任务子任务数或全库任务总数的创建上限；仍校验授权、执行轮次与层级")));
        out.add(msg("welcome", "down", "注册成功", "hello 校验通过的回执",
                """
                        {"action":"welcome","deviceId":1,"name":"crawl-sh-01"}""",
                List.of(
                        field("deviceId", "long", false, "设备在 crawler_device 表中的 id"),
                        field("name", "string", false, "归一后的设备名")),
                List.of(
                        "首次 hello 自动建档；之后重连同名即同一台设备（身份按设备名归一）")));
        out.add(msg("run", "down", "派单", "服务端把到期任务派给本设备",
                """
                        {"action":"run","taskId":9,"name":"每日列表抓取","bizCode":"demo_list",
                         "level":0,"parentTaskId":0,"runCount":1,"timeoutSeconds":600,"params":{"keyword":"手机","pages":3}}""",
                List.of(
                        field("taskId", "long", true, "任务 id，log/status/spawn 靠它关联"),
                        field("name", "string", false, "任务名"),
                        field("bizCode", "string", true, "业务编码——执行器据此路由到自己的抓取逻辑"),
                        field("level", "int", false, "0=跟任务 1=一级 2=二级"),
                        field("parentTaskId", "long", false, "上级任务 id（跟任务为 0）"),
                        field("runCount", "int", true, "本次执行轮次，log/status/spawn必须原样回传"),
                        field("timeoutSeconds", "int", true, "超时秒数；超时未回报服务端判 fail"),
                        field("params", "object", false, "任务参数，无参数时为 {}")),
                List.of(
                        "一个连接可同时被派多个任务（单设备并发上限 " + e.get("maxPerDevice") + "），靠 taskId 区分",
                        "每个 run 最终必须回一个 status")));
        out.add(msg("spawned", "down", "spawn 回执", "spawn 的处理结果",
                """
                        {"action":"spawned","parentTaskId":9,"taskId":12,"message":""}""",
                List.of(
                        field("parentTaskId", "long", true, "回传请求里的 parentTaskId"),
                        field("taskId", "long", true, "新建的任务 id；0 = 被拒"),
                        field("message", "string", false, "被拒原因；成功为空串")),
                List.of(
                        "常见拒绝：父任务不存在 / 2级之下不允许再派生 / params 不是合法 JSON 对象 / 达到派生上限")));
        out.add(msg("bye", "down", "拒绝/被踢", "被拒绝或被踢下线，收到后连接随即断开",
                """
                        {"action":"bye","reason":"token 无效或已过期，请先调用 Auth.Login"}""",
                List.of(
                        field("reason", "string", true, "拒绝原因")),
                List.of(
                        "常见 reason：token 无效或已过期（重新登录再连）/ 设备已被停用（联系管理员启用）",
                        "另有一些场景不发 bye 直接断 Close 帧：未知 action、消息非 JSON、超时未 hello、管理页停用设备")));
        return out;
    }

    private static Map<String, Object> msg(String action, String dir, String title, String desc,
                                           String example, List<Map<String, Object>> fields, List<String> notes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        m.put("dir", dir);
        m.put("title", title);
        m.put("desc", desc);
        m.put("example", example);
        m.put("fields", fields);
        m.put("notes", notes);
        return m;
    }

    private static Map<String, Object> field(String name, String type, boolean require, String desc) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", name);
        f.put("type", type);
        f.put("require", require);
        f.put("desc", desc);
        return f;
    }
}
