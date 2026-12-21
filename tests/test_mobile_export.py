import json
from pathlib import Path

import export_mobile_report
import pytest
from jsonschema import Draft202012Validator, FormatChecker


def _make_run(tmp_path):
    run = tmp_path / "20261221_120000"
    video = run / "7_测试视频"
    video.mkdir(parents=True)
    (video / "stats.json").write_text(json.dumps({
        "video_info": {"title": "测试视频", "bvid": "BV1abc",
                        "owner_name": "UP主", "view": 123, "pubdate": 0},
        "video_specs": {"duration_seconds": 120, "pages": [{"duration": 120}]},
        "comment_collection": {"strategy": "maximized",
                                "reported_total": 10, "complete": False},
        "collection_metadata": {"comment_complete": False,
                                    "comment_reported_total": 10},
        "danmaku_peaks": [{"time": "0:10", "density": 4,
                             "sample": ["好看"]}],
    }, ensure_ascii=False), encoding="utf-8")
    (video / "comments.json").write_text(json.dumps([{
        "rpid": 1, "mid": 99, "content": "太好看了", "like": 5,
        "rcount": 2, "ctime": 1,
    }, {
        "rpid": 2, "mid": 100, "content": "一般般", "like": 1,
        "rcount": 0, "ctime": 2,
    }], ensure_ascii=False), encoding="utf-8")
    (video / "danmaku.json").write_text(json.dumps([{
        "progress": 10_000, "content": "好看", "mode": 1,
    }], ensure_ascii=False), encoding="utf-8")
    (run / "resume_state.json").write_text(json.dumps({
        "series_number": 9, "total_videos": 1,
        "videos": {"7": {"state": "completed"}},
    }), encoding="utf-8")
    return run


def test_export_is_offline_and_keeps_contract_invariants(tmp_path, monkeypatch):
    run = _make_run(tmp_path)
    output = tmp_path / "report.json"

    def no_network():
        raise AssertionError("offline export attempted ranking request")

    monkeypatch.setattr("ranking.fetch_weekly_series", no_network)
    report = export_mobile_report.export_report(run, output,
                                                exported_at=export_mobile_report.datetime(
                                                    2026, 12, 21, 10, tzinfo=export_mobile_report.timezone.utc))

    assert output.is_file()
    assert report["source"]["series"] == {"number": 9, "name": ""}
    assert report["source"]["collector_status"] == "complete"
    assert report["summary"] == {"videos": 1, "comments": 2, "sub_replies": 2,
                                    "danmaku": 1, "views": 123}
    video = report["videos"][0]
    assert video["aid"] == "7" and video["collection"]["completeness"] == "partial"
    assert video["sentiment"]["classified_comments"] == 2
    assert video["sentiment"]["abstained_comments"] == 0
    assert video["sentiment"]["unprocessed_comments"] == 0
    assert video["peaks"][0]["bilibili_url"] == "https://www.bilibili.com/video/BV1abc?t=10"
    assert "mid" not in json.dumps(report) and str(run.resolve()) not in json.dumps(report)
    assert json.loads(output.read_text(encoding="utf-8"))["report_id"] == report["report_id"]
    schema = json.loads((Path(__file__).resolve().parents[1] /
                         "contracts/mobile-report-v1.schema.json").read_text(encoding="utf-8"))
    Draft202012Validator(schema, format_checker=FormatChecker()).validate(report)


def test_oversized_export_leaves_existing_output_untouched(tmp_path, monkeypatch):
    run = _make_run(tmp_path)
    output = tmp_path / "report.json"
    output.write_text("previous report", encoding="utf-8")
    original = export_mobile_report.build_report_data

    def oversized(*args, **kwargs):
        data = original(*args, **kwargs)
        data["videos"][0]["title"] = "测" * 512
        data["videos"][0]["top_comments"] = [
            {"text": "测" * 140, "like": 1, "replies": 0} for _ in range(3)
        ]
        data["videos"][0]["peaks"] = [{
            "second": 1, "density": 1, "samples": ["测" * 24] * 4,
            "link": None,
        }] * 5
        return data

    monkeypatch.setattr(export_mobile_report, "MAX_EXPORT_BYTES", 100)
    monkeypatch.setattr(export_mobile_report, "build_report_data", oversized)
    with pytest.raises(export_mobile_report.ExportError, match="export limit"):
        export_mobile_report.export_report(run, output)
    assert output.read_text(encoding="utf-8") == "previous report"


def test_export_rejects_duplicate_or_overreported_sentiment():
    report = {
        "videos": [{"aid": "1", "metrics": {"views": 0, "comments": 1,
                                "sub_replies": 0, "danmaku": 0},
                     "sentiment": {"counts": {"positive": 2, "neutral": 0, "negative": 0},
                                    "classified_comments": 2, "abstained_comments": 0,
                                    "unprocessed_comments": 0, "total_comments": 1}}],
        "summary": {"videos": 1, "comments": 1, "sub_replies": 0,
                    "danmaku": 0, "views": 0},
    }
    try:
        export_mobile_report._validate(report)
    except export_mobile_report.ExportError:
        pass
    else:
        raise AssertionError("invalid sentiment was accepted")


def test_collector_status_distinguishes_unknown_partial_complete_and_invalid(tmp_path):
    run = tmp_path / "run"
    run.mkdir()
    assert export_mobile_report._collector_status(str(run)) == ("unknown", None, None)
    (run / "resume_state.json").write_text(
        json.dumps({"total_videos": 0, "videos": {}}), encoding="utf-8")
    assert export_mobile_report._collector_status(str(run)) == ("unknown", None, 0)
    (run / "resume_state.json").write_text(json.dumps({
        "total_videos": 3,
        "videos": {"1": {"state": "completed"}, "2": {"state": "failed"}},
    }), encoding="utf-8")
    assert export_mobile_report._collector_status(str(run)) == ("partial", 1, 3)
    (run / "resume_state.json").write_text(json.dumps({
        "total_videos": 1, "videos": {"1": {"state": "completed"}},
    }), encoding="utf-8")
    assert export_mobile_report._collector_status(str(run)) == ("complete", 1, 1)
    for outstanding_state in ("failed", "pending", "processing"):
        (run / "resume_state.json").write_text(json.dumps({
            "total_videos": 1,
            "videos": {"1": {"state": "completed"},
                       "2": {"state": outstanding_state}},
        }), encoding="utf-8")
        assert export_mobile_report._collector_status(str(run)) == ("partial", 1, 1)
    (run / "resume_state.json").write_text(json.dumps({
        "total_videos": 1,
        "videos": {"1": {"state": "completed"}, "2": {"state": "completed"}},
    }), encoding="utf-8")
    with pytest.raises(export_mobile_report.ExportError, match="above planned count"):
        export_mobile_report._collector_status(str(run))
    (run / "resume_state.json").write_text(json.dumps({
        "videos": {"1": {"state": "completed"}},
    }), encoding="utf-8")
    assert export_mobile_report._collector_status(str(run)) == ("unknown", 1, None)
    (run / "resume_state.json").write_text(json.dumps({
        "videos": {"1": {"state": "completed"}, "2": {"state": "pending"}},
    }), encoding="utf-8")
    assert export_mobile_report._collector_status(str(run)) == ("partial", 1, None)


def test_report_id_is_content_stable_and_changes_with_data(tmp_path):
    run = _make_run(tmp_path)
    first = export_mobile_report.export_report(run)
    repeated = export_mobile_report.export_report(run)
    assert repeated["report_id"] == first["report_id"]
    stats_path = run / "7_测试视频" / "stats.json"
    stats = json.loads(stats_path.read_text(encoding="utf-8"))
    stats["video_info"]["view"] = 124
    stats_path.write_text(json.dumps(stats, ensure_ascii=False), encoding="utf-8")
    changed = export_mobile_report.export_report(run)
    assert changed["report_id"] != first["report_id"]


def test_export_refuses_to_overwrite_source_file(tmp_path):
    run = _make_run(tmp_path)
    source = run / "7_测试视频" / "stats.json"
    original = source.read_text(encoding="utf-8")
    with pytest.raises(export_mobile_report.ExportError, match="refusing to overwrite"):
        export_mobile_report.export_report(run, source)
    assert source.read_text(encoding="utf-8") == original
    nested = run / "exports" / "mobile-report-v1.json"
    nested.parent.mkdir()
    nested.write_text("previous nested file", encoding="utf-8")
    with pytest.raises(export_mobile_report.ExportError, match="root mobile-report-v1.json"):
        export_mobile_report.export_report(run, nested)
    assert nested.read_text(encoding="utf-8") == "previous nested file"


def test_empty_run_and_legacy_stats_export_unknowns(tmp_path):
    empty = tmp_path / "empty"
    empty.mkdir()
    (empty / "resume_state.json").write_text(
        json.dumps({"total_videos": 0, "videos": {}}), encoding="utf-8")
    report = export_mobile_report.export_report(empty)
    assert report["videos"] == []
    assert report["summary"] == {"videos": 0, "comments": 0, "sub_replies": 0,
                                 "danmaku": 0, "views": 0}
    assert report["source"]["collector_status"] == "unknown"

    legacy = tmp_path / "legacy"
    video = legacy / "17_old"
    video.mkdir(parents=True)
    stats_path = video / "stats.json"
    stats_path.write_text(json.dumps({
        "video_info": {"title": "旧目录", "view": 1},
        "collection_metadata": {"comment_strategy": "time"},
    }, ensure_ascii=False), encoding="utf-8")
    legacy_report = export_mobile_report.export_report(legacy)
    old_video = legacy_report["videos"][0]
    assert old_video["collection"]["strategy"] == "time"
    assert old_video["collection"]["completeness"] == "unknown"
    assert old_video["duration_seconds"] is None
    assert old_video["sentiment"]["method"] == "unavailable"
    assert old_video["sentiment"]["context"] == "unknown"
    assert legacy_report["source"]["collector_status"] == "unknown"


def test_cli_help_is_utf8_and_has_stable_usage(capsys):
    with pytest.raises(SystemExit) as exc:
        export_mobile_report.main(["--help"])
    assert exc.value.code == 0
    output = capsys.readouterr().out
    assert "导出供 Android 离线查看的 v1 JSON 报告" in output
