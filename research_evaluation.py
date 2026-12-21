"""本地研究评测：人工标注校验、评论对齐、基线指标和分组 bootstrap。

模块不联网、不调用模型，只读取标注文件、运行目录原始评论和已有 LLM 缓存。
"""
from __future__ import annotations

import argparse
import csv
import json
import math
import os
import random
from collections import Counter, defaultdict
from typing import Any, Callable, Mapping, Sequence

from json_utils import atomic_write_json
from stats import analyze_sentiment

SENTIMENT_LABELS = ("positive", "neutral", "negative")
SARCASM_VALUES = frozenset(("yes", "no", "uncertain"))
POLARITY_VALUES = frozenset(("positive", "negative", "neutral", "mixed", "unclear"))
SARCASM_TYPES = frozenset(("none", "polarity_clash", "mock_praise", "mock_complaint",
                           "situational_irony", "rhetorical_sarcasm", "other"))
CONTRAST_STRENGTHS = frozenset(("none", "weak", "medium", "strong"))
REQUIRED_FIELDS = ("run_id", "aid", "rpid", "topic", "comment", "gold_sentiment", "sarcasm")
OPTIONAL_ENUM_FIELDS = {
    "literal_polarity": POLARITY_VALUES,
    "intended_polarity": POLARITY_VALUES,
    "sarcasm_type": SARCASM_TYPES,
    "contrast_strength": CONTRAST_STRENGTHS,
}


class AnnotationValidationError(ValueError):
    """标注文件不符合研究 schema。"""


class EvaluationError(ValueError):
    """评测输入无效。"""


def _text(value: Any) -> str:
    return "" if value is None else str(value).strip()


def _positive_int(value: Any, field: str, line_no: int) -> int:
    try:
        number = int(str(value).strip())
    except (TypeError, ValueError) as exc:
        raise AnnotationValidationError(f"第 {line_no} 行 {field} 必须是正整数") from exc
    if number < 1:
        raise AnnotationValidationError(f"第 {line_no} 行 {field} 必须是正整数")
    return number


def _validate_annotation(raw: Mapping[str, Any], line_no: int) -> dict[str, Any]:
    if not isinstance(raw, Mapping):
        raise AnnotationValidationError(f"第 {line_no} 行必须是对象")
    missing = [field for field in REQUIRED_FIELDS if not _text(raw.get(field))]
    if missing:
        raise AnnotationValidationError(f"第 {line_no} 行缺少字段: {', '.join(missing)}")
    row = {key: _text(value) for key, value in raw.items()}
    row["aid"] = _positive_int(raw["aid"], "aid", line_no)
    row["rpid"] = _positive_int(raw["rpid"], "rpid", line_no)
    if row["gold_sentiment"] not in SENTIMENT_LABELS:
        raise AnnotationValidationError(f"第 {line_no} 行 gold_sentiment 无效: {row['gold_sentiment']!r}")
    if row["sarcasm"] not in SARCASM_VALUES:
        raise AnnotationValidationError(f"第 {line_no} 行 sarcasm 无效: {row['sarcasm']!r}（只能是 yes/no/uncertain）")
    for field, allowed in OPTIONAL_ENUM_FIELDS.items():
        value = row.get(field, "")
        if value and value not in allowed:
            raise AnnotationValidationError(f"第 {line_no} 行 {field} 无效: {value!r}")
    if _text(raw.get("confidence")):
        try:
            confidence = float(_text(raw["confidence"]))
        except ValueError as exc:
            raise AnnotationValidationError(f"第 {line_no} 行 confidence 必须是数字") from exc
        if not 0 <= confidence <= 1:
            raise AnnotationValidationError(f"第 {line_no} 行 confidence 必须在 0 到 1 之间")
        row["confidence"] = confidence
    return row


def load_annotations(path: str) -> list[dict[str, Any]]:
    """读取并严格校验 UTF-8 JSONL 或 CSV 标注文件。"""
    if not os.path.isfile(path):
        raise AnnotationValidationError(f"标注文件不存在: {path}")
    rows: list[dict[str, Any]] = []
    if path.lower().endswith(".csv"):
        with open(path, "r", encoding="utf-8-sig", newline="") as handle:
            reader = csv.DictReader(handle)
            names = [name.strip() if name else "" for name in (reader.fieldnames or [])]
            if not names:
                raise AnnotationValidationError("CSV 缺少表头")
            if len(names) != len(set(names)):
                raise AnnotationValidationError("CSV 表头包含重复字段")
            missing = [field for field in REQUIRED_FIELDS if field not in names]
            if missing:
                raise AnnotationValidationError(f"CSV 缺少字段: {', '.join(missing)}")
            for line_no, raw in enumerate(reader, 2):
                normalized_raw = {(key.strip() if key else key): value for key, value in raw.items()}
                rows.append(_validate_annotation(normalized_raw, line_no))
    else:
        with open(path, "r", encoding="utf-8-sig") as handle:
            for line_no, line in enumerate(handle, 1):
                if not line.strip():
                    continue
                try:
                    raw = json.loads(line)
                except json.JSONDecodeError as exc:
                    raise AnnotationValidationError(f"第 {line_no} 行不是有效 JSONL: {exc.msg}") from exc
                rows.append(_validate_annotation(raw, line_no))
    if not rows:
        raise AnnotationValidationError("标注文件没有有效记录")
    # 同一个 aid/rpid 在不同采集运行中可能合法重复；运行 ID 是数据集键的一部分。
    keys = [(row["run_id"], row["aid"], row["rpid"]) for row in rows]
    duplicates = [key for key, count in Counter(keys).items() if count > 1]
    if duplicates:
        raise AnnotationValidationError(f"标注文件存在重复 aid/rpid: {duplicates[:5]}")
    return rows


def _video_dirs(run_dir: str) -> list[tuple[int, str, str]]:
    if not os.path.isdir(run_dir):
        raise EvaluationError(f"运行目录不存在: {run_dir}")
    result = []
    for entry in sorted(os.listdir(run_dir)):
        aid_text, sep, title = entry.partition("_")
        if sep and aid_text.isdigit() and os.path.isdir(os.path.join(run_dir, entry)):
            result.append((int(aid_text), entry, title))
    return result


def _run_paths(run_dirs: str | Sequence[str]) -> list[str]:
    paths = [run_dirs] if isinstance(run_dirs, (str, os.PathLike)) else list(run_dirs)
    result = [os.path.abspath(os.fspath(path)) for path in paths]
    if not result:
        raise EvaluationError("至少需要一个运行目录")
    run_ids = [os.path.basename(os.path.normpath(path)) for path in result]
    if len(run_ids) != len(set(run_ids)):
        raise EvaluationError("运行目录名必须唯一，才能按 run_id 对齐标注")
    return result


def _load_run_comments_multi(run_dirs: str | Sequence[str]) -> dict[tuple[str, int, int], dict[str, Any]]:
    """读取一个或多个运行目录，按 run_id/aid/rpid 建索引。"""
    index: dict[tuple[str, int, int], dict[str, Any]] = {}
    for run_dir in _run_paths(run_dirs):
        run_id = os.path.basename(os.path.normpath(run_dir))
        for aid, entry, _ in _video_dirs(run_dir):
            path = os.path.join(run_dir, entry, "comments.json")
            if not os.path.isfile(path):
                continue
            try:
                with open(path, "r", encoding="utf-8") as handle:
                    comments = json.load(handle)
            except (OSError, json.JSONDecodeError) as exc:
                raise EvaluationError(f"无法读取 {path}: {exc}") from exc
            if not isinstance(comments, list):
                raise EvaluationError(f"{path} 必须是 JSON 数组")
            for comment in comments:
                if not isinstance(comment, Mapping) or comment.get("rpid") is None:
                    continue
                try:
                    rpid = int(comment["rpid"])
                except (TypeError, ValueError):
                    continue
                index.setdefault((run_id, aid, rpid), dict(comment))
    return index


def load_run_comments(run_dir: str) -> dict[tuple[int, int], dict[str, Any]]:
    """读取一个运行目录下的 comments.json，并按 aid/rpid 建索引。"""
    run_id = os.path.basename(os.path.normpath(os.path.abspath(run_dir)))
    return {(aid, rpid): comment for (source_run, aid, rpid), comment
            in _load_run_comments_multi(run_dir).items() if source_run == run_id}


def _find_video_dir(run_dir: str, aid: int) -> str | None:
    for found_aid, entry, _ in _video_dirs(run_dir):
        if found_aid == aid:
            return os.path.join(run_dir, entry)
    return None


def _load_video_topic(video_dir: str) -> str:
    """标题采用与抽样工具相同的 stats.video_info.title / 目录名顺序。"""
    fallback = os.path.basename(video_dir).partition("_")[2]
    stats_path = os.path.join(video_dir, "stats.json")
    if not os.path.isfile(stats_path):
        return fallback
    try:
        with open(stats_path, "r", encoding="utf-8") as handle:
            stats = json.load(handle)
    except (OSError, json.JSONDecodeError) as exc:
        raise EvaluationError(f"无法读取来源标题 {stats_path}: {exc}") from exc
    info = stats.get("video_info") if isinstance(stats, Mapping) else None
    if isinstance(info, Mapping):
        return _text(info.get("title")) or fallback
    return fallback


def _load_llm_labels(video_dir: str | None, model: str) -> dict[str, str]:
    if not video_dir:
        return {}
    try:
        from llm_sentiment import load_labels
        return load_labels(video_dir, model)
    except (ImportError, OSError, ValueError):
        return {}


def _llm_sentiment(label: Any) -> str | None:
    if not isinstance(label, str) or len(label) != 2:
        return None
    try:
        from llm_sentiment import CATEGORIES, SENTIMENT_CODES
    except (ImportError, TypeError, ValueError):
        return None
    # decode() 会把非法情感代码默认成 neutral，不适用于严格的研究评测。
    if label[0] not in SENTIMENT_CODES or label[1] not in CATEGORIES:
        return None
    return SENTIMENT_CODES[label[0]]


def align_baselines(annotations: Sequence[Mapping[str, Any]], run_dir: str | Sequence[str],
                    *, llm_model: str = "deepseek-chat") -> tuple[list[dict[str, Any]], dict[str, Any]]:
    """把标注与一个或多个运行目录的评论、词典和缓存 LLM 结果对齐。"""
    run_paths = _run_paths(run_dir)
    run_by_id = {os.path.basename(os.path.normpath(path)): path for path in run_paths}
    source = _load_run_comments_multi(run_paths)
    llm_by_video: dict[str, dict[str, str]] = {}
    topics_by_video: dict[str, str] = {}
    aligned: list[dict[str, Any]] = []
    coverage: dict[str, Any] = {"annotations": len(annotations), "source_found": 0,
                                "dictionary_predicted": 0, "llm_predicted": 0,
                                "llm_model": llm_model}
    for annotation in annotations:
        run_id = str(annotation["run_id"])
        key = (run_id, int(annotation["aid"]), int(annotation["rpid"]))
        raw = source.get(key)
        source_found = raw is not None
        source_run_dir = run_by_id.get(run_id)
        video_dir = _find_video_dir(source_run_dir, key[1]) if source_run_dir else None
        video_key = video_dir or ""
        if source_found:
            if _text(annotation.get("comment")) != _text(raw.get("content")):
                raise EvaluationError(f"标注 comment 与来源评论不一致: run_id={run_id}, aid={key[1]}, rpid={key[2]}")
            if video_dir and video_key not in topics_by_video:
                topics_by_video[video_key] = _load_video_topic(video_dir)
            if _text(annotation.get("topic")) != topics_by_video.get(video_key, ""):
                raise EvaluationError(f"标注 topic 与来源标题不一致: run_id={run_id}, aid={key[1]}, rpid={key[2]}")
            coverage["source_found"] += 1
        text = _text(raw.get("content")) if raw else ""
        dictionary_prediction = analyze_sentiment(text) if text else None
        if dictionary_prediction:
            coverage["dictionary_predicted"] += 1
        if video_key not in llm_by_video:
            llm_by_video[video_key] = _load_llm_labels(video_dir, llm_model)
        llm_prediction = _llm_sentiment(llm_by_video[video_key].get(str(key[2])))
        if llm_prediction:
            coverage["llm_predicted"] += 1
        aligned.append({"run_id": run_id, "aid": key[1], "rpid": key[2],
                        "gold_sentiment": annotation["gold_sentiment"],
                        "sarcasm": annotation["sarcasm"], "source_found": source_found,
                        "dictionary_sentiment": dictionary_prediction,
                        "llm_sentiment": llm_prediction})
    return aligned, coverage


def _safe_div(numerator: float, denominator: float) -> float:
    return numerator / denominator if denominator else 0.0


def classification_metrics(y_true: Sequence[str], y_pred: Sequence[str],
                           labels: Sequence[str]) -> dict[str, Any]:
    """accuracy、每类 precision/recall/F1、macro-F1 和混淆矩阵。"""
    if len(y_true) != len(y_pred):
        raise EvaluationError("y_true 和 y_pred 长度不一致")
    labels = tuple(labels)
    if not labels:
        raise EvaluationError("labels 不能为空")
    allowed = set(labels)
    if any(value not in allowed for value in y_true) or any(value not in allowed for value in y_pred):
        raise EvaluationError("预测或真实标签不在 labels 中")
    matrix = [[0 for _ in labels] for _ in labels]
    index = {label: i for i, label in enumerate(labels)}
    for truth, prediction in zip(y_true, y_pred):
        matrix[index[truth]][index[prediction]] += 1
    per_class = {}
    f1s = []
    for label in labels:
        i = index[label]
        tp = matrix[i][i]
        fp = sum(matrix[row][i] for row in range(len(labels)) if row != i)
        fn = sum(matrix[i][col] for col in range(len(labels)) if col != i)
        precision = _safe_div(tp, tp + fp)
        recall = _safe_div(tp, tp + fn)
        f1 = _safe_div(2 * precision * recall, precision + recall)
        support = sum(matrix[i])
        per_class[label] = {"precision": precision, "recall": recall,
                            "f1": f1, "support": support}
        f1s.append(f1)
    return {
        "n": len(y_true),
        "accuracy": _safe_div(sum(a == b for a, b in zip(y_true, y_pred)), len(y_true)),
        "macro_f1": _safe_div(sum(f1s), len(f1s)),
        "labels": list(labels), "per_class": per_class,
        "confusion_matrix": matrix,
    }


def binary_metrics(y_true: Sequence[str], y_pred: Sequence[str], *, positive: str = "yes") -> dict[str, Any]:
    """二分类指标；输入标签使用 no/yes，positive 默认 yes。"""
    if positive not in ("yes", "no"):
        raise EvaluationError("positive 只能是 yes 或 no")
    if len(y_true) != len(y_pred):
        raise EvaluationError("二分类真实值和预测值长度不一致")
    true_values = tuple(y_true)
    pred_values = tuple(y_pred)
    if any(value not in ("no", "yes") for value in true_values + pred_values):
        raise EvaluationError("二分类标签只能是 no/yes")
    negative = "no" if positive == "yes" else "yes"
    base = classification_metrics(true_values, pred_values, (negative, positive))
    positive_stats = base["per_class"][positive]
    return {"n": base["n"], "accuracy": base["accuracy"],
            "precision": positive_stats["precision"], "recall": positive_stats["recall"],
            "f1": positive_stats["f1"], "labels": base["labels"],
            "confusion_matrix": base["confusion_matrix"]}


def average_precision(y_true: Sequence[str], scores: Sequence[float], *, positive: str = "yes") -> float:
    """按分数阈值分组的 average precision；相同分数不依赖输入顺序。"""
    if len(y_true) != len(scores):
        raise EvaluationError("PR-AUC 输入长度不一致")
    if positive not in ("yes", "no") or any(value not in ("yes", "no") for value in y_true):
        raise EvaluationError("PR-AUC 标签只能是 no/yes")
    try:
        numeric_scores = [float(value) for value in scores]
    except (TypeError, ValueError) as exc:
        raise EvaluationError("PR-AUC 分数必须是有限数字") from exc
    if not all(math.isfinite(value) for value in numeric_scores):
        raise EvaluationError("PR-AUC 分数必须是有限数字")
    positives = sum(value == positive for value in y_true)
    if not positives:
        return 0.0
    thresholds: dict[float, list[str]] = defaultdict(list)
    for truth, score in zip(y_true, numeric_scores):
        thresholds[score].append(truth)
    hits = 0
    predicted = 0
    total = 0.0
    for score in sorted(thresholds, reverse=True):
        labels = thresholds[score]
        new_hits = sum(label == positive for label in labels)
        hits += new_hits
        predicted += len(labels)
        total += new_hits * hits / predicted
    return total / positives


def _percentile(values: Sequence[float], fraction: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    position = (len(ordered) - 1) * fraction
    lower, upper = math.floor(position), math.ceil(position)
    if lower == upper:
        return float(ordered[lower])
    return float(ordered[lower] + (ordered[upper] - ordered[lower]) * (position - lower))


def group_bootstrap(rows: Sequence[Mapping[str, Any]], scorer: Callable[[Sequence[Mapping[str, Any]]], float],
                    *, group_field: str = "aid", iterations: int = 1000, seed: int = 42) -> dict[str, Any]:
    """整组重采样（默认按视频 aid），输出点估计和 95% 百分位区间。"""
    if iterations < 1:
        raise EvaluationError("bootstrap iterations 必须大于 0")
    groups: dict[Any, list[Mapping[str, Any]]] = defaultdict(list)
    for row in rows:
        if group_field not in row:
            raise EvaluationError(f"bootstrap 行缺少分组字段: {group_field}")
        groups[row[group_field]].append(row)
    if not groups:
        return {"groups": 0, "iterations": 0, "estimate": None, "ci95": None}
    group_values = list(groups)
    rng = random.Random(seed)
    values = []
    for _ in range(iterations):
        sampled = []
        for _ in group_values:
            sampled.extend(groups[rng.choice(group_values)])
        values.append(float(scorer(sampled)))
    return {"groups": len(groups), "iterations": iterations, "seed": seed,
            "estimate": float(scorer(rows)),
            "ci95": [_percentile(values, 0.025), _percentile(values, 0.975)]}


def _model_metrics(rows: Sequence[Mapping[str, Any]], prediction_field: str,
                   *, sarcasm_field: str = "predicted_sarcasm",
                   bootstrap: int, seed: int) -> dict[str, Any]:
    sentiment_rows = [row for row in rows
                      if row.get("source_found", True)
                      and row.get(prediction_field) not in (None, "", "uncertain")]
    sentiment_true = [row["gold_sentiment"] for row in sentiment_rows]
    sentiment_pred = [row[prediction_field] for row in sentiment_rows]
    sentiment_abstained = sum(
        row.get("source_found", True) and row.get(prediction_field) == "uncertain"
        for row in rows)
    result: dict[str, Any] = {"sentiment": classification_metrics(
        sentiment_true, sentiment_pred, SENTIMENT_LABELS) if sentiment_rows
        else {"n": 0, "reason": "没有可对齐的预测"}}
    resolved_count = len(sentiment_rows)
    result["sentiment"].update({
        "total": len(rows),
        "resolved": resolved_count,
        "abstained": sentiment_abstained,
        "missing_or_unavailable": len(rows) - resolved_count - sentiment_abstained,
        "coverage": resolved_count / len(rows) if rows else None,
        "abstention_policy": "uncertain is excluded from polarity metrics and counted as abstention",
    })
    if bootstrap and sentiment_rows:
        result["sentiment"]["bootstrap_accuracy"] = group_bootstrap(
            sentiment_rows,
            lambda sample: classification_metrics(
                [r["gold_sentiment"] for r in sample],
                [r[prediction_field] for r in sample], SENTIMENT_LABELS)["accuracy"],
            iterations=bootstrap, seed=seed)
    sarcasm_rows = [row for row in rows if row.get("source_found", True)
                   and row.get(sarcasm_field) in ("yes", "no")
                   and row.get("sarcasm") in ("yes", "no")]
    if sarcasm_rows:
        result["sarcasm"] = binary_metrics(
            [row["sarcasm"] for row in sarcasm_rows],
            [row[sarcasm_field] for row in sarcasm_rows])
        if bootstrap:
            result["sarcasm"]["bootstrap_f1"] = group_bootstrap(
                sarcasm_rows,
                lambda sample: binary_metrics(
                    [r["sarcasm"] for r in sample],
                    [r[sarcasm_field] for r in sample])["f1"],
                iterations=bootstrap, seed=seed)
    else:
        result["sarcasm"] = {"n": 0, "reason": "当前基线没有反讽预测；需要提供 predicted_sarcasm"}
    return result


def evaluate_prediction_rows(rows: Sequence[Mapping[str, Any]], *,
                             sentiment_field: str = "predicted_sentiment",
                             sarcasm_field: str = "predicted_sarcasm",
                             sarcasm_score_field: str = "sarcasm_score",
                             bootstrap: int = 0, seed: int = 42) -> dict[str, Any]:
    """评估外部模型预测行，并在有连续分数时补充 PR-AUC。"""
    for index, row in enumerate(rows, 1):
        for field in ("aid", "gold_sentiment", "sarcasm", sentiment_field):
            if field not in row:
                raise EvaluationError(f"预测行 {index} 缺少字段: {field}")
    result = _model_metrics(rows, sentiment_field, sarcasm_field=sarcasm_field,
                            bootstrap=bootstrap, seed=seed)
    score_rows = [row for row in rows
                  if row.get("source_found", True)
                  and row.get(sarcasm_score_field) is not None
                  and row.get("sarcasm") in ("yes", "no")]
    if score_rows:
        try:
            scores = [float(row[sarcasm_score_field]) for row in score_rows]
        except (TypeError, ValueError) as exc:
            raise EvaluationError(f"{sarcasm_score_field} 必须是数字") from exc
        result["sarcasm"]["pr_auc"] = average_precision(
            [row["sarcasm"] for row in score_rows], scores)
        result["sarcasm"]["score_n"] = len(score_rows)
    return result


def evaluate(annotations: Sequence[Mapping[str, Any]], run_dir: str | Sequence[str], *,
             llm_model: str = "deepseek-chat", bootstrap: int = 0, seed: int = 42) -> dict[str, Any]:
    """评测项目词典基线和已有 LLM 缓存。"""
    aligned, coverage = align_baselines(annotations, run_dir, llm_model=llm_model)
    run_paths = _run_paths(run_dir)
    return {
        "schema_version": 1,
        "run_dir": run_paths[0] if len(run_paths) == 1 else run_paths,
        "annotation_rows": len(annotations), "coverage": coverage,
        "models": {
            "dictionary": _model_metrics(aligned, "dictionary_sentiment", bootstrap=bootstrap, seed=seed),
            f"llm:{llm_model}": _model_metrics(aligned, "llm_sentiment", bootstrap=bootstrap, seed=seed),
        },
        "aligned_rows": aligned,
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="评估 B 站评论人工标注与情感/反讽基线")
    parser.add_argument("--annotations", required=True, help="人工标注 JSONL 或 CSV")
    parser.add_argument("--run-dir", required=True, nargs="+", help="一个或多个已有采集运行目录")
    parser.add_argument("--llm-model", default="deepseek-chat", help="缓存 LLM 标签对应模型名")
    parser.add_argument("--bootstrap", type=int, default=0, help="按 aid bootstrap 次数，0 表示不计算")
    parser.add_argument("--seed", type=int, default=42, help="bootstrap 随机种子")
    parser.add_argument("--output", help="写入 JSON 报告；不填则打印到 stdout")
    args = parser.parse_args(argv)
    if args.bootstrap < 0:
        parser.error("--bootstrap 不能小于 0")
    report = evaluate(load_annotations(args.annotations), args.run_dir,
                      llm_model=args.llm_model, bootstrap=args.bootstrap, seed=args.seed)
    if args.output:
        atomic_write_json(args.output, report)
        print(f"评测报告已写入: {args.output}")
    else:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
