import json

import research_cli
from research_agreement import write_arbitration_table


def _annotation(run_id, aid, rpid, sentiment, sarcasm="no"):
    return {
        "run_id": run_id, "aid": aid, "rpid": str(rpid), "topic": f"topic-{aid}",
        "comment": f"comment-{rpid}", "sampling_stratum": f"{run_id}:{aid}",
        "annotation_status": "annotated", "duplicate_cluster_id": f"cluster-{rpid}",
        "gold_sentiment": sentiment, "sarcasm": sarcasm,
    }


def _write_jsonl(path, rows):
    path.write_text("".join(json.dumps(row, ensure_ascii=False) + chr(10) for row in rows),
                    encoding="utf-8")
    return path


def test_sample_command_delegates_to_sampling_module(tmp_path, monkeypatch, capsys):
    calls = {}

    def fake_manifest(run_dirs, **kwargs):
        calls["run_dirs"] = run_dirs
        calls.update(kwargs)
        return [{"run_id": "r"}], (tmp_path / "a.jsonl", tmp_path / "a.csv")

    monkeypatch.setattr("research_sampling.create_annotation_manifest", fake_manifest)

    assert research_cli.main([
        "sample", "run-a", "run-b", "--output", str(tmp_path),
        "--per-video", "7", "--total", "10", "--seed", "9", "--keep-duplicates",
    ]) == 0
    assert calls == {"run_dirs": ["run-a", "run-b"], "output_dir": str(tmp_path),
                     "per_video": 7, "total": 10, "seed": 9, "deduplicate": False}
    assert "已生成 1 条" in capsys.readouterr().out


def test_evaluate_command_writes_report_and_reads_models(tmp_path, monkeypatch, capsys):
    annotation_path = tmp_path / "annotations.jsonl"
    annotation_path.write_text("{}" + chr(10), encoding="utf-8")
    calls = {}

    monkeypatch.setattr("research_evaluation.load_annotations", lambda path: [{"ok": True}])

    def fake_evaluate(annotations, run_dir, **kwargs):
        calls.update({"annotations": annotations, "run_dir": run_dir, **kwargs})
        return {"models": {"dictionary": {"sentiment": {"macro_f1": 0.75}}}}

    monkeypatch.setattr("research_evaluation.evaluate", fake_evaluate)
    output = tmp_path / "report.json"

    assert research_cli.main([
        "evaluate", str(annotation_path), "--run-dir", "run-dir", "--output", str(output),
    ]) == 0
    assert calls["run_dir"] == ["run-dir"]
    assert calls["llm_model"] == "deepseek-chat" and calls["bootstrap"] == 0
    assert json.loads(output.read_text(encoding="utf-8"))["models"]["dictionary"]["sentiment"]["macro_f1"] == 0.75
    assert "macro_f1=0.75" in capsys.readouterr().out


def test_agreement_command_writes_metrics_and_arbitration_table(tmp_path, capsys):
    left = [_annotation("run1", 1, 1, "positive", "yes")]
    right = [_annotation("run1", 1, 1, "negative", "yes")]
    left_path = _write_jsonl(tmp_path / "a.jsonl", left)
    right_path = _write_jsonl(tmp_path / "b.jsonl", right)
    output_dir = tmp_path / "agreement"

    assert research_cli.main(["agreement", str(left_path), str(right_path),
                              "--output-dir", str(output_dir)]) == 0

    report = json.loads((output_dir / "agreement.json").read_text(encoding="utf-8"))
    arbitration = json.loads((output_dir / "arbitration.jsonl").read_text(encoding="utf-8").strip())
    assert report["matched_records"] == 1
    assert len(report["disagreements"]) == 1
    assert arbitration["rater_a_gold_sentiment"] == "positive"
    assert "分歧 1 项" in capsys.readouterr().out


def test_split_command_writes_aid_splits_and_audit_without_overwrite(tmp_path, capsys):
    rows = [_annotation("run1", aid, aid * 10, label)
            for aid, label in ((1, "positive"), (2, "neutral"), (3, "negative"))]
    annotation_path = _write_jsonl(tmp_path / "annotations.jsonl", rows)
    output_dir = tmp_path / "splits"

    assert research_cli.main(["split", str(annotation_path), "--output-dir", str(output_dir)]) == 0

    output_rows = [json.loads(line) for name in ("train", "validation", "test")
                   for line in (output_dir / f"{name}.jsonl").read_text(encoding="utf-8").splitlines()]
    assert len(output_rows) == 3 and {row["aid"] for row in output_rows} == {1, 2, 3}
    audit = json.loads((output_dir / "leakage-audit.json").read_text(encoding="utf-8"))
    assert audit["ok"] is True
    assert research_cli.main(["split", str(annotation_path), "--output-dir", str(output_dir)]) == 2
    assert "避免覆盖人工标注" in capsys.readouterr().err


def test_evaluate_predictions_aligns_by_triple_key_and_uses_gold(tmp_path, capsys):
    annotations = [
        _annotation("run1", 1, 11, "positive"),
        _annotation("run1", 2, 22, "neutral"),
        _annotation("run1", 3, 33, "negative"),
    ]
    annotation_path = _write_jsonl(tmp_path / "annotations.jsonl", annotations)
    predictions = [dict(row, sentiment_pred=row["gold_sentiment"], gold_sentiment="negative")
                   for row in annotations]
    prediction_path = _write_jsonl(tmp_path / "predictions.jsonl", predictions)
    output = tmp_path / "metrics.json"

    assert research_cli.main(["evaluate-predictions", str(annotation_path), str(prediction_path),
                              "--output", str(output)]) == 0

    report = json.loads(output.read_text(encoding="utf-8"))
    assert report["aligned"] == 3
    assert report["sentiment"]["macro_f1"] == 1
    assert "sentiment macro_f1=1.0" in capsys.readouterr().out


def test_evaluate_predictions_reports_all_abstentions_without_cli_error(tmp_path, capsys):
    annotation = _annotation("run1", 1, 11, "positive")
    annotation_path = _write_jsonl(tmp_path / "annotations.jsonl", [annotation])
    prediction_path = _write_jsonl(tmp_path / "predictions.jsonl",
                                   [dict(annotation, sentiment_pred="uncertain")])
    output = tmp_path / "metrics.json"

    assert research_cli.main(["evaluate-predictions", str(annotation_path),
                              str(prediction_path), "--sentiment-field", "sentiment_pred",
                              "--output", str(output)]) == 0

    report = json.loads(output.read_text(encoding="utf-8"))
    assert report["sentiment"]["n"] == 0
    assert report["sentiment"]["total"] == 1
    assert report["sentiment"]["resolved"] == 0
    assert report["sentiment"]["abstained"] == 1
    assert report["sentiment"]["coverage"] == 0
    assert "sentiment macro_f1=unavailable" in capsys.readouterr().out


def test_finalize_command_writes_validated_gold_from_review_table(tmp_path, capsys):
    source = _annotation("run1", 10, 20, "")
    source["annotation_status"] = "pending"
    annotation_path = _write_jsonl(tmp_path / "annotations.jsonl", [source])
    arbitration_row = {
        **source,
        "adjudicated_gold_sentiment": "negative",
        "adjudicated_sarcasm": "yes",
        "adjudicated_literal_polarity": "positive",
        "adjudicated_intended_polarity": "negative",
        "adjudicated_sarcasm_type": "mock_praise",
        "adjudicated_contrast_strength": "strong",
    }
    arbitration_path, _ = write_arbitration_table([arbitration_row], tmp_path / "review")
    output = tmp_path / "gold.jsonl"

    assert research_cli.main(["finalize", str(annotation_path), str(arbitration_path),
                              str(output)]) == 0

    result = json.loads(output.read_text(encoding="utf-8").strip())
    assert result["gold_sentiment"] == "negative"
    assert result["annotation_status"] == "adjudicated"
    assert "纳入 1 条" in capsys.readouterr().out
