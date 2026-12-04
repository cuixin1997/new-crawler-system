import getpass
import json
import os
import sys
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from websockets.exceptions import WebSocketException
from websockets.sync.client import connect


def login(api, username, password):
    fields = urlencode({"username": username, "password": password}).encode("ascii")
    request = Request(api.rstrip("/") + "/?s=Auth.Login", data=fields)
    with urlopen(request, timeout=15) as response:
        result = json.load(response)
    if result["ret"] != 200:
        raise RuntimeError(f"登录失败（{result['ret']}）：{result['msg']}")
    return result["data"]["token"]


def run_task(task):
    if task.get("bizCode") != "ws_demo":
        raise ValueError("缺少该业务的处理函数")
    params = task.get("params")
    keyword = params.get("keyword") if isinstance(params, dict) else None
    if not isinstance(keyword, str) or not keyword.strip():
        raise ValueError("keyword 必须是非空字符串")
    return f"已读取关键词「{keyword.strip()}」"


def work(socket, token, device):
    def send(**message):
        socket.send(json.dumps(message, ensure_ascii=False))

    send(action="hello", token=token, name=device, types=["ws_demo"])
    for text in socket:
        task = json.loads(text)
        action = task.get("action")
        if action == "welcome":
            print(f"设备 {task['name']} 已上线，等待派单", flush=True)
        elif action == "bye":
            raise RuntimeError(f"服务端拒绝连接：{task.get('reason', '')}")
        elif action == "run":
            run = {"taskId": task["taskId"], "runCount": task["runCount"]}
            try:
                message = run_task(task)
                status = "success"
            except Exception as error:
                message = str(error) or "业务处理失败"
                status = "fail"
            send(action="log", **run, lines=[message[:500]])
            send(action="status", **run, status=status, message=message[:500])
            print(f"任务 {run['taskId']} 第 {run['runCount']} 轮已发送 {status}", flush=True)


def main():
    api = os.getenv("CRAWLER_API", "http://127.0.0.1:8080")
    ws = os.getenv("CRAWLER_WS", "ws://127.0.0.1:8081")
    device = os.getenv("CRAWLER_DEVICE", "ws-python-01")
    user = os.getenv("CRAWLER_USER") or input("执行器账号：").strip()
    password = os.getenv("CRAWLER_PASSWORD") or getpass.getpass("密码：")
    token = login(api, user, password)
    with connect(ws, compression=None, open_timeout=10, ping_interval=None) as socket:
        work(socket, token, device)
    print("连接已关闭；重新运行可恢复接单。")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("已停止。")
    except (OSError, WebSocketException, RuntimeError, ValueError, KeyError) as error:
        sys.exit(str(error))
