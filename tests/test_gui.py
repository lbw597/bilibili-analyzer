import json
from pathlib import Path
from queue import Queue
from unittest.mock import Mock, patch

import pytest

from gui import core


def test_run_directory_and_log_resolution(tmp_path):
    run = tmp_path / "20261221_120000"
    run.mkdir()
    (run / "recollect.log").write_text("log", encoding="utf-8")
    assert core.normalize_run_dir(str(run)) == run.resolve()
    assert core.resolve_log_path(run) == run / "recollect.log"
    (run / "run.log").write_text("log", encoding="utf-8")
    assert core.resolve_log_path(run) == run / "run.log"


def test_log_resolution_uses_latest_mtime_and_run_log_tie_break(tmp_path):
    run = tmp_path / "run"
    run.mkdir()
    recollect = run / "recollect.log"
    regular = run / "run.log"
    recollect.write_text("new", encoding="utf-8")
    regular.write_text("old", encoding="utf-8")
    newer = recollect.stat().st_mtime_ns + 5_000_000
    older = newer - 10_000_000
    import os

    os.utime(recollect, ns=(newer, newer))
    os.utime(regular, ns=(older, older))
    assert core.resolve_log_path(run) == recollect
    os.utime(regular, ns=(newer, newer))
    assert core.resolve_log_path(run) == regular


def test_run_directory_validation(tmp_path):
    with pytest.raises(ValueError):
        core.normalize_run_dir("")
    with pytest.raises(FileNotFoundError):
        core.normalize_run_dir(tmp_path / "missing")


def test_load_progress_uses_dashboard_without_network_cache(tmp_path, monkeypatch):
    import dashboard

    run = tmp_path / "run"
    run.mkdir()
    (run / "resume_state.json").write_text(
        json.dumps({"series_number": 7, "total_videos": 1, "videos": {"1": {"title": "视频A"}}}),
        encoding="utf-8",
    )
    (run / "run.log").write_text("🎬 视频A\n", encoding="utf-8")

    def forbid_network(*_args):
        raise AssertionError("GUI 离线状态读取不应请求榜单")

    monkeypatch.setattr(dashboard._VideoListCache, "get", forbid_network)
    status = core.load_progress(run)
    assert status["series"] == 7
    assert status["video_count"] == 1
    assert status["rows"][0]["title"] == "视频A"
    assert status["volume_percent"] is None


def test_report_route_uses_local_file_uri(tmp_path):
    run = tmp_path / "含空格 run #1"
    run.mkdir()
    assert core.report_path(run) is None
    report = run / "weekly_report.html"
    report.write_text("<html></html>", encoding="utf-8")
    opened = []
    assert core.open_offline_report(run, opened.append) == report
    assert opened == [report.resolve().as_uri()]
    assert "%23" in opened[0]


def test_report_route_requires_generated_file(tmp_path):
    run = tmp_path / "run"
    run.mkdir()
    with pytest.raises(FileNotFoundError):
        core.open_offline_report(run, lambda _: None)


def test_generate_report_routes_to_existing_implementation(tmp_path, monkeypatch):
    import weekly_report

    run = tmp_path / "run"
    run.mkdir()
    calls = []

    def generate(directory, *, allow_network):
        calls.append((directory, allow_network))
        return str(run / "weekly_report.html")

    monkeypatch.setattr(weekly_report, "generate_weekly_report", generate)
    assert core.generate_report(run) == (run / "weekly_report.html").resolve()
    assert calls == [(str(run.resolve()), False)]


def test_progress_text_handles_missing_active_and_finished_state():
    assert "视频 0/0" in core.progress_text({})
    text = core.progress_text(
        {"done": 2, "video_count": 3, "failed": 1, "volume_percent": 48.5,
         "current": {"title": "视频A", "stage": "评论"}, "finished": False}
    )
    assert "视频 2/3" in text and "失败 1" in text
    assert "视频A（评论）" in text
    assert "已结束" in core.progress_text({"finished": True})


def test_cli_help_does_not_start_tk(capsys):
    import gui_app

    with pytest.raises(SystemExit) as exc:
        gui_app.main(["--help"])
    assert exc.value.code == 0
    assert "run_dir" in capsys.readouterr().out


def _app_for_message_poll(generation, result):
    from gui.app import AnalyzerApp

    app = AnalyzerApp.__new__(AnalyzerApp)
    app.root = Mock()
    app.generate_button = Mock()
    app.report_label = Mock()
    app.report_link = Mock()
    app._messages = Queue()
    app._messages.put((generation, *result))
    app._report_generation = generation
    app._report_running = True
    app.refresh = Mock()
    return app


def test_report_result_for_old_directory_is_discarded(tmp_path):
    old_report = tmp_path / "old" / "weekly_report.html"
    app = _app_for_message_poll(2, (old_report, None))
    # Model a report started under generation 1; the selected directory is now generation 2.
    app._messages = Queue()
    app._messages.put((1, old_report, None))

    with patch("gui.app.open_offline_report") as open_report:
        app._poll_messages()

    assert not app._report_running
    assert app.generate_button.configure.call_args.kwargs == {"state": "normal"}
    open_report.assert_not_called()
    app.refresh.assert_not_called()
    assert "已丢弃" in app.report_label.set.call_args.args[0]


def test_directory_change_increments_report_generation():
    from gui.app import AnalyzerApp

    app = AnalyzerApp.__new__(AnalyzerApp)
    app.directory = Mock()
    app.directory.get.return_value = "new-run"
    app._directory_value = "old-run"
    app._report_generation = 5
    app._report_running = True
    app.report_link = Mock()
    app.report_label = Mock()

    app._directory_changed()

    assert app._report_generation == 6
    assert app._directory_value == "new-run"
    app.report_link.configure.assert_called_once_with(cursor="arrow")
    assert "已更改" in app.report_label.set.call_args.args[0]


def test_report_backend_error_restores_normal_close_path():
    from gui.app import AnalyzerApp

    app = _app_for_message_poll(4, (None, "backend failed"))
    with patch("gui.app.messagebox.showerror") as show_error:
        app._poll_messages()

    assert not app._report_running
    assert app.generate_button.configure.call_args.kwargs == {"state": "normal"}
    assert "backend failed" in app.report_label.set.call_args.args[0]
    show_error.assert_called_once()

    app.root.destroy.reset_mock()
    app._close_window()
    app.root.destroy.assert_called_once_with()


def test_report_thread_start_error_restores_close_path(monkeypatch):
    from gui.app import AnalyzerApp

    app = AnalyzerApp.__new__(AnalyzerApp)
    app.directory = Mock()
    app.directory.get.return_value = "run"
    app._report_running = False
    app._report_generation = 0
    app._linked_report = None
    app.report_label = Mock()
    app.generate_button = Mock()
    app.root = Mock()
    monkeypatch.setattr("gui.app.normalize_run_dir", lambda _path: Path("run").resolve())

    class BrokenThread:
        def __init__(self, **_kwargs):
            pass

        def start(self):
            raise RuntimeError("thread unavailable")

    monkeypatch.setattr("gui.app.threading.Thread", BrokenThread)
    with patch("gui.app.messagebox.showerror") as show_error:
        app.generate_report()

    assert not app._report_running
    assert app.generate_button.configure.call_args.kwargs == {"state": "normal"}
    assert "thread unavailable" in app.report_label.set.call_args.args[0]
    show_error.assert_called_once()
    app._close_window()
    app.root.destroy.assert_called_once_with()
