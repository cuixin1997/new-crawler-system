"""Small patterns to adapt to a business; no work runs when this file is imported."""
import json
import time

from base_task import BaseTask


def ensure_active(task: BaseTask):
    """Native zero-delay sleep also checks cancellation, unlike a Python-only flag."""
    task.sleep(0)
    if task.timeout_reached() or task.remaining_seconds() <= 0:
        raise TimeoutError("任务有效期已结束")


def wait_and_click(task: BaseTask, selector, *, timeout=10, index=0):
    """Wait, then resolve the selector again at click time; never cache node coordinates."""
    if timeout <= 0:
        raise ValueError("timeout 必须大于 0")
    ensure_active(task)
    deadline = time.monotonic() + min(timeout, task.remaining_seconds())
    while time.monotonic() < deadline:
        ensure_active(task)
        found = task.ui.wait_for(selector, timeout=1)
        ensure_active(task)
        if time.monotonic() >= deadline:
            return False
        if found is not None and task.ui.click_center(selector, index=index):
            return True
        task.sleep(min(0.2, max(0, deadline - time.monotonic())))
    return False


def poll_json_capture(task: BaseTask, *, host, path, timeout=3):
    """Return (the original capture, decoded body), or None when no event arrives.

    Declare actual host/path rules in init.py before using this helper. Empty polls
    alone are not business completion evidence. The caller controls collection end.
    """
    if not path.startswith("/") or not isinstance(timeout, int) or not 1 <= timeout <= 30:
        raise ValueError("需要实际接口路径及 1~30 秒的轮询时间")
    ensure_active(task)
    capture = task.hook.poll(host, path, timeout=min(timeout, max(1, int(task.remaining_seconds()))))
    ensure_active(task)
    if capture is None:
        return None
    if not isinstance(capture, dict) or not isinstance(capture.get("response"), dict):
        raise ValueError("HOOK 事件缺少 response")
    response = capture["response"]
    flags = ("bodyOmitted", "bodyTruncated", "truncated", "body_omitted", "body_truncated")
    if any(capture.get(flag) or response.get(flag) for flag in flags):
        raise ValueError("HOOK 正文已截断或省略，不能作为完整结果")
    body = response.get("body")
    if isinstance(body, str):
        def reject_constant(_):
            raise ValueError("HOOK 正文包含非有限 JSON 数值")
        body = json.loads(body, parse_constant=reject_constant)
    if not isinstance(body, (dict, list)):
        raise ValueError("HOOK 正文必须是 JSON 对象或数组")
    return capture, body


def upload_batch(task: BaseTask, data, *, record_key, resource_id="", source_word="",
                 source_url="", attempts=1, retry_if=None):
    """Upload one complete object/array; retries preserve the same key and JSON.

    Caller chooses business-stable record_key, batch boundaries and explicitly
    retryable exceptions. Default attempts=1 does not retry unknown write outcomes.
    Successful/skipped results are returned unchanged; this helper does not invent
    record counts, split arrays, or emit progress without business evidence.
    """
    if not isinstance(data, (dict, list)):
        raise TypeError("data 必须是 dict 或 list")
    if not isinstance(attempts, int) or isinstance(attempts, bool) or not 1 <= attempts <= 10:
        raise ValueError("attempts 必须为 1~10 的整数")
    if attempts > 1 and not callable(retry_if):
        raise ValueError("重试需要业务明确提供 retry_if")
    frozen = json.dumps(data, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    for attempt in range(attempts):
        ensure_active(task)
        try:
            return task.tasks.upload(json.loads(frozen), record_key=record_key, resource_id=resource_id,
                                     source_word=source_word, source_url=source_url)
        except Exception as error:
            ensure_active(task)
            if attempt + 1 == attempts or not retry_if(error):
                raise
            task.sleep(min(0.25 * 2 ** attempt, 2.0))
