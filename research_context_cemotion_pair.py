"""Local CEmotion binary-polarity ablation with and without a video title.

Title concatenation does not turn CEmotion into a contextual sarcasm model.
Its sigmoid score is uncalibrated, and there is no neutral class. Actual fitted
weights, vocabulary and source artifacts are fingerprinted before inference.
"""
from __future__ import annotations

import argparse
import hashlib
import importlib.metadata
import json
import os
import sys
import time
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence
from uuid import uuid4

from research_cemotion import CEmotionError, classify_score, model_version, predict_scores
from research_context_llm import _atomic_write, _jsonl, load_context_requests

ADAPTER_VERSION = 2
TITLE_TEMPLATE = "视频标题：{topic}\n评论：{comment}"
LABELS = ("negative", "positive")


def _digest(value: Any) -> str:
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False,
                                     separators=(",", ":"), allow_nan=False).encode("utf-8")).hexdigest()


def _file_hash(path: str | os.PathLike[str]) -> str:
    digest = hashlib.sha256()
    with Path(path).open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def _positive_int(name: str, value: Any) -> None:
    if isinstance(value, bool) or not isinstance(value, int) or value < 1:
        raise CEmotionError(f"{name} 必须为正整数")


def _key(row: Mapping[str, Any]) -> tuple[str, int, str]:
    return row["run_id"], row["aid"], row["rpid"]


def load_pair(title_requests: str | os.PathLike[str],
              comment_requests: str | os.PathLike[str]) -> list[dict]:
    """Require exact unique keys/text and align by keys, independent of order."""
    title_batches, titles = load_context_requests(title_requests, "title")
    comment_batches, comments = load_context_requests(comment_requests, "comment")
    if title_batches[0]["messages"][0] != comment_batches[0]["messages"][0]:
        raise CEmotionError("标题版与纯评论版 system prompt 不同")
    comment_by_key = {_key(row): row for row in comments}
    if {_key(row) for row in titles} != set(comment_by_key):
        raise CEmotionError("标题版与纯评论版键集合不同")
    if any(row["comment"] != comment_by_key[_key(row)]["comment"] for row in titles):
        raise CEmotionError("标题版与纯评论版评论正文不同")
    return titles


def render_input(row: Mapping[str, Any], context_mode: str) -> str:
    if context_mode == "title":
        return TITLE_TEMPLATE.format(topic=row["topic"], comment=row["comment"])
    if context_mode == "comment":
        return row["comment"]
    raise CEmotionError("context_mode 必须为 title 或 comment")


def _token_lengths(backend: Any, texts: Sequence[str]) -> list[int]:
    """Count special tokens exactly as the upstream BERT tokenizer does."""
    counter = getattr(backend, "token_lengths", None)
    if not callable(counter):
        raise CEmotionError("backend 必须提供 token_lengths(texts)，以复现 CEmotion 的 128-token 截断")
    try:
        values = counter(list(texts))
    except Exception as exc:
        raise CEmotionError(f"无法计算 CEmotion 输入 token 数: {exc}") from exc
    if not isinstance(values, (list, tuple)) or len(values) != len(texts):
        raise CEmotionError("token_lengths 返回数量与输入文本数量不一致")
    lengths = []
    for index, value in enumerate(values, 1):
        if isinstance(value, bool) or not isinstance(value, int) or value < 2:
            raise CEmotionError(f"第 {index} 个 token 数必须是包含特殊 token 的正整数")
        lengths.append(value)
    return lengths


def prepare_title_input(row: Mapping[str, Any], backend: Any, *, max_tokens: int = 128,
                        comment_tokens: int | None = None) -> tuple[str, dict[str, Any]]:
    """Trim title context before allowing upstream truncation to touch a comment.

    If the comment alone exceeds the model limit, use it without any title or
    wrapper text so the reported comment tail loss is exactly the upstream
    right truncation count. Otherwise shorten the title prefix until the full
    comment and the rendered input both fit. If even the wrapper cannot fit,
    fall back to the raw comment.
    """
    _positive_int("max_tokens", max_tokens)
    if max_tokens < 2:
        raise CEmotionError("max_tokens 必须包含 BERT 的两个特殊 token")
    comment = row["comment"]
    topic = row["topic"]
    if comment_tokens is None:
        comment_tokens = _token_lengths(backend, [comment])[0]
    if comment_tokens > max_tokens:
        return comment, {
            "comment_tokens_before_truncation": comment_tokens,
            "input_tokens_before_truncation": comment_tokens,
            "comment_tokens_dropped": comment_tokens - max_tokens,
            "comment_truncated": True,
            "title_context_action": "dropped_comment_over_limit",
            "title_characters_dropped": len(topic),
        }

    prefix_length = len(topic)
    while True:
        if prefix_length == 0:
            return comment, {
                "comment_tokens_before_truncation": comment_tokens,
                "input_tokens_before_truncation": comment_tokens,
                "comment_tokens_dropped": 0,
                "comment_truncated": False,
                "title_context_action": "dropped_for_comment_budget",
                "title_characters_dropped": len(topic),
            }
        candidate_topic = topic[:prefix_length]
        candidate = TITLE_TEMPLATE.format(topic=candidate_topic, comment=comment)
        candidate_tokens = _token_lengths(backend, [candidate])[0]
        if candidate_tokens <= max_tokens:
            action = "kept" if prefix_length == len(topic) else "truncated"
            return candidate, {
                "comment_tokens_before_truncation": comment_tokens,
                "input_tokens_before_truncation": candidate_tokens,
                "comment_tokens_dropped": 0,
                "comment_truncated": False,
                "title_context_action": action,
                "title_characters_dropped": len(topic) - prefix_length,
            }
        # The tokenizer uses right truncation. Remove title characters from the
        # end; token excess is a useful step size, but always make progress.
        excess = candidate_tokens - max_tokens
        prefix_length = max(0, prefix_length - max(1, excess))


def create_local_backend(cache_dir: str | os.PathLike[str], *, threads: int = 4) -> Any:
    """Load an already cached upstream checkpoint with network access disabled."""
    _positive_int("threads", threads)
    cache = Path(cache_dir).resolve()
    checkpoint = cache / ".cemotion_cache" / "cemotion_2.0.pt"
    if not checkpoint.is_file():
        raise CEmotionError("cache_dir 下缺少 .cemotion_cache/cemotion_2.0.pt；不自动下载")
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
    try:
        import torch
        from cemotion import Cemotion
        from cemotion import app as upstream
    except ImportError as exc:
        raise CEmotionError("请使用安装 requirements-research-cemotion.txt 的独立环境") from exc
    if upstream.tokenizer.truncation_side != "right":
        raise CEmotionError("当前预算策略要求 CEmotion tokenizer.truncation_side=right")
    torch.set_num_threads(threads)
    original_cwd = Path.cwd()
    try:
        os.chdir(cache)
        fitted = Cemotion()
    finally:
        os.chdir(original_cwd)
    fitted.model.eval()
    weights = hashlib.sha256()
    for name, tensor in sorted(fitted.model.state_dict().items()):
        array = tensor.detach().cpu().contiguous().numpy()
        weights.update(json.dumps([name, str(array.dtype), list(array.shape)],
                                  separators=(",", ":")).encode("utf-8"))
        weights.update(array.tobytes())
    provenance = {
        "package": "Cemotion", "package_version": importlib.metadata.version("Cemotion"),
        "checkpoint_name": checkpoint.name, "checkpoint_sha256": _file_hash(checkpoint),
        "fitted_state_sha256": weights.hexdigest(),
        "tokenizer_vocab_sha256": _digest(upstream.tokenizer.get_vocab()),
        "model_config_sha256": _digest(fitted.model.bert.config.to_dict()),
        "upstream_module_sha256": _file_hash(upstream.__file__),
        "runtime": {"torch": torch.__version__,
                    "transformers": importlib.metadata.version("transformers"),
                    "device": str(fitted.device), "threads": threads, "eval": True},
        "offline": True, "test_double": False,
        "upstream_max_length": 128, "truncation": True, "truncation_side": "right",
    }

    class LocalBackend:
        model_version = provenance["package_version"]

        def predict(self, texts):
            with torch.inference_mode():
                return fitted.predict(texts)

        def token_lengths(self, texts):
            return [len(upstream.tokenizer.encode(text, add_special_tokens=True, truncation=False))
                    for text in texts]

    backend = LocalBackend()
    backend.provenance = provenance
    return backend


def run_context_pair(title_requests: str | os.PathLike[str],
                     comment_requests: str | os.PathLike[str],
                     output_dir: str | os.PathLike[str], *,
                     cache_dir: str | os.PathLike[str] | None = None,
                     batch_size: int = 32, threads: int = 4,
                     max_rows: int | None = None, backend: Any = None) -> dict:
    """Use one fitted backend for both modes; never calibrate on the pilot."""
    _positive_int("batch_size", batch_size)
    _positive_int("threads", threads)
    if max_rows is not None:
        _positive_int("max_rows", max_rows)
    destination = Path(output_dir).absolute()
    if destination.exists() or destination.is_symlink():
        raise CEmotionError("输出目录已存在，避免覆盖")
    input_hashes = {"title": _file_hash(title_requests), "comment": _file_hash(comment_requests)}
    requested = load_pair(title_requests, comment_requests)
    rows = requested[:max_rows] if max_rows is not None else requested
    if backend is None:
        if cache_dir is None:
            raise CEmotionError("真实推理必须指定已有 cache_dir")
        backend = create_local_backend(cache_dir, threads=threads)
    provenance = getattr(backend, "provenance", None)
    if not isinstance(provenance, Mapping) or not provenance:
        raise CEmotionError("backend 必须提供非空 provenance；测试 backend 需标记 test_double")
    provenance = dict(provenance)
    _positive_int("provenance.upstream_max_length", provenance.get("upstream_max_length"))
    if provenance["upstream_max_length"] < 2:
        raise CEmotionError("upstream_max_length 必须包含 BERT 的两个特殊 token")
    version = model_version(backend)
    model = f"Cemotion@{version}"
    revision = f"assets-sha256:{_digest(provenance)}"
    experiment_id = uuid4().hex
    started_at = datetime.now(timezone.utc).isoformat()
    started = time.perf_counter()
    destination.mkdir(parents=True, exist_ok=False)
    results, stats = {}, {}
    try:
        for mode in ("comment", "title"):
            predictions = []
            mode_started = time.perf_counter()
            comments = [row["comment"] for row in rows]
            comment_token_lengths = _token_lengths(backend, comments)
            if mode == "comment":
                texts = comments
                input_metrics = [{
                    "comment_tokens_before_truncation": token_count,
                    "input_tokens_before_truncation": token_count,
                    "comment_tokens_dropped": max(0, token_count - provenance["upstream_max_length"]),
                    "comment_truncated": token_count > provenance["upstream_max_length"],
                    "title_context_action": "not_provided",
                    "title_characters_dropped": 0,
                } for token_count in comment_token_lengths]
            else:
                prepared = [prepare_title_input(row, backend,
                                                max_tokens=provenance["upstream_max_length"],
                                                comment_tokens=comment_tokens)
                            for row, comment_tokens in zip(rows, comment_token_lengths)]
                texts = [text for text, _metrics in prepared]
                input_metrics = [metrics for _text, metrics in prepared]
            # Validate the prepared batch again before submitting any inference.
            lengths = _token_lengths(backend, texts)
            for row, text, measured, metrics in zip(rows, texts, lengths, input_metrics):
                if measured != metrics["input_tokens_before_truncation"]:
                    raise CEmotionError("构造后的 token 数与分词器复核不一致")
                if measured > provenance["upstream_max_length"] and text != row["comment"]:
                    raise CEmotionError("标题上下文仍挤占超限评论的预算")
            for start in range(0, len(rows), batch_size):
                selected = rows[start:start + batch_size]
                scores = predict_scores(
                    [{"comment": text} for text in texts[start:start + batch_size]],
                    backend, batch_size=batch_size)
                for offset, (row, score) in enumerate(zip(selected, scores), start):
                    prediction_row = dict(row)
                    if mode == "comment":
                        prediction_row.pop("topic", None)
                    prediction = {
                        **prediction_row, "model": model, "model_revision": revision,
                        "context_mode": mode, "experiment_id": experiment_id,
                        "adapter_version": ADAPTER_VERSION,
                        "prompt_version": ADAPTER_VERSION,
                        "prediction_capabilities": {
                            "sentiment": True, "sarcasm": False,
                            "context_sufficient": False,
                        },
                        "sentiment_pred": classify_score(score), "sentiment_score": score,
                        "sarcasm_pred": None, "context_sufficient": None,
                        "model_input_sha256": hashlib.sha256(texts[offset].encode("utf-8")).hexdigest(),
                    }
                    prediction.update(input_metrics[offset])
                    predictions.append(prediction)
                _atomic_write(destination / f"{mode}.progress.jsonl", _jsonl(predictions))
                print(f"{mode}: {len(predictions)}/{len(rows)} rows", flush=True)
            output = destination / ("title-predictions.jsonl" if mode == "title"
                                    else "comment-only-predictions.jsonl")
            os.replace(destination / f"{mode}.progress.jsonl", output)
            counts = Counter(row["sentiment_pred"] for row in predictions)
            stats[mode] = {"rows": len(predictions),
                           "sentiment_counts": {label: counts[label] for label in LABELS},
                           "mean_score": sum(row["sentiment_score"] for row in predictions) / len(predictions),
                           "comment_truncated_rows": sum(row["comment_truncated"] for row in predictions),
                           "comment_tokens_dropped_total": sum(row["comment_tokens_dropped"]
                                                                for row in predictions),
                           "title_context_actions": dict(Counter(row["title_context_action"]
                                                                  for row in predictions)),
                           "title_characters_dropped_total": sum(row["title_characters_dropped"]
                                                                 for row in predictions),
                           "elapsed_seconds": time.perf_counter() - mode_started,
                           "prediction_sha256": _file_hash(output)}
            results[mode] = predictions
        after = {"title": _file_hash(title_requests), "comment": _file_hash(comment_requests)}
        if after != input_hashes:
            raise CEmotionError("推理期间输入请求文件发生变化")
    except Exception as exc:
        _atomic_write(destination / "failed.json", json.dumps({
            "complete": False, "error_type": type(exc).__name__,
            "processed_rows_per_mode": {mode: value["rows"] for mode, value in stats.items()},
        }, ensure_ascii=False, indent=2) + "\n")
        raise
    transitions = {before: {after: 0 for after in LABELS} for before in LABELS}
    changes = 0
    total_delta = 0.0
    for comment, title in zip(results["comment"], results["title"]):
        transitions[comment["sentiment_pred"]][title["sentiment_pred"]] += 1
        changes += comment["sentiment_pred"] != title["sentiment_pred"]
        total_delta += abs(title["sentiment_score"] - comment["sentiment_score"])
    metadata = {
        "schema_version": 2, "adapter_version": ADAPTER_VERSION, "experiment_id": experiment_id,
        "model": model, "model_revision": revision, "provenance": provenance,
        "started_at_utc": started_at, "elapsed_seconds": time.perf_counter() - started,
        "requested_rows_per_mode": len(requested),
        "processed_rows_per_mode": {mode: values["rows"] for mode, values in stats.items()},
        "complete": len(rows) == len(requested), "paired_rows": len(rows),
        "input_sha256": input_hashes, "paired_keys_sha256": _digest([list(_key(row)) for row in rows]),
        "context_fields": {"title": ["topic", "comment"], "comment": ["comment"]},
        "title_template": TITLE_TEMPLATE, "inference_batch_size": batch_size,
        "comment_preservation": "Title context is shortened or dropped before model-side right truncation; over-limit comments are passed without title/wrapper and reported.",
        "labels": list(LABELS), "neutral_available": False, "sarcasm_available": False,
        "prediction_capabilities": {
            "sentiment": True, "sarcasm": False, "context_sufficient": False,
        },
        "decision_rule": "sentiment_score >= 0.5 => positive; otherwise negative",
        "score_semantics": "upstream sigmoid score, uncalibrated; 0=negative and 1=positive",
        "mode_stats": stats, "sentiment_changed_count": changes,
        "sentiment_changed_rate": changes / len(rows),
        "mean_absolute_score_delta": total_delta / len(rows),
        "transition_direction": "comment_only_to_title", "sentiment_transitions": transitions,
        "interpretation": "Title concatenation ablation only; no neutral or sarcasm detection. Outputs are not gold.",
    }
    _atomic_write(destination / "metadata.json",
                  json.dumps(metadata, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    return metadata


def main(argv: Sequence[str] | None = None, *, backend: Any = None) -> int:
    parser = argparse.ArgumentParser(description="本地 CEmotion 二分类标题/纯评论配对实验")
    parser.add_argument("--title-requests", required=True)
    parser.add_argument("--comment-requests", required=True)
    parser.add_argument("--output-dir", required=True, help="必须是新目录")
    parser.add_argument("--cache-dir", required=backend is None,
                        help="包含 .cemotion_cache/cemotion_2.0.pt 的已有目录")
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--max-rows", type=int)
    args = parser.parse_args(argv)
    try:
        metadata = run_context_pair(args.title_requests, args.comment_requests, args.output_dir,
                                    cache_dir=args.cache_dir, batch_size=args.batch_size,
                                    threads=args.threads, max_rows=args.max_rows, backend=backend)
    except (ValueError, OSError, RuntimeError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2
    print(json.dumps({"processed_rows_per_mode": metadata["processed_rows_per_mode"],
                      "complete": metadata["complete"],
                      "sentiment_changed_count": metadata["sentiment_changed_count"]},
                     ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
