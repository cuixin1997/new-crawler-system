import framework.ApiServer;

/**
 * 启动入口：run.bat 会先编译全部源码再运行本类。
 * 修改端口：改下面的 PORT，或在启动时传参 java -cp out App 9090
 */
public class App {

    /** 服务监听端口 */
    static final int PORT = 8080;

    public static void main(String[] args) throws Exception {
        int port = PORT;
        if (args.length > 0) {
            try {
                port = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                System.out.println("[提示] 端口参数非法：" + args[0] + "，改用默认端口 " + PORT);
            }
        }
        try {
            framework.AuthManager.load(); // 加载用户/权限配置（首次自动初始化 admin 账号）
            new ApiServer(port).start();
        } catch (java.net.BindException e) {
            System.out.println("[错误] 端口 " + port + " 已被占用：可能已经有一个服务在运行。");
            System.out.println("       解决办法（任选其一）：");
            System.out.println("       1. 运行 stop.bat 结束旧进程后重试");
            System.out.println("       2. 关闭旧的命令行窗口后重试");
            System.out.println("       3. 换端口启动：java -cp out App " + (port + 1));
        }
    }
}
