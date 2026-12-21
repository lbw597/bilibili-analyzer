"""Export a privacy-scoped, versioned JSON read model for the future Android client.

The exporter only reads an existing run directory. It never calls Bilibili, never
copies raw files, and deliberately leaves the series name empty when the local
manifest does not contain one.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import sys
from typing import Any

from json_utils import atomic_write_json
from rebuild import _load_json, _video_dirs
from weekly_report import build_report_data

SCHEMA_VERSION = "1.0"
REPORT_KIND = "bilibili-analyzer.mobile-report"
MAX_EXPORT_BYTES = 8 * 1024 * 1024
_IDENTIFIER_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$")
_BVID_RE = re.compile(r"^BV[A-Za-z0-9]{1,32}$")
_BILI_URL_RE = re.compile(
    r"^https://www\.bilibili\.com/video/BV[A-Za-z0-9]+"
    r"(?:\?t=[0-9]+|\?p=[1-9][0-9]*&t=[0-9]+)?$"
)


class ExportError(ValueError):
    """The local run cannot be represented by the v1 contract."""


def _text(value: Any, limit: int) -> str:
    value = " ".join(str(value or "").split())
    return value[:limit]


def _int(value: Any, *, default: int = 0) -> int:
    if isinstance(value, bool):
        return default
    try:
        number = int(value)
    except (TypeError, ValueError, OverflowError):
        return default
    return max(0, number)


def _optional_int(value: Any) -> int | None:
    if value is None:
        return None
    return _int(value)


def _number(value: Any) -> int | float:
    if isinstance(value, bool):
        return 0
    try:
        number = float(value)
    except (TypeError, ValueError, OverflowError):
        return 0
    if not math.isfinite(number) or number < 0:
        return 0
    return int(number) if number.is_integer() else number


def _safe_identifier(value: Any, fallback: str) -> str:
    raw = str(value or "")
    candidate = re.sub(r"[^A-Za-z0-9._-]+", "-", raw).strip("-._")
    if not candidate:
        digest = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]
        candidate = f"{fallback}-{digest}"
    if not candidate[0].isalnum():
        candidate = f"{fallback}-{candidate}"
    return candidate[:96]


def _safe_url(value: Any) -> str | None:
    value = str(value or "")
    return value if _BILI_URL_RE.fullmatch(value) else None


def _load_video_stats(run_dir: str) -> dict[int, dict]:
    result: dict[int, dict] = {}
    for aid, entry, _ in _video_dirs(run_dir):
        stats = _load_json(os.path.join(run_dir, entry, "stats.json"), {})
        if isinstance(stats, dict):
            result[aid] = stats
    return result


def _collector_status(run_dir: str) -> tuple[str, int | None, int | None]:
    state = _load_json(os.path.join(run_dir, "resume_state.json"), {})
    if not isinstance(state, dict) or not isinstance(state.get("videos"), dict):
        return "unknown", None, None
    entries = state["videos"]
    completed = sum(1 for item in entries.values()
                   if isinstance(item, dict) and item.get("state") == "completed")
    has_non_completed = any(not isinstance(item, dict) or item.get("state") != "completed"
                            for item in entries.values())
    planned_value = state.get("total_videos")
    planned = _optional_int(planned_value)
    if planned is not None and completed > planned:
        raise ExportError(f"resume state lists {completed} completed videos, above planned count {planned}")
    if planned is not None and planned > 0 and completed == planned and not has_non_completed:
        return "complete", completed, planned
    if planned is not None and planned > 0:
        return "partial", completed, planned
    if planned is None and has_non_completed:
        return "partial", completed, None
    if planned is None and completed:
        return "unknown", completed, None
    return "unknown", completed if entries else None, planned


def _collection(video: dict, stats: dict) -> dict:
    collection = stats.get("comment_collection") or {}
    metadata = stats.get("collection_metadata") or {}
    if not isinstance(collection, dict):
        collection = {}
    if not isinstance(metadata, dict):
        metadata = {}
    valid_strategies = {"full", "maximized", "time"}
    strategy = next((candidate for candidate in (
        video.get("comment_strategy"),
        collection.get("strategy"),
        metadata.get("comment_strategy"),
    ) if isinstance(candidate, str) and candidate in valid_strategies), "unknown")
    complete = metadata.get("comment_complete")
    if complete is None:
        complete = collection.get("complete")
    if isinstance(complete, bool):
        completeness = "complete" if complete else "partial"
    else:
        completeness = "unknown"
    reported = metadata.get("comment_reported_total")
    if reported is None:
        reported = collection.get("reported_total")
    return {
        "strategy": strategy,
        "completeness": completeness,
        "reported_total": _optional_int(reported),
    }


def _sentiment(video: dict) -> dict:
    total = _int(video.get("comments"))
    raw = video.get("sentiment") or {}
    counts = {label: _int(raw.get(label)) for label in ("positive", "neutral", "negative")}
    classified = sum(counts.values())
    if classified > total:
        raise ExportError(f"sentiment counts exceed comments for aid={video.get('aid')}")
    method = "dictionary" if total else "unavailable"
    return {
        "method": method,
        "model_id": None,
        "model_revision": None,
        "context": "comment_only" if total else "unknown",
        "counts": counts,
        "classified_comments": classified,
        "abstained_comments": 0,
        "unprocessed_comments": total - classified,
        "total_comments": total,
        "coverage_ratio": classified / total if total else 0,
    }


def _video(video: dict, stats: dict) -> dict:
    aid = _int(video.get("aid"))
    if aid <= 0:
        raise ExportError(f"invalid aid in report: {video.get('aid')!r}")
    bvid = str(video.get("bvid") or "")
    bvid = bvid if _BVID_RE.fullmatch(bvid) else None
    specs = stats.get("video_specs") or {}
    if not isinstance(specs, dict):
        specs = {}
    pages = specs.get("pages") or []
    if not isinstance(pages, list):
        pages = []
    raw_duration = (video.get("duration") or stats.get("duration_seconds") or
                    sum((page.get("duration") or 0 for page in pages if isinstance(page, dict))) or
                    specs.get("duration_seconds"))
    duration = _number(raw_duration) if raw_duration is not None else None
    comments = []
    for item in (video.get("top_comments") or [])[:3]:
        if not isinstance(item, dict):
            continue
        comments.append({
            "text": _text(item.get("text"), 140),
            "likes": _int(item.get("like")),
            "replies": _int(item.get("replies")),
        })
    peaks = []
    for item in (video.get("peaks") or [])[:5]:
        if not isinstance(item, dict):
            continue
        peaks.append({
            "second": _int(item.get("second")),
            "density_per_6_seconds": _int(item.get("density")),
            "samples": [_text(sample, 24) for sample in (item.get("samples") or [])[:4]],
            "bilibili_url": _safe_url(item.get("link")),
        })
    metrics = {
        "views": _int(video.get("view")),
        "comments": _int(video.get("comments")),
        "sub_replies": _int(video.get("sub_replies")),
        "danmaku": _int(video.get("danmaku")),
        "danmaku_density_per_minute": _number(video.get("danmaku_density")),
    }
    return {
        "aid": str(aid),
        "bvid": bvid,
        "title": _text(video.get("title"), 512),
        "owner_name": _text(video.get("owner"), 128),
        "bilibili_url": _safe_url(video.get("link")),
        "duration_seconds": duration,
        "collection": _collection(video, stats),
        "metrics": metrics,
        "sentiment": _sentiment(video),
        "top_comments": comments,
        "peaks": peaks,
    }


def _validate(report: dict) -> None:
    if report.get("schema_version") != SCHEMA_VERSION or report.get("kind") != REPORT_KIND:
        raise ExportError("unsupported mobile report version or kind")
    if not isinstance(report.get("report_id"), str) or not _IDENTIFIER_RE.fullmatch(report["report_id"]):
        raise ExportError("invalid report_id")
    if len(report.get("videos", [])) > 2000:
        raise ExportError("mobile report exceeds 2000 videos")
    try:
        exported_at = datetime.fromisoformat(report["exported_at"].replace("Z", "+00:00"))
    except (KeyError, AttributeError, TypeError, ValueError) as exc:
        raise ExportError("exported_at must be an RFC 3339 timestamp") from exc
    if exported_at.tzinfo is None or exported_at.utcoffset() is None:
        raise ExportError("exported_at must include a timezone offset")
    videos = report["videos"]
    summary = report["summary"]
    if summary["videos"] != len(videos):
        raise ExportError("summary.videos does not match videos")
    for key in ("comments", "sub_replies", "danmaku", "views"):
        if summary[key] != sum(item["metrics"][key] for item in videos):
            raise ExportError(f"summary.{key} does not match video metrics")
        if summary[key] > 9_007_199_254_740_991:
            raise ExportError(f"summary.{key} exceeds the mobile integer limit")
    aids = [item["aid"] for item in videos]
    if len(aids) != len(set(aids)):
        raise ExportError("duplicate aid in mobile report")
    for item in videos:
        sentiment = item["sentiment"]
        counts = sentiment["counts"]
        if sentiment["total_comments"] != item["metrics"]["comments"]:
            raise ExportError("sentiment total does not match video comments")
        if sum(counts.values()) != sentiment["classified_comments"]:
            raise ExportError("sentiment classified count mismatch")
        if sentiment["classified_comments"] + sentiment["abstained_comments"] + \
                sentiment["unprocessed_comments"] != sentiment["total_comments"]:
            raise ExportError("classified, abstained and unprocessed counts do not match total comments")
        total = sentiment["total_comments"]
        expected_coverage = sentiment["classified_comments"] / total if total else 0
        if not math.isclose(sentiment["coverage_ratio"], expected_coverage, abs_tol=1e-12):
            raise ExportError("sentiment coverage ratio mismatch")
        if sentiment["method"] == "dictionary" and sentiment["abstained_comments"] != 0:
            raise ExportError("dictionary sentiment cannot abstain")
        if any(value > 9_007_199_254_740_991 for value in
               (*counts.values(), total, sentiment["classified_comments"],
                sentiment["abstained_comments"], sentiment["unprocessed_comments"])):
            raise ExportError("sentiment count exceeds the mobile integer limit")


def export_report(run_dir: str | os.PathLike[str], output_path: str | os.PathLike[str] | None = None,
                  *, report_id: str | None = None, exported_at: datetime | None = None) -> dict:
    """Build and optionally atomically write a v1 mobile report."""
    run_path = Path(run_dir).expanduser().resolve()
    if not run_path.is_dir():
        raise FileNotFoundError(f"运行目录不存在：{run_path}")
    target_path = Path(output_path).expanduser().resolve() if output_path is not None else None
    if target_path is not None:
        try:
            target_path.relative_to(run_path)
        except ValueError:
            pass
        else:
            if target_path != run_path / "mobile-report-v1.json":
                raise ExportError(
                    "output inside a run directory must be its root mobile-report-v1.json; "
                    "refusing to overwrite source or report files"
                )
    data = build_report_data(str(run_path), allow_network=False, embed_media=False)
    stats_by_aid = _load_video_stats(str(run_path))
    videos = [_video(item, stats_by_aid.get(_int(item.get("aid")), {}))
              for item in data.get("videos", [])]
    summary = {
        "videos": len(videos),
        "comments": sum(item["metrics"]["comments"] for item in videos),
        "sub_replies": sum(item["metrics"]["sub_replies"] for item in videos),
        "danmaku": sum(item["metrics"]["danmaku"] for item in videos),
        "views": sum(item["metrics"]["views"] for item in videos),
    }
    series = data.get("series") or {}
    number = series.get("number")
    number = _int(number) if number is not None else None
    if number == 0:
        number = None
    run_id = _safe_identifier(run_path.name, "run")
    stamp = exported_at or datetime.now(timezone.utc)
    if stamp.tzinfo is None:
        stamp = stamp.replace(tzinfo=timezone.utc)
    status, completed, planned = _collector_status(str(run_path))
    digest = _load_json(os.path.join(str(run_path), "weekly_summary.json"), {})
    generated_at_raw = (digest.get("generated_at")
                        if isinstance(digest, dict) and isinstance(digest.get("generated_at"), str)
                        else None)
    source_timezone = None
    if generated_at_raw:
        try:
            generated = datetime.fromisoformat(generated_at_raw.replace("Z", "+00:00"))
        except ValueError:
            generated = None
        if generated is not None and generated.tzinfo is not None:
            source_timezone = str(generated.tzinfo)
    report = {
        "schema_version": SCHEMA_VERSION,
        "kind": REPORT_KIND,
        "exported_at": stamp.isoformat(timespec="seconds"),
        "source": {
            "run_id": run_id,
            "series": {"number": number, "name": _text(series.get("name"), 256)},
            "generated_at_raw": generated_at_raw,
            "timezone": source_timezone,
            "collector_status": status,
            "completed_videos": completed,
            "planned_videos": planned,
        },
        "summary": summary,
        "videos": videos,
    }
    if report_id is not None:
        report["report_id"] = _safe_identifier(report_id, "report")
    else:
        fingerprint = {key: report[key] for key in ("source", "summary", "videos")}
        canonical = json.dumps(fingerprint, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        suffix = hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:16]
        report["report_id"] = _safe_identifier(f"{run_id[:70]}-{suffix}", "report")
    _validate(report)
    serialized = json.dumps(report, ensure_ascii=False, indent=2).encode("utf-8")
    if len(serialized) > MAX_EXPORT_BYTES:
        raise ExportError(f"mobile report exceeds the {MAX_EXPORT_BYTES}-byte export limit")
    if output_path is not None:
        atomic_write_json(str(target_path), report)
    return report


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure:
            reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description="导出供 Android 离线查看的 v1 JSON 报告")
    parser.add_argument("run_dir", help="已有采集运行目录")
    parser.add_argument("-o", "--output", help="输出文件（默认 <运行目录>/mobile-report-v1.json）")
    parser.add_argument("--report-id", help="可选稳定报告 ID")
    args = parser.parse_args(argv)
    output = args.output or os.path.join(args.run_dir, "mobile-report-v1.json")
    try:
        export_report(args.run_dir, output, report_id=args.report_id)
    except (OSError, ExportError) as exc:
        parser.exit(2, f"导出失败：{exc}\n")
    print(f"已导出：{Path(output).expanduser().resolve()}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
