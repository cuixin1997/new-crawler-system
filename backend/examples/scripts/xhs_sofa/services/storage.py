"""将白名单公开字段 JSONL 存在执行器私有目录的稳定业务路径。"""

import json
import os
import time


def save_records(entry_file, task_id, records):
    # Android 脚本落盘：files/scripts/<bizCode>/<version>/app.py。
    # 保存到 files/scripts/<bizCode>/captures，热更新版本目录时不会被清除。
    business_dir = os.path.dirname(os.path.dirname(os.path.abspath(entry_file)))
    out_dir = os.path.join(business_dir, "captures")
    os.makedirs(out_dir, exist_ok=True)
    name = "task_%d_%d.jsonl" % (int(task_id), time.time_ns())
    path = os.path.join(out_dir, name)
    pending = path + ".tmp"
    try:
        with open(pending, "w", encoding="utf-8", newline="\n") as file:
            for record in records:
                file.write(json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n")
        os.replace(pending, path)
    finally:
        if os.path.exists(pending):
            os.remove(pending)
    return path
