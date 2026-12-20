"""Stable local sampling and annotation-manifest helpers for research."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import os
import re
import tempfile
import unicodedata
from collections import defaultdict
from pathlib import Path
from typing import Any, Iterable, Iterator, Sequence


REQUIRED_FIELDS = (
    "run_id", "aid", "rpid", "topic", "comment", "sampling_stratum",
    "annotation_status",
)
ANNOTATION_FIELDS = (
    *REQUIRED_FIELDS, "duplicate_cluster_id", "duplicate_cluster_size",
    "duplicate_representative", "sample_rank", "like", "rcount", "ctime",
    "gold_sentiment", "sarcasm", "literal_polarity", "intended_polarity",
    "sarcasm_type", "contrast_strength", "confidence", "adjudicated",
)
ANNOTATION_STATUSES = {"pending", "annotated", "adjudicated", "excluded"}
SENTIMENT_VALUES = {"", "positive", "neutral", "negative"}
SARCASM_VALUES = {"", "yes", "no", "uncertain"}
POLARITY_VALUES = {"", "positive", "negative", "neutral", "mixed", "unclear"}
SARCASM_TYPES = {
    "", "none", "polarity_clash", "mock_praise", "mock_complaint",
    "situational_irony", "rhetorical_sarcasm", "other",
}
CONTRAST_VALUES = {"", "none", "weak", "medium", "strong"}
_VIDEO_DIR_RE = re.compile(r"^(?P<aid>[0-9]+)_(?P<title>.*)$")


class AnnotationSchemaError(ValueError):
    """One or more annotation records violate the local schema."""


class SamplingInputError(ValueError):
    """A requested run directory does not contain readable comments."""


def _load_json(path: Path, default: Any) -> Any:
    try:
        with path.open("r", encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, json.JSONDecodeError):
        return default


def _coerce_int(value: Any, default: int = 0) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def _normalise_text(text: str) -> str:
    text = unicodedata.normalize("NFKC", str(text or "")).casefold()
    return " ".join(text.replace("\u200b", "").split())


def _cluster_id(comment: str) -> str:
    normalized = _normalise_text(comment)
    if not normalized:
        return ""
    return "text-" + hashlib.sha256(normalized.encode("utf-8")).hexdigest()[:16]


def _stable_key(record: dict[str, Any], seed: str) -> str:
    value = "\0".join((str(seed), str(record.get("run_id", "")),
                        str(record.get("aid", "")), str(record.get("rpid", ""))))
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _video_dirs(run_dir: Path) -> Iterator[tuple[int, Path, str]]:
    if not run_dir.is_dir():
        return
    for child in sorted(run_dir.iterdir(), key=lambda item: item.name):
        match = _VIDEO_DIR_RE.match(child.name)
        if not match or not child.is_dir() or not (child / "comments.json").is_file():
            continue
        yield int(match.group("aid")), child, match.group("title")


def load_comment_records(run_dirs: str | os.PathLike[str] | Iterable[str | os.PathLike[str]]) -> list[dict[str, Any]]:
    """Read valid comments and video titles from one or more local run dirs."""
    paths = [Path(run_dirs)] if isinstance(run_dirs, (str, os.PathLike)) else [Path(p) for p in run_dirs]
    if not paths:
        raise SamplingInputError("no run directories were provided")
    records: list[dict[str, Any]] = []
    for run_path in paths:
        if not run_path.is_dir():
            raise SamplingInputError(f"run directory does not exist or is not a directory: {run_path}")
        run_id = run_path.name
        run_record_start = len(records)
        for aid, video_dir, dir_title in _video_dirs(run_path):
            stats = _load_json(video_dir / "stats.json", {})
            info = stats.get("video_info", {}) if isinstance(stats, dict) else {}
            topic = str((info or {}).get("title") or dir_title or "")
            comments_path = video_dir / "comments.json"
            try:
                with comments_path.open("r", encoding="utf-8") as handle:
                    rows = json.load(handle)
            except (json.JSONDecodeError, UnicodeError) as exc:
                raise SamplingInputError(f"invalid comments JSON in {comments_path}: {exc}") from exc
            except OSError as exc:
                raise SamplingInputError(f"cannot read comments file {comments_path}: {exc}") from exc
            if not isinstance(rows, list):
                raise SamplingInputError(f"comments JSON must be a list: {comments_path}")
            stratum = f"{run_id}:{aid}"
            for index, row in enumerate(rows):
                if not isinstance(row, dict):
                    continue
                content = str(row.get("content") or row.get("message") or "").strip()
                rpid = row.get("rpid")
                if rpid is None or not content:
                    continue
                records.append({
                    "run_id": run_id, "aid": aid, "rpid": str(rpid),
                    "topic": topic, "comment": content,
                    "sampling_stratum": stratum, "like": _coerce_int(row.get("like")),
                    "rcount": _coerce_int(row.get("rcount")),
                    "ctime": row.get("ctime") or "", "source_index": index,
                })
        if len(records) == run_record_start:
            raise SamplingInputError(f"no valid comments found in run directory: {run_path}")
    return records


def mark_duplicate_clusters(records: Sequence[dict[str, Any]], seed: str = "research-v1") -> list[dict[str, Any]]:
    """Mark exact normalized-text clusters; representative choice is stable."""
    # Representatives are chosen within each run/video stratum so a repeated
    # template in one video cannot consume the quota of every other video.
    # The cluster id itself remains text-global, making cross-stratum leakage
    # visible to the later train/test splitter.
    groups: dict[tuple[str, str], list[dict[str, Any]]] = defaultdict(list)
    for record in records:
        cluster = _cluster_id(str(record.get("comment", "")))
        groups[(cluster, str(record.get("sampling_stratum", "")))].append(record)
    result: list[dict[str, Any]] = []
    for (cluster, _stratum), members in groups.items():
        representative = min(members, key=lambda item: _stable_key(item, seed))
        for record in members:
            copy = dict(record)
            copy.update({
                "duplicate_cluster_id": cluster,
                "duplicate_cluster_size": len(members),
                "duplicate_representative": record is representative,
            })
            result.append(copy)
    return result


def _allocate_total(groups: dict[str, list[dict[str, Any]]], total: int, seed: str) -> list[dict[str, Any]]:
    if total <= 0 or not groups:
        return []
    names = sorted(groups)
    quota = min(total // len(names), min(len(groups[name]) for name in names))
    selected: list[dict[str, Any]] = []
    ordered = {name: sorted(groups[name], key=lambda item: _stable_key(item, seed)) for name in names}
    for name in names:
        selected.extend(ordered[name][:quota])
    chosen = {id(item) for item in selected}
    leftovers = [item for name in names for item in ordered[name] if id(item) not in chosen]
    selected.extend(sorted(leftovers, key=lambda item: _stable_key(item, seed))[:total - len(selected)])
    return selected


def sample_records(records: Sequence[dict[str, Any]], *, per_video: int | None = 50,
                   total: int | None = None, seed: str = "research-v1",
                   deduplicate: bool = True) -> list[dict[str, Any]]:
    """Stable sample stratified by run_id and aid, with annotation fields initialized."""
    if per_video is not None and per_video < 1:
        raise ValueError("per_video must be positive or None")
    if total is not None and total < 1:
        raise ValueError("total must be positive or None")
    if per_video is None and total is None:
        raise ValueError("per_video or total is required")
    marked = mark_duplicate_clusters(records, seed=seed)
    candidates = [r for r in marked if r["duplicate_representative"]] if deduplicate else marked
    groups: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for item in candidates:
        groups[str(item["sampling_stratum"])].append(item)
    if per_video is not None:
        capped = {stratum: sorted(items, key=lambda value: _stable_key(value, seed))[:per_video]
                  for stratum, items in groups.items()}
        selected = (_allocate_total(capped, total, seed) if total is not None
                    else [item for stratum in sorted(capped) for item in capped[stratum]])
    else:
        selected = _allocate_total(groups, total or 0, seed)
    selected.sort(key=lambda item: (str(item["sampling_stratum"]), _stable_key(item, seed)))
    ranks: dict[str, int] = defaultdict(int)
    output = []
    for item in selected:
        row = dict(item)
        stratum = str(row["sampling_stratum"])
        ranks[stratum] += 1
        row["sample_rank"] = ranks[stratum]
        row["annotation_status"] = "pending"
        for field in ANNOTATION_FIELDS:
            row.setdefault(field, "")
        output.append({field: row.get(field, "") for field in ANNOTATION_FIELDS})
    return output


def validate_annotation_record(record: Any) -> list[str]:
    if not isinstance(record, dict):
        return ["record must be an object"]
    errors = [f"missing field: {field}" for field in REQUIRED_FIELDS if field not in record]
    for field in ("run_id", "rpid", "topic", "comment", "sampling_stratum", "annotation_status"):
        if field in record and not isinstance(record[field], str):
            errors.append(f"{field} must be a string")
    for field in ("run_id", "rpid", "sampling_stratum"):
        if field in record and isinstance(record[field], str) and not record[field].strip():
            errors.append(f"{field} must not be empty")
    if "aid" in record and (isinstance(record["aid"], bool) or not isinstance(record["aid"], int) or record["aid"] <= 0):
        errors.append("aid must be a positive integer")
    if record.get("annotation_status") not in ANNOTATION_STATUSES:
        errors.append("annotation_status is invalid")
    choices = (("gold_sentiment", SENTIMENT_VALUES), ("sarcasm", SARCASM_VALUES),
               ("literal_polarity", POLARITY_VALUES), ("intended_polarity", POLARITY_VALUES),
               ("sarcasm_type", SARCASM_TYPES), ("contrast_strength", CONTRAST_VALUES))
    for field, allowed in choices:
        if record.get(field, "") not in allowed:
            errors.append(f"{field} is invalid")
    if record.get("annotation_status") in {"annotated", "adjudicated"}:
        for field in ("gold_sentiment", "sarcasm"):
            value = record.get(field, "")
            if value is None or (isinstance(value, str) and not value.strip()):
                errors.append(f"{field} is required when annotation_status is {record['annotation_status']}")
    confidence = record.get("confidence", "")
    if confidence is not None and not (isinstance(confidence, str) and not confidence.strip()):
        if isinstance(confidence, bool):
            errors.append("confidence must be a finite number between 0 and 1")
        else:
            try:
                confidence_value = float(confidence)
            except (TypeError, ValueError):
                errors.append("confidence must be a finite number between 0 and 1")
            else:
                if not math.isfinite(confidence_value) or not 0 <= confidence_value <= 1:
                    errors.append("confidence must be a finite number between 0 and 1")
    if not str(record.get("comment", "")).strip():
        errors.append("comment must not be empty")
    return errors


def validate_annotation_records(records: Iterable[dict[str, Any]]) -> None:
    errors = []
    seen: dict[tuple[str, int, str], int] = {}
    for index, record in enumerate(records, 1):
        row_errors = validate_annotation_record(record)
        errors.extend(f"row {index}: {message}" for message in row_errors)
        if not isinstance(record, dict):
            continue
        run_id, aid, rpid = record.get("run_id"), record.get("aid"), record.get("rpid")
        if (isinstance(run_id, str) and run_id.strip() and isinstance(aid, int)
                and not isinstance(aid, bool) and aid > 0 and isinstance(rpid, str) and rpid.strip()):
            key = (run_id.strip(), aid, rpid.strip())
            if key in seen:
                errors.append(f"row {index}: duplicate run_id/aid/rpid (first seen at row {seen[key]})")
            else:
                seen[key] = index
    if errors:
        raise AnnotationSchemaError("; ".join(errors))


def _read_annotation_jsonl(path: Path) -> list[dict[str, Any]]:
    records = []
    with path.open("r", encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, 1):
            if not line.strip():
                continue
            try:
                records.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise AnnotationSchemaError(f"line {line_number}: invalid JSON: {exc}") from exc
    return records


def read_annotation_records(path: str | os.PathLike[str]) -> list[dict[str, Any]]:
    """Read and validate a UTF-8 CSV or JSONL annotation file."""
    source = Path(path)
    suffix = source.suffix.casefold()
    if suffix == ".jsonl":
        records = _read_annotation_jsonl(source)
    elif suffix == ".csv":
        try:
            with source.open("r", encoding="utf-8-sig", newline="") as handle:
                records = list(csv.DictReader(handle))
        except (OSError, csv.Error) as exc:
            raise AnnotationSchemaError(f"cannot read annotation CSV {source}: {exc}") from exc
        for index, record in enumerate(records, 1):
            raw_aid = record.get("aid")
            try:
                record["aid"] = int(raw_aid)
            except (TypeError, ValueError) as exc:
                raise AnnotationSchemaError(f"row {index}: aid must be a positive integer") from exc
    else:
        raise AnnotationSchemaError(f"annotation file must have .csv or .jsonl extension: {source}")
    validate_annotation_records(records)
    return records


def read_annotation_jsonl(path: str | os.PathLike[str]) -> list[dict[str, Any]]:
    """Read JSONL annotation records (compatibility API)."""
    source = Path(path)
    records = _read_annotation_jsonl(source)
    validate_annotation_records(records)
    return records


def _atomic_text(path: Path, writer) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temp_path = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
            writer(handle)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_path, path)
    finally:
        try:
            os.unlink(temp_path)
        except FileNotFoundError:
            pass


def write_annotation_files(records: Sequence[dict[str, Any]], output_dir: str | os.PathLike[str]) -> tuple[Path, Path]:
    validate_annotation_records(records)
    directory = Path(output_dir)
    jsonl_path, csv_path = directory / "annotation.jsonl", directory / "annotation.csv"
    existing = [path for path in (jsonl_path, csv_path) if path.exists()]
    if existing:
        names = ", ".join(str(path) for path in existing)
        raise FileExistsError(f"annotation output already exists ({names}); choose a new output directory")
    _atomic_text(jsonl_path, lambda handle: [handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n") for row in records])
    def write_csv(handle):
        writer = csv.DictWriter(handle, fieldnames=list(ANNOTATION_FIELDS), extrasaction="ignore")
        writer.writeheader()
        writer.writerows(records)
    _atomic_text(csv_path, write_csv)
    return jsonl_path, csv_path


def create_annotation_manifest(run_dirs: str | os.PathLike[str] | Iterable[str | os.PathLike[str]],
                               output_dir: str | os.PathLike[str] = "research_private", *,
                               per_video: int | None = 50, total: int | None = None,
                               seed: str = "research-v1", deduplicate: bool = True):
    directory = Path(output_dir)
    existing = [directory / name for name in ("annotation.jsonl", "annotation.csv")
                if (directory / name).exists()]
    if existing:
        names = ", ".join(str(path) for path in existing)
        raise FileExistsError(f"annotation output already exists ({names}); choose a new output directory")
    records = sample_records(load_comment_records(run_dirs), per_video=per_video, total=total,
                             seed=seed, deduplicate=deduplicate)
    return records, write_annotation_files(records, output_dir)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="从本地 B 站运行目录生成研究标注清单")
    parser.add_argument("run_dirs", nargs="+")
    parser.add_argument("--output", default="research_private")
    parser.add_argument("--per-video", type=int, default=50)
    parser.add_argument("--total", type=int, default=None)
    parser.add_argument("--seed", default="research-v1")
    parser.add_argument("--keep-duplicates", action="store_true")
    args = parser.parse_args(argv)
    records, paths = create_annotation_manifest(args.run_dirs, args.output, per_video=args.per_video,
                                                total=args.total, seed=args.seed,
                                                deduplicate=not args.keep_duplicates)
    print(f"生成 {len(records)} 条标注记录")
    print(f"JSONL: {paths[0]}")
    print(f"CSV: {paths[1]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
