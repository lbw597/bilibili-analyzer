import csv
import json

import pytest

from research_sampling import (
    ANNOTATION_FIELDS,
    AnnotationSchemaError,
    SamplingInputError,
    create_annotation_manifest,
    load_comment_records,
    read_annotation_jsonl,
    read_annotation_records,
    sample_records,
    validate_annotation_record,
    validate_annotation_records,
)


def _make_run(root, run_id="20261220_120000"):
    run = root / run_id
    for aid, title in ((101, "视频甲"), (202, "视频乙")):
        video = run / f"{aid}_{title}"
        video.mkdir(parents=True)
        (video / "stats.json").write_text(
            json.dumps({"video_info": {"title": title}}, ensure_ascii=False), encoding="utf-8"
        )
        rows = [
            {"rpid": aid * 100 + 1, "content": "重复模板 [doge]", "like": 1, "rcount": 2},
            {"rpid": aid * 100 + 2, "content": f"这条评论属于{title}", "like": 3, "rcount": 0},
            {"rpid": aid * 100 + 3, "content": "重复模板 [doge]", "like": 5, "rcount": 0},
        ]
        (video / "comments.json").write_text(json.dumps(rows, ensure_ascii=False), encoding="utf-8")
    return run


def _valid_record(**overrides):
    record = {
        "run_id": "run-a", "aid": 101, "rpid": "1001", "topic": "topic",
        "comment": "comment", "sampling_stratum": "run-a:101",
        "annotation_status": "pending", "gold_sentiment": "", "sarcasm": "",
        "confidence": "",
    }
    record.update(overrides)
    return record


def test_load_records_keeps_topic_and_stratum(tmp_path):
    run = _make_run(tmp_path)
    rows = load_comment_records(run)
    assert len(rows) == 6
    assert {row["sampling_stratum"] for row in rows} == {f"{run.name}:101", f"{run.name}:202"}
    assert rows[0]["topic"] == "视频甲"
    assert "member_name" not in rows[0] and "mid" not in rows[0]


def test_missing_run_directory_and_runs_without_valid_comments_are_errors(tmp_path):
    with pytest.raises(SamplingInputError, match="does not exist"):
        load_comment_records(tmp_path / "missing-run")

    run = _make_run(tmp_path)
    for comments_path in run.glob("*/comments.json"):
        comments_path.write_text(json.dumps([{"content": "no rpid"}, {"rpid": 2, "content": "  "}]),
                                 encoding="utf-8")
    with pytest.raises(SamplingInputError, match="no valid comments"):
        load_comment_records(run)


def test_damaged_comments_json_is_reported_with_its_path(tmp_path):
    run = _make_run(tmp_path)
    comments_path = run / "101_视频甲" / "comments.json"
    comments_path.write_text("{broken", encoding="utf-8")

    with pytest.raises(SamplingInputError, match="invalid comments JSON") as error:
        load_comment_records(run)

    assert str(comments_path) in str(error.value)


def test_sampling_is_stable_stratified_and_deduplicated(tmp_path):
    run = _make_run(tmp_path)
    rows = load_comment_records(run)
    first = sample_records(rows, per_video=2, seed="seed-a")
    second = sample_records(rows, per_video=2, seed="seed-a")
    kept = sample_records(rows, per_video=3, seed="seed-a", deduplicate=False)
    assert first == second
    assert len(first) == 4
    assert all(row["annotation_status"] == "pending" for row in first)
    assert all(row["duplicate_representative"] for row in first)
    assert len(kept) == 6
    assert any(row["duplicate_cluster_size"] == 2 for row in kept)
    assert {row["sampling_stratum"] for row in first} == {f"{run.name}:101", f"{run.name}:202"}


def test_total_only_allocation_is_near_even(tmp_path):
    run = _make_run(tmp_path)
    rows = sample_records(load_comment_records(run), per_video=None, total=3)
    assert len(rows) == 3
    counts = {stratum: sum(row["sampling_stratum"] == stratum for row in rows)
              for stratum in {row["sampling_stratum"] for row in rows}}
    assert max(counts.values()) - min(counts.values()) <= 1


def test_manifest_writes_jsonl_csv_and_validates(tmp_path):
    run = _make_run(tmp_path)
    records, (jsonl, csv_path) = create_annotation_manifest(run, tmp_path / "research_private", per_video=1)
    assert len(records) == 2 and set(ANNOTATION_FIELDS) == set(records[0])
    assert read_annotation_jsonl(jsonl) == records
    csv_records = read_annotation_records(csv_path)
    assert len(csv_records) == 2
    assert all(isinstance(row["aid"], int) for row in csv_records)
    assert all(row["annotation_status"] == "pending" and row["gold_sentiment"] == ""
               and row["sarcasm"] == "" for row in csv_records)
    with csv_path.open(newline="", encoding="utf-8-sig") as handle:
        csv_rows = list(csv.DictReader(handle))
    assert len(csv_rows) == 2 and csv_rows[0]["annotation_status"] == "pending"


def test_manifest_refuses_to_overwrite_existing_annotation_files(tmp_path):
    run = _make_run(tmp_path)
    output_dir = tmp_path / "research_private"
    _, (jsonl_path, _) = create_annotation_manifest(run, output_dir, per_video=1)
    edited = json.loads(jsonl_path.read_text(encoding="utf-8").splitlines()[0])
    edited.update({"annotation_status": "annotated", "gold_sentiment": "neutral", "sarcasm": "uncertain"})
    jsonl_path.write_text(json.dumps(edited, ensure_ascii=False) + "\n", encoding="utf-8")
    original = jsonl_path.read_bytes()

    with pytest.raises(FileExistsError, match="choose a new output directory"):
        create_annotation_manifest(run, output_dir, per_video=1)

    assert jsonl_path.read_bytes() == original


def test_schema_validation_rejects_invalid_values():
    errors = validate_annotation_record({"run_id": "r", "aid": 0, "rpid": "1"})
    assert any("missing field" in error for error in errors)
    assert "aid must be a positive integer" in errors
    with pytest.raises(AnnotationSchemaError):
        validate_annotation_records([{
            "run_id": "r", "aid": 1, "rpid": "1", "topic": "t", "comment": "c",
            "sampling_stratum": "r:1", "annotation_status": "bad",
        }])


@pytest.mark.parametrize("field", ["run_id", "rpid", "sampling_stratum"])
def test_schema_requires_nonempty_identity_fields(field):
    row = _valid_record(**{field: "  "})
    assert any(f"{field} must not be empty" in error for error in validate_annotation_record(row))


def test_schema_requires_unique_identity_triplet():
    with pytest.raises(AnnotationSchemaError, match="duplicate run_id/aid/rpid"):
        validate_annotation_records([_valid_record(), _valid_record(comment="another comment")])


@pytest.mark.parametrize("confidence", ["NaN", "inf", -0.01, 1.01, "not-a-number"])
def test_schema_rejects_invalid_confidence(confidence):
    assert any("confidence must be a finite number" in error
               for error in validate_annotation_record(_valid_record(confidence=confidence)))


@pytest.mark.parametrize("confidence", ["", 0, 0.5, 1, None])
def test_schema_accepts_empty_or_bounded_finite_confidence(confidence):
    assert validate_annotation_record(_valid_record(confidence=confidence)) == []


@pytest.mark.parametrize("status", ["annotated", "adjudicated"])
def test_completed_status_requires_sentiment_and_sarcasm_labels(status):
    errors = validate_annotation_record(_valid_record(annotation_status=status))
    assert any("gold_sentiment is required" in error for error in errors)
    assert any("sarcasm is required" in error for error in errors)


def test_uncertain_sarcasm_is_preserved_and_excluded_can_have_blank_labels():
    adjudicated = _valid_record(annotation_status="adjudicated", gold_sentiment="neutral", sarcasm="uncertain")
    excluded = _valid_record(annotation_status="excluded")

    assert validate_annotation_record(adjudicated) == []
    assert validate_annotation_record(excluded) == []
