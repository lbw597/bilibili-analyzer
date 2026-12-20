"""Independent CEmotion sentiment baseline with validation-only thresholds.

The verified upstream API is ``from cemotion import Cemotion`` and
``Cemotion().predict(list[str]) -> [[text, score], ...]``. The heavy package is
loaded only when inference starts; tests and threshold tools need no model files.
"""
from __future__ import annotations

import argparse
import csv
import importlib.metadata
import json
import math
import os
import tempfile
import unicodedata
from bisect import bisect_left, bisect_right
from collections import Counter
from collections.abc import Iterable, Mapping, Sequence
from pathlib import Path
from typing import Any, Callable

KEY_FIELDS = ("run_id", "aid", "rpid")
INPUT_FIELDS = (*KEY_FIELDS, "topic", "comment")
SENTIMENT_LABELS = ("negative", "neutral", "positive")
CALIBRATION_LABELS = frozenset(SENTIMENT_LABELS)
MODEL_PACKAGE = "Cemotion"
MODEL_PACKAGE_VERSION = "2.2.3"


class CEmotionError(ValueError):
    """Invalid input, model output, or calibration metadata."""


def _text(value: Any) -> str:
    return "" if value is None else str(value).strip()


def _aid(value: Any, line: int) -> int:
    if isinstance(value, bool) or not isinstance(value, (str, int)):
        raise CEmotionError(f"第 {line} 行 aid 必须是正整数")
    try:
        parsed = int(value)
    except (TypeError, ValueError) as exc:
        raise CEmotionError(f"第 {line} 行 aid 必须是正整数") from exc
    if parsed <= 0 or (isinstance(value, str) and str(parsed) != value.strip().lstrip("+")):
        raise CEmotionError(f"第 {line} 行 aid 必须是正整数")
    return parsed


def _normalise_comment(value: str) -> str:
    normalized = unicodedata.normalize("NFKC", value).casefold().replace("\u200b", "")
    return " ".join(normalized.split())


def validate_rows(rows: Iterable[Mapping[str, Any]], *, require_gold: bool = False,
                  require_validation_split: bool = False) -> list[dict[str, Any]]:
    """Normalize keys and validate inference or validation calibration records."""
    result: list[dict[str, Any]] = []
    seen: set[tuple[str, int, str]] = set()
    for line, source in enumerate(rows, 1):
        if not isinstance(source, Mapping):
            raise CEmotionError(f"第 {line} 行必须是对象")
        missing = [field for field in INPUT_FIELDS if field not in source]
        if missing:
            raise CEmotionError(f"第 {line} 行缺少字段: {', '.join(missing)}")
        row = dict(source)
        for field in ("run_id", "rpid", "topic", "comment"):
            if not isinstance(row[field], str):
                raise CEmotionError(f"第 {line} 行 {field} 必须是字符串")
        row["run_id"] = row["run_id"].strip()
        row["rpid"] = row["rpid"].strip()
        row["topic"] = row["topic"].strip()
        row["comment"] = row["comment"].strip()
        row["aid"] = _aid(row["aid"], line)
        if not row["run_id"] or not row["rpid"]:
            raise CEmotionError(f"第 {line} 行 run_id/rpid 不能为空")
        if not row["comment"]:
            raise CEmotionError(f"第 {line} 行 comment 不能为空")
        key = (row["run_id"], row["aid"], row["rpid"])
        if key in seen:
            raise CEmotionError(f"输入存在重复 run_id/aid/rpid: {key}")
        seen.add(key)
        if require_validation_split:
            split = _text(row.get("split")).casefold()
            if split != "validation":
                raise CEmotionError(f"校准记录必须来自 split=validation；第 {line} 行为 {split or '缺失'}")
            row["split"] = split
        if require_gold:
            label = _text(row.get("gold_sentiment")).casefold()
            if label not in CALIBRATION_LABELS:
                raise CEmotionError(f"第 {line} 行 gold_sentiment 必须为 negative/neutral/positive")
            row["gold_sentiment"] = label
        result.append(row)
    if not result:
        raise CEmotionError("输入文件没有有效记录")
    return result


def load_rows(source: str | os.PathLike[str], *, require_gold: bool = False,
              require_validation_split: bool = False) -> list[dict[str, Any]]:
    """Read strict JSONL or CSV records with unique three-part keys."""
    path = Path(source)
    if not path.is_file():
        raise CEmotionError(f"输入文件不存在: {path}")
    rows: list[dict[str, Any]] = []
    try:
        if path.suffix.casefold() == ".csv":
            with path.open("r", encoding="utf-8-sig", newline="") as handle:
                reader = csv.DictReader(handle)
                fields = [field.strip() if field else "" for field in (reader.fieldnames or [])]
                if not fields:
                    raise CEmotionError("CSV 缺少表头")
                if len(fields) != len(set(fields)):
                    raise CEmotionError("CSV 表头包含重复字段")
                for line, raw in enumerate(reader, 2):
                    if None in raw:
                        raise CEmotionError(f"第 {line} 行 CSV 字段数量与表头不一致")
                    rows.append({(key.strip() if key else key): value for key, value in raw.items()})
        else:
            with path.open("r", encoding="utf-8-sig") as handle:
                for line, raw in enumerate(handle, 1):
                    if not raw.strip():
                        continue
                    try:
                        row = json.loads(raw)
                    except json.JSONDecodeError as exc:
                        raise CEmotionError(f"第 {line} 行不是有效 JSONL") from exc
                    if not isinstance(row, dict):
                        raise CEmotionError(f"第 {line} 行必须是对象")
                    rows.append(row)
    except (OSError, UnicodeError) as exc:
        raise CEmotionError(f"无法读取 {path}: {exc}") from exc
    return validate_rows(rows, require_gold=require_gold,
                         require_validation_split=require_validation_split)


def ensure_calibration_disjoint(inference_rows: Sequence[Mapping[str, Any]],
                                calibration_rows: Sequence[Mapping[str, Any]]) -> None:
    """Reject validation rows overlapping inference by global video or text."""
    inference_aids = {str(int(row["aid"])) for row in inference_rows}
    calibration_aids = {str(int(row["aid"])) for row in calibration_rows}
    overlapping_aids = sorted(inference_aids & calibration_aids, key=int)
    if overlapping_aids:
        raise CEmotionError(f"推理集与校准集包含相同 aid: {overlapping_aids[:10]}")
    inference_texts = {_normalise_comment(str(row["comment"])) for row in inference_rows}
    calibration_texts = {_normalise_comment(str(row["comment"])) for row in calibration_rows}
    if "" in inference_texts or "" in calibration_texts:
        raise CEmotionError("comment 归一化后不能为空")
    overlap_texts = len(inference_texts & calibration_texts)
    if overlap_texts:
        raise CEmotionError(f"推理集与校准集包含 {overlap_texts} 种重复评论文本")
    inference_clusters = {str(row["duplicate_cluster_id"]).strip() for row in inference_rows
                          if _text(row.get("duplicate_cluster_id"))}
    calibration_clusters = {str(row["duplicate_cluster_id"]).strip() for row in calibration_rows
                            if _text(row.get("duplicate_cluster_id"))}
    overlap_clusters = inference_clusters & calibration_clusters
    if overlap_clusters:
        raise CEmotionError(f"推理集与校准集包含重复文本簇: {sorted(overlap_clusters)[:10]}")


def create_backend() -> Any:
    """Lazily import the upstream Cemotion package and create its documented class."""
    try:
        from cemotion import Cemotion
    except ImportError as exc:
        raise CEmotionError("未安装 Cemotion；请在 Python 3.7–3.10 环境安装 requirements-research-cemotion.txt") from exc
    return Cemotion()


def model_version(backend: Any) -> str:
    explicit = getattr(backend, "model_version", None)
    if explicit:
        return str(explicit)
    try:
        return importlib.metadata.version(MODEL_PACKAGE)
    except importlib.metadata.PackageNotFoundError:
        return MODEL_PACKAGE_VERSION


def _score(value: Any, position: int) -> float:
    if isinstance(value, bool):
        raise CEmotionError(f"模型第 {position} 个分数不是数值")
    try:
        number = float(value)
    except (TypeError, ValueError) as exc:
        raise CEmotionError(f"模型第 {position} 个分数不是数值") from exc
    if not math.isfinite(number) or not 0 <= number <= 1:
        raise CEmotionError(f"模型第 {position} 个分数必须在 0 到 1 之间")
    return number


def _parse_batch_result(raw: Any, texts: Sequence[str]) -> list[float]:
    """Parse the upstream-documented ``[[text, score], ...]`` batch result."""
    if not isinstance(raw, (list, tuple)) or len(raw) != len(texts):
        raise CEmotionError("Cemotion 批量返回值数量与输入文本数量不一致")
    scores = []
    for index, (item, text) in enumerate(zip(raw, texts), 1):
        if not isinstance(item, (list, tuple)) or len(item) != 2 or item[0] != text:
            raise CEmotionError(f"Cemotion 第 {index} 个批量返回项必须为 [原文本, 分数]")
        scores.append(_score(item[1], index))
    return scores


def predict_scores(rows: Sequence[Mapping[str, Any]], backend: Any, *, batch_size: int = 32) -> list[float]:
    """Send comments only to the verified Cemotion batch API."""
    if batch_size < 1:
        raise CEmotionError("batch_size 必须大于 0")
    predict = getattr(backend, "predict", None)
    if not callable(predict):
        raise CEmotionError("backend 必须提供 predict(list[str]) 方法")
    scores: list[float] = []
    comments = [str(row["comment"]) for row in rows]
    for start in range(0, len(comments), batch_size):
        batch = comments[start:start + batch_size]
        try:
            raw = predict(batch)
        except Exception as exc:
            raise CEmotionError(f"Cemotion 推理失败（批次起始行 {start + 1}）: {exc}") from exc
        scores.extend(_parse_batch_result(raw, batch))
    return scores


def _normalise_scores(rows: Sequence[Mapping[str, Any]], scores: Sequence[Any]) -> list[float]:
    if len(rows) != len(scores):
        raise CEmotionError("校准记录与分数数量不一致")
    return [_score(value, index) for index, value in enumerate(scores, 1)]


def _macro_f1(prefix: Sequence[Sequence[int]], total: Sequence[int],
              low_index: int, high_index: int, n: int, gold_counts: Sequence[int]) -> float:
    matrix = [[0, 0, 0] for _ in SENTIMENT_LABELS]
    for gold_index in range(3):
        negative = prefix[low_index][gold_index]
        neutral = prefix[high_index][gold_index] - negative
        positive = total[gold_index] - prefix[high_index][gold_index]
        matrix[gold_index] = [negative, neutral, positive]
    del n
    values = []
    for index in range(3):
        predicted_count = sum(matrix[gold][index] for gold in range(3))
        denominator = predicted_count + gold_counts[index]
        values.append(2 * matrix[index][index] / denominator if denominator else 0.0)
    return sum(values) / 3


def calibrate_thresholds(rows: Sequence[Mapping[str, Any]], scores: Sequence[Any], *,
                         model: str, model_ver: str | None = None) -> dict[str, Any]:
    """Select two score boundaries by validation-only three-class macro-F1.

    Scores below ``negative_below`` map to negative; scores above
    ``positive_above`` map to positive; the inclusive interval between them maps
    to neutral. Candidate boundaries represent every possible contiguous split
    of the observed score groups, including all-negative/all-positive choices.
    """
    if not rows:
        raise CEmotionError("校准集不能为空")
    if any(_text(row.get("split")).casefold() != "validation" for row in rows):
        raise CEmotionError("阈值只能使用 split=validation 的校准记录")
    labels = [_text(row.get("gold_sentiment")).casefold() for row in rows]
    invalid = sorted(set(labels) - CALIBRATION_LABELS)
    if invalid:
        raise CEmotionError(f"校准集 gold_sentiment 非法: {invalid}")
    numeric_scores = _normalise_scores(rows, scores)
    label_index = {label: index for index, label in enumerate(SENTIMENT_LABELS)}
    ordered = sorted(zip(numeric_scores, (label_index[label] for label in labels)), key=lambda pair: pair[0])
    sorted_scores = [score for score, _ in ordered]
    prefix: list[tuple[int, int, int]] = [(0, 0, 0)]
    running = [0, 0, 0]
    for _score_value, category in ordered:
        running[category] += 1
        prefix.append(tuple(running))
    total = tuple(running)
    candidates = {math.nextafter(sorted_scores[0], -math.inf),
                  math.nextafter(sorted_scores[-1], math.inf)}
    unique_scores = sorted(set(sorted_scores))
    candidates.update((left + right) / 2 for left, right in zip(unique_scores, unique_scores[1:]))
    boundaries = sorted(candidates)
    gold_counts = tuple(labels.count(label) for label in SENTIMENT_LABELS)
    best: tuple[float, float, float] | None = None
    for lower in boundaries:
        low_index = bisect_left(sorted_scores, lower)
        for upper in boundaries:
            if upper < lower:
                continue
            high_index = bisect_right(sorted_scores, upper)
            score = _macro_f1(prefix, total, low_index, high_index, len(rows), gold_counts)
            candidate = (score, lower, upper)
            if best is None or score > best[0] + 1e-12:
                best = candidate
    assert best is not None
    return {
        "schema_version": 1,
        "model": model,
        "model_version": model_ver or MODEL_PACKAGE_VERSION,
        "calibration": {"split": "validation", "sample_count": len(rows),
                          "labels": list(SENTIMENT_LABELS), "macro_f1": best[0]},
        "thresholds": {"negative_below": best[1], "positive_above": best[2]},
        "decision_rule": "score < negative_below => negative; score > positive_above => positive; otherwise neutral",
    }


def validate_thresholds(document: Mapping[str, Any], *, model_ver: str | None = None) -> dict[str, Any]:
    if document.get("schema_version") != 1:
        raise CEmotionError("thresholds 文件 schema_version 必须为 1")
    thresholds = document.get("thresholds")
    if not isinstance(thresholds, Mapping) or not document.get("model"):
        raise CEmotionError("thresholds 文件缺少 model 或 thresholds")
    try:
        lower = float(thresholds["negative_below"])
        upper = float(thresholds["positive_above"])
    except (KeyError, TypeError, ValueError) as exc:
        raise CEmotionError("thresholds 文件边界必须是数值") from exc
    if not math.isfinite(lower) or not math.isfinite(upper) or lower > upper:
        raise CEmotionError("thresholds 文件边界无效：要求有限且 negative_below <= positive_above")
    if model_ver and str(document.get("model_version")) != model_ver:
        raise CEmotionError(f"thresholds 模型版本 {document.get('model_version')} 与当前模型 {model_ver} 不一致")
    return dict(document)


def classify_score(score: Any, thresholds: Mapping[str, Any] | None = None) -> str:
    value = _score(score, 1)
    if thresholds is None:
        return "positive" if value >= 0.5 else "negative"
    data = validate_thresholds(thresholds)
    limits = data["thresholds"]
    if value < float(limits["negative_below"]):
        return "negative"
    if value > float(limits["positive_above"]):
        return "positive"
    return "neutral"


def build_prediction_rows(rows: Sequence[Mapping[str, Any]], scores: Sequence[Any], *,
                          model: str, thresholds: Mapping[str, Any] | None = None) -> list[dict[str, Any]]:
    numeric_scores = _normalise_scores(rows, scores)
    predictions = []
    for row, score in zip(rows, numeric_scores):
        prediction = {
            "run_id": row["run_id"], "aid": int(row["aid"]), "rpid": row["rpid"],
            "topic": row["topic"], "comment": row["comment"], "model": model,
            "sentiment_pred": classify_score(score, thresholds), "sentiment_score": score,
        }
        predictions.append(prediction)
    return predictions


def run_predictions(inference_rows: Sequence[Mapping[str, Any]], backend: Any, *,
                    calibration_rows: Sequence[Mapping[str, Any]] | None = None,
                    thresholds: Mapping[str, Any] | None = None, batch_size: int = 32) -> tuple[list[dict[str, Any]], dict[str, Any] | None]:
    if calibration_rows is not None and thresholds is not None:
        raise CEmotionError("calibration 与 thresholds 不能同时指定")
    version = model_version(backend)
    model = f"Cemotion@{version}"
    if calibration_rows is not None:
        ensure_calibration_disjoint(inference_rows, calibration_rows)
        if any(_text(row.get("split")).casefold() == "validation" for row in inference_rows):
            raise CEmotionError("开启 calibration 时推理集不能包含 validation 记录")
        calibration_scores = predict_scores(calibration_rows, backend, batch_size=batch_size)
        thresholds = calibrate_thresholds(calibration_rows, calibration_scores,
                                          model=model, model_ver=version)
    elif thresholds is not None:
        thresholds = validate_thresholds(thresholds, model_ver=version)
        if any(_text(row.get("split")).casefold() == "validation" for row in inference_rows):
            raise CEmotionError("加载 thresholds 时推理集不能包含 validation 记录")
    inference_scores = predict_scores(inference_rows, backend, batch_size=batch_size)
    return build_prediction_rows(inference_rows, inference_scores, model=model, thresholds=thresholds), thresholds


def _atomic_write(path: Path, writer: Callable[[Any], None]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
            writer(handle)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
    finally:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass


def write_jsonl(rows: Sequence[Mapping[str, Any]], path: str | os.PathLike[str]) -> Path:
    output = Path(path)
    def write(handle: Any) -> None:
        for row in rows:
            handle.write(json.dumps(dict(row), ensure_ascii=False, separators=(",", ":")) + "\n")
    _atomic_write(output, write)
    return output


def write_thresholds(document: Mapping[str, Any], path: str | os.PathLike[str]) -> Path:
    output = Path(path)
    _atomic_write(output, lambda handle: handle.write(json.dumps(dict(document), ensure_ascii=False, indent=2) + "\n"))
    return output


def write_metadata(prediction_path: str | os.PathLike[str], *, model: str,
                   thresholds: Mapping[str, Any] | None) -> Path:
    output = Path(str(prediction_path) + ".metadata.json")
    calibrated = thresholds is not None
    document = {
        "model": model,
        "task": "sentiment analysis; sarcasm detection is not provided",
        "mode": "validation_calibrated_three_class" if calibrated else "binary_fixed_0.5",
        "labels": list(SENTIMENT_LABELS) if calibrated else ["negative", "positive"],
        "neutral_available": calibrated,
        "score_semantics": "CEmotion sentiment confidence: 0=negative, 1=positive",
        "calibration": dict(thresholds.get("calibration", {})) if calibrated else None,
        "thresholds": dict(thresholds.get("thresholds", {})) if calibrated else {"positive_at_or_above": 0.5},
    }
    _atomic_write(output, lambda handle: handle.write(json.dumps(document, ensure_ascii=False, indent=2) + "\n"))
    return output


def main(argv: Sequence[str] | None = None, *, backend_factory: Callable[[], Any] = create_backend) -> int:
    parser = argparse.ArgumentParser(description="使用 CEmotion 生成中文情感基线预测")
    parser.add_argument("annotations", help="JSONL 或 CSV；每行需要 run_id/aid/rpid/topic/comment")
    parser.add_argument("--output", default="predictions.jsonl", help="预测 JSONL 输出路径")
    parser.add_argument("--calibration", help="带 split=validation 和 gold_sentiment 的阈值校准集")
    parser.add_argument("--calibration-output", help="保存由 validation 选出的阈值 JSON")
    parser.add_argument("--thresholds", help="加载已校准阈值 JSON")
    parser.add_argument("--batch-size", type=int, default=32)
    args = parser.parse_args(argv)
    if args.batch_size < 1:
        parser.error("--batch-size 必须大于 0")
    if args.calibration and args.thresholds:
        parser.error("--calibration 与 --thresholds 不能同时指定")
    if args.calibration_output and not args.calibration:
        parser.error("--calibration-output 需要 --calibration")
    inference_rows = load_rows(args.annotations)
    calibration_rows = (load_rows(args.calibration, require_gold=True, require_validation_split=True)
                        if args.calibration else None)
    thresholds = None
    if args.thresholds:
        try:
            thresholds = json.loads(Path(args.thresholds).read_text(encoding="utf-8-sig"))
        except (OSError, UnicodeError, json.JSONDecodeError) as exc:
            parser.error(f"无法读取 thresholds 文件: {exc}")
        if not isinstance(thresholds, dict):
            parser.error("thresholds 文件根节点必须是 JSON 对象")
    if calibration_rows is not None:
        ensure_calibration_disjoint(inference_rows, calibration_rows)
        if any(_text(row.get("split")).casefold() == "validation" for row in inference_rows):
            parser.error("开启 calibration 时推理集不能包含 validation 记录")
    backend = backend_factory()
    predictions, chosen = run_predictions(inference_rows, backend, calibration_rows=calibration_rows,
                                          thresholds=thresholds, batch_size=args.batch_size)
    write_jsonl(predictions, args.output)
    version = model_version(backend)
    write_metadata(args.output, model=f"Cemotion@{version}", thresholds=chosen)
    if chosen is not None and args.calibration_output:
        write_thresholds(chosen, args.calibration_output)
        print(f"校准阈值已写入: {args.calibration_output}")
    print(f"CEmotion 预测已写入: {args.output}（{len(predictions)} 条）")
    print(f"元数据已写入: {args.output}.metadata.json")
    return 0


__all__ = ["CALIBRATION_LABELS", "CEmotionError", "SENTIMENT_LABELS",
           "build_prediction_rows", "calibrate_thresholds", "classify_score",
           "create_backend", "ensure_calibration_disjoint", "load_rows",
           "main", "model_version", "predict_scores", "run_predictions",
           "validate_rows", "validate_thresholds", "write_jsonl",
           "write_metadata", "write_thresholds"]


if __name__ == "__main__":
    raise SystemExit(main())
