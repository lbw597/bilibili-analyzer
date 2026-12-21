import json

import pytest

import research_context_llama_cpp as adapter


def _write_requests(path, context_mode, rows_by_batch):
    batches = []
    for index, rows in enumerate(rows_by_batch, 1):
        batch_rows = []
        for row in rows:
            batch_rows.append(
                {
                    "run_id": row["run_id"],
                    "aid": row["aid"],
                    "rpid": row["rpid"],
                    **({"topic": row["topic"]} if context_mode == "title" else {}),
                    "comment": row["comment"],
                }
            )
        batches.append(
            {
                "batch_id": f"batch-{index}",
                "context_mode": context_mode,
                "prompt_version": adapter.REQUEST_PROMPT_VERSION,
                "messages": [
                    {"role": "system", "content": "synthetic fixture system prompt"},
                    {
                        "role": "user",
                        "content": "\n".join(
                            json.dumps(row, ensure_ascii=False) for row in batch_rows
                        ),
                    },
                ],
            }
        )
    path.write_text(
        "".join(json.dumps(batch, ensure_ascii=False) + "\n" for batch in batches),
        encoding="utf-8",
    )


def _paired_files(tmp_path, split=False, comment_override=None):
    rows = [
        {
            "run_id": "synthetic-run",
            "aid": 101,
            "rpid": 9001,
            "topic": "synthetic video topic A",
            "comment": "这段合成测试文本读起来很愉快。",
        },
        {
            "run_id": "synthetic-run",
            "aid": 101,
            "rpid": 9002,
            "topic": "synthetic video topic B",
            "comment": "这条合成测试文本表达了不满。",
        },
    ]
    title_path = tmp_path / "title-requests.jsonl"
    comment_path = tmp_path / "comment-requests.jsonl"
    if split:
        title_rows_by_batch = [[rows[0]], [rows[1]]]
        comment_rows = [dict(row) for row in rows]
        if comment_override is not None:
            comment_rows[0]["comment"] = comment_override
        comment_rows_by_batch = [[comment_rows[0]], [comment_rows[1]]]
    else:
        title_rows_by_batch = [rows]
        comment_rows = [dict(row) for row in rows]
        if comment_override is not None:
            comment_rows[0]["comment"] = comment_override
        comment_rows_by_batch = [comment_rows]
    _write_requests(title_path, "title", title_rows_by_batch)
    _write_requests(comment_path, "comment", comment_rows_by_batch)
    return title_path, comment_path


class FakePredictor:
    def __init__(self):
        self.messages = []

    def __call__(self, messages):
        self.messages.append(messages)
        evidence = json.loads(messages[1]["content"])
        positive = "愉快" in evidence["comment"]
        response = {
            "sentiment_pred": "positive" if positive else "negative",
            "sarcasm_pred": "no",
            "confidence": 0.75,
            "context_sufficient": True,
        }
        return json.dumps(response, ensure_ascii=False), {"prompt_tokens": 11, "completion_tokens": 19}


def test_pairing_uses_one_prompt_per_row_and_writes_provenance(tmp_path):
    title_path, comment_path = _paired_files(tmp_path)
    output_dir = tmp_path / "private-output"
    predictor = FakePredictor()

    metadata = adapter.run_context_pair(
        title_path, comment_path, output_dir, predictor=predictor
    )

    assert len(predictor.messages) == 4
    title_evidence = [json.loads(item[1]["content"]) for item in predictor.messages[:2]]
    comment_evidence = [json.loads(item[1]["content"]) for item in predictor.messages[2:]]
    assert all(set(row) == {"topic", "comment"} for row in title_evidence)
    assert all(set(row) == {"comment"} for row in comment_evidence)
    assert metadata["complete"] is True
    assert metadata["model"] == adapter.MODEL_ID
    assert metadata["revision"] == adapter.MODEL_REVISION
    assert metadata["gguf_sha256"] == adapter.MODEL_SHA256
    title_results = [json.loads(line) for line in (output_dir / "title-predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    comment_results = [json.loads(line) for line in (output_dir / "comment-only-predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [row["rpid"] for row in title_results] == ["9001", "9002"]
    assert title_results[0]["sentiment_pred"] == "positive"
    assert title_results[1]["sentiment_pred"] == "negative"
    assert all(row["prompt_tokens"] == 11 and row["completion_tokens"] == 19 for row in title_results + comment_results)
    assert all(row["model_revision"] == adapter.MODEL_REVISION for row in title_results + comment_results)


def test_max_batches_processes_matched_prefix_only(tmp_path):
    title_path, comment_path = _paired_files(tmp_path, split=True)
    output_dir = tmp_path / "limited-output"
    predictor = FakePredictor()

    metadata = adapter.run_context_pair(
        title_path, comment_path, output_dir, predictor=predictor, max_batches=1
    )

    assert len(predictor.messages) == 2
    assert metadata["complete"] is False
    assert metadata["requested_rows_per_mode"] == 2
    assert metadata["selected_rows_per_mode"] == 1
    assert metadata["processed_rows_per_mode"] == {"title": 1, "comment": 1}


def test_paired_comment_mismatch_is_rejected_before_output_creation(tmp_path):
    title_path, comment_path = _paired_files(tmp_path, comment_override="mismatching synthetic sentence")
    output_dir = tmp_path / "must-not-exist"

    with pytest.raises(adapter.ContextInferenceError, match="评论正文不同"):
        adapter.run_context_pair(title_path, comment_path, output_dir, predictor=FakePredictor())

    assert not output_dir.exists()


@pytest.mark.parametrize(
    "response",
    [
        "not json",
        json.dumps({"sentiment_pred": "positive", "sarcasm_pred": "no", "confidence": 0.75}),
        json.dumps({"sentiment_pred": "positive", "sarcasm_pred": "no", "confidence": 0.7, "context_sufficient": True}),
        json.dumps({"sentiment_pred": "positive", "sarcasm_pred": "no", "confidence": True, "context_sufficient": True}),
        json.dumps({"sentiment_pred": "positive", "sarcasm_pred": "no", "confidence": 0.75, "context_sufficient": True, "extra": 1}),
    ],
)
def test_prediction_parser_rejects_invalid_outputs(response):
    row = {
        "run_id": "synthetic-run",
        "aid": 101,
        "rpid": "9001",
        "topic": "synthetic topic",
        "comment": "synthetic comment",
    }
    with pytest.raises(adapter.ContextInferenceError):
        adapter.parse_prediction(
            response, row, context_mode="title", model_revision=adapter.MODEL_REVISION,
            batch_id="batch-1", experiment_id="synthetic-id", inference_seconds=0.1,
        )


def test_prediction_parser_keeps_neutral_and_uncertain_labels():
    row = {
        "run_id": "synthetic-run",
        "aid": 101,
        "rpid": "9001",
        "topic": "synthetic topic",
        "comment": "合成的普通陈述句。",
    }
    response = json.dumps(
        {
            "sentiment_pred": "neutral",
            "sarcasm_pred": "uncertain",
            "confidence": 0.5,
            "context_sufficient": False,
        }
    )
    parsed = adapter.parse_prediction(
        response, row, context_mode="title", model_revision=adapter.MODEL_REVISION,
        batch_id="batch-1", experiment_id="synthetic-id", inference_seconds=0.1,
    )
    assert parsed["sentiment_pred"] == "neutral"
    assert parsed["sarcasm_pred"] == "uncertain"
    assert parsed["context_sufficient"] is False


def test_input_schema_rejects_extra_row_field(tmp_path):
    title_path, comment_path = _paired_files(tmp_path)
    batch = json.loads(title_path.read_text(encoding="utf-8").splitlines()[0])
    row = json.loads(batch["messages"][1]["content"].splitlines()[0])
    row["unapproved_field"] = "synthetic"
    batch["messages"][1]["content"] = json.dumps(row, ensure_ascii=False)
    title_path.write_text(json.dumps(batch, ensure_ascii=False) + "\n", encoding="utf-8")

    with pytest.raises(adapter.ContextInferenceError, match="字段与导出 schema"):
        adapter.load_context_requests(title_path, "title")
