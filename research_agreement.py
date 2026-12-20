"""双人人工标注一致性计算和分歧仲裁表导出，不读取模型预测或网络。"""
from __future__ import annotations

import csv
import json
import os
import tempfile
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

from research_sampling import (
    CONTRAST_VALUES,
    POLARITY_VALUES,
    SARCASM_TYPES,
    SARCASM_VALUES,
    SENTIMENT_VALUES,
)

DEFAULT_FIELDS = ("gold_sentiment", "sarcasm", "literal_polarity",
                  "intended_polarity", "sarcasm_type", "contrast_strength")
KEY_FIELDS = ("run_id", "aid", "rpid")
CONTEXT_FIELDS = ("run_id", "aid", "rpid", "topic", "comment",
                  "sampling_stratum", "duplicate_cluster_id", "like", "rcount", "ctime")
LABEL_VALUES = {
    "gold_sentiment": SENTIMENT_VALUES,
    "sarcasm": SARCASM_VALUES,
    "literal_polarity": POLARITY_VALUES,
    "intended_polarity": POLARITY_VALUES,
    "sarcasm_type": SARCASM_TYPES,
    "contrast_strength": CONTRAST_VALUES,
}


class AgreementInputError(ValueError):
    """双标输入缺字段、重复键或无法解析。"""


def _text(value: Any) -> str:
    return "" if value is None else str(value).strip()


def _key(row: Mapping[str, Any], line: int) -> tuple[str, int, str]:
    missing = [name for name in KEY_FIELDS if not _text(row.get(name))]
    if missing:
        raise AgreementInputError(f"第 {line} 行缺少键字段: {', '.join(missing)}")
    if isinstance(row["aid"], bool) or not isinstance(row["aid"], (str, int)):
        raise AgreementInputError(f"第 {line} 行 aid 必须是整数")
    try:
        aid = int(row["aid"])
    except (TypeError, ValueError) as exc:
        raise AgreementInputError(f"第 {line} 行 aid 必须是整数") from exc
    if aid <= 0:
        raise AgreementInputError(f"第 {line} 行 aid 必须为正整数")
    return _text(row["run_id"]), aid, _text(row["rpid"])


def _index(rows: Sequence[Mapping[str, Any]]) -> dict[tuple[str, int, str], Mapping[str, Any]]:
    result = {}
    for line, row in enumerate(rows, 1):
        if not isinstance(row, Mapping):
            raise AgreementInputError(f"第 {line} 行必须是对象")
        key = _key(row, line)
        if key in result:
            raise AgreementInputError(f"重复 run_id/aid/rpid: {key}")
        for field, allowed in LABEL_VALUES.items():
            value = _text(row.get(field))
            if value and value not in allowed:
                raise AgreementInputError(f"第 {line} 行 {field} 标签无效: {value}")
        result[key] = row
    return result


def load_annotator_records(source: str | os.PathLike[str] | Iterable[Mapping[str, Any]]) -> list[dict[str, Any]]:
    """读取并校验一位标注者的 JSONL、CSV 文件或内存记录。"""
    if not isinstance(source, (str, os.PathLike)):
        rows = list(source)
    else:
        path = Path(source)
        if not path.is_file():
            raise AgreementInputError(f"标注文件不存在: {path}")
        rows = []
        try:
            if path.suffix.lower() == ".csv":
                with path.open(encoding="utf-8-sig", newline="") as handle:
                    reader = csv.DictReader(handle)
                    if not reader.fieldnames:
                        raise AgreementInputError("CSV 缺少表头")
                    rows.extend(dict(row) for row in reader)
            else:
                with path.open(encoding="utf-8-sig") as handle:
                    for line, raw in enumerate(handle, 1):
                        if not raw.strip():
                            continue
                        try:
                            row = json.loads(raw)
                        except json.JSONDecodeError as exc:
                            raise AgreementInputError(f"第 {line} 行 JSON 无效") from exc
                        if not isinstance(row, dict):
                            raise AgreementInputError(f"第 {line} 行必须是对象")
                        rows.append(row)
        except (OSError, UnicodeError) as exc:
            raise AgreementInputError(f"无法读取 {path}: {exc}") from exc
    _index(rows)
    return [dict(row) for row in rows]


def cohens_kappa(rater_a: Sequence[Any], rater_b: Sequence[Any], *,
                 ignore_values: Iterable[str] = ("",),
                 labels: Sequence[str] | None = None) -> dict[str, Any]:
    """计算 nominal Cohen's kappa；默认只忽略空值，保留 uncertain 类别。

    设 ignore_values=("", "uncertain") 可另算敏感性结果；labels 可固定类别顺序。
    无有效样本或 expected agreement 为 1 时 kappa 为 None，原因见 undefined_reason。
    """
    if len(rater_a) != len(rater_b):
        raise AgreementInputError("两位标注者的标签数量不一致")
    ignored_values = {_text(v) for v in ignore_values}
    pairs, ignored = [], 0
    for a, b in zip(rater_a, rater_b):
        a, b = _text(a), _text(b)
        if a in ignored_values or b in ignored_values:
            ignored += 1
        else:
            pairs.append((a, b))
    categories = [_text(v) for v in labels] if labels is not None else sorted({v for pair in pairs for v in pair})
    if len(categories) != len(set(categories)):
        raise AgreementInputError("labels 不能有重复值")
    index = {label: i for i, label in enumerate(categories)}
    invalid = sorted({v for pair in pairs for v in pair if v not in index})
    if invalid:
        raise AgreementInputError(f"labels 未包含这些标注值: {invalid}")
    n = len(pairs)
    matrix = [[0] * len(categories) for _ in categories]
    for a, b in pairs:
        matrix[index[a]][index[b]] += 1
    if not n:
        return {"n": 0, "ignored": ignored, "observed_agreement": None,
                "expected_agreement": None, "kappa": None,
                "undefined_reason": "no_valid_pairs",
                "labels": categories, "confusion_matrix": matrix}
    observed = sum(matrix[i][i] for i in range(len(categories))) / n
    row_sum = [sum(row) for row in matrix]
    col_sum = [sum(matrix[i][j] for i in range(len(categories))) for j in range(len(categories))]
    expected = sum(row_sum[i] * col_sum[i] for i in range(len(categories))) / n**2
    kappa = None if expected == 1 else (observed - expected) / (1 - expected)
    return {"n": n, "ignored": ignored, "observed_agreement": observed,
            "expected_agreement": expected, "kappa": kappa,
            "undefined_reason": "expected_agreement_is_one" if expected == 1 else None,
            "labels": categories, "confusion_matrix": matrix}


def compare_annotations(rater_a: Any, rater_b: Any, *, fields: Sequence[str] = DEFAULT_FIELDS,
                        ignore_values: Iterable[str] = ("",)) -> dict[str, Any]:
    """按 run_id/aid/rpid 对齐双标，返回字段指标、分歧和仲裁表行。"""
    if not fields or len(fields) != len(set(fields)):
        raise AgreementInputError("fields 必须非空且无重复")
    unknown_fields = sorted(set(fields) - LABEL_VALUES.keys())
    if unknown_fields:
        raise AgreementInputError(f"fields 包含不支持的字段: {unknown_fields}")
    left = _index(load_annotator_records(rater_a))
    right = _index(load_annotator_records(rater_b))
    shared = sorted(set(left) & set(right))
    ignored = {_text(v) for v in ignore_values}
    metrics, disagreements, unresolved, arbitration = {}, [], [], []
    for key in shared:
        a, b = left[key], right[key]
        for field in ("topic", "comment"):
            if a.get(field, "") != b.get(field, ""):
                raise AgreementInputError(f"同一 run_id/aid/rpid 的 {field} 上下文不一致: {key}")
        row = {field: a.get(field, b.get(field, "")) for field in CONTEXT_FIELDS}
        status = "agreement"
        for field in fields:
            av, bv = _text(a.get(field)), _text(b.get(field))
            row[f"rater_a_{field}"], row[f"rater_b_{field}"] = av, bv
            if av in ignored or bv in ignored:
                row[f"field_status_{field}"] = "unresolved"
                row[f"adjudicated_{field}"] = ""
                status = "review"
                unresolved.append({"run_id": key[0], "aid": key[1], "rpid": key[2],
                                   "field": field, "rater_a": av, "rater_b": bv})
            elif av == bv:
                row[f"field_status_{field}"] = "agreement"
                row[f"adjudicated_{field}"] = av
            else:
                row[f"field_status_{field}"] = "disagreement"
                row[f"adjudicated_{field}"] = ""
                status = "review"
                disagreements.append({"run_id": key[0], "aid": key[1], "rpid": key[2],
                                      "topic": row.get("topic", ""),
                                      "comment": row.get("comment", ""),
                                      "field": field, "rater_a": av, "rater_b": bv})
        row["adjudication_status"] = status
        row["adjudicator"] = row["adjudicated_at"] = ""
        arbitration.append(row)
    for field in fields:
        av, bv = ([_text(left[key].get(field)) for key in shared],
                  [_text(right[key].get(field)) for key in shared])
        metrics[field] = cohens_kappa(av, bv, ignore_values=ignored)
        metrics[field]["unresolved"] = sum(x in ignored or y in ignored for x, y in zip(av, bv))
    fmt = lambda key: {"run_id": key[0], "aid": key[1], "rpid": key[2]}
    return {"matched_records": len(shared), "fields": metrics,
            "unmatched_rater_a": [fmt(key) for key in sorted(set(left) - set(right))],
            "unmatched_rater_b": [fmt(key) for key in sorted(set(right) - set(left))],
            "disagreements": disagreements, "unresolved": unresolved,
            "arbitration_rows": arbitration}


def _atomic_write(path: Path, writer) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temp = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
            writer(handle)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp, path)
    finally:
        try:
            os.unlink(temp)
        except FileNotFoundError:
            pass


def write_arbitration_table(rows: Sequence[Mapping[str, Any]], output_dir: str | os.PathLike[str], *,
                            basename: str = "arbitration") -> tuple[Path, Path]:
    """原子写入仲裁 JSONL/CSV 文件，返回两条路径。"""
    if not basename or Path(basename).name != basename:
        raise AgreementInputError("basename 只能为文件名")
    directory = Path(output_dir)
    jsonl, csv_path = directory / f"{basename}.jsonl", directory / f"{basename}.csv"
    columns = list(dict.fromkeys(field for row in rows for field in row)) or list(CONTEXT_FIELDS)
    _atomic_write(jsonl, lambda handle: [handle.write(
        json.dumps(dict(row), ensure_ascii=False, separators=(",", ":")) + "\n") for row in rows])
    def csv_writer(handle):
        writer = csv.DictWriter(handle, fieldnames=columns, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)
    _atomic_write(csv_path, csv_writer)
    return jsonl, csv_path


__all__ = ["AgreementInputError", "DEFAULT_FIELDS", "cohens_kappa",
           "compare_annotations", "load_annotator_records", "write_arbitration_table"]
