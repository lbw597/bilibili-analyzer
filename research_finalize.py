"""Finalize a reviewed double-annotation arbitration table into gold labels."""
from __future__ import annotations

import csv
import json
import os
import tempfile
from pathlib import Path
from typing import Any, Mapping

from research_agreement import DEFAULT_FIELDS, LABEL_VALUES, load_annotator_records
from research_sampling import ANNOTATION_FIELDS, read_annotation_records, validate_annotation_records


class FinalizationError(ValueError):
    """The reviewed arbitration table cannot produce a complete gold set."""


def _key(row: Mapping[str, Any]) -> tuple[str, int, str]:
    return str(row["run_id"]).strip(), int(row["aid"]), str(row["rpid"]).strip()


def _atomic_write(path: Path, records: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8", newline="") as handle:
            if path.suffix.casefold() == ".csv":
                writer = csv.DictWriter(handle, fieldnames=list(ANNOTATION_FIELDS), extrasaction="ignore")
                writer.writeheader()
                writer.writerows(records)
            else:
                for row in records:
                    handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
    finally:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass


def finalize_annotations(annotations_source: str | os.PathLike[str],
                         arbitration_source: str | os.PathLike[str],
                         output_path: str | os.PathLike[str]) -> tuple[Path, int]:
    """Merge reviewed ``adjudicated_*`` columns into a validated gold file.

    Every non-excluded source row must have a matching arbitration row and a
    non-empty, schema-valid decision for all six label fields. Agreement rows
    already contain the shared value; reviewers fill any blank disagreement or
    unresolved decisions before calling this function. Existing output is never
    replaced.
    """
    annotations = read_annotation_records(annotations_source)
    arbitration = load_annotator_records(arbitration_source)
    destination = Path(output_path)
    if destination.suffix.casefold() not in {".jsonl", ".csv"}:
        raise FinalizationError("output_path 必须以 .jsonl 或 .csv 结尾")
    if destination.exists():
        raise FileExistsError(f"金标输出已存在，避免覆盖: {destination}")

    arbitration_by_key = {_key(row): row for row in arbitration}
    source_keys = {_key(row) for row in annotations}
    extra = sorted(set(arbitration_by_key) - source_keys)
    missing = sorted(source_keys - set(arbitration_by_key))
    if extra or missing:
        raise FinalizationError(
            f"标注与仲裁表键不一致：缺仲裁 {missing[:5]}；多余仲裁 {extra[:5]}")

    finalized: list[dict[str, Any]] = []
    unresolved: list[tuple[tuple[str, int, str], str]] = []
    for original in annotations:
        key = _key(original)
        review = arbitration_by_key[key]
        for field in ("topic", "comment"):
            if str(original.get(field, "")).strip() != str(review.get(field, "")).strip():
                raise FinalizationError(f"来源与仲裁表 {field} 不一致: {key}")
        row = dict(original)
        if row.get("annotation_status") == "excluded":
            finalized.append(row)
            continue
        for field in DEFAULT_FIELDS:
            value = str(review.get(f"adjudicated_{field}") or "").strip()
            if not value or value not in LABEL_VALUES[field]:
                unresolved.append((key, field))
                continue
            row[field] = value
        row["annotation_status"] = "adjudicated"
        row["adjudicated"] = "yes"
        finalized.append(row)
    if unresolved:
        preview = [f"{key}:{field}" for key, field in unresolved[:10]]
        raise FinalizationError(
            f"仍有 {len(unresolved)} 个标签未裁决，请补齐 adjudicated_* 列: {preview}")

    validate_annotation_records(finalized)
    _atomic_write(destination, finalized)
    return destination, sum(row.get("annotation_status") != "excluded" for row in finalized)


__all__ = ["FinalizationError", "finalize_annotations"]
