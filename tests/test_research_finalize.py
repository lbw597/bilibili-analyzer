import json

import pytest

from research_agreement import compare_annotations, write_arbitration_table
from research_finalize import FinalizationError, finalize_annotations
from research_sampling import read_annotation_records


LABELS = {
    "gold_sentiment": "negative",
    "sarcasm": "yes",
    "literal_polarity": "positive",
    "intended_polarity": "negative",
    "sarcasm_type": "mock_praise",
    "contrast_strength": "strong",
}


def _row(**overrides):
    row = {
        "run_id": "run1", "aid": 10, "rpid": "20",
        "topic": "topic", "comment": "comment",
        "sampling_stratum": "run1:10", "annotation_status": "pending",
        "duplicate_cluster_id": "cluster-20", "gold_sentiment": "",
        "sarcasm": "", "literal_polarity": "",
        "intended_polarity": "", "sarcasm_type": "",
        "contrast_strength": "", "adjudicated": "",
    }
    row.update(overrides)
    return row


def _write_jsonl(path, rows):
    path.write_text("".join(json.dumps(row, ensure_ascii=False) + chr(10) for row in rows),
                    encoding="utf-8")
    return path


def _review_rows(*, left_gold=None, right_gold=None, base=None):
    left_labels = dict(LABELS, gold_sentiment=left_gold or LABELS["gold_sentiment"])
    right_labels = dict(LABELS, gold_sentiment=right_gold or LABELS["gold_sentiment"])
    left = _row(**left_labels)
    right = _row(**right_labels)
    if base is not None:
        left["comment"] = right["comment"] = base["comment"]
        left["topic"] = right["topic"] = base["topic"]
    result = compare_annotations([left], [right])
    return result["arbitration_rows"]


@pytest.mark.parametrize("suffix", [".jsonl", ".csv"])
def test_finalize_merges_agreement_and_reviewed_decision(tmp_path, suffix):
    base = _row()
    annotations = _write_jsonl(tmp_path / "annotations.jsonl", [base])
    arbitration = _review_rows(left_gold="positive", right_gold="negative")
    assert arbitration[0]["adjudicated_gold_sentiment"] == ""
    arbitration[0]["adjudicated_gold_sentiment"] = "neutral"
    arbitration_path, _ = write_arbitration_table(arbitration, tmp_path / "review")
    output = tmp_path / f"gold{suffix}"

    result, included = finalize_annotations(annotations, arbitration_path, output)

    row = read_annotation_records(result)[0]
    assert included == 1
    assert row["gold_sentiment"] == "neutral"
    assert row["sarcasm"] == "yes"
    assert row["annotation_status"] == "adjudicated"
    assert row["adjudicated"] == "yes"


def test_finalize_refuses_unresolved_labels_without_writing_output(tmp_path):
    annotations = _write_jsonl(tmp_path / "annotations.jsonl", [_row()])
    arbitration, _ = write_arbitration_table(
        _review_rows(left_gold="positive", right_gold="negative"), tmp_path / "review")
    output = tmp_path / "gold.jsonl"

    with pytest.raises(FinalizationError, match="仍有 1 个标签未裁决"):
        finalize_annotations(annotations, arbitration, output)

    assert not output.exists()


def test_finalize_rejects_arbitration_context_mismatch(tmp_path):
    annotations = _write_jsonl(tmp_path / "annotations.jsonl", [_row()])
    arbitration_rows = _review_rows()
    arbitration_rows[0]["comment"] = "different comment"
    arbitration, _ = write_arbitration_table(arbitration_rows, tmp_path / "review")

    with pytest.raises(FinalizationError, match="comment 不一致"):
        finalize_annotations(annotations, arbitration, tmp_path / "gold.jsonl")


def test_finalize_preserves_excluded_rows_without_gold_labels(tmp_path):
    annotations = _write_jsonl(
        tmp_path / "annotations.jsonl", [_row(annotation_status="excluded")])
    arbitration_rows = compare_annotations([_row()], [_row()])["arbitration_rows"]
    arbitration, _ = write_arbitration_table(arbitration_rows, tmp_path / "review")

    output, included = finalize_annotations(annotations, arbitration, tmp_path / "gold.jsonl")

    row = read_annotation_records(output)[0]
    assert included == 0
    assert row["annotation_status"] == "excluded"
    assert row["gold_sentiment"] == row["sarcasm"] == ""


def test_finalize_refuses_to_overwrite_existing_file(tmp_path):
    annotations = _write_jsonl(tmp_path / "annotations.jsonl", [_row()])
    arbitration, _ = write_arbitration_table(_review_rows(), tmp_path / "review")
    output = tmp_path / "gold.jsonl"
    output.write_text("keep me", encoding="utf-8")

    with pytest.raises(FileExistsError, match="避免覆盖"):
        finalize_annotations(annotations, arbitration, output)

    assert output.read_text(encoding="utf-8") == "keep me"
