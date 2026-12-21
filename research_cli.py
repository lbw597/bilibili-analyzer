"""研究 CLI：抽样、双标一致性、切分泄漏审计与模型评测。

该入口只读已有运行目录中的评论和标题，研究文件默认写入
research_private/（已加入 .gitignore）。模型下载、人工标注和付费 API
调用都在 CLI 之外完成。
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import csv
from pathlib import Path
import tempfile

from json_utils import atomic_write_json


def _write_report(report: dict, output: str | None, default_base: str) -> str:
    path = output or os.path.splitext(default_base)[0] + ".evaluation.json"
    atomic_write_json(path, report)
    return path


def _write_jsonl(path: Path, records: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8", newline="") as handle:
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


def _cmd_sample(args: argparse.Namespace) -> int:
    from research_sampling import create_annotation_manifest

    records, paths = create_annotation_manifest(
        args.run_dirs,
        output_dir=args.output,
        per_video=args.per_video,
        total=args.total,
        seed=args.seed,
        deduplicate=not args.keep_duplicates,
    )
    print(f"已生成 {len(records)} 条标注清单")
    print(f"JSONL: {paths[0]}")
    print(f"CSV:   {paths[1]}")
    return 0


def _cmd_validate(args: argparse.Namespace) -> int:
    from research_sampling import read_annotation_records

    records = read_annotation_records(args.annotations)
    print(f"标注文件有效：{len(records)} 条")
    return 0


def _load_prediction_records(path: str) -> list[dict]:
    source = Path(path)
    if not source.is_file():
        raise ValueError(f"预测文件不存在: {path}")
    if source.suffix.lower() == ".csv":
        with source.open("r", encoding="utf-8-sig", newline="") as handle:
            return [dict(row) for row in csv.DictReader(handle)]
    rows = []
    with source.open("r", encoding="utf-8-sig") as handle:
        for line_no, line in enumerate(handle, 1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise ValueError(f"预测文件第 {line_no} 行 JSON 无效: {exc.msg}") from exc
            if not isinstance(row, dict):
                raise ValueError(f"预测文件第 {line_no} 行必须为对象")
            rows.append(row)
    return rows


def _cmd_agreement(args: argparse.Namespace) -> int:
    from research_agreement import compare_annotations, write_arbitration_table

    if not args.basename or Path(args.basename).name != args.basename:
        raise ValueError("basename 只能为文件名")
    output_dir = Path(args.output_dir)
    output_paths = [output_dir / f"{args.basename}.jsonl",
                    output_dir / f"{args.basename}.csv", output_dir / "agreement.json"]
    existing = [str(path) for path in output_paths if path.exists()]
    if existing:
        raise ValueError(f"仲裁输出已存在，避免覆盖人工结果: {existing}")
    result = compare_annotations(args.rater_a, args.rater_b)
    jsonl_path, csv_path = write_arbitration_table(
        result["arbitration_rows"], output_dir, basename=args.basename)
    report = {key: value for key, value in result.items() if key != "arbitration_rows"}
    report["arbitration_files"] = {"jsonl": str(jsonl_path), "csv": str(csv_path)}
    report_path = output_dir / "agreement.json"
    atomic_write_json(str(report_path), report)
    print(f"双标对齐 {result['matched_records']} 条；分歧 {len(result['disagreements'])} 项；未决 {len(result['unresolved'])} 项")
    print(f"报告: {report_path}")
    print(f"仲裁表: {jsonl_path} / {csv_path}")
    return 0


def _cmd_finalize(args: argparse.Namespace) -> int:
    from research_finalize import finalize_annotations

    output, included = finalize_annotations(args.annotations, args.arbitration, args.output)
    print(f"金标已定稿: {output}（纳入 {included} 条；excluded 记录保留在文件中）")
    return 0


def _cmd_compare_reference(args: argparse.Namespace) -> int:
    from research_reference import compare_reference, write_comparison

    report, records = compare_reference(
        args.reference, predictions_path=args.predictions, model=args.model,
        reference_sentiment_field=args.reference_sentiment_field,
        reference_sarcasm_field=args.reference_sarcasm_field,
        reference_confidence_field=args.reference_confidence_field,
        sentiment_field=args.sentiment_field, sarcasm_field=args.sarcasm_field,
        confidence_threshold=args.confidence_threshold,
    )
    output = write_comparison(report, records, args.output_dir)
    sentiment = report["sentiment"]
    print(f"主观参考对照已写入 {output}（{sentiment['matched_count']}/{sentiment['n']} 个有标签预测同标签）")
    print(f"声明：不是金标准确率；预测覆盖 {sentiment['n']}/{sentiment['reference_count']} 条。")
    return 0


def _cmd_export_context(args: argparse.Namespace) -> int:
    from research_reference import export_context_requests

    output = export_context_requests(args.annotations, args.output_dir,
                                     context_mode=args.context_mode,
                                     batch_size=args.batch_size)
    print(f"已导出 {args.context_mode} 上下文模型输入：{output}；未执行模型推理。")
    return 0


def _cmd_split(args: argparse.Namespace) -> int:
    from research_sampling import read_annotation_records
    from research_split import audit_duplicate_leakage, split_records

    rows = read_annotation_records(args.annotations)
    splits = split_records(
        rows, proportions=(args.train, args.validation, args.test),
        seed=args.seed, require_nonempty=not args.allow_empty)
    audit = audit_duplicate_leakage(splits)
    output_dir = Path(args.output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    paths = {name: output_dir / f"{name}.jsonl" for name in splits}
    existing = [str(path) for path in paths.values() if path.exists()]
    if existing:
        raise ValueError(f"输出已存在，避免覆盖人工标注: {existing}")
    for name, records in splits.items():
        _write_jsonl(paths[name], records)
    audit_path = output_dir / "leakage-audit.json"
    atomic_write_json(str(audit_path), audit)
    print(f"切分完成：train={len(splits['train'])}, validation={len(splits['validation'])}, test={len(splits['test'])}")
    print(f"重复文本跨集合簇数: {audit['leaked_cluster_count']}；审计: {audit_path}")
    return 0 if audit["ok"] else 1


def _cmd_evaluate_predictions(args: argparse.Namespace) -> int:
    from research_evaluation import evaluate_prediction_rows, load_annotations

    annotations = load_annotations(args.annotations)
    predictions = _load_prediction_records(args.predictions)
    by_key = {}
    for index, row in enumerate(predictions, 1):
        try:
            key = (str(row["run_id"]), int(row["aid"]), int(row["rpid"]))
        except (KeyError, TypeError, ValueError) as exc:
            raise ValueError(f"预测第 {index} 行缺少有效 run_id/aid/rpid") from exc
        if key in by_key:
            raise ValueError(f"预测文件包含重复键: {key}")
        by_key[key] = row
    aligned, missing = [], []
    for annotation in annotations:
        key = (str(annotation["run_id"]), int(annotation["aid"]), int(annotation["rpid"]))
        prediction = by_key.get(key)
        if prediction is None:
            missing.append(key)
            continue
        for field in ("topic", "comment"):
            if field in prediction and str(prediction[field]).strip() != str(annotation[field]).strip():
                raise ValueError(f"预测与标注 {field} 不一致: {key}")
        aligned.append({**prediction, **annotation})
    if not aligned:
        raise ValueError("预测文件没有与标注键对齐的记录")
    report = evaluate_prediction_rows(
        aligned, sentiment_field=args.sentiment_field, sarcasm_field=args.sarcasm_field,
        sarcasm_score_field=args.sarcasm_score_field, bootstrap=args.bootstrap, seed=args.seed)
    report.update({"model": args.model, "annotations": len(annotations),
                   "predictions": len(predictions), "aligned": len(aligned),
                   "missing_prediction_keys": [list(key) for key in missing]})
    path = _write_report(report, args.output, args.predictions)
    print(f"外部预测评测：{path}（对齐 {len(aligned)}/{len(annotations)} 条；模型 {args.model}）")
    macro_f1 = report["sentiment"].get("macro_f1")
    print(f"  sentiment macro_f1={macro_f1 if macro_f1 is not None else 'unavailable'}")
    return 0


def _cmd_evaluate(args: argparse.Namespace) -> int:
    from research_evaluation import evaluate, load_annotations

    annotations = load_annotations(args.annotations)
    report = evaluate(
        annotations,
        args.run_dir,
        llm_model=args.llm_model or "deepseek-chat",
        bootstrap=args.bootstrap,
        seed=args.seed,
    )
    path = _write_report(report, args.output, args.annotations)
    print(f"评测完成：{path}")
    for name, result in report.get("models", {}).items():
        metric = (result.get("sentiment") or {}).get("macro_f1")
        print(f"  {name}: macro_f1={metric if metric is not None else 'unavailable'}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="B站评论研究抽样与基线评测")
    sub = parser.add_subparsers(dest="command", required=True)

    sample = sub.add_parser("sample", help="从运行目录生成稳定的人工标注清单")
    sample.add_argument("run_dirs", nargs="+", help="一次或多次采集运行目录")
    sample.add_argument("--output", default="research_private", help="清单输出目录")
    sample.add_argument("--per-video", type=int, default=50, help="每个视频最多抽样条数")
    sample.add_argument("--total", type=int, default=None, help="全局最多抽样条数")
    sample.add_argument("--seed", type=int, default=42)
    sample.add_argument("--keep-duplicates", action="store_true", help="保留相同文本的重复评论")
    sample.set_defaults(handler=_cmd_sample)

    validate = sub.add_parser("validate", help="校验人工标注 JSONL 或 CSV")
    validate.add_argument("annotations")
    validate.set_defaults(handler=_cmd_validate)

    evaluate = sub.add_parser("evaluate", help="评估词典和已有 LLM 基线")
    evaluate.add_argument("annotations")
    evaluate.add_argument("--run-dir", required=True, nargs="+", help="与标注记录对应的一个或多个运行目录")
    evaluate.add_argument("--llm-model", default=None, help="已有 llm_sentiment 标签的模型名")
    evaluate.add_argument("--bootstrap", type=int, default=0, help="按 aid 分组 bootstrap 次数，0 表示不计算")
    evaluate.add_argument("--seed", type=int, default=42)
    evaluate.add_argument("--output", default=None, help="评测 JSON 输出路径")
    evaluate.set_defaults(handler=_cmd_evaluate)

    agreement = sub.add_parser("agreement", help="计算双标一致性并导出仲裁表")
    agreement.add_argument("rater_a")
    agreement.add_argument("rater_b")
    agreement.add_argument("--output-dir", default="research_private/agreement")
    agreement.add_argument("--basename", default="arbitration")
    agreement.set_defaults(handler=_cmd_agreement)

    finalize = sub.add_parser("finalize", help="把已裁决仲裁表合并为最终金标")
    finalize.add_argument("annotations", help="原始标注清单 JSONL/CSV")
    finalize.add_argument("arbitration", help="agreement 命令生成并已人工补完的仲裁表")
    finalize.add_argument("output", help="新的最终金标 .jsonl 或 .csv 路径；已存在时拒绝覆盖")
    finalize.set_defaults(handler=_cmd_finalize)

    reference = sub.add_parser("compare-reference", help="与明确声明来源的主观意见作描述性对照，不使用金标字段")
    reference.add_argument("reference", help="含 codex_sentiment/codex_sarcasm/judgement_source 的主观意见 JSONL/CSV")
    reference.add_argument("--predictions", default=None, help="外部预测 JSONL/CSV；省略时运行本地词典")
    reference.add_argument("--model", default=None)
    reference.add_argument("--reference-sentiment-field", default="codex_sentiment")
    reference.add_argument("--reference-sarcasm-field", default="codex_sarcasm")
    reference.add_argument("--reference-confidence-field", default="codex_confidence")
    reference.add_argument("--sentiment-field", default="sentiment_pred")
    reference.add_argument("--sarcasm-field", default="sarcasm_pred")
    reference.add_argument("--confidence-threshold", type=float, default=0.5)
    reference.add_argument("--output-dir", default="research_private/reference-comparison")
    reference.set_defaults(handler=_cmd_compare_reference)

    context = sub.add_parser("export-context", help="导出带视频标题的模型请求；可在独立环境运行")
    context.add_argument("annotations", help="含 run_id/aid/rpid/topic/comment 的 JSONL/CSV")
    context.add_argument("--output-dir", required=True, help="必须是新的输出目录，不会覆盖现有结果")
    context.add_argument("--context-mode", choices=("title", "comment"), default="title",
                         help="title 包含视频标题；comment 用于配对消融对照")
    context.add_argument("--batch-size", type=int, default=20)
    context.set_defaults(handler=_cmd_export_context)

    split = sub.add_parser("split", help="按 aid 分组切分并审计重复文本泄漏")
    split.add_argument("annotations")
    split.add_argument("--output-dir", default="research_private/splits")
    split.add_argument("--train", type=float, default=0.70)
    split.add_argument("--validation", type=float, default=0.15)
    split.add_argument("--test", type=float, default=0.15)
    split.add_argument("--seed", type=int, default=42)
    split.add_argument("--allow-empty", action="store_true", help="少于三个 aid 时允许空集合")
    split.set_defaults(handler=_cmd_split)

    external = sub.add_parser("evaluate-predictions", help="按人工标注键评估外部模型预测")
    external.add_argument("annotations")
    external.add_argument("predictions", help="JSONL 或 CSV，含 run_id/aid/rpid 与预测字段")
    external.add_argument("--model", default="external-model")
    external.add_argument("--sentiment-field", default="sentiment_pred")
    external.add_argument("--sarcasm-field", default="sarcasm_pred")
    external.add_argument("--sarcasm-score-field", default="sarcasm_score")
    external.add_argument("--bootstrap", type=int, default=0)
    external.add_argument("--seed", type=int, default=42)
    external.add_argument("--output", default=None)
    external.set_defaults(handler=_cmd_evaluate_predictions)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        return args.handler(args)
    except (ValueError, OSError, json.JSONDecodeError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
