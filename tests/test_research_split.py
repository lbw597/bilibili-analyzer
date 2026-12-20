import pytest

from research_split import SplitError, audit_duplicate_leakage, split_records


def _rows():
    rows = []
    for aid, count in ((101, 8), (202, 5), (303, 4), (404, 3), (505, 2), (606, 2)):
        for index in range(count):
            rows.append({
                "run_id": "run-a", "aid": aid, "rpid": aid * 100 + index,
                "comment": f"c-{aid}-{index}",
                "duplicate_cluster_id": f"cluster-{aid}-{index}",
            })
    return rows


def test_split_is_reproducible_and_keeps_aid_groups_together():
    rows = _rows()
    first = split_records(rows, seed=19)
    second = split_records(rows, seed=19)

    assert first == second
    assert set(first) == {"train", "validation", "test"}
    assert all(first[name] for name in first)
    group_splits = {}
    for split, items in first.items():
        for row in items:
            group_splits.setdefault(row["aid"], set()).add(split)
            assert row["split"] == split
    assert all(len(splits) == 1 for splits in group_splits.values())
    assert sum(map(len, first.values())) == len(rows)


def test_same_video_across_runs_stays_in_one_split():
    rows = _rows()
    rows.extend(dict(row, run_id="run-b") for row in _rows())

    result = split_records(rows, seed=19)

    for aid in {row["aid"] for row in rows}:
        locations = [(name, row["run_id"]) for name, items in result.items()
                     for row in items if row["aid"] == aid]
        assert len({name for name, _ in locations}) == 1
        assert {run_id for _, run_id in locations} == {"run-a", "run-b"}
    assert all("split" not in row for row in rows)


def test_two_videos_require_explicit_permission_for_empty_partitions():
    rows = [{"run_id": run, "aid": aid, "rpid": aid * 10}
            for run in ("run-a", "run-b") for aid in (1, 2)]
    with pytest.raises(SplitError, match="at least three distinct aid"):
        split_records(rows)

    result = split_records(rows, require_nonempty=False)

    assert set(result) == {"train", "validation", "test"}
    assert sum(map(len, result.values())) == len(rows)
    assert any(not items for items in result.values())
    for aid in (1, 2):
        assert len({name for name, items in result.items()
                    for row in items if row["aid"] == aid}) == 1


def test_split_seed_changes_assignment_but_is_stable_per_seed():
    rows = _rows()
    first = split_records(rows, seed=3)
    different = split_records(rows, seed=4)
    assignment = lambda result: {row["aid"]: split for split, items in result.items() for row in items}

    assert assignment(first) != assignment(different)


def test_proportions_validation_and_too_few_groups():
    with pytest.raises(SplitError, match="sum to 1"):
        split_records(_rows(), proportions=(0.6, 0.2, 0.3))
    with pytest.raises(SplitError, match="greater than zero"):
        split_records(_rows(), proportions=(1.0, 0.0, 0.0))
    with pytest.raises(SplitError, match="at least three"):
        split_records(_rows()[:2])
    with pytest.raises(SplitError, match="empty dataset"):
        split_records([])
    with pytest.raises(SplitError, match="proportions keys"):
        split_records(_rows(), proportions={"train": 1})
    with pytest.raises(SplitError, match="must contain"):
        split_records(_rows(), proportions=(0.7, 0.3))


def test_duplicate_leakage_audit_reports_cluster_locations():
    splits = {
        "train": [{"run_id": "r1", "aid": 1, "rpid": 10, "duplicate_cluster_id": "same"},
                  {"run_id": "r1", "aid": 1, "rpid": 11, "duplicate_cluster_id": "local"}],
        "validation": [{"run_id": "r1", "aid": 2, "rpid": 20, "duplicate_cluster_id": "local"}],
        "test": [{"run_id": "r2", "aid": 3, "rpid": 30, "duplicate_cluster_id": "same"},
                 {"run_id": "r2", "aid": 4, "rpid": 40}],
    }

    audit = audit_duplicate_leakage(splits)

    assert audit["ok"] is False
    assert audit["cluster_count"] == 2
    assert audit["leaked_cluster_count"] == 2
    assert audit["leaks"]["same"]["splits"] == ["test", "train"]
    assert audit["leaks"]["local"]["locations"][1] == {
        "split": "validation", "run_id": "r1", "aid": 2, "rpid": 20,
    }


def test_duplicate_cluster_inside_one_split_is_not_leakage():
    audit = audit_duplicate_leakage({
        "train": [{"duplicate_cluster_id": "x"}, {"duplicate_cluster_id": "x"}],
        "validation": [], "test": [{"duplicate_cluster_id": " "}],
    })

    assert audit == {"ok": True, "cluster_count": 1, "leaked_cluster_count": 0, "leaks": {}}
