import csv
import json

import pytest

from research_sampling import (
    ANNOTATION_FIELDS,
    AnnotationSchemaError,
    create_annotation_manifest,
    load_comment_records,
    read_annotation_jsonl,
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


def test_load_records_keeps_topic_and_stratum(tmp_path):
    run = _make_run(tmp_path)
    rows = load_comment_records(run)
    assert len(rows) == 6
    assert {row["sampling_stratum"] for row in rows} == {f"{run.name}:101", f"{run.name}:202"}
    assert rows[0]["topic"] == "视频甲"
    assert "member_name" not in rows[0] and "mid" not in rows[0]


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
    with csv_path.open(newline="", encoding="utf-8-sig") as handle:
        csv_rows = list(csv.DictReader(handle))
    assert len(csv_rows) == 2 and csv_rows[0]["annotation_status"] == "pending"


def test_schema_validation_rejects_invalid_values():
    errors = validate_annotation_record({"run_id": "r", "aid": 0, "rpid": "1"})
    assert any("missing field" in error for error in errors)
    assert "aid must be a positive integer" in errors
    with pytest.raises(AnnotationSchemaError):
        validate_annotation_records([{
            "run_id": "r", "aid": 1, "rpid": "1", "topic": "t", "comment": "c",
            "sampling_stratum": "r:1", "annotation_status": "bad",
        }])
