"""可选的 Tkinter 桌面入口；命令行帮助不加载桌面或报告依赖。"""

import argparse
import sys


def main(argv=None) -> int:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure:
            reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description="B站每周必看分析器本地桌面 GUI")
    parser.add_argument("run_dir", nargs="?", help="可选：启动时预选的运行目录")
    args = parser.parse_args(argv)
    try:
        from gui.app import run
    except ImportError as exc:
        print(f"桌面组件加载失败：{exc}。请安装 Python 的 tkinter 组件。", file=sys.stderr)
        return 1
    run(args.run_dir)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
