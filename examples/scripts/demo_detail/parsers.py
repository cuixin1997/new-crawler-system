"""解析工具（与 demo_list 共用风格的独立模块，供包内绝对导入）。"""

import re

TITLE_RE = re.compile(r"<title>(.*?)</title>", re.S | re.I)


def first_title(html):
    m = TITLE_RE.search(html)
    return re.sub(r"\s+", " ", m.group(1)).strip() if m else ""
