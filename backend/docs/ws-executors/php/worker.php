<?php
declare(strict_types=1);

require __DIR__ . '/vendor/autoload.php';

use Ratchet\Client\WebSocket;
use Ratchet\Client\Connector;
use React\EventLoop\Loop;
use React\Socket\Connector as SocketConnector;

const BUSINESS = 'ws_demo';

function login(string $api, string $user, string $password): string
{
    $context = stream_context_create(['http' => [
        'method' => 'POST',
        'timeout' => 15,
        'follow_location' => 0,
        'header' => "Content-Type: application/x-www-form-urlencoded\r\n",
        'content' => http_build_query(['username' => $user, 'password' => $password]),
    ]]);
    $body = file_get_contents(rtrim($api, '/') . '/?s=Auth.Login', false, $context);
    if ($body === false) {
        throw new RuntimeException('登录请求失败，请核对 HTTP 地址与连通性');
    }
    $reply = json_decode($body, true, 512, JSON_THROW_ON_ERROR);
    if ($reply['ret'] !== 200 || empty($reply['data']['token'])) {
        throw new RuntimeException('登录失败：' . ($reply['msg'] ?? '缺少 token'));
    }
    return $reply['data']['token'];
}

function sendFrame(WebSocket $ws, array $frame): void
{
    $ws->send(json_encode($frame, JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR));
}

function runBusiness(array $task): string
{
    if ($task['bizCode'] !== BUSINESS) {
        throw new InvalidArgumentException('执行器不支持此业务');
    }
    $keyword = $task['params']['keyword'] ?? null;
    if (!is_string($keyword) || trim($keyword) === '') {
        throw new InvalidArgumentException('keyword 必须是非空字符串');
    }
    // 在这里调用自己的采集函数，等结果保存完成后返回摘要。
    return '已读取关键词「' . mb_substr(trim($keyword), 0, 200, 'UTF-8') . '」';
}

function handleFrame(WebSocket $ws, string $text): void
{
    $task = json_decode($text, true, 512, JSON_THROW_ON_ERROR);
    switch ($task['action']) {
        case 'welcome':
            echo "设备 {$task['name']} 已登记，等待 " . BUSINESS . PHP_EOL;
            return;
        case 'bye':
            throw new RuntimeException('服务端拒绝连接：' . $task['reason']);
        case 'run':
            $taskId = $task['taskId'] ?? null;
            $runCount = $task['runCount'] ?? null;
            if (!is_int($taskId) || $taskId <= 0 || !is_int($runCount) || $runCount <= 0) {
                throw new UnexpectedValueException('任务缺少有效的 taskId/runCount');
            }
            try {
                $summary = runBusiness($task);
                $status = 'success';
            } catch (Throwable $error) {
                $summary = $error->getMessage();
                $status = 'fail';
            }
            $run = ['taskId' => $taskId, 'runCount' => $runCount];
            sendFrame($ws, $run + ['action' => 'log', 'lines' => [$summary]]);
            sendFrame($ws, $run + ['action' => 'status', 'status' => $status, 'message' => $summary]);
            echo "任务 {$taskId} 第 {$runCount} 轮已发送 {$status}" . PHP_EOL;
    }
}

try {
    $user = getenv('CRAWLER_USER');
    $password = getenv('CRAWLER_PASSWORD');
    if ($user === false || $user === '' || $password === false || $password === '') {
        throw new RuntimeException('请设置 CRAWLER_USER 和 CRAWLER_PASSWORD');
    }
    $token = login(getenv('CRAWLER_API') ?: 'http://127.0.0.1:8080', $user, $password);
    $device = getenv('CRAWLER_DEVICE') ?: 'php-ws-01';
    $exitCode = 0;
    $url = getenv('CRAWLER_WS') ?: 'ws://127.0.0.1:8081';
    $host = trim((string)parse_url($url, PHP_URL_HOST), '[]');
    $needsDns = filter_var($host, FILTER_VALIDATE_IP) === false;
    $connector = new Connector(Loop::get(), new SocketConnector(['dns' => $needsDns, 'timeout' => 15]));
    $connector($url)->then(
        function (WebSocket $ws) use ($token, $device, &$exitCode) {
            $ws->on('message', function ($message) use ($ws, &$exitCode) {
                try {
                    handleFrame($ws, (string)$message);
                } catch (Throwable $error) {
                    fwrite(STDERR, $error->getMessage() . PHP_EOL);
                    $exitCode = 1;
                    $ws->close();
                }
            });
            $ws->on('close', function ($code = null, $reason = null) use (&$exitCode) {
                fwrite(STDERR, "连接关闭 {$code} {$reason}" . PHP_EOL);
                $exitCode = 1;
            });
            sendFrame($ws, ['action' => 'hello', 'token' => $token, 'name' => $device, 'types' => [BUSINESS]]);
        },
        function (Throwable $error) use (&$exitCode) {
            fwrite(STDERR, 'WS 连接失败：' . $error->getMessage() . PHP_EOL);
            $exitCode = 1;
        }
    );
    Loop::run();
    exit($exitCode);
} catch (Throwable $error) {
    fwrite(STDERR, $error->getMessage() . PHP_EOL);
    exit(1);
}
