"""页面解析：从 HTML 提取标题（示例用正则；真实业务可换 BeautifulSoup 等）。

注意：第三方库需要在 APP 的 chaquopy.pip 里声明（requests 已内置），
或使用纯标准库实现，脚本包本身不装依赖。
"""

import re

TITLE_RE = re.compile(r"<title>(.*?)</title>", re.S | re.I)
H1_RE = re.compile(r"<h1[^>]*>(.*?)</h1>", re.S | re.I)


def parse_titles(html):
    out = []
    for pattern in (TITLE_RE, H1_RE):
        for m in pattern.finditer(html):
            text = re.sub(r"\s+", " ", m.group(1)).strip()
            if text:
                out.append(text)
    return out
