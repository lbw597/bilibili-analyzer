"""Deterministic group splits and duplicate-template leakage audits.

Rows are grouped globally by aid, so a video's comments across runs cannot cross
train, validation, and test. Existing duplicate_cluster_id values are audited across
the resulting splits; this module reports leakage and never changes labels.
"""
from __future__ import annotations

import hashlib
import math
from collections import defaultdict
from collections.abc import Mapping, Sequence
from typing import Any


SPLIT_NAMES = ("train", "validation", "test")


class SplitError(ValueError):
    """Split parameters or records are invalid for a safe group split."""


def _ratio_map(proportions: Sequence[float] | Mapping[str, float]) -> dict[str, float]:
    try:
        if isinstance(proportions, Mapping):
            if set(proportions) != set(SPLIT_NAMES):
                raise SplitError(f"proportions keys must be exactly {SPLIT_NAMES}")
            values = {name: float(proportions[name]) for name in SPLIT_NAMES}
        else:
            if len(proportions) != 3:
                raise SplitError("proportions must contain train, validation, test values")
            values = dict(zip(SPLIT_NAMES, map(float, proportions)))
    except SplitError:
        raise
    except (TypeError, ValueError) as exc:
        raise SplitError("split proportions must be numeric") from exc
    if any(not math.isfinite(value) or value <= 0 for value in values.values()):
        raise SplitError("all split proportions must be finite and greater than zero")
    total = sum(values.values())
    if not math.isclose(total, 1.0, rel_tol=1e-9, abs_tol=1e-9):
        raise SplitError(f"split proportions must sum to 1, got {total}")
    return values


def _group_key(row: Mapping[str, Any], run_field: str, aid_field: str) -> str:
    run_id, aid = row.get(run_field), row.get(aid_field)
    if run_id is None or not str(run_id).strip():
        raise SplitError(f"row is missing non-empty {run_field}")
    if aid is None or not str(aid).strip():
        raise SplitError(f"row is missing non-empty {aid_field}")
    return str(aid)


def _stable_hash(seed: int | str, key: str) -> str:
    material = f"{seed}\0{key}".encode("utf-8")
    return hashlib.sha256(material).hexdigest()


def split_records(records: Sequence[Mapping[str, Any]], *,
                  proportions: Sequence[float] | Mapping[str, float] = (0.70, 0.15, 0.15),
                  seed: int | str = 42, run_field: str = "run_id", aid_field: str = "aid",
                  require_nonempty: bool = True) -> dict[str, list[dict[str, Any]]]:
    """Assign complete videos to deterministic train/validation/test splits.

    Allocation balances approximate row counts while keeping each aid together
    across all runs. run_field is validated and retained for annotation alignment,
    but does not distinguish groups. If require_nonempty is true, at least three
    distinct videos are required. False permits empty partitions, including for
    datasets containing one or two videos. Ratios are approximate targets.
    Returned rows are copies with a split field added.
    """
    ratios = _ratio_map(proportions)
    groups: dict[str, list[Mapping[str, Any]]] = defaultdict(list)
    for row in records:
        if not isinstance(row, Mapping):
            raise SplitError("each record must be a mapping")
        groups[_group_key(row, run_field, aid_field)].append(row)
    if not groups:
        raise SplitError("cannot split an empty dataset")
    if require_nonempty and len(groups) < len(SPLIT_NAMES):
        raise SplitError("at least three distinct aid groups are required")

    total_rows = sum(map(len, groups.values()))
    targets = {name: total_rows * ratios[name] for name in SPLIT_NAMES}
    sizes = {name: 0 for name in SPLIT_NAMES}
    assigned: dict[str, str] = {}

    def tie_key(name: str) -> str:
        return hashlib.sha256(f"{seed}\0split\0{name}".encode("utf-8")).hexdigest()

    ordered_groups = sorted(groups, key=lambda key: (-len(groups[key]), _stable_hash(seed, key)))
    if require_nonempty:
        # Put one group in each split first, assigning larger groups to larger targets.
        bucket_order = sorted(SPLIT_NAMES, key=lambda name: (-targets[name], tie_key(name)))
        for key, name in zip(ordered_groups[:len(SPLIT_NAMES)], bucket_order):
            assigned[key] = name
            sizes[name] += len(groups[key])
        ordered_groups = ordered_groups[len(SPLIT_NAMES):]

    for key in ordered_groups:
        group_size = len(groups[key])

        def cost(name: str) -> tuple[float, str]:
            before = (sizes[name] - targets[name]) ** 2 / max(targets[name], 1.0)
            after = (sizes[name] + group_size - targets[name]) ** 2 / max(targets[name], 1.0)
            return after - before, tie_key(name)

        chosen = min(SPLIT_NAMES, key=cost)
        assigned[key] = chosen
        sizes[chosen] += group_size

    result = {name: [] for name in SPLIT_NAMES}
    for key in sorted(groups):
        split = assigned[key]
        for source in groups[key]:
            row = dict(source)
            row["split"] = split
            result[split].append(row)
    if require_nonempty and any(not result[name] for name in SPLIT_NAMES):
        raise SplitError("split allocation produced an empty split")
    return result


def audit_duplicate_leakage(splits: Mapping[str, Sequence[Mapping[str, Any]]], *,
                            cluster_field: str = "duplicate_cluster_id",
                            run_field: str = "run_id", aid_field: str = "aid",
                            rpid_field: str = "rpid") -> dict[str, Any]:
    """Report duplicate-text clusters represented in more than one split.

    Blank or absent cluster IDs are ignored. Concrete row locations are included
    to help researchers repair the split or sample explicitly.
    """
    occurrences: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for split_name, rows in splits.items():
        for row in rows:
            if not isinstance(row, Mapping):
                raise SplitError("each split record must be a mapping")
            cluster = row.get(cluster_field)
            if cluster is None or not str(cluster).strip():
                continue
            occurrences[str(cluster)].append({
                "split": str(split_name), "run_id": row.get(run_field),
                "aid": row.get(aid_field), "rpid": row.get(rpid_field),
            })
    leaked = {}
    for cluster, locations in occurrences.items():
        split_names = sorted({location["split"] for location in locations})
        if len(split_names) > 1:
            leaked[cluster] = {"splits": split_names, "locations": locations}
    return {"ok": not leaked, "cluster_count": len(occurrences),
            "leaked_cluster_count": len(leaked), "leaks": leaked}


def split_and_audit(records: Sequence[Mapping[str, Any]], **kwargs) -> tuple[dict[str, list[dict[str, Any]]], dict[str, Any]]:
    """Return deterministic splits plus duplicate-cluster leakage results."""
    splits = split_records(records, **kwargs)
    return splits, audit_duplicate_leakage(splits)
