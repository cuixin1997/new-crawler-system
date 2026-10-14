"""演示列表抓取：纯 HTTP（脚本包未声明任何能力）。

演示要点：
- 多文件 OOP：入口 main.py 只暴露 TaskClass；解析逻辑拆在 parsers.py；
  业务类继承执行器内置的 base_task.BaseTask，用 self.log / self.params / 超时自查。
- 真实业务把 run() 里的逻辑换成你的抓取代码即可。
"""

import requests

from base_task import BaseTask
from parsers import parse_titles


class DemoListTask(BaseTask):
    name = "演示-列表采集"

    def setup(self):
        self.log(f"参数：{self.params}")

    def run(self):
        url = self.params.get("url", "https://example.com/")
        resp = requests.get(
            url, timeout=15, headers={"User-Agent": "crawler-executor-demo/1.0"})
        resp.raise_for_status()
        titles = parse_titles(resp.text)
        self.log(f"拉到 {len(titles)} 个标题：{titles[:5]}")
        return {"url": url, "items": len(titles), "titles": titles[:20]}
