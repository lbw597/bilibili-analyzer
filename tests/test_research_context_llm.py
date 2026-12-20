import json

import pytest

import research_context_llm as local_llm


def _input_row(aid=1, *, topic=True, comment="同一评论"):
    row = {"run_id": "run-1", "aid": aid, "rpid": str(aid + 100), "comment": comment}
    if topic:
        row["topic"] = f"视频标题 {aid}"
    return row


def _request_file(path, context_mode, rows, *, prompt="prompt", batch_size=None):
    batch_size = batch_size or len(rows)
    batches = []
    for offset in range(0, len(rows), batch_size):
        payload = "".join(json.dumps(row, ensure_ascii=False) + "\n"
                          for row in rows[offset:offset + batch_size])
        batches.append({
            "batch_id": f"batch-{len(batches) + 1:04d}",
            "prompt_version": 1, "context_mode": context_mode,
            "messages": [{"role": "system", "content": prompt},
                         {"role": "user", "content": payload}],
        })
    path.write_text("".join(json.dumps(batch, ensure_ascii=False) + "\n"
                            for batch in batches), encoding="utf-8")
    return path


def _response(rows, *, title_mode=False):
    return "\n".join(json.dumps({
        "run_id": row["run_id"], "aid": row["aid"], "rpid": row["rpid"],
        "sentiment_pred": "positive" if title_mode else "neutral",
        "sarcasm_pred": "uncertain", "confidence": 0.75,
        "context_sufficient": bool(title_mode), "rationale": "按当前输入作判断",
    }, ensure_ascii=False) for row in rows)


def test_local_structured_schema_has_only_supported_fields_and_discrete_confidence():
    schema = local_llm.STRUCTURED_SCHEMA

    assert set(schema["required"]) == {
        "sentiment_pred", "sarcasm_pred", "confidence", "context_sufficient",
    }
    assert set(schema["properties"]) == set(schema["required"])
    assert schema["properties"]["confidence"]["enum"] == [0.25, 0.5, 0.75, 1.0]
    assert "rationale" not in schema["properties"]
    batch_schema = local_llm._batch_schema(5)
    assert batch_schema["type"] == "array"
    assert batch_schema["minItems"] == batch_schema["maxItems"] == 5
    with pytest.raises(local_llm.ContextInferenceError, match="正整数"):
        local_llm._batch_schema(True)


def test_load_context_requests_validates_mode_and_preserves_input_order(tmp_path):
    path = _request_file(tmp_path / "title.jsonl", "title",
                         [_input_row(1), _input_row(2, comment="第二条")])

    batches, rows = local_llm.load_context_requests(path, "title")

    assert [row["aid"] for row in rows] == [1, 2]
    assert batches[0]["messages"][0]["content"] == "prompt"


def test_request_loader_rejects_wrong_mode_and_comment_mode_topic(tmp_path):
    title = _request_file(tmp_path / "title.jsonl", "title", [_input_row()])
    with pytest.raises(local_llm.ContextInferenceError, match="模式"):
        local_llm.load_context_requests(title, "comment")
    comment = _request_file(tmp_path / "comment.jsonl", "comment", [_input_row()])
    with pytest.raises(local_llm.ContextInferenceError, match="不应包含 topic"):
        local_llm.load_context_requests(comment, "comment")


def test_parse_batch_predictions_accepts_json_array_and_code_fence():
    rows = [_input_row(1), _input_row(2)]
    values = [json.loads(line) for line in _response(rows, title_mode=True).splitlines()]
    fence = chr(96) * 3
    parsed = local_llm.parse_batch_predictions(
        fence + "json\n" + json.dumps(values, ensure_ascii=False) + "\n" + fence,
        rows, context_mode="title", model="unit-model", revision="rev", batch_id="batch-0001")

    assert [row["aid"] for row in parsed] == [1, 2]
    assert all(row["context_mode"] == "title" for row in parsed)
    assert all(row["model_revision"] == "rev" and row["confidence"] == 0.75 for row in parsed)


@pytest.mark.parametrize("wrapper", ["prefix {payload}", "{payload} trailing junk"])
def test_parse_batch_predictions_rejects_text_before_or_after_json(wrapper):
    response = _response([_input_row()])
    wrapped = wrapper.format(payload=response)

    with pytest.raises(local_llm.ContextInferenceError, match="JSON"):
        local_llm.parse_batch_predictions(
            wrapped, [_input_row()], context_mode="title",
            model="unit-model", revision="rev", batch_id="batch-0001")


@pytest.mark.parametrize("response,match", [
    ('{"run_id":"run-1","aid":1,"rpid":"101"}', "缺少 sentiment_pred"),
    (_response([_input_row(1), _input_row(1, comment="duplicate")]), "重复键"),
    (_response([_input_row(2)]), "意外键"),
])
def test_parse_batch_predictions_rejects_missing_duplicate_or_extra_rows(response, match):
    with pytest.raises(local_llm.ContextInferenceError, match=match):
        local_llm.parse_batch_predictions(
            response, [_input_row()], context_mode="title",
            model="unit-model", revision="rev", batch_id="batch-0001")


def test_parse_batch_predictions_rejects_invalid_labels_and_confidence():
    bad = json.loads(_response([_input_row()]))
    bad["sentiment_pred"] = "probably positive"
    with pytest.raises(local_llm.ContextInferenceError, match="标签无效"):
        local_llm.parse_batch_predictions(
            json.dumps(bad), [_input_row()], context_mode="title",
            model="unit-model", revision="rev", batch_id="batch-0001")
    bad = json.loads(_response([_input_row()]))
    bad["confidence"] = 1.5
    with pytest.raises(local_llm.ContextInferenceError, match="confidence"):
        local_llm.parse_batch_predictions(
            json.dumps(bad), [_input_row()], context_mode="title",
            model="unit-model", revision="rev", batch_id="batch-0001")


def test_run_pair_uses_same_fake_model_for_aligned_modes_and_writes_metadata(tmp_path):
    title_rows = [_input_row(1), _input_row(2, comment="第二条")]
    comment_rows = [{k: v for k, v in row.items() if k != "topic"} for row in title_rows]
    title = _request_file(tmp_path / "title.jsonl", "title", title_rows)
    comment = _request_file(tmp_path / "comment.jsonl", "comment", comment_rows)
    calls = []

    def generator(messages):
        rows = [json.loads(line) for line in messages[1]["content"].splitlines()]
        calls.append("topic" in rows[0])
        return _response(rows, title_mode="topic" in rows[0])

    output = tmp_path / "paired"
    metadata = local_llm.run_context_pair(title, comment, output, generator=generator)

    assert calls == [True, False]
    assert metadata["complete"] is True
    assert metadata["experiment_id"]
    title_output = [json.loads(line) for line in (output / "title-predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    comment_output = [json.loads(line) for line in (output / "comment-only-predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [row["sentiment_pred"] for row in title_output] == ["positive", "positive"]
    assert [row["sentiment_pred"] for row in comment_output] == ["neutral", "neutral"]
    assert title_output[0]["topic"] == "视频标题 1" and "topic" not in comment_output[0]
    assert title_output[0]["experiment_id"] == comment_output[0]["experiment_id"]
    assert title_output[0]["generation_mode"] == "greedy_json_schema_batch"


def test_run_pair_rejects_changed_comment_or_existing_output(tmp_path):
    title = _request_file(tmp_path / "title.jsonl", "title", [_input_row()])
    comment = _request_file(tmp_path / "comment.jsonl", "comment",
                            [_input_row(topic=False, comment="不同评论")])
    with pytest.raises(local_llm.ContextInferenceError, match="正文不同"):
        local_llm.run_context_pair(title, comment, tmp_path / "paired", generator=lambda _: "")
    comment.write_text(_request_file(tmp_path / "replacement.jsonl", "comment",
                                     [_input_row(topic=False)]).read_text(encoding="utf-8"),
                       encoding="utf-8")
    output = tmp_path / "existing"
    output.mkdir()
    with pytest.raises(local_llm.ContextInferenceError, match="避免覆盖"):
        local_llm.run_context_pair(title, comment, output, generator=lambda _: "")


def test_run_pair_limit_marks_smoke_output_incomplete(tmp_path):
    title_rows = [_input_row(1), _input_row(2, comment="第二条")]
    comment_rows = [{k: v for k, v in row.items() if k != "topic"} for row in title_rows]
    title = _request_file(tmp_path / "title.jsonl", "title", title_rows, batch_size=1)
    comment = _request_file(tmp_path / "comment.jsonl", "comment", comment_rows, batch_size=1)

    metadata = local_llm.run_context_pair(
        title, comment, tmp_path / "smoke", generator=lambda messages: _response(
            [json.loads(line) for line in messages[1]["content"].splitlines()]), max_batches=1)

    assert metadata["complete"] is False
    assert metadata["requested_rows_per_mode"] == 2
    assert metadata["processed_rows_per_mode"] == {"title": 1, "comment": 1}
    assert metadata["processed_batches_per_mode"] == {"title": 1, "comment": 1}


def test_cli_with_injected_generator_reports_completion(tmp_path, capsys):
    title = _request_file(tmp_path / "title.jsonl", "title", [_input_row()])
    comment = _request_file(tmp_path / "comment.jsonl", "comment",
                            [_input_row(topic=False)])
    assert local_llm.main([
        "--title-requests", str(title), "--comment-requests", str(comment),
        "--output-dir", str(tmp_path / "cli"),
    ], generator=lambda messages: _response(
        [json.loads(line) for line in messages[1]["content"].splitlines()])) == 0
    assert "完整覆盖=True" in capsys.readouterr().out


@pytest.mark.parametrize("change,match", [
    (lambda batch: batch.update(batch_id="../../outside"), "batch_id"),
    (lambda batch: batch.update(prompt_version=True), "prompt_version"),
    (lambda batch: batch["messages"][0].update(content=" "), "messages schema"),
])
def test_request_loader_rejects_unsafe_batch_names_and_invalid_prompt_schema(tmp_path, change, match):
    path = _request_file(tmp_path / "requests.jsonl", "title", [_input_row()])
    batch = json.loads(path.read_text(encoding="utf-8"))
    change(batch)
    path.write_text(json.dumps(batch, ensure_ascii=False), encoding="utf-8")
    with pytest.raises(local_llm.ContextInferenceError, match=match):
        local_llm.load_context_requests(path, "title")


def test_request_loader_rejects_unexpected_input_fields(tmp_path):
    path = _request_file(tmp_path / "requests.jsonl", "title",
                         [{**_input_row(), "reference_sentiment": "positive"}])
    with pytest.raises(local_llm.ContextInferenceError, match="字段"):
        local_llm.load_context_requests(path, "title")


@pytest.mark.parametrize("field,value,match", [
    ("sentiment_pred", ["positive"], "标签无效"),
    ("sarcasm_pred", {"yes": True}, "标签无效"),
    ("confidence", True, "confidence"),
    ("confidence", float("nan"), "confidence"),
    ("context_sufficient", "false", "布尔值"),
    ("rationale", " " , "rationale"),
    ("comment", "被模型改写", "与输入不一致"),
])
def test_parser_rejects_malformed_prediction_fields(field, value, match):
    response = json.loads(_response([_input_row()]))
    response[field] = value
    with pytest.raises(local_llm.ContextInferenceError, match=match):
        local_llm.parse_batch_predictions(
            json.dumps(response), [_input_row()], context_mode="title",
            model="unit-model", revision="rev", batch_id="batch-0001")


@pytest.mark.parametrize("suffix", ['\n{"run_id":', '\n]'])
def test_parser_rejects_truncated_or_malformed_tail_instead_of_silently_skipping_it(suffix):
    with pytest.raises(local_llm.ContextInferenceError, match="无效或截断"):
        local_llm.parse_batch_predictions(
            _response([_input_row()]) + suffix, [_input_row()], context_mode="title",
            model="unit-model", revision="rev", batch_id="batch-0001")


@pytest.mark.parametrize("field,value,match", [
    ("batch_id", "batch-altered", "batch_id 不同"),
    ("prompt", "altered prompt", "system prompt 不同"),
    ("aid", 2, "键或顺序不同"),
])
def test_pair_rejects_changed_batch_prompt_or_keys_before_calling_model(tmp_path, field, value, match):
    title = _request_file(tmp_path / "title.jsonl", "title", [_input_row()])
    comment = _request_file(tmp_path / "comment.jsonl", "comment", [_input_row(topic=False)])
    batch = json.loads(comment.read_text(encoding="utf-8"))
    if field == "prompt":
        batch["messages"][0]["content"] = value
    elif field == "aid":
        row = json.loads(batch["messages"][1]["content"])
        row[field] = value
        batch["messages"][1]["content"] = json.dumps(row)
    else:
        batch[field] = value
    comment.write_text(json.dumps(batch), encoding="utf-8")
    calls = []
    with pytest.raises(local_llm.ContextInferenceError, match=match):
        local_llm.run_context_pair(title, comment, tmp_path / "output",
                                   generator=lambda messages: calls.append(messages))
    assert calls == []
    assert not (tmp_path / "output").exists()


def test_failed_batch_preserves_previous_progress_and_raw_error(tmp_path):
    rows = [_input_row(1), _input_row(2)]
    title = _request_file(tmp_path / "title.jsonl", "title", rows, batch_size=1)
    comment = _request_file(tmp_path / "comment.jsonl", "comment",
                            [{k: v for k, v in row.items() if k != "topic"} for row in rows],
                            batch_size=1)
    calls = []

    def generate(messages):
        calls.append(messages)
        return _response([rows[0]]) if len(calls) == 1 else "{"

    output = tmp_path / "failed"
    with pytest.raises(local_llm.ContextInferenceError, match="截断"):
        local_llm.run_context_pair(title, comment, output, generator=generate)

    progress = [json.loads(line) for line in (output / "title.progress.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [row["aid"] for row in progress] == [1]
    error = json.loads((output / "failed-title-batch-0002.json").read_text(encoding="utf-8"))
    assert error["batch_id"] == "batch-0002" and error["raw_response"] == "{"
    assert not (output / "title-predictions.jsonl").exists()
    assert not (output / "metadata.json").exists()
    assert len(calls) == 2


def test_nonstring_generator_output_is_recorded_without_masking_original_error(tmp_path):
    title = _request_file(tmp_path / "title.jsonl", "title", [_input_row()])
    comment = _request_file(tmp_path / "comment.jsonl", "comment", [_input_row(topic=False)])
    output = tmp_path / "invalid-generator"
    with pytest.raises(local_llm.ContextInferenceError, match="必须返回字符串"):
        local_llm.run_context_pair(title, comment, output, generator=lambda _: {1, 2})
    error = json.loads((output / "failed-title-batch-0001.json").read_text(encoding="utf-8"))
    assert error["raw_response"] == "{1, 2}"
