"""Copy only the parts needed by the business; implement run before publishing."""
from base_task import BaseTask


class TaskClass(BaseTask):
    def run(self):
        # Establish input, selectors/endpoints, completion evidence and output schema
        # from the existing business. Helpers live in services/runtime_patterns.py.
        # Report progress only after actual actions/records, and return a summary.
        raise NotImplementedError("请先实现业务入口、结束条件和上传格式，再发布脚本。")
