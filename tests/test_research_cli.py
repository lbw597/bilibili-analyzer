import json

import research_cli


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
