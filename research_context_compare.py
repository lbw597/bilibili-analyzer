"""Describe paired context effects without treating model opinions as gold."""
from __future__ import annotations

import argparse
import json
import os
import sys
from collections import Counter
from pathlib import Path
from typing import Any, Mapping, Sequence

from research_reference import (
    KEY_FIELDS, SARCASM_LABELS, _jsonl, _write_bundle, compare_reference, load_rows,
)

SENTIMENT_LABELS = ("positive", "neutral", "negative", "uncertain")
RUN_FIELDS = ("experiment_id", "inference_device", "inference_dtype",
              "inference_max_new_tokens", "generation_mode")
CAPABILITY_FIELDS = ("sentiment", "sarcasm", "context_sufficient")
LEGACY_CAPABILITIES = {field: True for field in CAPABILITY_FIELDS}
LEGACY_CAPABILITY_LIMITED_MODELS = frozenset(("senlou/weibo-sentiment-chinese-bert",))
INTERPRETATION = (
    "同一模型的配对描述性比较；标签变化不等于改进。与主观参考更一致或更不一致都不是准确率变化，"
    "参考意见不是金标。uncertain 单独计数，不当作 neutral；共同确定标签的一致性变化须结合覆盖率阅读。"
)


def _key(row: Mapping[str, Any]) -> tuple[str, int, str]:
    return tuple(row[field] for field in KEY_FIELDS)


def _capabilities(row: Mapping[str, Any]) -> dict[str, bool]:
    """Read explicit capabilities or infer documented legacy model families."""
    if "prediction_capabilities" not in row:
        model = str(row.get("model", ""))
        if model in LEGACY_CAPABILITY_LIMITED_MODELS or model.startswith("Cemotion@"):
            return {"sentiment": True, "sarcasm": False, "context_sufficient": False}
        return dict(LEGACY_CAPABILITIES)
    value = row["prediction_capabilities"]
    if (not isinstance(value, Mapping) or set(value) != set(CAPABILITY_FIELDS)
            or any(not isinstance(value[field], bool) for field in CAPABILITY_FIELDS)):
        raise ValueError(f"预测 {_key(row)} 的 prediction_capabilities schema 无效")
    return {field: value[field] for field in CAPABILITY_FIELDS}


def _load_predictions(path: str | os.PathLike[str], mode: str) -> tuple[list[dict], tuple]:
    rows = load_rows(path, require_context=False)
    identities = set()
    for row in rows:
        key = _key(row)
        legacy_capability_limited = (
            "prediction_capabilities" not in row
            and (row.get("model") in LEGACY_CAPABILITY_LIMITED_MODELS
                 or str(row.get("model", "")).startswith("Cemotion@")))
        if (mode == "comment" and "topic" in row and legacy_capability_limited
                and str(row.get("model", "")).startswith("Cemotion@")):
            row.pop("topic", None)
        if not isinstance(row.get("comment"), str) or not row["comment"].strip():
            raise ValueError(f"预测 {key} 的 comment 不能为空")
        if row.get("context_mode") != mode:
            raise ValueError(f"预测 {key} 的 context_mode 应为 {mode}")
        if mode == "title":
            if not isinstance(row.get("topic"), str) or not row["topic"].strip():
                raise ValueError(f"标题模式预测 {key} 的 topic 不能为空")
        elif "topic" in row:
            raise ValueError(f"纯评论模式预测 {key} 不应包含 topic")
        if row.get("sentiment_pred") not in SENTIMENT_LABELS:
            raise ValueError(f"预测 {key} 的 sentiment_pred 无效")
        capabilities = _capabilities(row)
        sarcasm = row.get("sarcasm_pred")
        if capabilities["sarcasm"]:
            if sarcasm not in SARCASM_LABELS:
                raise ValueError(f"预测 {key} 的 sarcasm_pred 无效")
        elif sarcasm is not None and not legacy_capability_limited:
            raise ValueError(f"预测 {key} 不支持反讽时 sarcasm_pred 必须为 null")
        else:
            row["sarcasm_pred"] = None
        context_sufficient = row.get("context_sufficient")
        if capabilities["context_sufficient"]:
            if not isinstance(context_sufficient, bool):
                raise ValueError(f"预测 {key} 的 context_sufficient 必须为布尔值")
        elif context_sufficient is not None and not legacy_capability_limited:
            raise ValueError(f"预测 {key} 不支持语境充分度时 context_sufficient 必须为 null")
        else:
            row["context_sufficient"] = None
        if not capabilities["sentiment"]:
            raise ValueError(f"预测 {key} 缺少情感输出能力，不能执行情感配对比较")
        for field in ("model", "model_revision"):
            if not isinstance(row.get(field), str) or not row[field].strip():
                raise ValueError(f"预测 {key} 缺少 {field}")
        version = row.get("prompt_version")
        if version is None and str(row.get("model", "")).startswith("Cemotion@"):
            version = row.get("adapter_version", 1)
        if isinstance(version, bool) or not isinstance(version, int) or version < 1:
            raise ValueError(f"预测 {key} 的 prompt_version 必须为正整数")
        identities.add((row["model"], row["model_revision"], version,
                        tuple(capabilities[field] for field in CAPABILITY_FIELDS)))
    if len(identities) != 1:
        raise ValueError(f"{mode} 组混用了不同模型、revision 或 prompt_version")
    metadata_rows = [all(field in row for field in RUN_FIELDS) for row in rows]
    if any(metadata_rows) and not all(metadata_rows):
        raise ValueError(f"{mode} 组运行元数据有缺项")
    run_identity = None
    if all(metadata_rows):
        for row in rows:
            for field in ("experiment_id", "inference_device", "inference_dtype",
                          "generation_mode"):
                if not isinstance(row[field], str) or not row[field].strip():
                    raise ValueError(f"预测 { _key(row) } 的 {field} 必须为非空字符串")
            maximum = row["inference_max_new_tokens"]
            if isinstance(maximum, bool) or not isinstance(maximum, int) or maximum < 1:
                raise ValueError(f"预测 {_key(row)} 的 inference_max_new_tokens 必须为正整数")
        run_identities = {tuple(row[field] for field in RUN_FIELDS) for row in rows}
        if len(run_identities) != 1:
            raise ValueError(f"{mode} 组混用了不同推理运行或生成设置")
        run_identity = next(iter(run_identities))
    model, revision, version, capability_tuple = next(iter(identities))
    capabilities = dict(zip(CAPABILITY_FIELDS, capability_tuple))
    return rows, (model, revision, version, capabilities, run_identity)


def _mode_summary(rows: Sequence[Mapping[str, Any]]) -> dict:
    count = len(rows)
    capabilities = _capabilities(rows[0]) if rows else dict(LEGACY_CAPABILITIES)
    sentiments = Counter(row["sentiment_pred"] for row in rows)
    sarcasm = Counter(row["sarcasm_pred"] for row in rows if row.get("sarcasm_pred") is not None)
    sufficient = (sum(row["context_sufficient"] for row in rows)
                  if capabilities["context_sufficient"] else None)
    return {
        "capabilities": capabilities,
        "rows": count,
        "sentiment_counts": {label: sentiments[label] for label in SENTIMENT_LABELS},
        "sarcasm_counts": ({label: sarcasm[label] for label in SARCASM_LABELS}
                           if capabilities["sarcasm"] else None),
        "sentiment_uncertain_rate": sentiments["uncertain"] / count if count else None,
        "sarcasm_uncertain_rate": (sarcasm["uncertain"] / count
                                     if count and capabilities["sarcasm"] else None),
        "context_sufficient_count": sufficient,
        "context_sufficient_rate": (sufficient / count
                                       if count and capabilities["context_sufficient"] else None),
    }


def _transitions(pairs: Sequence[Mapping[str, Any]], field: str, labels: Sequence[str]) -> dict:
    available = (all(pair["title_prediction"].get(field) is not None
                     and pair["comment_prediction"].get(field) is not None for pair in pairs)
                 if pairs else True)
    if not available:
        return {
            "available": False, "reason": "prediction_capability_unavailable",
            "direction": "comment_only_to_title", "matrix": None,
            "paired_rows": len(pairs), "changed_count": None, "changed_rate": None,
        }
    matrix = {before: {after: 0 for after in labels} for before in labels}
    for pair in pairs:
        matrix[pair["comment_prediction"][field]][pair["title_prediction"][field]] += 1
    changed = sum(pair["comment_prediction"][field] != pair["title_prediction"][field]
                  for pair in pairs)
    return {
        "available": True, "direction": "comment_only_to_title", "matrix": matrix,
        "paired_rows": len(pairs), "changed_count": changed,
        "changed_rate": changed / len(pairs) if pairs else None,
    }


def _reference_change(pairs: Sequence[Mapping[str, Any]], reference_by_key: Mapping[tuple, dict],
                      *, prediction_field: str, reference_field: str,
                      resolved_labels: Sequence[str], available: bool = True) -> dict:
    if not available:
        return {
            "available": False, "reason": "prediction_capability_unavailable",
            "jointly_resolved_rows": None, "title_matches_jointly_resolved": None,
            "comment_matches_jointly_resolved": None, "closer_to_reference": None,
            "farther_from_reference": None,
            "title_agreement_jointly_resolved": None,
            "comment_agreement_jointly_resolved": None,
        }
    counts = Counter()
    for pair in pairs:
        reference = reference_by_key[_key(pair)][reference_field]
        if reference not in resolved_labels:
            counts["reference_uncertain_rows"] += 1
            continue
        counts["resolved_reference_rows"] += 1
        title = pair["title_prediction"][prediction_field]
        comment = pair["comment_prediction"][prediction_field]
        title_resolved = title in resolved_labels
        comment_resolved = comment in resolved_labels
        if title_resolved and comment_resolved:
            counts["jointly_resolved_rows"] += 1
            title_match, comment_match = title == reference, comment == reference
            counts["title_matches_jointly_resolved"] += title_match
            counts["comment_matches_jointly_resolved"] += comment_match
            if title_match and not comment_match:
                counts["closer_to_reference"] += 1
            elif comment_match and not title_match:
                counts["farther_from_reference"] += 1
            else:
                counts["unchanged_reference_match_status"] += 1
        elif title_resolved:
            counts["comment_uncertain_title_resolved"] += 1
            counts["newly_resolved_title_matches_reference"] += title == reference
        elif comment_resolved:
            counts["comment_resolved_title_uncertain"] += 1
            counts["title_uncertain_comment_matches_reference"] += comment == reference
        else:
            counts["both_uncertain"] += 1
    names = (
        "reference_uncertain_rows", "resolved_reference_rows", "jointly_resolved_rows",
        "title_matches_jointly_resolved", "comment_matches_jointly_resolved",
        "closer_to_reference", "farther_from_reference", "unchanged_reference_match_status",
        "comment_uncertain_title_resolved", "newly_resolved_title_matches_reference",
        "comment_resolved_title_uncertain", "title_uncertain_comment_matches_reference",
        "both_uncertain",
    )
    result = {name: counts[name] for name in names}
    result["available"] = True
    denominator = counts["jointly_resolved_rows"]
    for mode in ("title", "comment"):
        result[f"{mode}_agreement_jointly_resolved"] = (
            counts[f"{mode}_matches_jointly_resolved"] / denominator if denominator else None)
    result["interpretation"] = "closer/farther 仅指共同确定标签中与主观参考的一致性变化；不是准确率或真实性判断。"
    return result


def compare_context_pair(title_predictions: str | os.PathLike[str],
                         comment_predictions: str | os.PathLike[str], *,
                         reference_path: str | os.PathLike[str] | None = None,
                         expected_rows: int | None = None,
                         allow_partial: bool = False) -> tuple[dict, list[dict]]:
    """Validate one model/revision and pair by keys, without depending on order.

    Unequal key sets require explicit ``allow_partial``; all transition and
    reference-change metrics then use only the shared keys. Per-mode reference
    summaries still include every reference row, exposing coverage differences.
    """
    if expected_rows is not None and (isinstance(expected_rows, bool)
                                      or not isinstance(expected_rows, int) or expected_rows < 1):
        raise ValueError("expected_rows 必须为正整数")
    title_rows, title_identity = _load_predictions(title_predictions, "title")
    comment_rows, comment_identity = _load_predictions(comment_predictions, "comment")
    if title_identity != comment_identity:
        raise ValueError("两组模型、revision、prompt_version 或推理配置不一致")
    title_by_key = {_key(row): row for row in title_rows}
    comment_by_key = {_key(row): row for row in comment_rows}
    title_keys, comment_keys = set(title_by_key), set(comment_by_key)
    shared = title_keys & comment_keys
    if title_keys != comment_keys and not allow_partial:
        raise ValueError("两组键集合不一致；若需比较交集并报告缺失，显式使用 allow_partial")
    if not shared:
        raise ValueError("两组没有可配对的键")
    pairs = []
    for title in title_rows:
        key = _key(title)
        if key not in shared:
            continue
        comment = comment_by_key[key]
        if title["comment"] != comment["comment"]:
            raise ValueError(f"配对评论正文不一致: {key}")
        pairs.append({
            **{field: title[field] for field in (*KEY_FIELDS, "topic", "comment")},
            "prediction_capabilities": dict(title_identity[3]),
            "title_prediction": {field: title[field] for field in (
                "sentiment_pred", "sarcasm_pred", "context_sufficient")},
            "comment_prediction": {field: comment[field] for field in (
                "sentiment_pred", "sarcasm_pred", "context_sufficient")},
            "sentiment_changed": title["sentiment_pred"] != comment["sentiment_pred"],
            "sarcasm_changed": (title["sarcasm_pred"] != comment["sarcasm_pred"]
                                  if title_identity[3]["sarcasm"] else None),
            "context_sufficient_changed": (
                title["context_sufficient"] != comment["context_sufficient"]
                if title_identity[3]["context_sufficient"] else None),
        })
    reference_report = None
    if reference_path is not None:
        # Reuse the subjective-reference schema and content checks, including
        # refusal to read gold_* as a replacement for subjective fields.
        title_reference, title_compared = compare_reference(
            reference_path, predictions_path=title_predictions, model=title_identity[0])
        comment_reference, _ = compare_reference(
            reference_path, predictions_path=comment_predictions, model=title_identity[0])
        reference_count = title_reference["sentiment"]["reference_count"]
        if expected_rows is not None and expected_rows != reference_count:
            raise ValueError("expected_rows 与参考文件条数不一致")
        expected_rows = reference_count
        reference_by_key = {_key(row): row for row in title_compared}
        for pair in pairs:
            reference = reference_by_key[_key(pair)]
            pair["reference_sentiment"] = reference["reference_sentiment"]
            pair["reference_sarcasm"] = reference["reference_sarcasm"]
        unavailable_reference = {
            "available": False, "reason": "prediction_capability_unavailable",
            "n": None, "resolved_reference_count": None,
            "coverage": None, "agreement_rate": None,
        }
        reference_report = {
            "kind": "subjective_not_gold",
            "reference_rows": reference_count,
            "paired_reference_rows": len(pairs),
            "source_count": len(title_reference["reference_sources"]),
            "title": {
                "sentiment": title_reference["sentiment"],
                "sarcasm": (title_reference["sarcasm"]
                             if title_identity[3]["sarcasm"] else dict(unavailable_reference)),
                "by_reference_sarcasm": (title_reference["by_reference_sarcasm"]
                                            if title_identity[3]["sarcasm"] else None),
            },
            "comment": {
                "sentiment": comment_reference["sentiment"],
                "sarcasm": (comment_reference["sarcasm"]
                             if title_identity[3]["sarcasm"] else dict(unavailable_reference)),
                "by_reference_sarcasm": (comment_reference["by_reference_sarcasm"]
                                            if title_identity[3]["sarcasm"] else None),
            },
            "sentiment_change_on_shared_keys": _reference_change(
                pairs, reference_by_key, prediction_field="sentiment_pred",
                reference_field="reference_sentiment", resolved_labels=SENTIMENT_LABELS[:-1]),
            "sarcasm_change_on_shared_keys": _reference_change(
                pairs, reference_by_key, prediction_field="sarcasm_pred",
                reference_field="reference_sarcasm", resolved_labels=("yes", "no"),
                available=title_identity[3]["sarcasm"]),
        }
    union_count = len(title_keys | comment_keys)
    if expected_rows is not None and union_count > expected_rows:
        raise ValueError("预测键总数超过 expected_rows")
    context_matrix = None
    if title_identity[3]["context_sufficient"]:
        context_matrix = {"false_to_false": 0, "false_to_true": 0,
                          "true_to_false": 0, "true_to_true": 0}
        for pair in pairs:
            before = str(pair["comment_prediction"]["context_sufficient"]).lower()
            after = str(pair["title_prediction"]["context_sufficient"]).lower()
            context_matrix[f"{before}_to_{after}"] += 1
    report = {
        "schema_version": 1, "interpretation": INTERPRETATION,
        "model": title_identity[0], "model_revision": title_identity[1],
        "prompt_version": title_identity[2],
        "prediction_capabilities": dict(title_identity[3]),
        "generation": (
            dict(zip(RUN_FIELDS, title_identity[4])) if title_identity[4] is not None else None),
        "coverage": {
            "title_rows": len(title_rows), "comment_rows": len(comment_rows),
            "paired_rows": len(pairs), "union_rows": union_count,
            "title_only_rows": len(title_keys - comment_keys),
            "comment_only_rows": len(comment_keys - title_keys),
            "paired_key_sets_equal": title_keys == comment_keys,
            "expected_rows": expected_rows,
            "paired_coverage": len(pairs) / expected_rows if expected_rows else None,
            "fully_covers_expected": len(pairs) == expected_rows if expected_rows else None,
            "partial_pairing_requested": bool(allow_partial),
        },
        "all_available_by_mode": {
            "title": _mode_summary(title_rows), "comment": _mode_summary(comment_rows)},
        "shared_keys_by_mode": {
            "title": _mode_summary([title_by_key[_key(pair)] for pair in pairs]),
            "comment": _mode_summary([comment_by_key[_key(pair)] for pair in pairs])},
        "sentiment_transitions": _transitions(pairs, "sentiment_pred", SENTIMENT_LABELS),
        "sarcasm_transitions": _transitions(pairs, "sarcasm_pred", SARCASM_LABELS),
        "context_sufficient_transitions": {
            "available": title_identity[3]["context_sufficient"],
            **({"direction": "comment_only_to_title", "counts": context_matrix}
               if context_matrix is not None else
               {"reason": "prediction_capability_unavailable", "counts": None}),
        },
        "reference": reference_report,
    }
    return report, pairs


def _rate(value: float | None) -> str:
    return f"{value:.1%}" if value is not None else "无可比较标签"


def write_context_comparison(report: dict, rows: list[dict],
                             output_dir: str | os.PathLike[str]) -> Path:
    """Write aggregate-only JSON/Markdown and private row details to a new dir."""
    coverage = report["coverage"]
    lines = [
        "# 标题语境配对比较", "", report["interpretation"], "",
        f"模型：{report['model']}；revision：{report['model_revision']}。", "",
        f"标题组 {coverage['title_rows']} 条；纯评论组 {coverage['comment_rows']} 条；配对 {coverage['paired_rows']} 条。",
        f"仅标题组有 {coverage['title_only_rows']} 条；仅纯评论组有 {coverage['comment_only_rows']} 条。",
        (f"预期 {coverage['expected_rows']} 条；配对覆盖率 {_rate(coverage['paired_coverage'])}。"
         if coverage["expected_rows"] is not None else "未提供完整输入清单或预期条数，不能由两组相同的键推断全量覆盖。"),
        "", "以下两组分布均使用同一批配对键；所有可用记录的分布另见 comparison.json。", "",
        "| 模式 | 配对条数 | 情感 uncertain | 反讽 uncertain | 自报语境充分 |",
        "| --- | ---: | ---: | ---: | ---: |",
    ]
    def available_value(summary: Mapping[str, Any], field: str, formatter) -> str:
        if not summary.get("capabilities", {}).get(field, True):
            return "未建模"
        return formatter()

    for mode, name in (("title", "标题 + 评论"), ("comment", "仅评论")):
        summary = report["shared_keys_by_mode"][mode]
        sentiment_uncertain = _rate(summary["sentiment_uncertain_rate"])
        sarcasm_uncertain = available_value(
            summary, "sarcasm", lambda: _rate(summary["sarcasm_uncertain_rate"]))
        context_sufficient = available_value(
            summary, "context_sufficient", lambda: _rate(summary["context_sufficient_rate"]))
        lines.append(f"| {name} | {summary['rows']} | {sentiment_uncertain} | "
                     f"{sarcasm_uncertain} | {context_sufficient} |")
    changes = f"加入标题后，情感标签变化 {report['sentiment_transitions']['changed_count']} 条"
    if report["prediction_capabilities"]["sarcasm"]:
        changes += f"，反讽标签变化 {report['sarcasm_transitions']['changed_count']} 条。"
    else:
        changes += "；反讽未建模。"
    lines += ["", changes]
    if report["prediction_capabilities"]["context_sufficient"]:
        lines.append("语境充分是模型的自报判断，不证明视频或对话语境已经完整。")
    else:
        lines.append("表中标为未建模的能力不作预测统计。")
    lines.append("")
    reference = report["reference"]
    if reference is not None:
        lines += ["| 主观参考对照 | 标题组有效标签 / 参考确定标签 | 标题组一致率 | 纯评论组有效标签 / 参考确定标签 | 纯评论组一致率 |",
                  "| --- | ---: | ---: | ---: | ---: |"]
        for field, name in (("sentiment", "情感"), ("sarcasm", "反讽")):
            title, comment = reference["title"][field], reference["comment"][field]
            if not title.get("available", True):
                lines.append(f"| {name} | 未建模 | 未建模 | 未建模 | 未建模 |")
            else:
                lines.append(f"| {name} | {title['n']} / {title['resolved_reference_count']} | {_rate(title['agreement_rate'])} | "
                             f"{comment['n']} / {comment['resolved_reference_count']} | {_rate(comment['agreement_rate'])} |")
        lines += ["", "上述各组有效标签覆盖不同，不能直接把一致率差值称作效果提升。", "",
                  "| 两组共同确定的配对标签 | 条数 | 加标题后更符合参考 | 加标题后更不符合参考 |",
                  "| --- | ---: | ---: | ---: |"]
        for field, name in (("sentiment", "情感"), ("sarcasm", "反讽")):
            change = reference[f"{field}_change_on_shared_keys"]
            if not change.get("available", True):
                lines.append(f"| {name} | 未建模 | 未建模 | 未建模 |")
            else:
                lines.append(f"| {name} | {change['jointly_resolved_rows']} | {change['closer_to_reference']} | {change['farther_from_reference']} |")
        lines += ["", "确定标签与 uncertain 之间的变化单独记录在 JSON 中；参考反讽 uncertain 不参与反讽二分类一致性。",
                  "这些是与一次主观判断的描述性一致性，不是金标准确率，也不是总体表现估计。", ""]
    lines += ["完整转移矩阵和覆盖率见 comparison.json；逐条内容只保存在本输出目录的 paired-rows.jsonl 和 disagreements.jsonl。", ""]
    disagreements = [row for row in rows if any(row[field] for field in (
        "sentiment_changed", "sarcasm_changed", "context_sufficient_changed"))]
    return _write_bundle(output_dir, {
        "comparison.json": json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n",
        "comparison.md": "\n".join(lines),
        "paired-rows.jsonl": _jsonl(rows), "disagreements.jsonl": _jsonl(disagreements),
    })


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="比较同一模型的标题/纯评论配对预测（非金标）")
    parser.add_argument("--title-predictions", required=True)
    parser.add_argument("--comment-predictions", required=True)
    parser.add_argument("--reference", default=None, help="可选 Codex 主观意见 JSONL/CSV")
    parser.add_argument("--expected-rows", type=int, default=None)
    parser.add_argument("--allow-partial", action="store_true", help="允许不同键集合，仅用交集做配对比较")
    parser.add_argument("--output-dir", required=True, help="必须是不存在的新目录；逐条内容仅写入该目录")
    args = parser.parse_args(argv)
    try:
        report, rows = compare_context_pair(
            args.title_predictions, args.comment_predictions, reference_path=args.reference,
            expected_rows=args.expected_rows, allow_partial=args.allow_partial)
        output = write_context_comparison(report, rows, args.output_dir)
    except (ValueError, OSError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2
    coverage = report["coverage"]
    print(f"已比较 {coverage['paired_rows']} 条配对记录；不是金标准确率。")
    print(f"结果：{output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
