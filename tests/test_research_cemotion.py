import csv
import json

import pytest

from research_cemotion import (
    CEmotionError,
    calibrate_thresholds,
    classify_score,
    ensure_calibration_disjoint,
    load_rows,
    main,
    predict_scores,
    run_predictions,
    validate_rows,
)


def _row(aid, rpid, comment, *, split=None, label=None, run_id="run"):
    row = {"run_id": run_id, "aid": aid, "rpid": str(rpid), "topic": "topic", "comment": comment}
    if split is not None:
        row["split"] = split
    if label is not None:
        row["gold_sentiment"] = label
    return row


class FakeBackend:
    model_version = "fake-1"

    def __init__(self, scores):
        self.scores = scores
        self.calls = []

    def predict(self, texts):
        self.calls.append(list(texts))
        return [[text, self.scores[text]] for text in texts]


def _calibration():
    return [
        _row(20, 1, "very bad", split="validation", label="negative"),
        _row(21, 2, "neither bad nor good", split="validation", label="neutral"),
        _row(22, 3, "very good", split="validation", label="positive"),
    ]


def _test_rows():
    return [
        _row(30, 1, "test bad", split="test"),
        _row(31, 2, "test neutral", split="test"),
        _row(32, 3, "test good", split="test"),
    ]


def test_upstream_documented_batch_shape_sends_comments_only_and_validates_scores():
    rows = validate_rows([_row(1, 1, "comment only")])
    backend = FakeBackend({"comment only": 0.75})

    assert predict_scores(rows, backend, batch_size=1) == [0.75]
    assert backend.calls == [["comment only"]]

    class BadBackend:
        def predict(self, texts):
            return [["different text", 0.5]]

    with pytest.raises(CEmotionError, match="原文本"):
        predict_scores(rows, BadBackend())


def test_validation_calibration_finds_three_classes_and_records_metadata():
    rows = _calibration()
    scores = [0.1, 0.5, 0.9]
    result = calibrate_thresholds(rows, scores, model="Cemotion@fake-1", model_ver="fake-1")

    assert result["calibration"] == {
        "split": "validation", "sample_count": 3,
        "labels": ["negative", "neutral", "positive"], "macro_f1": 1.0,
    }
    assert result["thresholds"]["negative_below"] <= result["thresholds"]["positive_above"]
    assert [classify_score(score, result) for score in scores] == ["negative", "neutral", "positive"]


@pytest.mark.parametrize("split", ["train", "test", "", "validation-test"])
def test_calibration_rejects_any_non_validation_split(split):
    row = _row(1, 1, "text", split=split, label="positive")
    with pytest.raises(CEmotionError, match="validation"):
        calibrate_thresholds([row], [0.9], model="Cemotion@fake")


@pytest.mark.parametrize("label", ["uncertain", "", "positive-ish"])
def test_calibration_rejects_labels_outside_three_class_sentiment(label):
    row = _row(1, 1, "text", split="validation", label=label)
    with pytest.raises(CEmotionError, match="gold_sentiment"):
        calibrate_thresholds([row], [0.5], model="Cemotion@fake")


def test_calibration_rejects_global_video_overlap_across_different_runs():
    inference = [_row(7, 1, "held out", run_id="inference-run")]
    calibration = [_row(7, 2, "validation", split="validation", label="positive", run_id="cal-run")]
    with pytest.raises(CEmotionError, match="相同 aid"):
        ensure_calibration_disjoint(inference, calibration)


def test_calibration_rejects_duplicate_normalized_text_and_duplicate_cluster():
    calibration = [_row(20, 1, "ＣＡＴ   says hi", split="validation", label="neutral")]
    inference = [_row(30, 2, "cat says hi")]
    with pytest.raises(CEmotionError, match="重复评论文本"):
        ensure_calibration_disjoint(inference, calibration)

    calibration = [{**calibration[0], "comment": "another sentence", "duplicate_cluster_id": "text-x"}]
    inference = [{**inference[0], "duplicate_cluster_id": "text-x"}]
    with pytest.raises(CEmotionError, match="重复文本簇"):
        ensure_calibration_disjoint(inference, calibration)


def test_binary_default_is_explicitly_without_neutral_and_output_has_no_gold_fields():
    row = {**_row(30, 1, "good", label="positive"), "sarcasm": "no"}
    rows = validate_rows([row])
    backend = FakeBackend({"good": 0.8})
    predictions, thresholds = run_predictions(rows, backend)

    assert thresholds is None
    assert predictions[0]["sentiment_pred"] == "positive"
    assert predictions[0]["sentiment_score"] == 0.8
    assert set(predictions[0]) == {"run_id", "aid", "rpid", "topic", "comment", "model",
                                   "sentiment_pred", "sentiment_score"}
    assert "gold_sentiment" not in predictions[0] and "sarcasm" not in predictions[0]
    assert classify_score(0.5) == "positive"
    assert classify_score(0.499999) == "negative"


def test_run_predictions_calibrates_then_predicts_and_rejects_version_mismatch():
    calibration = _calibration()
    inference = _test_rows()
    scores = {
        "very bad": 0.1, "neither bad nor good": 0.5, "very good": 0.9,
        "test bad": 0.1, "test neutral": 0.5, "test good": 0.9,
    }
    backend = FakeBackend(scores)

    predictions, thresholds = run_predictions(inference, backend, calibration_rows=calibration)

    assert [row["sentiment_pred"] for row in predictions] == ["negative", "neutral", "positive"]
    assert thresholds["calibration"]["macro_f1"] == 1.0
    assert backend.calls == [["very bad", "neither bad nor good", "very good"],
                             ["test bad", "test neutral", "test good"]]
    mismatched = {**thresholds, "model_version": "different"}
    with pytest.raises(CEmotionError, match="版本"):
        run_predictions(inference, backend, thresholds=mismatched)


def test_threshold_mode_rejects_validation_in_inference_input():
    calibration = _calibration()
    scores = {"very bad": 0.1, "neither bad nor good": 0.5, "very good": 0.9}
    thresholds = calibrate_thresholds(calibration, [0.1, 0.5, 0.9],
                                      model="Cemotion@fake-1", model_ver="fake-1")
    validation_inference = [_row(30, 1, "held out", split="validation")]
    backend = FakeBackend({**scores, "held out": 0.5})

    with pytest.raises(CEmotionError, match="推理集不能包含 validation"):
        run_predictions(validation_inference, backend, thresholds=thresholds)


def test_programmatic_calibration_rejects_validation_in_inference_set():
    inference = [_row(30, 1, "test text", split="validation")]
    with pytest.raises(CEmotionError, match="推理集不能包含 validation"):
        run_predictions(inference, FakeBackend({"test text": 0.5}), calibration_rows=_calibration())


def test_jsonl_and_csv_loaders_validate_required_fields_and_unique_keys(tmp_path):
    row = _row(1, 1, "comment", split="validation", label="neutral")
    jsonl = tmp_path / "records.jsonl"
    jsonl.write_text(json.dumps(row) + "\n", encoding="utf-8")
    assert load_rows(jsonl, require_gold=True, require_validation_split=True)[0]["aid"] == 1

    csv_path = tmp_path / "records.csv"
    with csv_path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(row))
        writer.writeheader()
        writer.writerow(row)
    assert load_rows(csv_path, require_gold=True, require_validation_split=True)[0]["comment"] == "comment"

    duplicate = tmp_path / "duplicate.jsonl"
    duplicate.write_text(json.dumps(_row(1, 1, "first")) + "\n" +
                         json.dumps(_row(1, 1, "second")) + "\n", encoding="utf-8")
    with pytest.raises(CEmotionError, match="重复 run_id/aid/rpid"):
        load_rows(duplicate)


def test_cli_writes_predictions_calibration_and_metadata_without_real_model(tmp_path):
    inference_path = tmp_path / "test.jsonl"
    calibration_path = tmp_path / "validation.jsonl"
    inference_path.write_text("".join(json.dumps(row) + "\n" for row in _test_rows()), encoding="utf-8")
    calibration_path.write_text("".join(json.dumps(row) + "\n" for row in _calibration()), encoding="utf-8")
    output_path = tmp_path / "predictions.jsonl"
    threshold_path = tmp_path / "thresholds.json"
    backend = FakeBackend({
        "very bad": 0.1, "neither bad nor good": 0.5, "very good": 0.9,
        "test bad": 0.1, "test neutral": 0.5, "test good": 0.9,
    })

    assert main([str(inference_path), "--output", str(output_path),
                 "--calibration", str(calibration_path),
                 "--calibration-output", str(threshold_path)],
                backend_factory=lambda: backend) == 0

    prediction_rows = [json.loads(line) for line in output_path.read_text(encoding="utf-8").splitlines()]
    assert [row["sentiment_pred"] for row in prediction_rows] == ["negative", "neutral", "positive"]
    assert all("gold_sentiment" not in row and "sarcasm" not in row for row in prediction_rows)
    thresholds = json.loads(threshold_path.read_text(encoding="utf-8"))
    assert thresholds["calibration"]["sample_count"] == 3
    metadata = json.loads((tmp_path / "predictions.jsonl.metadata.json").read_text(encoding="utf-8"))
    assert metadata["neutral_available"] is True
    assert metadata["mode"] == "validation_calibrated_three_class"
