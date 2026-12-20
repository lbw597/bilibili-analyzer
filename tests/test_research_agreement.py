import csv
import json

import pytest

from research_agreement import (
    AgreementInputError,
    cohens_kappa,
    compare_annotations,
    load_annotator_records,
    write_arbitration_table,
)


def _record(run, aid, rpid, sentiment, sarcasm="no", **extra):
    return {"run_id": run, "aid": aid, "rpid": str(rpid), "topic": f"topic-{aid}",
            "comment": "sample comment", "gold_sentiment": sentiment,
            "sarcasm": sarcasm, "literal_polarity": "positive", **extra}


def test_cohens_kappa_and_ignore_values():
    result = cohens_kappa(["yes", "no", "yes", "no"], ["yes", "yes", "no", "no"])
    assert result["n"] == 4
    assert result["observed_agreement"] == pytest.approx(0.5)
    assert result["expected_agreement"] == pytest.approx(0.5)
    assert result["kappa"] == pytest.approx(0.0)

    ignored = cohens_kappa(["positive", "", "negative", "uncertain"],
                           ["positive", "negative", "negative", "positive"],
                           ignore_values=("", "uncertain"),
                           labels=["positive", "negative"])
    assert ignored["n"] == 2 and ignored["ignored"] == 2
    assert ignored["kappa"] == 1.0

    kept = cohens_kappa(["", "uncertain"], ["uncertain", "uncertain"], ignore_values=())
    assert kept["n"] == 2 and kept["labels"] == ["", "uncertain"]

    default = cohens_kappa(["yes", "uncertain", ""], ["yes", "yes", "no"])
    assert default["n"] == 2 and default["ignored"] == 1
    assert default["labels"] == ["uncertain", "yes"]
    assert default["observed_agreement"] == pytest.approx(0.5)


def test_cohens_kappa_no_pairs_and_bad_lengths():
    result = cohens_kappa(["", ""], ["no", "yes"])
    assert result["kappa"] is None
    assert result["undefined_reason"] == "no_valid_pairs"
    with pytest.raises(AgreementInputError, match="数量不一致"):
        cohens_kappa(["yes"], [])


def test_cohens_kappa_single_category_is_undefined_despite_perfect_observed_agreement():
    result = cohens_kappa(["yes", "yes"], ["yes", "yes"])
    assert result["n"] == 2
    assert result["observed_agreement"] == 1
    assert result["expected_agreement"] == 1
    assert result["kappa"] is None
    assert result["undefined_reason"] == "expected_agreement_is_one"


def test_compare_aligns_by_run_aid_rpid_and_lists_field_disagreement():
    a = [
        _record("run-a", 1, 10, "positive", "no"),
        _record("run-b", 1, 10, "neutral", "yes"),
        _record("run-a", 2, 20, "negative", "no"),
    ]
    b = [
        _record("run-b", 1, 10, "negative", "no"),
        _record("run-a", 1, 10, "positive", "no"),
        _record("run-a", 2, 21, "negative", "no"),
    ]

    report = compare_annotations(a, b, fields=("gold_sentiment", "sarcasm"))

    assert report["matched_records"] == 2
    assert report["fields"]["gold_sentiment"]["n"] == 2
    assert report["fields"]["gold_sentiment"]["kappa"] == pytest.approx(1 / 3)
    assert len(report["disagreements"]) == 2
    assert {row["field"] for row in report["disagreements"]} == {"gold_sentiment", "sarcasm"}
    assert report["disagreements"][0]["run_id"] == "run-b"
    assert report["unmatched_rater_a"] == [{"run_id": "run-a", "aid": 2, "rpid": "20"}]
    assert report["unmatched_rater_b"] == [{"run_id": "run-a", "aid": 2, "rpid": "21"}]
    arbitration = {row["run_id"]: row for row in report["arbitration_rows"]}
    assert arbitration["run-a"]["adjudication_status"] == "agreement"
    assert arbitration["run-b"]["adjudication_status"] == "review"
    assert arbitration["run-b"]["adjudicated_gold_sentiment"] == ""


def test_uncertain_is_a_category_in_main_report_and_can_be_ignored_explicitly():
    a = [_record("run", 1, 2, "positive", "uncertain")]
    b = [_record("run", 1, 2, "positive", "yes")]
    main = compare_annotations(a, b, fields=("gold_sentiment", "sarcasm"))
    assert len(main["disagreements"]) == 1
    assert main["disagreements"][0]["field"] == "sarcasm"
    assert main["unresolved"] == []
    assert main["fields"]["sarcasm"]["n"] == 1
    assert main["fields"]["sarcasm"]["observed_agreement"] == 0

    report = compare_annotations(
        a, b,
        fields=("gold_sentiment", "sarcasm"),
        ignore_values=("", "uncertain"),
    )
    assert report["disagreements"] == []
    assert report["unresolved"] == [{"run_id": "run", "aid": 1, "rpid": "2",
                                     "field": "sarcasm", "rater_a": "uncertain", "rater_b": "yes"}]
    assert report["fields"]["sarcasm"]["n"] == 0


def test_both_missing_annotations_are_in_unresolved_list_and_not_agreement():
    row = _record("run", 1, 2, "", "")
    report = compare_annotations([row], [row], fields=("gold_sentiment", "sarcasm"))
    assert len(report["unresolved"]) == 2
    assert report["fields"]["gold_sentiment"]["unresolved"] == 1
    assert report["arbitration_rows"][0]["adjudication_status"] == "review"


def test_ignore_values_generator_applies_to_all_fields():
    row = _record("run", 1, 2, "", "")
    report = compare_annotations([row], [row], fields=("gold_sentiment", "sarcasm"),
                                 ignore_values=(value for value in ("",)))
    assert all(metric["n"] == 0 for metric in report["fields"].values())


@pytest.mark.parametrize("field", ["topic", "comment"])
def test_shared_key_with_different_context_is_rejected(field):
    row = _record("run", 1, 2, "positive")
    other = {**row, field: "different text"}
    with pytest.raises(AgreementInputError, match=f"{field} 上下文不一致"):
        compare_annotations([row], [other])


@pytest.mark.parametrize("field", [
    "gold_sentiment", "sarcasm", "literal_polarity",
    "intended_polarity", "sarcasm_type", "contrast_strength",
])
def test_unknown_nonempty_labels_are_rejected(field):
    row = {**_record("run", 1, 2, "positive"), field: "TYPO"}
    with pytest.raises(AgreementInputError, match=f"{field} 标签无效"):
        load_annotator_records([row])


@pytest.mark.parametrize("aid", [True, 1.5, "1.5", 0])
def test_reader_rejects_noninteger_or_nonpositive_aid(aid):
    with pytest.raises(AgreementInputError, match="aid 必须"):
        load_annotator_records([_record("run", aid, 2, "positive")])


def test_reader_rejects_nonobjects_and_unknown_comparison_fields():
    with pytest.raises(AgreementInputError, match="必须是对象"):
        load_annotator_records(["not an object"])
    with pytest.raises(AgreementInputError, match="不支持的字段"):
        compare_annotations([], [], fields=("sentiment_typo",))


def test_csv_and_jsonl_inputs_align_when_aid_has_different_storage_types(tmp_path):
    row = _record("run", 1, 2, "positive", "uncertain")
    jsonl = tmp_path / "rater-a.jsonl"
    csv_path = tmp_path / "rater-b.csv"
    jsonl.write_text(json.dumps(row) + chr(10), encoding="utf-8")
    with csv_path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(row))
        writer.writeheader()
        writer.writerow(row)
    result = compare_annotations(jsonl, csv_path, fields=("gold_sentiment", "sarcasm"))
    assert result["matched_records"] == 1
    assert result["fields"]["sarcasm"]["n"] == 1
    assert result["arbitration_rows"][0]["adjudicated_sarcasm"] == "uncertain"


def test_reader_rejects_duplicate_key(tmp_path):
    path = tmp_path / "duplicate.jsonl"
    row = _record("run", 1, 2, "positive")
    path.write_text(json.dumps(row) + chr(10) + json.dumps(row) + chr(10), encoding="utf-8")
    with pytest.raises(AgreementInputError, match="重复"):
        load_annotator_records(path)


def test_write_arbitration_jsonl_and_csv_atomically(tmp_path):
    rows = [{"run_id": "run", "aid": 1, "rpid": "2", "adjudication_status": "review",
             "rater_a_gold_sentiment": "positive", "rater_b_gold_sentiment": "negative"}]

    jsonl, csv_path = write_arbitration_table(rows, tmp_path / "out")

    assert json.loads(jsonl.read_text(encoding="utf-8")) == rows[0]
    with csv_path.open(encoding="utf-8", newline="") as handle:
        csv_rows = list(csv.DictReader(handle))
    assert csv_rows[0]["adjudication_status"] == "review"
    assert csv_rows[0]["rater_a_gold_sentiment"] == "positive"


def test_compare_rejects_duplicate_keys_and_unsafe_basename(tmp_path):
    rows = [_record("run", 1, 2, "positive"), _record("run", 1, 2, "negative")]
    with pytest.raises(AgreementInputError, match="重复"):
        compare_annotations(rows, rows)
    with pytest.raises(AgreementInputError, match="文件名"):
        write_arbitration_table([], tmp_path, basename="../outside")
