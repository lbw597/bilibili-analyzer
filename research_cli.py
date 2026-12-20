"""研究路线 CLI：生成标注清单、校验标注并评估现有基线。

该入口只读已有运行目录中的评论和标题，研究文件默认写入
research_private/（已加入 .gitignore）。模型下载、人工标注和付费 API
调用都在 CLI 之外完成。
"""
from __future__ import annotations

import argparse
import json
import os
import sys

from json_utils import atomic_write_json


def _write_report(report: dict, output: str | None, default_base: str) -> str:
    path = output or os.path.splitext(default_base)[0] + ".evaluation.json"
    atomic_write_json(path, report)
    return path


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
    from research_sampling import read_annotation_jsonl, validate_annotation_records

    records = read_annotation_jsonl(args.annotations)
    validate_annotation_records(records)
    print(f"标注文件有效：{len(records)} 条")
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

    validate = sub.add_parser("validate", help="校验人工标注 JSONL")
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
