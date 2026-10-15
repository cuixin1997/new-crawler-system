"""首页的处理逻辑；其他页面可按相同方式新增独立文件。"""


class HomePage:
    def __init__(self, task):
        self.task = task

    def collect(self):
        self.task.log("开始处理首页")
        if self.task.timeout_reached():
            raise TimeoutError("任务已超时")
        return {"count": 0}
