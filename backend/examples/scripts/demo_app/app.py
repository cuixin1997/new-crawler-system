"""脚本项目入口：执行器根据 entry=app.py 加载 TaskClass。"""

from base_task import BaseTask
from pages.home import HomePage


class AppTask(BaseTask):
    def run(self):
        return HomePage(self).collect()


TaskClass = AppTask
