import framework.ApiServer;

/**
 * 启动入口：run.bat 会先编译全部源码再运行本类。
 * 修改端口：改下面的 PORT / WS_PORT，或启动时传参：
 *   java -cp out App [HTTP端口] [WebSocket端口]   （默认 8080 8081，WS 供爬虫执行器长连接接入）
 */
public class App {

    /** API 服务监听端口 */
    static final int PORT = 8080;
    /** 执行器 WebSocket 接入端口（TaskManager 调度引擎用） */
    static final int WS_PORT = 8081;

    public static void main(String[] args) throws Exception {
        int port = PORT;
        int wsPort = WS_PORT;
        if (args.length > 0) {
            try {
                port = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                System.out.println("[提示] 端口参数非法：" + args[0] + "，改用默认端口 " + PORT);
            }
        }
        if (args.length > 1) {
            try {
                wsPort = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                System.out.println("[提示] WebSocket 端口参数非法：" + args[1] + "，改用默认端口 " + WS_PORT);
            }
        }
        try {
            framework.AuthManager.load();  // 加载用户/权限配置（首次自动初始化 admin 账号）
            api.CollectionStore.ensure(); // Install collection policies before either execution protocol can claim.
            framework.TaskManager.start(wsPort); // 爬虫任务引擎：建表 + 执行器 WS + 调度循环
            framework.ScriptManager.start(); // 脚本仓库：建包、版本、文件、版本元信息和草稿表（幂等）
            Runtime.getRuntime().addShutdownHook(new Thread(framework.TaskManager::shutdown));
            new ApiServer(port).start();
        } catch (java.net.BindException e) {
            System.out.println("[错误] 端口已被占用：可能已经有一个服务在运行（HTTP " + port + " / WS " + wsPort + "）。");
            System.out.println("       解决办法（任选其一）：");
            System.out.println("       1. 运行 stop.bat 结束旧进程后重试");
            System.out.println("       2. 关闭旧的命令行窗口后重试");
            System.out.println("       3. 换端口启动：java -cp out App " + (port + 1) + " " + (wsPort + 1));
        } catch (RuntimeException e) {
            // 各模块启动失败（如 WS 端口被占、数据库不可用）已自带中文说明，直接展示不打印裸堆栈
            System.out.println(e.getMessage() == null ? String.valueOf(e) : e.getMessage());
        }
    }
}
