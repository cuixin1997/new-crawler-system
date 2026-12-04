#requires -Version 7.0
$ErrorActionPreference = 'Stop'

function Send-Frame([Net.WebSockets.ClientWebSocket]$Socket, [hashtable]$Frame) {
    $json = ConvertTo-Json -InputObject $Frame -Compress -Depth 8
    $bytes = [Text.Encoding]::UTF8.GetBytes($json)
    $segment = [ArraySegment[byte]]::new($bytes)
    $null = $Socket.SendAsync($segment, [Net.WebSockets.WebSocketMessageType]::Text,
        $true, [Threading.CancellationToken]::None).GetAwaiter().GetResult()
}

function Receive-Frame([Net.WebSockets.ClientWebSocket]$Socket) {
    $buffer = [byte[]]::new(4096)
    $segment = [ArraySegment[byte]]::new($buffer)
    $message = [IO.MemoryStream]::new()
    try {
        do {
            $part = $Socket.ReceiveAsync($segment, [Threading.CancellationToken]::None).GetAwaiter().GetResult()
            if ($part.MessageType -eq [Net.WebSockets.WebSocketMessageType]::Close) {
                Write-Host "连接已关闭（$($part.CloseStatus)）$($part.CloseStatusDescription)"
                return $null
            }
            if ($part.MessageType -ne [Net.WebSockets.WebSocketMessageType]::Text) {
                throw '派单通道只接受文本消息'
            }
            $message.Write($buffer, 0, $part.Count)
        } until ($part.EndOfMessage)
        $utf8 = [Text.UTF8Encoding]::new($false, $true)
        return ConvertFrom-Json -AsHashtable -InputObject ($utf8.GetString($message.ToArray()))
    } finally {
        $message.Dispose()
    }
}

function Invoke-Crawler($Params) {
    $keyword = $Params.keyword
    if ($keyword -isnot [string] -or [string]::IsNullOrWhiteSpace($keyword)) {
        throw '需要非空字符串 keyword'
    }
    return "已读取关键词：$($keyword.Trim())"
}

$api = $env:CRAWLER_API ?? 'http://127.0.0.1:8080'
$wsAddress = $env:CRAWLER_WS ?? 'ws://127.0.0.1:8081'
$device = $env:CRAWLER_DEVICE ?? 'powershell-ws-01'
$username = $env:CRAWLER_USER
if ([string]::IsNullOrWhiteSpace($username)) { throw '请设置 CRAWLER_USER' }
$password = $env:CRAWLER_PASSWORD
if ([string]::IsNullOrEmpty($password)) {
    $secret = Read-Host '执行器密码' -AsSecureString
    $password = [Net.NetworkCredential]::new('', $secret).Password
}
$login = Invoke-RestMethod -Uri ($api.TrimEnd('/') + '/?s=Auth.Login') -Method Post -TimeoutSec 15 -MaximumRedirection 0 `
    -ContentType 'application/x-www-form-urlencoded; charset=utf-8' -Body @{username = $username; password = $password}
if ($login.ret -ne 200 -or [string]::IsNullOrWhiteSpace($login.data.token)) {
    throw "登录失败（ret=$($login.ret)）$($login.msg)"
}

$socket = [Net.WebSockets.ClientWebSocket]::new()
$connectTimeout = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(10))
try {
    $null = $socket.ConnectAsync([uri]$wsAddress, $connectTimeout.Token).GetAwaiter().GetResult()
    Send-Frame $socket @{action = 'hello'; token = $login.data.token; name = $device; types = @('ws_demo')}
    $registered = $false
    while ($socket.State -eq [Net.WebSockets.WebSocketState]::Open) {
        $frame = Receive-Frame $socket
        if ($null -eq $frame) { break }
        switch -CaseSensitive ($frame.action) {
            'welcome' {
                $registered = $true
                Write-Host "已登记 $($frame.name)（#$($frame.deviceId)），等待派单"
            }
            'bye' { throw "平台拒绝：$($frame.reason)" }
            'run' {
                if (!$registered) { throw '在 welcome 之前收到 run' }
                if ($null -eq $frame.taskId -or $null -eq $frame.runCount) { throw '派单缺少标识' }
                $id = $frame.taskId
                $count = $frame.runCount
                Send-Frame $socket @{action = 'log'; taskId = $id; runCount = $count; lines = @('开始处理任务')}
                try {
                    if ($frame.bizCode -cne 'ws_demo') { throw '未知业务编码' }
                    $message = Invoke-Crawler $frame.params
                    $status = 'success'
                } catch {
                    $message = $_.Exception.Message
                    $status = 'fail'
                }
                $message = $message.Substring(0, [Math]::Min(500, $message.Length))
                Send-Frame $socket @{action = 'status'; taskId = $id; runCount = $count; status = $status; message = $message}
                Write-Host "任务 $id 第 $count 轮已发送 $status"
            }
        }
    }
} finally {
    $connectTimeout.Dispose()
    $socket.Dispose()
}
