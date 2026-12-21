import json

import pytest

import research_context_compare as comparison


def _prediction(aid=1, *, mode="title", sentiment="neutral", sarcasm="no", sufficient=True):
    row = {
        "run_id": "private-run-token", "aid": aid, "rpid": str(9876500 + aid),
        "comment": f"private-comment-token-{aid}",
        "sentiment_pred": sentiment, "sarcasm_pred": sarcasm,
        "context_sufficient": sufficient, "confidence": 0.8, "rationale": "判断依据",
        "context_mode": mode, "model": "unit-model", "model_revision": "pinned-revision",
        "prompt_version": 1,
    }
    if mode == "title":
        row["topic"] = f"private-topic-token-{aid}"
    return row


def _reference(aid=1, *, sentiment="neutral", sarcasm="no"):
    row = _prediction(aid)
    return {
        **{field: row[field] for field in ("run_id", "aid", "rpid", "topic", "comment")},
        "codex_sentiment": sentiment, "codex_sarcasm": sarcasm,
        "codex_confidence": 0.8, "judgement_source": "subjective_not_gold",
    }


def _jsonl(path, rows):
    path.write_text("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows),
                    encoding="utf-8")
    return path


def _inputs(tmp_path, title_rows=None, comment_rows=None):
    return (
        _jsonl(tmp_path / "title.jsonl", title_rows if title_rows is not None else [_prediction()]),
        _jsonl(tmp_path / "comment.jsonl", comment_rows if comment_rows is not None else [
            _prediction(mode="comment")]),
    )


def test_pairing_uses_keys_and_handles_uncertainty_separately_from_neutral(tmp_path):
    title, comment = _inputs(tmp_path, [
        _prediction(1, sentiment="positive", sarcasm="yes", sufficient=True),
        _prediction(2, sentiment="uncertain", sarcasm="uncertain", sufficient=False),
    ], [
        _prediction(2, mode="comment", sentiment="neutral", sarcasm="no", sufficient=True),
        _prediction(1, mode="comment", sentiment="negative", sarcasm="uncertain", sufficient=False),
    ])

    report, rows = comparison.compare_context_pair(title, comment, expected_rows=4)

    assert [row["aid"] for row in rows] == [1, 2]
    assert report["coverage"]["paired_rows"] == 2
    assert report["coverage"]["paired_coverage"] == 0.5
    assert report["coverage"]["fully_covers_expected"] is False
    assert report["shared_keys_by_mode"]["title"]["sentiment_uncertain_rate"] == 0.5
    matrix = report["sentiment_transitions"]["matrix"]
    assert matrix["negative"]["positive"] == 1
    assert matrix["neutral"]["uncertain"] == 1
    assert report["sentiment_transitions"]["changed_count"] == 2
    assert report["context_sufficient_transitions"]["counts"] == {
        "false_to_false": 0, "false_to_true": 1, "true_to_false": 1, "true_to_true": 0}
    assert report["reference"] is None


def test_unsupported_prediction_capabilities_are_not_reported_as_outputs(tmp_path):
    title_row = _prediction(sarcasm=None, sufficient=None)
    comment_row = _prediction(mode="comment", sarcasm=None, sufficient=None)
    capabilities = {"sentiment": True, "sarcasm": False, "context_sufficient": False}
    title_row["prediction_capabilities"] = dict(capabilities)
    comment_row["prediction_capabilities"] = dict(capabilities)
    title, comment = _inputs(tmp_path, [title_row], [comment_row])
    reference = _jsonl(tmp_path / "reference.jsonl", [_reference()])

    report, rows = comparison.compare_context_pair(
        title, comment, reference_path=reference, expected_rows=1)
    output = comparison.write_context_comparison(report, rows, tmp_path / "unsupported-report")
    markdown = (output / "comparison.md").read_text(encoding="utf-8")

    assert report["prediction_capabilities"] == capabilities
    assert report["all_available_by_mode"]["title"]["sarcasm_counts"] is None
    assert report["all_available_by_mode"]["title"]["sarcasm_uncertain_rate"] is None
    assert report["all_available_by_mode"]["title"]["context_sufficient_count"] is None
    assert report["sarcasm_transitions"]["matrix"] is None
    assert report["context_sufficient_transitions"]["counts"] is None
    assert report["reference"]["title"]["sarcasm"]["available"] is False
    assert report["reference"]["title"]["by_reference_sarcasm"] is None
    assert report["reference"]["sarcasm_change_on_shared_keys"]["jointly_resolved_rows"] is None
    assert "未建模" in markdown


def test_legacy_bert_placeholders_are_inferred_as_unmodeled(tmp_path):
    title_row = _prediction(sarcasm="uncertain", sufficient=False)
    comment_row = _prediction(mode="comment", sarcasm="uncertain", sufficient=False)
    for row in (title_row, comment_row):
        row["model"] = "senlou/weibo-sentiment-chinese-bert"

    title, comment = _inputs(tmp_path, [title_row], [comment_row])

    report, pairs = comparison.compare_context_pair(title, comment, expected_rows=1)

    assert report["prediction_capabilities"] == {
        "sentiment": True, "sarcasm": False, "context_sufficient": False,
    }
    assert pairs[0]["title_prediction"]["sarcasm_pred"] is None
    assert pairs[0]["title_prediction"]["context_sufficient"] is None
    assert report["all_available_by_mode"]["title"]["sarcasm_uncertain_rate"] is None


def test_legacy_cemotion_rows_infer_version_and_drop_comment_topic(tmp_path):
    title_row = _prediction()
    comment_row = _prediction(mode="comment")
    for row in (title_row, comment_row):
        row.update({
            "model": "Cemotion@2.2.3",
            "model_revision": "legacy-assets-sha256:synthetic",
            "adapter_version": 1,
        })
        row.pop("prompt_version")
        row.pop("sarcasm_pred")
        row.pop("context_sufficient")
        row.pop("prediction_capabilities", None)
    comment_row["topic"] = "legacy title carried by old exporter"
    title, comment = _inputs(tmp_path, [title_row], [comment_row])

    report, pairs = comparison.compare_context_pair(title, comment, expected_rows=1)

    assert report["prompt_version"] == 1
    assert report["prediction_capabilities"] == {
        "sentiment": True, "sarcasm": False, "context_sufficient": False,
    }
    assert "topic" not in pairs[0]["comment_prediction"]
    assert report["sarcasm_transitions"]["available"] is False


def test_legacy_qwen_rows_keep_existing_full_capability_format(tmp_path):
    title_row = _prediction(sarcasm="yes", sufficient=True)
    comment_row = _prediction(mode="comment", sarcasm="no", sufficient=False)
    for row in (title_row, comment_row):
        row["model"] = "Qwen/Qwen2.5-0.5B-Instruct"

    title, comment = _inputs(tmp_path, [title_row], [comment_row])

    report, _ = comparison.compare_context_pair(title, comment)

    assert report["prediction_capabilities"] == {
        "sentiment": True, "sarcasm": True, "context_sufficient": True,
    }
    assert report["sarcasm_transitions"]["available"] is True
    assert report["context_sufficient_transitions"]["available"] is True


def test_equal_key_sets_do_not_claim_full_dataset_coverage_without_expected_size(tmp_path):
    title, comment = _inputs(tmp_path)

    report, _ = comparison.compare_context_pair(title, comment)

    assert report["coverage"]["paired_key_sets_equal"] is True
    assert report["coverage"]["fully_covers_expected"] is None
    assert report["coverage"]["paired_coverage"] is None


def test_unequal_keys_require_explicit_partial_pairing_and_keep_all_mode_counts(tmp_path):
    title, comment = _inputs(tmp_path, [_prediction(1), _prediction(2)], [
        _prediction(2, mode="comment"), _prediction(3, mode="comment")])
    with pytest.raises(ValueError, match="键集合不一致"):
        comparison.compare_context_pair(title, comment)

    report, rows = comparison.compare_context_pair(title, comment, allow_partial=True, expected_rows=3)

    assert len(rows) == 1 and rows[0]["aid"] == 2
    assert report["coverage"]["title_only_rows"] == 1
    assert report["coverage"]["comment_only_rows"] == 1
    assert report["coverage"]["paired_coverage"] == pytest.approx(1 / 3)
    assert report["all_available_by_mode"]["title"]["rows"] == 2
    assert report["shared_keys_by_mode"]["title"]["rows"] == 1


@pytest.mark.parametrize("mutation,match", [
    ({"comment": "different"}, "正文不一致"),
    ({"model_revision": "other-revision"}, "两组模型"),
    ({"model": "another-model"}, "两组模型"),
    ({"prompt_version": 2}, "两组模型"),
    ({"context_mode": "title"}, "context_mode"),
    ({"context_sufficient": "false"}, "必须为布尔值"),
    ({"sentiment_pred": "maybe"}, "sentiment_pred 无效"),
    ({"sarcasm_pred": "maybe"}, "sarcasm_pred 无效"),
    ({"topic": "unexpected"}, "不应包含 topic"),
])
def test_rejects_mismatched_context_model_or_prediction_schema(tmp_path, mutation, match):
    comment_row = _prediction(mode="comment")
    comment_row.update(mutation)
    title, comment = _inputs(tmp_path, comment_rows=[comment_row])
    with pytest.raises(ValueError, match=match):
        comparison.compare_context_pair(title, comment)


def test_rejects_mixed_model_revision_within_a_mode_and_duplicate_keys(tmp_path):
    rows = [_prediction(1), _prediction(2)]
    rows[1]["model_revision"] = "different"
    title, comment = _inputs(tmp_path, rows, [
        _prediction(1, mode="comment"), _prediction(2, mode="comment")])
    with pytest.raises(ValueError, match="混用了"):
        comparison.compare_context_pair(title, comment)
    _jsonl(title, [_prediction(1), _prediction(1)])
    with pytest.raises(ValueError, match="重复"):
        comparison.compare_context_pair(title, comment)


def test_rejects_pairs_from_different_experiment_runs(tmp_path):
    title_row = _prediction()
    comment_row = _prediction(mode="comment")
    for row, experiment_id in ((title_row, "title-experiment"),
                               (comment_row, "comment-experiment")):
        row.update({
            "experiment_id": experiment_id, "inference_device": "cpu",
            "inference_dtype": "torch.float32", "inference_max_new_tokens": 128,
            "generation_mode": "greedy_json_schema_per_row",
        })
    title, comment = _inputs(tmp_path, [title_row], [comment_row])

    with pytest.raises(ValueError, match="推理配置不一致"):
        comparison.compare_context_pair(title, comment)


def test_subjective_reference_changes_use_jointly_resolved_rows_and_show_abstentions(tmp_path):
    title, comment = _inputs(tmp_path, [
        _prediction(1, sentiment="positive", sarcasm="yes"),
        _prediction(2, sentiment="uncertain", sarcasm="uncertain"),
        _prediction(3, sentiment="negative", sarcasm="no"),
        _prediction(4, sentiment="positive", sarcasm="uncertain"),
    ], [
        _prediction(1, mode="comment", sentiment="negative", sarcasm="no"),
        _prediction(2, mode="comment", sentiment="negative", sarcasm="yes"),
        _prediction(3, mode="comment", sentiment="neutral", sarcasm="uncertain"),
        _prediction(4, mode="comment", sentiment="positive", sarcasm="uncertain"),
    ])
    reference = _jsonl(tmp_path / "reference.jsonl", [
        _reference(1, sentiment="positive", sarcasm="no"),
        _reference(2, sentiment="negative", sarcasm="yes"),
        _reference(3, sentiment="neutral", sarcasm="no"),
        _reference(4, sentiment="positive", sarcasm="uncertain"),
        _reference(5),
    ])

    report, rows = comparison.compare_context_pair(title, comment, reference_path=reference)

    assert report["coverage"]["paired_coverage"] == 0.8
    assert report["reference"]["kind"] == "subjective_not_gold"
    assert report["reference"]["title"]["sentiment"]["n"] == 3
    assert report["reference"]["comment"]["sentiment"]["n"] == 4
    change = report["reference"]["sentiment_change_on_shared_keys"]
    assert change["jointly_resolved_rows"] == 3
    assert change["closer_to_reference"] == change["farther_from_reference"] == 1
    assert change["title_agreement_jointly_resolved"] == pytest.approx(2 / 3)
    assert change["comment_agreement_jointly_resolved"] == pytest.approx(2 / 3)
    assert change["comment_resolved_title_uncertain"] == 1
    assert change["title_uncertain_comment_matches_reference"] == 1
    sarcasm = report["reference"]["sarcasm_change_on_shared_keys"]
    assert sarcasm["jointly_resolved_rows"] == 1
    assert sarcasm["farther_from_reference"] == 1
    assert sarcasm["reference_uncertain_rows"] == 1
    assert sarcasm["comment_uncertain_title_resolved"] == 1
    assert sarcasm["newly_resolved_title_matches_reference"] == 1
    assert rows[0]["reference_sentiment"] == "positive"


def test_reference_requires_explicit_subjective_fields_and_matching_text(tmp_path):
    title, comment = _inputs(tmp_path)
    row = _reference()
    del row["codex_sentiment"]
    row["gold_sentiment"] = "neutral"
    reference = _jsonl(tmp_path / "reference.jsonl", [row])
    with pytest.raises(ValueError, match="不会读取 gold_sentiment"):
        comparison.compare_context_pair(title, comment, reference_path=reference)
    row = _reference()
    row["topic"] = "different topic"
    _jsonl(reference, [row])
    with pytest.raises(ValueError, match="topic 不一致"):
        comparison.compare_context_pair(title, comment, reference_path=reference)


def test_rejects_prediction_keys_outside_reference_and_bad_expected_count(tmp_path):
    title, comment = _inputs(tmp_path, [_prediction(1), _prediction(2)], [
        _prediction(1, mode="comment"), _prediction(2, mode="comment")])
    reference = _jsonl(tmp_path / "reference.jsonl", [_reference()])
    with pytest.raises(ValueError, match="以外的键"):
        comparison.compare_context_pair(title, comment, reference_path=reference)
    with pytest.raises(ValueError, match="超过 expected_rows"):
        comparison.compare_context_pair(title, comment, expected_rows=1)
    with pytest.raises(ValueError, match="正整数"):
        comparison.compare_context_pair(title, comment, expected_rows=True)
    _jsonl(reference, [_reference(1), _reference(2)])
    with pytest.raises(ValueError, match="参考文件条数不一致"):
        comparison.compare_context_pair(title, comment, reference_path=reference, expected_rows=3)


def test_aggregate_outputs_omit_private_keys_text_and_paths_and_refuse_overwrite(tmp_path):
    title, comment = _inputs(tmp_path)
    reference = _jsonl(tmp_path / "reference.jsonl", [_reference()])
    report, rows = comparison.compare_context_pair(title, comment, reference_path=reference)
    output = comparison.write_context_comparison(report, rows, tmp_path / "comparison")

    for filename in ("comparison.json", "comparison.md"):
        aggregate = (output / filename).read_text(encoding="utf-8")
        assert "private-run-token" not in aggregate
        assert "private-comment-token" not in aggregate
        assert "private-topic-token" not in aggregate
        assert "9876501" not in aggregate
        assert str(tmp_path) not in aggregate
        assert '"run_id"' not in aggregate
    private = (output / "paired-rows.jsonl").read_text(encoding="utf-8")
    assert "private-comment-token" in private
    assert (output / "disagreements.jsonl").read_text(encoding="utf-8") == ""
    with pytest.raises(ValueError, match="避免覆盖"):
        comparison.write_context_comparison(report, rows, output)
    assert (output / "paired-rows.jsonl").read_text(encoding="utf-8") == private


def test_cli_writes_new_bundle_and_returns_validation_errors(tmp_path, capsys):
    title, comment = _inputs(tmp_path, [_prediction(sentiment="positive")])
    output = tmp_path / "cli-result"
    args = ["--title-predictions", str(title), "--comment-predictions", str(comment),
            "--expected-rows", "2", "--output-dir", str(output)]
    assert comparison.main(args) == 0
    assert "不是金标准确率" in capsys.readouterr().out
    assert json.loads((output / "comparison.json").read_text(encoding="utf-8"))["coverage"]["paired_rows"] == 1
    assert len((output / "disagreements.jsonl").read_text(encoding="utf-8").splitlines()) == 1
    assert comparison.main(args) == 2
    assert "避免覆盖" in capsys.readouterr().err
