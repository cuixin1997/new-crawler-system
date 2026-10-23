"""Standalone entry point; opening the window never starts consuming messages."""
from __future__ import annotations

import argparse


def main() -> None:
    parser = argparse.ArgumentParser(description="RabbitMQ → MySQL 桌面入库工具")
    parser.add_argument("--demo", action="store_true", help="使用合成样本预览界面，不连接任何服务")
    args = parser.parse_args()
    try:
        from gui import IngestorApp
        app = IngestorApp(demo=args.demo)
        app.mainloop()
    except ImportError as error:
        raise SystemExit("无法启动。请使用带 Tkinter 的 Python，并按 requirements.txt 安装依赖。") from error


if __name__ == "__main__":
    main()
