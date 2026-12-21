import json

import pytest

import research_context_classifier as classifier


def _row(aid=1, *, topic=True, comment="合成测试评论"):
    row = {"run_id": "synthetic-run", "aid": aid, "rpid": str(aid + 100),
           "comment": comment}
    if topic:
        row["topic"] = f"合成标题 {aid}"
    return row


def _request_file(path, mode, rows, batch_size=None):
    batch_size = batch_size or len(rows)
    batches = []
    for offset in range(0, len(rows), batch_size):
        user_content = "".join(json.dumps(row, ensure_ascii=False) + "\n"
                                 for row in rows[offset:offset + batch_size])
        batches.append({
            "batch_id": f"batch-{len(batches) + 1:04d}",
            "prompt_version": 1, "context_mode": mode,
            "messages": [{"role": "system", "content": "合成请求"},
                         {"role": "user", "content": user_content}],
        })
    path.write_text("".join(json.dumps(batch, ensure_ascii=False) + "\n"
                               for batch in batches), encoding="utf-8")
    return path


class FakeBackend:
    classes = ("negative", "positive", "neutral")
    max_length = 512
    truncation_side = "right"

    def __init__(self):
        self.calls = []

    def predict_proba(self, texts):
        self.calls.append(list(texts))
        values = []
        for text in texts:
            if "模糊" in text:
                values.append({"negative": 0.51, "positive": 0.10, "neutral": 0.39})
            elif "满意" in text:
                values.append({"negative": 0.12, "positive": 0.78, "neutral": 0.10})
            else:
                values.append({"negative": 0.81, "positive": 0.09, "neutral": 0.10})
        return values

    def token_lengths(self, texts):
        return [len(text) + 2 for text in texts]


def test_class_mapping_uses_id2label_semantics_and_unknown_threshold():
    mapping = classifier._class_mapping({"0": "negative (stars 1, 2 and 3)",
                                         "1": "positive (stars 4 and 5)"})

    assert mapping == {0: "negative", 1: "positive"}
    assert classifier._sentiment({"negative": 0.51, "positive": 0.10, "neutral": 0.39}, min_confidence=0.60) == ("uncertain", 0.51)
    assert classifier._sentiment({"negative": 0.12, "positive": 0.78, "neutral": 0.10}, min_confidence=0.60) == ("positive", 0.78)
    with pytest.raises(classifier.ClassifierInferenceError, match="无法映射"):
        classifier._class_mapping({"0": "LABEL_0", "1": "LABEL_1"})


@pytest.mark.parametrize("probabilities", [
    [{"negative": 0.4, "positive": 0.4, "neutral": 0.1}],
    [{"negative": 0.1, "positive": 0.9}],
    [{"negative": float("nan"), "positive": 0.0, "neutral": 0.0}],
    [{"negative": True, "positive": 0.0, "neutral": 0.0}],
    [{"negative": 1.1, "positive": -0.1, "neutral": 0.0}],
])
def test_rejects_invalid_or_misaligned_probability_outputs(probabilities):
    with pytest.raises(classifier.ClassifierInferenceError):
        classifier._validate_probabilities(probabilities, 1, ("negative", "positive", "neutral"))


def test_paired_run_is_synthetic_batched_strict_and_records_unknown_policy(tmp_path):
    title_rows = [_row(1, comment="满意"), _row(2, comment="模糊")]
    comment_rows = [{key: value for key, value in row.items() if key != "topic"}
                    for row in title_rows]
    title = _request_file(tmp_path / "title.jsonl", "title", title_rows, batch_size=2)
    comment = _request_file(tmp_path / "comment.jsonl", "comment", comment_rows, batch_size=2)
    backend = FakeBackend()
    output = tmp_path / "paired"

    metadata = classifier.run_context_pair(title, comment, output, backend=backend, batch_size=1)

    assert len(backend.calls) == 4
    assert backend.calls[0] == ["标题：合成标题 1\n评论：满意"]
    assert backend.calls[2] == ["满意"]
    assert metadata["complete"] is True
    assert metadata["revision"] == classifier.DEFAULT_REVISION
    assert metadata["model_card_url"].endswith(
        f"/blob/{classifier.DEFAULT_REVISION}/README.md")
    assert metadata["license"] == "Apache-2.0"
    assert metadata["model_class"] == "3-class sequence classifier"
    assert "Weibo" in metadata["training_domain"]
    assert metadata["unknown_policy"]["three_class"].endswith("uncertain")
    assert metadata["input_tokenization"] == {
        "max_length": 512, "truncation": True, "truncation_side": "right",
    }
    title_predictions = [json.loads(line) for line in
                         (output / "title-predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    comment_predictions = [json.loads(line) for line in
                            (output / "comment-only-predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [row["sentiment_pred"] for row in title_predictions] == ["positive", "uncertain"]
    assert [row["sentiment_pred"] for row in comment_predictions] == ["positive", "uncertain"]
    assert title_predictions[0]["sarcasm_pred"] is None
    assert title_predictions[0]["context_sufficient"] is None
    assert title_predictions[0]["prediction_capabilities"] == {
        "sentiment": True, "sarcasm": False, "context_sufficient": False,
    }
    assert sum(title_predictions[0]["class_probabilities"].values()) == pytest.approx(1.0)
    assert title_predictions[0]["model_revision"] == classifier.DEFAULT_REVISION
    assert title_predictions[0]["experiment_id"] == comment_predictions[0]["experiment_id"]
    assert title_predictions[0]["topic"] == "合成标题 1"
    assert "topic" not in comment_predictions[0]
    assert title_predictions[0]["model_input_tokens_before_truncation"] > 2
    assert title_predictions[0]["model_input_tokens_dropped"] == 0
    assert title_predictions[0]["model_input_truncated"] is False
    assert metadata["tokenization_stats"]["title"]["truncated_rows"] == 0


def test_rejects_pair_mismatch_without_calling_classifier(tmp_path):
    title = _request_file(tmp_path / "title.jsonl", "title", [_row()])
    comment = _request_file(tmp_path / "comment.jsonl", "comment",
                            [_row(topic=False, comment="另一条合成评论")])
    backend = FakeBackend()

    with pytest.raises(classifier.ClassifierInferenceError, match="正文不同"):
        classifier.run_context_pair(title, comment, tmp_path / "paired", backend=backend)

    assert backend.calls == []
    assert not (tmp_path / "paired").exists()


def test_rejects_unpinned_revision_and_existing_output(tmp_path):
    title = _request_file(tmp_path / "title.jsonl", "title", [_row()])
    comment = _request_file(tmp_path / "comment.jsonl", "comment", [_row(topic=False)])
    with pytest.raises(classifier.ClassifierInferenceError, match="40 位"):
        classifier.run_context_pair(title, comment, tmp_path / "a",
                                    revision="main", backend=FakeBackend())
    output = tmp_path / "exists"
    output.mkdir()
    with pytest.raises(classifier.ClassifierInferenceError, match="避免覆盖"):
        classifier.run_context_pair(title, comment, output, backend=FakeBackend())


def test_cli_synthetic_smoke_with_injected_fake_backend(tmp_path, capsys):
    title = _request_file(tmp_path / "title.jsonl", "title", [_row(comment="满意")])
    comment = _request_file(tmp_path / "comment.jsonl", "comment",
                            [_row(topic=False, comment="满意")])

    status = classifier.main([
        "--title-requests", str(title), "--comment-requests", str(comment),
        "--output-dir", str(tmp_path / "cli-smoke"), "--min-confidence", "0.8",
    ], backend=FakeBackend())

    assert status == 0
    assert "完整覆盖=True" in capsys.readouterr().out


@pytest.mark.parametrize("comment_length,expected_dropped", [(510, 0), (511, 1)])
def test_tokenization_records_exact_512_token_boundary(tmp_path, comment_length, expected_dropped):
    row = _row(comment="长" * comment_length)
    title = _request_file(tmp_path / "title.jsonl", "title", [row])
    comment = _request_file(tmp_path / "comment.jsonl", "comment",
                            [{key: value for key, value in row.items() if key != "topic"}])
    output = tmp_path / "boundary"

    metadata = classifier.run_context_pair(title, comment, output, backend=FakeBackend())

    title_prediction = json.loads((output / "title-predictions.jsonl").read_text(encoding="utf-8"))
    comment_prediction = json.loads((output / "comment-only-predictions.jsonl").read_text(encoding="utf-8"))
    assert comment_prediction["model_input_tokens_before_truncation"] == comment_length + 2
    assert comment_prediction["model_input_tokens_dropped"] == expected_dropped
    assert comment_prediction["model_input_truncated"] is bool(expected_dropped)
    assert metadata["tokenization_stats"]["comment"]["truncated_rows"] == bool(expected_dropped)
    assert title_prediction["model_input_tokens_dropped"] >= expected_dropped
