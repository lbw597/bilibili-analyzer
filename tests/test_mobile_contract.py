import copy
import json
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator, FormatChecker

import export_mobile_report


CONTRACTS = Path(__file__).resolve().parents[1] / "contracts"
SCHEMA_PATH = CONTRACTS / "mobile-report-v1.schema.json"
REPORT_EXAMPLE_PATH = CONTRACTS / "examples" / "mobile-report-v1.example.json"
LIST_EXAMPLE_PATH = CONTRACTS / "examples" / "mobile-report-list-v1.example.json"


@pytest.fixture(scope="module")
def contract():
    schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
    Draft202012Validator.check_schema(schema)
    return schema, Draft202012Validator(schema, format_checker=FormatChecker())


def _read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def test_report_and_weekly_summary_list_examples_validate(contract):
    _, validator = contract
    report = _read(REPORT_EXAMPLE_PATH)
    report_list = _read(LIST_EXAMPLE_PATH)

    validator.validate(report)
    validator.validate(report_list)

    assert report["kind"] == "bilibili-analyzer.mobile-report"
    assert report_list["kind"] == "bilibili-analyzer.mobile-report-list"
    assert report_list["items"][0]["report_id"] == report["report_id"]


def test_empty_and_legacy_exports_validate_without_inventing_duration_or_completeness(
    tmp_path, contract,
):
    _, validator = contract
    empty_run = tmp_path / "empty-run"
    empty_run.mkdir()

    empty = export_mobile_report.export_report(empty_run)

    validator.validate(empty)
    assert empty["videos"] == []
    assert empty["summary"] == {
        "videos": 0, "comments": 0, "sub_replies": 0, "danmaku": 0, "views": 0,
    }
    assert empty["source"]["collector_status"] == "unknown"
    assert empty["source"]["completed_videos"] is None
    assert empty["source"]["planned_videos"] is None

    legacy_run = tmp_path / "legacy-run"
    legacy_video = legacy_run / "123_旧格式"
    legacy_video.mkdir(parents=True)
    (legacy_video / "stats.json").write_text(json.dumps({
        "video_info": {"title": "旧格式视频", "view": 3},
        "video_specs": {},
    }, ensure_ascii=False), encoding="utf-8")
    (legacy_video / "comments.json").write_text(json.dumps([{
        "rpid": 7, "content": "一条旧格式评论", "like": 1, "rcount": 0, "ctime": 1,
    }], ensure_ascii=False), encoding="utf-8")

    legacy = export_mobile_report.export_report(legacy_run)

    validator.validate(legacy)
    video = legacy["videos"][0]
    assert video["duration_seconds"] is None
    assert video["collection"] == {
        "strategy": "unknown", "completeness": "unknown", "reported_total": None,
    }
    assert legacy["source"]["collector_status"] == "unknown"
    assert video["sentiment"]["classified_comments"] == 1
    assert video["sentiment"]["abstained_comments"] == 0
    assert video["sentiment"]["unprocessed_comments"] == 0


def test_collection_metadata_fallback_and_duration_sources_are_preserved():
    collection = export_mobile_report._collection(
        {"comment_strategy": "unknown"},
        {
            "comment_collection": {"strategy": "unknown"},
            "collection_metadata": {
                "comment_strategy": "full",
                "comment_complete": True,
                "comment_reported_total": 20,
            },
        },
    )
    assert collection == {"strategy": "full", "completeness": "complete", "reported_total": 20}
    assert export_mobile_report._collection(
        {"comment_strategy": "unknown"},
        {"comment_collection": {"strategy": "maximized"},
         "collection_metadata": {"comment_strategy": "full"}},
    )["strategy"] == "maximized"
    assert export_mobile_report._collection(
        {"comment_strategy": "time"},
        {"comment_collection": {"strategy": "maximized"},
         "collection_metadata": {"comment_strategy": "full"}},
    )["strategy"] == "time"

    base_video = {
        "aid": 9, "title": "时长来源回退", "owner": "UP", "bvid": "", "link": None,
        "comments": 0, "sub_replies": 0, "danmaku": 0, "danmaku_density": 0,
        "sentiment": {"positive": 0, "neutral": 0, "negative": 0},
    }
    assert export_mobile_report._video(base_video, {"duration_seconds": 180})[
        "duration_seconds"
    ] == 180
    assert export_mobile_report._video(base_video, {"video_specs": {"pages": [
        {"duration": 100}, {"duration": 80},
    ]}})["duration_seconds"] == 180
    assert export_mobile_report._video(base_video, {})["duration_seconds"] is None


def test_synthetic_report_has_private_fields_removed_and_counts_reconcile():
    report = _read(REPORT_EXAMPLE_PATH)
    assert report["summary"]["videos"] == len(report["videos"])
    for video in report["videos"]:
        sentiment = video["sentiment"]
        assert sum(sentiment["counts"].values()) == sentiment["classified_comments"]
        assert (sentiment["classified_comments"] + sentiment["abstained_comments"]
                + sentiment["unprocessed_comments"] == sentiment["total_comments"])
        assert sentiment["coverage_ratio"] == (
            sentiment["classified_comments"] / sentiment["total_comments"]
            if sentiment["total_comments"] else 0
        )
        assert "mid" not in video and "uid" not in video and "mid_hash" not in video
        assert "path" not in video and "cookie" not in video


@pytest.mark.parametrize("mutate", [
    lambda report: report.update(schema_version="2.0"),
    lambda report: report["videos"][0].update(local_path="C:/private/run"),
    lambda report: report["videos"][0].update(bilibili_url="https://example.invalid/video"),
    lambda report: report["videos"][0]["sentiment"].update(unprocessed_comments=-1),
    lambda report: report["videos"][0]["sentiment"].update(
        method="unavailable", context="unknown", counts={"positive": 1, "neutral": 2, "negative": 1},
        classified_comments=4, unprocessed_comments=0, coverage_ratio=1,
    ),
])
def test_schema_rejects_unknown_version_extra_private_url_and_invalid_counts(contract, mutate):
    _, validator = contract
    report = copy.deepcopy(_read(REPORT_EXAMPLE_PATH))
    mutate(report)
    assert not validator.is_valid(report)
