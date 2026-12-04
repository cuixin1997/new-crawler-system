using System.Text;
using System.Net.WebSockets;
using System.Text.Json;

internal static class Program
{
    const string Business = "ws_demo";

    static string Setting(string name, string fallback) =>
        Environment.GetEnvironmentVariable(name) is { Length: > 0 } value ? value : fallback;

    static async Task<string> Login(string api, string user, string password)
    {
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };
        using var form = new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["username"] = user,
            ["password"] = password
        });
        using var response = await http.PostAsync(api.TrimEnd('/') + "/?s=Auth.Login", form);
        response.EnsureSuccessStatusCode();
        using var document = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        var reply = document.RootElement;
        if (reply.GetProperty("ret").GetInt32() != 200)
            throw new InvalidOperationException("登录失败：" + reply.GetProperty("msg").GetString());
        return reply.GetProperty("data").GetProperty("token").GetString()
            ?? throw new InvalidDataException("登录响应缺少 token");
    }

    static Task Send(ClientWebSocket socket, object message) =>
        socket.SendAsync(new ArraySegment<byte>(JsonSerializer.SerializeToUtf8Bytes(message)),
            WebSocketMessageType.Text, true, CancellationToken.None);

    static async Task<JsonDocument> Receive(ClientWebSocket socket)
    {
        using var data = new MemoryStream();
        var chunk = new ArraySegment<byte>(new byte[8192]);
        WebSocketReceiveResult part;
        do
        {
            part = await socket.ReceiveAsync(chunk, CancellationToken.None);
            if (part.MessageType == WebSocketMessageType.Close)
            {
                await socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "", CancellationToken.None);
                throw new EndOfStreamException("连接已关闭：" + part.CloseStatusDescription);
            }
            if (part.MessageType != WebSocketMessageType.Text)
                throw new InvalidDataException("执行器协议需要 JSON 文本消息");
            data.Write(chunk.Array!, 0, part.Count);
        }
        while (!part.EndOfMessage);
        data.Position = 0;
        return JsonDocument.Parse(data);
    }

    static string RunBusiness(JsonElement task)
    {
        if (task.GetProperty("bizCode").GetString() != Business)
            throw new ArgumentException("执行器不支持此业务");
        var parameters = task.GetProperty("params");
        if (parameters.ValueKind != JsonValueKind.Object ||
            !parameters.TryGetProperty("keyword", out var field) || field.ValueKind != JsonValueKind.String ||
            string.IsNullOrWhiteSpace(field.GetString()))
            throw new ArgumentException("keyword 必须是非空字符串");
        var keyword = field.GetString()!.Trim();
        // 在这里调用自己的采集函数，等结果保存完成后返回摘要。
        return "已读取关键词「" + string.Concat(keyword.EnumerateRunes().Take(200)) + "」";
    }

    static async Task Run()
    {
        var user = Setting("CRAWLER_USER", "");
        var password = Setting("CRAWLER_PASSWORD", "");
        if (user.Length == 0 || password.Length == 0)
            throw new InvalidOperationException("请设置 CRAWLER_USER 和 CRAWLER_PASSWORD");
        var token = await Login(Setting("CRAWLER_API", "http://127.0.0.1:8080"), user, password);
        var name = Setting("CRAWLER_DEVICE", "csharp-ws-01");
        using var socket = new ClientWebSocket();
        await socket.ConnectAsync(new Uri(Setting("CRAWLER_WS", "ws://127.0.0.1:8081")), CancellationToken.None);
        await Send(socket, new { action = "hello", token, name, types = new[] { Business } });
        while (true)
        {
            using var document = await Receive(socket);
            var task = document.RootElement;
            switch (task.GetProperty("action").GetString())
            {
                case "welcome":
                    Console.WriteLine($"设备 {name} 已登记，等待 {Business}");
                    break;
                case "bye":
                    throw new InvalidOperationException("服务端拒绝连接：" + task.GetProperty("reason").GetString());
                case "run":
                    var taskId = task.GetProperty("taskId").GetInt64();
                    var runCount = task.GetProperty("runCount").GetInt32();
                    if (taskId <= 0 || runCount <= 0)
                        throw new InvalidDataException("任务缺少有效的 taskId/runCount");
                    string summary, status;
                    try
                    {
                        summary = RunBusiness(task);
                        status = "success";
                    }
                    catch (Exception error)
                    {
                        summary = error.Message;
                        status = "fail";
                    }
                    await Send(socket, new { action = "log", taskId, runCount, lines = new[] { summary } });
                    await Send(socket, new { action = "status", taskId, runCount, status, message = summary });
                    Console.WriteLine($"任务 {taskId} 第 {runCount} 轮已发送 {status}");
                    break;
            }
        }
    }

    static async Task<int> Main()
    {
        try { await Run(); return 0; }
        catch (Exception error) { Console.Error.WriteLine(error.Message); return 1; }
    }
}
