import hashlib
import json

import pytest

import research_context_cemotion_pair as pair
import research_context_compare as comparison


def _row(index, comment=None):
    return {"run_id": "synthetic", "aid": index, "rpid": str(index + 100),
            "topic": f"合成标题{index}", "comment": comment or f"合成评论{index}"}


def _requests(path, mode, rows):
    inputs = [{key: value for key, value in row.items() if key != "topic" or mode == "title"}
              for row in rows]
    batch = {"batch_id": "batch-1", "prompt_version": 1, "context_mode": mode,
             "messages": [{"role": "system", "content": "synthetic prompt"},
                          {"role": "user", "content": "\n".join(json.dumps(row, ensure_ascii=False)
                                                                     for row in inputs)}]}
    path.write_text(json.dumps(batch, ensure_ascii=False) + "\n", encoding="utf-8")
    return path


class FakeBackend:
    model_version = "synthetic-1"
    provenance = {"test_double": True, "upstream_max_length": 128, "offline": True}

    def __init__(self):
        self.calls = []

    def predict(self, texts):
        self.calls.append(list(texts))
        return [[text, 0.9 if text.startswith("视频标题：") else 0.1] for text in texts]

    def token_lengths(self, texts):
        # Synthetic tokenizer: one token per character plus BERT's two specials.
        return [len(text) + 2 for text in texts]


def _paths(tmp_path, rows=None):
    rows = rows or [_row(1), _row(2)]
    title = _requests(tmp_path / "title.jsonl", "title", rows)
    comment = _requests(tmp_path / "comment.jsonl", "comment", list(reversed(rows)))
    return title, comment, tmp_path / "new-output"


def _read(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]


def test_same_backend_key_aligns_and_sees_only_condition_fields(tmp_path):
    title, comment, output = _paths(tmp_path)
    backend = FakeBackend()
    metadata = pair.run_context_pair(title, comment, output, backend=backend, batch_size=1)

    assert backend.calls == [["合成评论1"], ["合成评论2"],
                             ["视频标题：合成标题1\n评论：合成评论1"],
                             ["视频标题：合成标题2\n评论：合成评论2"]]
    assert metadata["complete"] is True
    assert metadata["processed_rows_per_mode"] == {"comment": 2, "title": 2}
    assert metadata["sentiment_changed_count"] == 2
    assert metadata["sentiment_transitions"]["negative"]["positive"] == 2
    assert metadata["mean_absolute_score_delta"] == pytest.approx(0.8)
    assert metadata["mode_stats"]["title"]["comment_truncated_rows"] == 0
    assert metadata["mode_stats"]["title"]["title_context_actions"] == {"kept": 2}
    assert metadata["mode_stats"]["comment"]["comment_truncated_rows"] == 0
    assert metadata["input_sha256"]["title"] == hashlib.sha256(title.read_bytes()).hexdigest()
    predictions = _read(output / "title-predictions.jsonl")
    comments = _read(output / "comment-only-predictions.jsonl")
    assert [row["aid"] for row in predictions] == [1, 2]
    assert [row["aid"] for row in comments] == [1, 2]
    assert predictions[0]["model_revision"] == comments[0]["model_revision"]
    assert predictions[0]["experiment_id"] == comments[0]["experiment_id"]
    assert predictions[0]["model_input_sha256"] == hashlib.sha256(
        backend.calls[2][0].encode("utf-8")).hexdigest()
    assert predictions[0]["sarcasm_pred"] is None
    assert predictions[0]["context_sufficient"] is None
    assert metadata["neutral_available"] is metadata["sarcasm_available"] is False
    assert metadata["labels"] == ["negative", "positive"]
    assert "uncalibrated" in metadata["score_semantics"]


@pytest.mark.parametrize("problem", ["keys", "text", "duplicate"])
def test_bad_pair_is_rejected_before_backend_use(tmp_path, problem):
    title, comment, output = _paths(tmp_path)
    rows = [_row(1), _row(3) if problem == "keys" else _row(2)]
    if problem == "text":
        rows[1]["comment"] = "不同合成评论"
    if problem == "duplicate":
        rows[1] = rows[0]
    _requests(comment, "comment", rows)
    backend = FakeBackend()
    with pytest.raises(ValueError):
        pair.run_context_pair(title, comment, output, backend=backend)
    assert backend.calls == []
    assert not output.exists()


@pytest.mark.parametrize("kwargs", [{"batch_size": True}, {"batch_size": 0},
                                   {"threads": -1}, {"max_rows": False}])
def test_invalid_options_are_rejected(tmp_path, kwargs):
    title, comment, output = _paths(tmp_path)
    with pytest.raises(ValueError, match="正整数"):
        pair.run_context_pair(title, comment, output, backend=FakeBackend(), **kwargs)


def test_partial_run_is_explicit_and_existing_directory_is_preserved(tmp_path):
    title, comment, output = _paths(tmp_path)
    metadata = pair.run_context_pair(title, comment, output, backend=FakeBackend(), max_rows=1)
    assert metadata["complete"] is False
    assert metadata["requested_rows_per_mode"] == 2
    assert metadata["paired_rows"] == 1
    backend = FakeBackend()
    with pytest.raises(ValueError, match="已存在"):
        pair.run_context_pair(title, comment, output, backend=backend)
    assert backend.calls == []


@pytest.mark.parametrize("bad_value", [float("nan"), float("inf"), -0.1, 1.1, True])
def test_invalid_score_records_failure_without_fabricating_completion(tmp_path, bad_value):
    title, comment, output = _paths(tmp_path)

    class BadScore(FakeBackend):
        def predict(self, texts):
            return [[text, bad_value] for text in texts]

    with pytest.raises(ValueError):
        pair.run_context_pair(title, comment, output, backend=BadScore())
    assert not (output / "metadata.json").exists()
    failure = json.loads((output / "failed.json").read_text(encoding="utf-8"))
    assert failure["complete"] is False
    assert failure["processed_rows_per_mode"] == {}


def test_fixed_threshold_boundary_and_no_neutral(tmp_path):
    title, comment, output = _paths(tmp_path, [_row(1)])

    class Boundary(FakeBackend):
        def predict(self, texts):
            return [[text, 0.5 if text.startswith("视频标题：") else 0.499999] for text in texts]

    pair.run_context_pair(title, comment, output, backend=Boundary())
    assert _read(output / "title-predictions.jsonl")[0]["sentiment_pred"] == "positive"
    assert _read(output / "comment-only-predictions.jsonl")[0]["sentiment_pred"] == "negative"


def test_title_is_shrunk_before_full_comment_can_be_truncated(tmp_path):
    row = _row(1, comment="评论尾部完整保留")
    row["topic"] = "长标题" * 100
    title, comment, output = _paths(tmp_path, [row])
    backend = FakeBackend()

    metadata = pair.run_context_pair(title, comment, output, backend=backend)

    prediction = _read(output / "title-predictions.jsonl")[0]
    assert prediction["title_context_action"] == "truncated"
    assert prediction["title_characters_dropped"] > 0
    assert prediction["comment_truncated"] is False
    assert prediction["comment_tokens_dropped"] == 0
    title_input = backend.calls[-1][0]
    assert title_input.endswith("评论：评论尾部完整保留")
    assert len(title_input) + 2 <= 128
    assert metadata["mode_stats"]["title"]["comment_truncated_rows"] == 0


def test_over_limit_comment_drops_title_and_reports_exact_tail_loss(tmp_path):
    row = _row(1, comment="评" * 150)
    title, comment, output = _paths(tmp_path, [row])
    backend = FakeBackend()

    metadata = pair.run_context_pair(title, comment, output, backend=backend)

    prediction = _read(output / "title-predictions.jsonl")[0]
    assert backend.calls[-1][0] == row["comment"]
    assert prediction["title_context_action"] == "dropped_comment_over_limit"
    assert prediction["title_characters_dropped"] == len(row["topic"])
    assert prediction["comment_tokens_before_truncation"] == 152
    assert prediction["input_tokens_before_truncation"] == 152
    assert prediction["comment_truncated"] is True
    assert prediction["comment_tokens_dropped"] == 24
    assert metadata["mode_stats"]["title"]["comment_truncated_rows"] == 1
    assert metadata["mode_stats"]["title"]["comment_tokens_dropped_total"] == 24


@pytest.mark.parametrize("comment_length", [118, 125, 126])
def test_near_limit_comment_is_returned_whole_when_wrapper_cannot_fit(comment_length):
    row = _row(1, comment="评" * comment_length)
    prepared, metrics = pair.prepare_title_input(row, FakeBackend())

    assert prepared == row["comment"]
    assert metrics["title_context_action"] == "dropped_for_comment_budget"
    assert metrics["comment_tokens_before_truncation"] == comment_length + 2
    assert metrics["comment_tokens_dropped"] == 0
    assert metrics["comment_truncated"] is False
    assert len(prepared) + 2 <= 128


def test_title_and_comment_exactly_filling_budget_are_preserved():
    row = _row(1, comment="评论尾部")
    row["topic"] = "题" * (128 - len(pair.TITLE_TEMPLATE.format(topic="", comment=row["comment"])) - 2)

    prepared, metrics = pair.prepare_title_input(row, FakeBackend())

    assert prepared == pair.render_input(row, "title")
    assert len(prepared) + 2 == 128
    assert metrics["title_context_action"] == "kept"
    assert metrics["comment_truncated"] is False
    assert metrics["comment_tokens_dropped"] == 0


def test_missing_budget_api_fails_before_predict(tmp_path):
    class NoTokenizer(FakeBackend):
        token_lengths = None

    title, comment, output = _paths(tmp_path)
    backend = NoTokenizer()
    with pytest.raises(ValueError, match="token_lengths"):
        pair.run_context_pair(title, comment, output, backend=backend)
    assert backend.calls == []


@pytest.mark.parametrize("values", [[1, 1], [True, 2], [2]])
def test_invalid_tokenizer_counts_fail_closed(tmp_path, values):
    class BadTokenizer(FakeBackend):
        def token_lengths(self, texts):
            return values

    title, comment, output = _paths(tmp_path)
    with pytest.raises(ValueError, match="token"):
        pair.run_context_pair(title, comment, output, backend=BadTokenizer())


def test_cached_backend_rejects_missing_checkpoint_without_imports_or_download(tmp_path):
    with pytest.raises(ValueError, match="不自动下载"):
        pair.create_local_backend(tmp_path)


def test_cli_works_with_local_fake(tmp_path):
    title, comment, output = _paths(tmp_path)
    assert pair.main(["--title-requests", str(title), "--comment-requests", str(comment),
                      "--output-dir", str(output)], backend=FakeBackend()) == 0


def test_emitted_pair_uses_common_compare_schema_and_marks_unsupported_fields(tmp_path):
    title, comment, output = _paths(tmp_path)
    pair.run_context_pair(title, comment, output, backend=FakeBackend())

    title_predictions = output / "title-predictions.jsonl"
    comment_predictions = output / "comment-only-predictions.jsonl"
    title_rows = _read(title_predictions)
    comment_rows = _read(comment_predictions)
    assert all("topic" not in row for row in comment_rows)
    for row in title_rows + comment_rows:
        assert row["prompt_version"] == pair.ADAPTER_VERSION
        assert row["sarcasm_pred"] is None
        assert row["context_sufficient"] is None
        assert row["prediction_capabilities"] == {
            "sentiment": True, "sarcasm": False, "context_sufficient": False,
        }

    report, paired = comparison.compare_context_pair(
        title_predictions, comment_predictions, expected_rows=2)

    assert len(paired) == 2
    assert report["prediction_capabilities"]["sentiment"] is True
    assert report["prediction_capabilities"]["sarcasm"] is False
    assert report["all_available_by_mode"]["title"]["sarcasm_counts"] is None
    assert report["all_available_by_mode"]["title"]["sarcasm_uncertain_rate"] is None
    assert report["all_available_by_mode"]["title"]["context_sufficient_rate"] is None
    assert report["sarcasm_transitions"]["available"] is False
    assert report["sarcasm_transitions"]["changed_count"] is None
    assert report["context_sufficient_transitions"]["available"] is False
