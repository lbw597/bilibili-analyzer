import json

import pytest

import research_cli
import research_reference as reference


def _row(aid=1, *, sentiment="neutral", sarcasm="no", text="内容", topic="标题"):
    return {
        "run_id": "run-1", "aid": aid, "rpid": aid + 100,
        "topic": topic, "comment": text,
        "judgement_source": "manual_subjective_review_not_gold",
        "codex_sentiment": sentiment, "codex_sarcasm": sarcasm,
        "codex_confidence": 0.8, "note": "上下文参考意见",
    }


def _jsonl(path, rows):
    path.write_text("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows),
                    encoding="utf-8")
    return path


def test_compare_dictionary_to_subjective_reference_and_by_sarcasm(tmp_path, monkeypatch):
    source = _jsonl(tmp_path / "reference.jsonl", [
        _row(1, sentiment="positive", sarcasm="yes", text="same"),
        _row(2, sentiment="negative", sarcasm="no", text="same"),
        _row(3, sentiment="neutral", sarcasm="uncertain", text="same"),
    ])
    monkeypatch.setattr(reference, "analyze_sentiment", lambda _: "neutral")

    report, rows = reference.compare_reference(source)

    assert report["reference_kind"] == "subjective_not_gold"
    assert report["sentiment"]["matched_count"] == 1
    assert report["sentiment"]["agreement_rate"] == pytest.approx(1 / 3)
    assert report["sentiment"]["n"] == 3
    assert report["by_reference_sarcasm"]["yes"]["matched_count"] == 0
    assert report["by_reference_sarcasm"]["uncertain"]["matched_count"] == 1
    assert rows[0]["judgement_source"] == "manual_subjective_review_not_gold"
    assert rows[0]["sentiment_pred"] == "neutral"
    assert report["interpretation"].startswith("与单次主观意见")


def test_comparison_honours_missing_predictions_and_never_falls_back_to_gold(tmp_path):
    source_rows = [_row(1, sentiment="positive"), _row(2, sentiment="negative")]
    source_rows[0]["gold_sentiment"] = "positive"
    source = _jsonl(tmp_path / "reference.jsonl", source_rows)
    predictions = _jsonl(tmp_path / "predictions.jsonl", [
        {"run_id": "run-1", "aid": 1, "rpid": 101, "topic": "标题", "comment": "内容",
         "sentiment_pred": "positive", "sarcasm_pred": "yes"},
    ])

    report, rows = reference.compare_reference(source, predictions_path=predictions,
                                               model="context-llm")

    assert report["sentiment"]["matched_count"] == 1
    assert report["sentiment"]["n"] == 1
    assert report["sentiment"]["reference_count"] == 2
    assert report["missing_prediction_keys"] == [["run-1", 2, "102"]]
    assert report["sarcasm"]["n"] == 1
    assert rows[0]["sarcasm_pred"] == "yes"
    assert rows[1]["sentiment_pred"] is None


def test_binary_reference_subset_excludes_absent_neutral_class_from_macro_f1(tmp_path):
    source = _jsonl(tmp_path / "reference.jsonl", [
        _row(1, sentiment="positive"), _row(2, sentiment="negative"),
    ])
    predictions = _jsonl(tmp_path / "predictions.jsonl", [
        {"run_id": "run-1", "aid": 1, "rpid": 101, "sentiment_pred": "positive"},
        {"run_id": "run-1", "aid": 2, "rpid": 102, "sentiment_pred": "negative"},
    ])

    report, _ = reference.compare_reference(source, predictions_path=predictions)

    assert report["sentiment"]["labels"] == ["positive", "negative"]
    assert report["sentiment"]["descriptive_macro_f1"] == 1


@pytest.mark.parametrize("mutate,match", [
    (lambda row: row.update(topic=7), "topic 必须"),
    (lambda row: row.update(rpid="NaN"), "rpid 必须"),
])
def test_context_inputs_reject_malformed_rows(tmp_path, mutate, match):
    row = _row()
    mutate(row)
    source = _jsonl(tmp_path / "input.jsonl", [row])
    with pytest.raises(ValueError, match=match):
        reference.load_rows(source)


def test_external_alignment_checks_context_and_rejects_extra_prediction(tmp_path):
    source = _jsonl(tmp_path / "reference.jsonl", [_row()])
    wrong = {"run_id": "run-1", "aid": 1, "rpid": 101,
             "topic": "别的视频", "comment": "内容", "sentiment_pred": "neutral"}
    prediction_path = _jsonl(tmp_path / "predictions.jsonl", [wrong])
    with pytest.raises(ValueError, match="topic 不一致"):
        reference.compare_reference(source, predictions_path=prediction_path)
    wrong["topic"] = "标题"
    wrong["aid"] = 99
    _jsonl(prediction_path, [wrong])
    with pytest.raises(ValueError, match="以外的键"):
        reference.compare_reference(source, predictions_path=prediction_path)


def test_write_comparison_atomically_refuses_existing_output(tmp_path):
    # A compact valid report is produced by the public comparison path.
    source = _jsonl(tmp_path / "reference.jsonl", [_row()])
    report, records = reference.compare_reference(source)
    output = reference.write_comparison(report, records, tmp_path / "comparison")
    assert json.loads((output / "comparison.json").read_text(encoding="utf-8"))["reference_kind"] == "subjective_not_gold"
    assert json.loads((output / "comparison.jsonl").read_text(encoding="utf-8").strip())[
        "judgement_source"] == "manual_subjective_review_not_gold"
    with pytest.raises(ValueError, match="避免覆盖"):
        reference.write_comparison(report, records, output)


def test_export_context_requests_preserves_full_title_and_comment_and_can_ablate_title(tmp_path):
    text = "很长的表情评论" * 130
    title = "这是视频标题：好好好"
    source = _jsonl(tmp_path / "source.jsonl", [_row(text=text, topic=title), _row(2, text="评论2")])
    output = reference.export_context_requests(source, tmp_path / "with-title", batch_size=1)
    batches = [json.loads(line) for line in (output / "requests.jsonl").read_text(
        encoding="utf-8").splitlines()]
    first_payload = json.loads(batches[0]["messages"][1]["content"])
    assert len(batches) == 2
    assert first_payload["topic"] == title and first_payload["comment"] == text
    assert batches[0]["context_mode"] == "title"
    assert json.loads((output / "metadata.json").read_text(encoding="utf-8"))["full_text_preserved"]

    ablation = reference.export_context_requests(source, tmp_path / "without-title",
                                                 context_mode="comment")
    first_request = json.loads((ablation / "requests.jsonl").read_text(
        encoding="utf-8").splitlines()[0])
    first_payload = json.loads(first_request["messages"][1]["content"].splitlines()[0])
    second_payload = json.loads(first_request["messages"][1]["content"].splitlines()[1])
    assert "topic" not in first_payload
    assert first_payload["comment"] == text
    assert second_payload["comment"] == "评论2"


def test_export_does_not_overwrite_existing_directory(tmp_path):
    source = _jsonl(tmp_path / "source.jsonl", [_row()])
    output = tmp_path / "existing"
    output.mkdir()
    sentinel = output / "sentinel.txt"
    sentinel.write_text("preserve", encoding="utf-8")
    with pytest.raises(ValueError, match="避免覆盖"):
        reference.export_context_requests(source, output)
    assert sentinel.read_text(encoding="utf-8") == "preserve"


def test_cli_export_context_and_reference_comparison(tmp_path, capsys):
    source = _jsonl(tmp_path / "source.jsonl", [_row()])
    export = tmp_path / "requests"
    assert research_cli.main(["export-context", str(source), "--output-dir", str(export)]) == 0
    assert "未执行模型推理" in capsys.readouterr().out
    comparison = tmp_path / "comparison"
    assert research_cli.main(["compare-reference", str(source), "--output-dir", str(comparison)]) == 0
    output = capsys.readouterr().out
    assert "不是金标准确率" in output
    assert (comparison / "disagreements.jsonl").is_file()
