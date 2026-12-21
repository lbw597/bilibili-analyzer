"""Run a pinned Chinese Weibo sentiment classifier on paired requests.

The model predicts positive/neutral/negative. It does not assess sarcasm or whether
context is sufficient; low confidence is reported as "uncertain".
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence
from uuid import uuid4

import research_context_llm as request_format

DEFAULT_MODEL = "senlou/weibo-sentiment-chinese-bert"
DEFAULT_REVISION = "ded2418225560cea381d14e5a7dbf087c90c641d"
ADAPTER_VERSION = 1
UNKNOWN_LABEL = "uncertain"
SENTIMENT_LABELS = frozenset(("positive", "neutral", "negative", UNKNOWN_LABEL))


class ClassifierInferenceError(ValueError):
    """Invalid requests, classifier output, or model configuration."""


def _pinned_revision(value: str) -> str:
    if not isinstance(value, str) or not re.fullmatch(r"[0-9a-fA-F]{40}", value):
        raise ClassifierInferenceError("revision 必须是 40 位 Git commit SHA")
    return value.lower()


def _class_mapping(id2label: Mapping[Any, Any]) -> dict[int, str]:
    """Resolve class names without relying on their numeric order."""
    mapping: dict[int, str] = {}
    for raw_id, raw_label in id2label.items():
        try:
            index = int(raw_id)
        except (TypeError, ValueError) as exc:
            raise ClassifierInferenceError("模型 id2label 的键必须是类别编号") from exc
        if isinstance(raw_id, bool) or index < 0 or index in mapping:
            raise ClassifierInferenceError("模型 id2label 类别编号无效或重复")
        label = str(raw_label).casefold()
        if "negative" in label or "负" in label:
            polarity = "negative"
        elif "neutral" in label or "中性" in label:
            polarity = "neutral"
        elif "positive" in label or "正" in label:
            polarity = "positive"
        else:
            raise ClassifierInferenceError(f"模型类别无法映射为正向或负向: {raw_label}")
        if polarity in mapping.values():
            raise ClassifierInferenceError("模型 id2label 类别重复")
        mapping[index] = polarity
    if (not {"negative", "positive"}.issubset(set(mapping.values()))
            or set(mapping.values()) not in ({"negative", "positive"},
                                              {"negative", "neutral", "positive"})):
        raise ClassifierInferenceError("模型必须包含正向、负向，可选中性类别")
    return mapping


def _validate_probabilities(raw: Any, count: int, classes: Sequence[str]) -> list[dict[str, float]]:
    if not isinstance(raw, (list, tuple)) or len(raw) != count:
        raise ClassifierInferenceError("分类器概率数量与输入数量不一致")
    result = []
    for position, item in enumerate(raw, 1):
        if not isinstance(item, Mapping) or set(item) != set(classes):
            raise ClassifierInferenceError(f"第 {position} 条概率类别必须与模型 id2label 一致")
        values = {}
        for label in classes:
            value = item[label]
            if isinstance(value, bool):
                raise ClassifierInferenceError(f"第 {position} 条概率不是有效数值")
            try:
                probability = float(value)
            except (TypeError, ValueError) as exc:
                raise ClassifierInferenceError(f"第 {position} 条概率不是有效数值") from exc
            if not math.isfinite(probability) or not 0 <= probability <= 1:
                raise ClassifierInferenceError(f"第 {position} 条概率必须在 0 到 1 之间")
            values[label] = probability
        if not math.isclose(sum(values.values()), 1.0, rel_tol=1e-5, abs_tol=1e-5):
            raise ClassifierInferenceError(f"第 {position} 条类别概率之和必须为 1")
        result.append(values)
    return result


def _sentiment(probabilities: Mapping[str, float], *, min_confidence: float) -> tuple[str, float]:
    label = max(probabilities, key=probabilities.__getitem__)
    confidence = probabilities[label]
    return (label if confidence >= min_confidence else UNKNOWN_LABEL), confidence


def _token_metrics(backend: Any, texts: Sequence[str], *, max_length: int) -> list[dict[str, Any]]:
    counter = getattr(backend, "token_lengths", None)
    if not callable(counter):
        raise ClassifierInferenceError("backend 必须提供 token_lengths(texts) 以记录模型截断")
    try:
        lengths = counter(list(texts))
    except Exception as exc:
        raise ClassifierInferenceError(f"无法计算分类器输入 token 数: {exc}") from exc
    if not isinstance(lengths, (list, tuple)) or len(lengths) != len(texts):
        raise ClassifierInferenceError("token_lengths 返回数量与输入数量不一致")
    result = []
    for position, value in enumerate(lengths, 1):
        if isinstance(value, bool) or not isinstance(value, int) or value < 2:
            raise ClassifierInferenceError(f"第 {position} 条 token 数必须包含特殊 token")
        result.append({
            "model_input_tokens_before_truncation": value,
            "model_input_tokens_used": min(value, max_length),
            "model_input_tokens_dropped": max(0, value - max_length),
            "model_input_truncated": value > max_length,
        })
    return result


def _make_backend(model_id: str, revision: str, *, device: str, threads: int) -> tuple[Any, dict]:
    try:
        import torch
        import transformers
        from transformers import AutoModelForSequenceClassification, AutoTokenizer
    except ImportError as exc:
        raise ClassifierInferenceError(
            "请在独立环境安装 PyTorch 与 Transformers 后重试") from exc
    if device not in ("auto", "cpu", "cuda"):
        raise ClassifierInferenceError("device 必须为 auto、cpu 或 cuda")
    if isinstance(threads, bool) or not isinstance(threads, int) or threads < 1:
        raise ClassifierInferenceError("threads 必须为正整数")
    torch.set_num_threads(threads)
    selected_device = ("cuda" if device == "auto" and torch.cuda.is_available()
                       else "cpu" if device == "auto" else device)
    if selected_device == "cuda" and not torch.cuda.is_available():
        raise ClassifierInferenceError("请求 CUDA 推理，但未检测到可用 CUDA 设备")
    tokenizer = AutoTokenizer.from_pretrained(
        model_id, revision=revision, trust_remote_code=False)
    model = AutoModelForSequenceClassification.from_pretrained(
        model_id, revision=revision, trust_remote_code=False, use_safetensors=True)
    labels = _class_mapping(model.config.id2label)
    if int(model.config.num_labels) != len(labels):
        raise ClassifierInferenceError("载入模型 num_labels 与 id2label 不一致")
    model.to(selected_device)
    model.eval()

    class Backend:
        classes = tuple(labels[index] for index in sorted(labels))
        max_length = 512
        truncation_side = tokenizer.truncation_side

        def token_lengths(self, texts: Sequence[str]) -> list[int]:
            return [len(tokenizer.encode(text, add_special_tokens=True, truncation=False))
                    for text in texts]

        def predict_proba(self, texts: Sequence[str]) -> list[dict[str, float]]:
            encoded = tokenizer(list(texts), padding=True, truncation=True,
                                max_length=self.max_length, return_tensors="pt")
            encoded = {name: value.to(selected_device) for name, value in encoded.items()}
            with torch.inference_mode():
                logits = model(**encoded).logits.float()
                probabilities = torch.softmax(logits, dim=-1).cpu().tolist()
            return [{polarity: float(row[index]) for index, polarity in labels.items()}
                    for row in probabilities]

    runtime = {"torch": torch.__version__, "transformers": transformers.__version__,
               "device": selected_device, "dtype": "torch.float32", "threads": threads,
               "max_input_tokens": 512, "truncation": True,
               "truncation_side": tokenizer.truncation_side,
               "id2label": {str(key): value for key, value in labels.items()}}
    if selected_device == "cuda":
        runtime["device_name"] = torch.cuda.get_device_name(0)
    return Backend(), runtime


def _input_text(row: Mapping[str, Any], context_mode: str) -> str:
    if context_mode == "comment":
        return str(row["comment"])
    return f"标题：{row['topic']}\n评论：{row['comment']}"


def _atomic_write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
    finally:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass


def _jsonl(rows: Sequence[Mapping[str, Any]]) -> str:
    return "".join(json.dumps(dict(row), ensure_ascii=False, allow_nan=False) + "\n"
                   for row in rows)


def run_context_pair(title_requests: str | os.PathLike[str],
                     comment_requests: str | os.PathLike[str],
                     output_dir: str | os.PathLike[str], *,
                     model_id: str = DEFAULT_MODEL, revision: str = DEFAULT_REVISION,
                     min_confidence: float = 0.60, batch_size: int = 32,
                     threads: int = 4, device: str = "auto",
                     max_batches: int | None = None, backend: Any | None = None) -> dict:
    """Run same fixed classifier on aligned title and comment-only request batches."""
    pinned = _pinned_revision(revision)
    if not isinstance(model_id, str) or not model_id.strip():
        raise ClassifierInferenceError("model_id 不能为空")
    if isinstance(min_confidence, bool) or not isinstance(min_confidence, (float, int)) or not math.isfinite(min_confidence) or not 0.5 <= min_confidence <= 1:
        raise ClassifierInferenceError("min_confidence 必须为 0.5 到 1 之间的数值")
    if isinstance(batch_size, bool) or not isinstance(batch_size, int) or batch_size < 1:
        raise ClassifierInferenceError("batch_size 必须为正整数")
    if isinstance(threads, bool) or not isinstance(threads, int) or threads < 1:
        raise ClassifierInferenceError("threads 必须为正整数")
    if device not in ("auto", "cpu", "cuda"):
        raise ClassifierInferenceError("device 必须为 auto、cpu 或 cuda")
    if max_batches is not None and (isinstance(max_batches, bool)
                                    or not isinstance(max_batches, int) or max_batches < 1):
        raise ClassifierInferenceError("max_batches 必须为正整数")
    title_batches, title_rows = request_format.load_context_requests(title_requests, "title")
    comment_batches, comment_rows = request_format.load_context_requests(comment_requests, "comment")
    title_keys = [request_format._key(row, index) for index, row in enumerate(title_rows, 1)]
    comment_keys = [request_format._key(row, index) for index, row in enumerate(comment_rows, 1)]
    if title_keys != comment_keys:
        raise ClassifierInferenceError("标题版与纯评论版的键或顺序不同")
    if any(a["comment"] != b["comment"] for a, b in zip(title_rows, comment_rows)):
        raise ClassifierInferenceError("标题版与纯评论版评论正文不同")
    if len(title_batches) != len(comment_batches):
        raise ClassifierInferenceError("标题版与纯评论版批次数不同")
    for title_batch, comment_batch in zip(title_batches, comment_batches):
        if (title_batch["batch_id"] != comment_batch["batch_id"]
                or len(title_batch["input_rows"]) != len(comment_batch["input_rows"])):
            raise ClassifierInferenceError("标题版与纯评论版 batch_id 或批次条数不同")
    selected = title_batches[:max_batches] if max_batches else title_batches
    destination = Path(output_dir).absolute()
    if destination.exists() or destination.is_symlink():
        raise ClassifierInferenceError(f"输出已存在，避免覆盖: {destination}")
    if backend is None:
        backend, runtime = _make_backend(model_id, pinned, device=device, threads=threads)
    else:
        runtime = {"device": "test-double", "dtype": "float32", "threads": threads}
    predict = getattr(backend, "predict_proba", None)
    if not callable(predict):
        raise ClassifierInferenceError("backend 必须提供 predict_proba(list[str]) 方法")
    classes = getattr(backend, "classes", None)
    if (not isinstance(classes, (tuple, list))
            or set(classes) not in ({"negative", "positive"},
                                   {"negative", "neutral", "positive"})
            or len(classes) != len(set(classes))):
        raise ClassifierInferenceError("backend.classes 必须列出模型的正负类别和可选中性类别")
    classes = tuple(classes)
    max_input_tokens = getattr(backend, "max_length", 512)
    if isinstance(max_input_tokens, bool) or not isinstance(max_input_tokens, int) or max_input_tokens < 2:
        raise ClassifierInferenceError("backend.max_length 必须为至少 2 的整数")
    truncation_side = getattr(backend, "truncation_side", "unknown")
    label_mapping = ("binary_low_confidence_to_uncertain" if len(classes) == 2
                     else "native_three_class_with_low_confidence_uncertain")
    destination.mkdir(parents=True, exist_ok=False)
    experiment_id = uuid4().hex
    started_at = datetime.now(timezone.utc).isoformat()
    started = time.perf_counter()
    complete: dict[str, list[dict]] = {}
    for mode, batches in (("title", selected), ("comment", comment_batches[:len(selected)])):
        prefix = "title" if mode == "title" else "comment-only"
        progress_path = destination / f"{prefix}.progress.jsonl"
        predictions: list[dict] = []
        for batch_no, batch in enumerate(batches, 1):
            rows = batch["input_rows"]
            print(f"{mode}: start batch {batch_no}/{len(batches)}; {len(rows)} rows", flush=True)
            for offset in range(0, len(rows), batch_size):
                chunk = rows[offset:offset + batch_size]
                texts = [_input_text(row, mode) for row in chunk]
                token_provenance = _token_metrics(
                    backend, texts, max_length=max_input_tokens)
                try:
                    probabilities = _validate_probabilities(predict(texts), len(texts), classes)
                except ClassifierInferenceError:
                    raise
                except Exception as exc:
                    raise ClassifierInferenceError(
                        f"本地分类器推理失败（{mode} 批次 {batch_no}）: {exc}") from exc
                for row, values, token_metrics in zip(chunk, probabilities, token_provenance):
                    sentiment, confidence = _sentiment(values, min_confidence=float(min_confidence))
                    predictions.append({
                        **row,
                        "sentiment_pred": sentiment,
                        "sarcasm_pred": None,
                        "confidence": confidence,
                        "class_probabilities": dict(values),
                        "context_sufficient": None,
                        "prediction_capabilities": {
                            "sentiment": True, "sarcasm": False,
                            "context_sufficient": False,
                        },
                        "label_mapping": label_mapping,
                        "min_confidence": float(min_confidence),
                        "context_mode": mode,
                        "model": model_id,
                        "model_revision": pinned,
                        "prompt_version": ADAPTER_VERSION,
                        "classifier_adapter_version": ADAPTER_VERSION,
                        "experiment_id": experiment_id,
                        "inference_device": runtime.get("device", "unknown"),
                        "inference_dtype": runtime.get("dtype", "unspecified"),
                        "inference_max_new_tokens": 1,
                        "generation_mode": "classifier_softmax",
                        **token_metrics,
                    })
            _atomic_write(progress_path, _jsonl(predictions))
            print(f"{mode}: batch {batch_no}/{len(batches)}; {len(predictions)} rows", flush=True)
        complete[mode] = predictions
        os.replace(progress_path, destination / f"{prefix}-predictions.jsonl")
    verified_default = model_id == DEFAULT_MODEL and pinned == DEFAULT_REVISION
    metadata = {
        "schema_version": 1, "model": model_id, "revision": pinned,
        "model_card_url": f"https://huggingface.co/{model_id}/blob/{pinned}/README.md",
        "license": ("Apache-2.0" if verified_default
                    else "not independently verified for this model/revision"),
        "training_domain": ("Chinese Weibo sentiment; model card says neutral examples were added by rules"
                            if verified_default else "not independently verified for this model/revision"),
        "model_class": f"{len(classes)}-class sequence classifier",
        "id2label": runtime.get("id2label",
                                  {str(index): label for index, label in enumerate(classes)}),
        "parameter_scale": ("102269955 float32 parameters; pinned model.safetensors is 409103316 bytes"
                             if verified_default else "not independently verified"),
        "experiment_id": experiment_id, "started_at_utc": started_at,
        "elapsed_seconds": time.perf_counter() - started, "runtime": runtime,
        "adapter_version": ADAPTER_VERSION, "min_confidence": float(min_confidence),
        "unknown_policy": {
            "binary": "max_softmax below threshold maps to uncertain",
            "three_class": "max_softmax below threshold maps to uncertain",
            "min_confidence": float(min_confidence),
        },
        "sarcasm_policy": "not modeled; emitted as null",
        "prediction_capabilities": {
            "sentiment": True, "sarcasm": False, "context_sufficient": False,
        },
        "context_sufficient_policy": "not modeled",
        "input_tokenization": {
            "max_length": max_input_tokens, "truncation": True,
            "truncation_side": truncation_side,
        },
        "requested_rows_per_mode": len(title_rows),
        "processed_rows_per_mode": {name: len(rows) for name, rows in complete.items()},
        "requested_batches_per_mode": len(title_batches),
        "processed_batches_per_mode": {"title": len(selected), "comment": len(selected)},
        "tokenization_stats": {
            mode: {
                "rows": len(predictions),
                "truncated_rows": sum(row["model_input_truncated"] for row in predictions),
                "tokens_dropped_total": sum(row["model_input_tokens_dropped"]
                                               for row in predictions),
                "maximum_tokens_before_truncation": max(
                    (row["model_input_tokens_before_truncation"] for row in predictions),
                    default=0),
            }
            for mode, predictions in complete.items()
        },
        "complete": all(len(complete.get(mode, [])) == len(title_rows)
                         for mode in ("title", "comment")),
        "context_fields": {"title": ["topic", "comment"], "comment": ["comment"]},
        "input_sha256": {
            "title": hashlib.sha256(Path(title_requests).read_bytes()).hexdigest(),
            "comment": hashlib.sha256(Path(comment_requests).read_bytes()).hexdigest(),
        },
        "interpretation": ("same local Chinese Weibo classifier in both conditions; outputs are"
                          " model opinions, not gold labels, and domain shift is expected"),
    }
    _atomic_write(destination / "metadata.json",
                  json.dumps(metadata, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    return metadata


def main(argv: Sequence[str] | None = None, *, backend: Any | None = None) -> int:
    parser = argparse.ArgumentParser(description="本地中文三分类器标题/评论配对情感基线")
    parser.add_argument("--title-requests", required=True, help="export-context 生成的 title requests.jsonl")
    parser.add_argument("--comment-requests", required=True, help="export-context 生成的 comment requests.jsonl")
    parser.add_argument("--output-dir", required=True, help="必须是一个新目录")
    parser.add_argument("--model", default=DEFAULT_MODEL)
    parser.add_argument("--revision", default=DEFAULT_REVISION, help="固定 40 位 Git commit SHA")
    parser.add_argument("--min-confidence", type=float, default=0.60,
                        help="max-softmax 低于此值时映射为 uncertain；范围 0.5–1")
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--device", choices=("auto", "cpu", "cuda"), default="auto")
    parser.add_argument("--max-batches", type=int, default=None,
                        help="限制两种模式各自运行的前 N 个批次")
    args = parser.parse_args(argv)
    try:
        metadata = run_context_pair(
            args.title_requests, args.comment_requests, args.output_dir,
            model_id=args.model, revision=args.revision,
            min_confidence=args.min_confidence, batch_size=args.batch_size,
            threads=args.threads, device=args.device, max_batches=args.max_batches,
            backend=backend)
    except (ValueError, OSError, RuntimeError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2
    print(f"配对推理完成：{metadata['processed_rows_per_mode']}；完整覆盖={metadata['complete']}")
    print(f"模型：{metadata['model']} revision={metadata['revision']}")
    print(f"结果：{args.output_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
