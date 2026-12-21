"""GUI 的本地路由，不导入 Tk、Android 或采集模块。"""

from __future__ import annotations

import os
from pathlib import Path
import webbrowser

REPORT_NAME = "weekly_report.html"
LOG_CANDIDATES = ("run.log", "recollect.log")


def normalize_run_dir(value: str | os.PathLike[str]) -> Path:
    """校验用户选择的目录；允许其中尚未生成任何进度文件。"""
    if value is None or not str(value).strip():
        raise ValueError("请选择运行目录")
    path = Path(value).expanduser().resolve()
    if not path.is_dir():
        raise FileNotFoundError(f"运行目录不存在：{path}")
    return path


def resolve_log_path(run_dir: str | os.PathLike[str]) -> Path | None:
    """选择最近更新的日志；同一时间戳时固定优先 run.log。"""
    candidates = []
    directory = Path(run_dir)
    for priority, name in enumerate(LOG_CANDIDATES):
        candidate = directory / name
        if candidate.is_file():
            candidates.append((candidate.stat().st_mtime_ns, -priority, candidate))
    return max(candidates, key=lambda item: (item[0], item[1]))[2] if candidates else None


def load_progress(run_dir: str | os.PathLike[str]) -> dict:
    """复用看板解析器；video_list=None 避免榜单接口或其他网络请求。"""
    from dashboard import build_status

    directory = normalize_run_dir(run_dir)
    log = resolve_log_path(directory)
    return build_status(str(directory), str(log) if log else None, None)


def report_path(run_dir: str | os.PathLike[str]) -> Path | None:
    candidate = normalize_run_dir(run_dir) / REPORT_NAME
    return candidate if candidate.is_file() else None


def open_offline_report(run_dir: str | os.PathLike[str], opener=None) -> Path:
    """使用 file URI 打开已有周报，兼容空格、中文和特殊路径字符。"""
    report = report_path(run_dir)
    if report is None:
        raise FileNotFoundError(f"尚未找到 {REPORT_NAME}，请先生成周报")
    (opener or webbrowser.open_new_tab)(report.as_uri())
    return report


def generate_report(run_dir: str | os.PathLike[str]) -> Path:
    """按需加载报告依赖，直接复用离线周报入口。"""
    from weekly_report import generate_weekly_report

    directory = normalize_run_dir(run_dir)
    return Path(generate_weekly_report(str(directory), allow_network=False)).resolve()


def progress_text(status: dict) -> str:
    """把看板数据压缩为桌面状态行，不假定评论总量已知。"""
    done, total = status.get("done", 0), status.get("video_count", 0)
    failed = status.get("failed", 0)
    volume = status.get("volume_percent")
    volume_text = "未知" if volume is None else f"{volume}%"
    current = status.get("current") or {}
    current_text = "已结束" if status.get("finished") else (current.get("title") or "等待下一个视频")
    if current.get("stage") and not status.get("finished"):
        current_text += f"（{current['stage']}）"
    suffix = f"，失败 {failed}" if failed else ""
    return f"视频 {done}/{total}{suffix} · 评论量进度 {volume_text} · 当前：{current_text}"
