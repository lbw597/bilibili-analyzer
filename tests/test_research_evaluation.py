import json
from itertools import permutations

import pytest

import research_evaluation as evaluation
from llm_sentiment import save_labels


FIELDS = ("run_id", "aid", "rpid", "topic", "comment", "gold_sentiment", "sarcasm")


def _row(aid, rpid, topic, comment, sentiment, sarcasm="no"):
    return {"run_id": "run1", "aid": aid, "rpid": rpid, "topic": topic,
            "comment": comment, "gold_sentiment": sentiment, "sarcasm": sarcasm}


def _make_run(tmp_path):
    run = tmp_path / "run1"
    video = run / "1_视频甲"
    video.mkdir(parents=True)
    comments = [
        {"rpid": 101, "content": "太好看了"},
        {"rpid": 102, "content": "这也太烂了"},
        {"rpid": 103, "content": "什么时候更新"},
    ]
    (video / "comments.json").write_text(json.dumps(comments, ensure_ascii=False), encoding="utf-8")
    save_labels(str(video), {"101": "正1", "102": "负2", "103": "中4"}, "deepseek-chat")
    return run


def test_load_annotations_jsonl_strict_and_normalizes(tmp_path):
    path = tmp_path / "pilot.jsonl"
    path.write_text(json.dumps(_row(1, 2, "标题", "好看", "positive"), ensure_ascii=False) + chr(10),
                    encoding="utf-8")

    rows = evaluation.load_annotations(str(path))

    assert rows[0]["aid"] == 1 and rows[0]["rpid"] == 2
    assert rows[0]["gold_sentiment"] == "positive"


def test_load_annotations_csv_and_rejects_invalid_gold(tmp_path):
    path = tmp_path / "pilot.csv"
    path.write_text(",".join(FIELDS) + chr(10) +
                    "run1,1,2,标题,评论,not-a-label,no" + chr(10), encoding="utf-8")

    with pytest.raises(evaluation.AnnotationValidationError, match="gold_sentiment"):
        evaluation.load_annotations(str(path))


def test_load_annotations_rejects_duplicate_keys(tmp_path):
    path = tmp_path / "pilot.jsonl"
    value = json.dumps(_row(1, 2, "标题", "好看", "positive"), ensure_ascii=False)
    path.write_text(value + chr(10) + value + chr(10), encoding="utf-8")

    with pytest.raises(evaluation.AnnotationValidationError, match="重复"):
        evaluation.load_annotations(str(path))


def test_classification_and_binary_metrics():
    metrics = evaluation.classification_metrics(
        ["positive", "neutral", "negative"],
        ["positive", "negative", "negative"],
        evaluation.SENTIMENT_LABELS,
    )
    assert metrics["accuracy"] == pytest.approx(2 / 3)
    assert metrics["per_class"]["positive"]["recall"] == 1
    assert metrics["confusion_matrix"][1][2] == 1

    binary = evaluation.binary_metrics(["yes", "no", "yes"], ["yes", "yes", "no"])
    assert binary["precision"] == pytest.approx(0.5)
    assert binary["recall"] == pytest.approx(0.5)
    assert evaluation.average_precision(["yes", "no", "yes"], [0.9, 0.8, 0.1]) == pytest.approx(5 / 6)


def test_average_precision_is_invariant_to_tied_score_input_order():
    pairs = [("yes", 0.8), ("no", 0.8), ("yes", 0.2), ("no", 0.1)]
    for ordered in permutations(pairs):
        truths, scores = zip(*ordered)
        assert evaluation.average_precision(truths, scores) == pytest.approx(7 / 12)
    assert evaluation.average_precision(["yes", "no"], [0.5, 0.5]) == 0.5


@pytest.mark.parametrize("scores", [[float("nan")], [float("inf")], ["invalid"]])
def test_average_precision_rejects_nonfinite_or_invalid_scores(scores):
    with pytest.raises(evaluation.EvaluationError, match="有限数字"):
        evaluation.average_precision(["yes"], scores)


@pytest.mark.parametrize("label", ["错1", "正9", "neutral", "正1extra", "", None, 31])
def test_cached_llm_compact_label_requires_valid_enumerations(label):
    assert evaluation._llm_sentiment(label) is None
    assert evaluation._llm_sentiment("正1") == "positive"
    assert evaluation._llm_sentiment("中7") == "neutral"
    assert evaluation._llm_sentiment("负2") == "negative"


def test_group_bootstrap_is_reproducible():
    rows = [{"aid": 1, "ok": 1}, {"aid": 1, "ok": 0}, {"aid": 2, "ok": 1}]
    score = lambda sample: sum(row["ok"] for row in sample) / len(sample)

    first = evaluation.group_bootstrap(rows, score, iterations=50, seed=7)
    second = evaluation.group_bootstrap(rows, score, iterations=50, seed=7)

    assert first == second
    assert first["groups"] == 2 and len(first["ci95"]) == 2


def test_external_prediction_rows_include_sarcasm_pr_auc():
    rows = [
        {"aid": 1, "gold_sentiment": "positive", "sarcasm": "yes",
         "predicted_sentiment": "positive", "predicted_sarcasm": "yes", "sarcasm_score": 0.9},
        {"aid": 1, "gold_sentiment": "negative", "sarcasm": "no",
         "predicted_sentiment": "neutral", "predicted_sarcasm": "yes", "sarcasm_score": 0.8},
        {"aid": 2, "gold_sentiment": "neutral", "sarcasm": "no",
         "predicted_sentiment": "neutral", "predicted_sarcasm": "no", "sarcasm_score": 0.1},
    ]

    result = evaluation.evaluate_prediction_rows(rows)

    assert result["sentiment"]["n"] == 3
    assert result["sarcasm"]["f1"] == pytest.approx(2 / 3)
    assert result["sarcasm"]["pr_auc"] == pytest.approx(1.0)


def test_external_prediction_rows_exclude_missing_source_from_sarcasm_and_score_metrics():
    rows = [
        {"aid": 1, "gold_sentiment": "positive", "sarcasm": "yes",
         "predicted_sentiment": "positive", "predicted_sarcasm": "yes", "sarcasm_score": 0.9,
         "source_found": True},
        {"aid": 2, "gold_sentiment": "negative", "sarcasm": "no",
         "predicted_sentiment": "negative", "predicted_sarcasm": "no", "sarcasm_score": 0.1,
         "source_found": True},
        {"aid": 3, "gold_sentiment": "positive", "sarcasm": "yes",
         "predicted_sentiment": "positive", "predicted_sarcasm": "no", "sarcasm_score": 0.0,
         "source_found": False},
    ]

    result = evaluation.evaluate_prediction_rows(rows)

    assert result["sentiment"]["total"] == 3
    assert result["sentiment"]["resolved"] == 2
    assert result["sentiment"]["missing_or_unavailable"] == 1
    assert result["sentiment"]["coverage"] == pytest.approx(2 / 3)
    assert result["sarcasm"]["n"] == 2
    assert result["sarcasm"]["score_n"] == 2
    assert result["sarcasm"]["pr_auc"] == pytest.approx(1.0)


def test_external_prediction_rows_require_prediction_schema():
    with pytest.raises(evaluation.EvaluationError, match="缺少字段"):
        evaluation.evaluate_prediction_rows([{"aid": 1, "gold_sentiment": "positive", "sarcasm": "no"}])
    with pytest.raises(evaluation.EvaluationError, match="positive"):
        evaluation.binary_metrics(["yes"], ["yes"], positive="maybe")


def test_external_prediction_uncertain_is_abstention_not_a_polarity():
    rows = [
        {"aid": 1, "gold_sentiment": "positive", "sarcasm": "no",
         "sentiment_pred": "positive"},
        {"aid": 2, "gold_sentiment": "negative", "sarcasm": "no",
         "sentiment_pred": "uncertain"},
        {"aid": 3, "gold_sentiment": "neutral", "sarcasm": "yes",
         "sentiment_pred": "negative"},
    ]

    result = evaluation.evaluate_prediction_rows(rows, sentiment_field="sentiment_pred")

    assert result["sentiment"]["n"] == 2
    assert result["sentiment"]["accuracy"] == pytest.approx(0.5)
    assert result["sentiment"]["total"] == 3
    assert result["sentiment"]["resolved"] == 2
    assert result["sentiment"]["abstained"] == 1
    assert result["sentiment"]["missing_or_unavailable"] == 0
    assert result["sentiment"]["coverage"] == pytest.approx(2 / 3)


def test_align_and_evaluate_dictionary_and_cached_llm(tmp_path):
    run = _make_run(tmp_path)
    annotations = [
        _row(1, 101, "视频甲", "太好看了", "positive"),
        _row(1, 102, "视频甲", "这也太烂了", "negative"),
        _row(1, 103, "视频甲", "什么时候更新", "neutral"),
        _row(1, 999, "视频甲", "缺失来源", "neutral"),
    ]

    aligned, coverage = evaluation.align_baselines(annotations, str(run))
    report = evaluation.evaluate(annotations, str(run), bootstrap=20, seed=3)

    assert coverage["source_found"] == 3
    assert coverage["dictionary_predicted"] == 3
    assert coverage["llm_predicted"] == 3
    assert aligned[0]["dictionary_sentiment"] == "positive"
    assert report["models"]["dictionary"]["sentiment"]["n"] == 3
    assert report["models"]["dictionary"]["sentiment"]["bootstrap_accuracy"]["groups"] == 1
    assert report["models"]["dictionary"]["sarcasm"]["n"] == 0


def test_alignment_rejects_comment_mismatch(tmp_path):
    run = _make_run(tmp_path)
    with pytest.raises(evaluation.EvaluationError, match="comment 与来源评论不一致"):
        evaluation.align_baselines([_row(1, 101, "视频甲", "错误文本", "positive")], str(run))


def test_alignment_verifies_topic_against_source_stats_title(tmp_path):
    run = _make_run(tmp_path)
    (run / "1_视频甲" / "stats.json").write_text(
        json.dumps({"video_info": {"title": "完整视频标题"}}, ensure_ascii=False), encoding="utf-8")
    with pytest.raises(evaluation.EvaluationError, match="topic 与来源标题不一致"):
        evaluation.align_baselines([_row(1, 101, "视频甲", "太好看了", "positive")], str(run))
    aligned, _ = evaluation.align_baselines(
        [_row(1, 101, "完整视频标题", "太好看了", "positive")], str(run))
    assert aligned[0]["source_found"]


def test_invalid_cached_llm_label_is_excluded_from_coverage(tmp_path):
    run = _make_run(tmp_path)
    save_labels(str(run / "1_视频甲"), {"101": "错1"}, "deepseek-chat")
    _, coverage = evaluation.align_baselines(
        [_row(1, 101, "视频甲", "太好看了", "positive")], str(run))
    assert coverage["dictionary_predicted"] == 1
    assert coverage["llm_predicted"] == 0


def test_align_supports_multiple_runs_with_same_aid_and_rpid(tmp_path):
    run1 = _make_run(tmp_path)
    run2 = tmp_path / "run2"
    video = run2 / "1_视频乙"
    video.mkdir(parents=True)
    (video / "comments.json").write_text(
        json.dumps([{"rpid": 101, "content": "这也太烂了"}], ensure_ascii=False),
        encoding="utf-8",
    )
    annotations = [
        _row(1, 101, "视频甲", "太好看了", "positive"),
        {**_row(1, 101, "视频乙", "这也太烂了", "negative"), "run_id": run2.name},
    ]

    aligned, coverage = evaluation.align_baselines(annotations, [str(run1), str(run2)])

    assert coverage["source_found"] == 2
    assert aligned[0]["dictionary_sentiment"] == "positive"
    assert aligned[1]["dictionary_sentiment"] == "negative"
    report = evaluation.evaluate(annotations, [str(run1), str(run2)], bootstrap=20, seed=11)
    assert report["models"]["dictionary"]["sentiment"]["bootstrap_accuracy"]["groups"] == 1


def test_sarcasm_bootstrap_groups_same_aid_across_runs():
    rows = [
        {"run_id": "run1", "aid": 1, "gold_sentiment": "positive", "sarcasm": "no",
         "predicted_sentiment": "positive", "predicted_sarcasm": "no"},
        {"run_id": "run2", "aid": 1, "gold_sentiment": "negative", "sarcasm": "yes",
         "predicted_sentiment": "negative", "predicted_sarcasm": "yes"},
    ]
    report = evaluation.evaluate_prediction_rows(rows, bootstrap=20, seed=3)
    assert report["sentiment"]["bootstrap_accuracy"]["groups"] == 1
    assert report["sarcasm"]["bootstrap_f1"]["groups"] == 1
