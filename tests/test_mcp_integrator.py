import json

import mcp_integrator


def _write_manifest(run, task):
    (run / "mcp_manifest.json").write_text(
        json.dumps({"tasks": [task]}, ensure_ascii=False), encoding="utf-8",
    )


def test_cmd_apply_accepts_result_inside_video_dir(tmp_path, monkeypatch):
    run = tmp_path / "run"
    video = run / "1_video"
    video.mkdir(parents=True)
    (video / "stats.json").write_text(json.dumps({"video_info": {}}), encoding="utf-8")
    result = video / "cover_analysis.json"
    result.write_text(json.dumps({"analysis": "画面分析"}), encoding="utf-8")
    _write_manifest(run, {
        "task_id": "cover_1", "type": "cover", "video_dir": "1_video",
        "result_path": str(result), "status": "pending",
    })
    monkeypatch.setattr("report_writer.generate_video_report", lambda *args, **kwargs: "report.md")

    mcp_integrator.cmd_apply(str(run))

    stats = json.loads((video / "stats.json").read_text(encoding="utf-8"))
    manifest = json.loads((run / "mcp_manifest.json").read_text(encoding="utf-8"))
    assert stats["mcp_analysis"]["cover"] == "画面分析"
    assert manifest["tasks"][0]["status"] == "completed"


def test_cmd_apply_rejects_result_outside_run_root(tmp_path, monkeypatch):
    run = tmp_path / "run"
    video = run / "1_video"
    video.mkdir(parents=True)
    (video / "stats.json").write_text(json.dumps({"video_info": {}}), encoding="utf-8")
    outside = tmp_path / "outside.json"
    outside.write_text(json.dumps({"analysis": "不应写入"}), encoding="utf-8")
    _write_manifest(run, {
        "task_id": "cover_1", "type": "cover", "video_dir": "1_video",
        "result_path": str(outside), "status": "pending",
    })
    monkeypatch.setattr("report_writer.generate_video_report", lambda *args, **kwargs: "report.md")

    mcp_integrator.cmd_apply(str(run))

    stats = json.loads((video / "stats.json").read_text(encoding="utf-8"))
    manifest = json.loads((run / "mcp_manifest.json").read_text(encoding="utf-8"))
    assert "mcp_analysis" not in stats
    assert manifest["tasks"][0]["status"] == "pending"


def test_manifest_video_dir_must_be_a_direct_child(tmp_path, monkeypatch):
    run = tmp_path / "run"
    (run / "1_video").mkdir(parents=True)
    outside = tmp_path / "outside"
    outside.mkdir()
    (outside / "stats.json").write_text(json.dumps({"video_info": {}}), encoding="utf-8")
    result = outside / "cover_analysis.json"
    result.write_text(json.dumps({"analysis": "不应写入"}), encoding="utf-8")
    _write_manifest(run, {
        "task_id": "cover_1", "type": "cover", "video_dir": "../outside",
        "result_path": str(result), "status": "pending",
    })
    monkeypatch.setattr("report_writer.generate_video_report", lambda *args, **kwargs: "report.md")

    mcp_integrator.cmd_apply(str(run))

    stats = json.loads((outside / "stats.json").read_text(encoding="utf-8"))
    assert "mcp_analysis" not in stats


def test_cmd_apply_accepts_run_relative_result_path(tmp_path, monkeypatch):
    run = tmp_path / "run"
    video = run / "1_video"
    video.mkdir(parents=True)
    (video / "stats.json").write_text(json.dumps({"video_info": {}}), encoding="utf-8")
    (video / "cover_analysis.json").write_text(
        json.dumps({"task_id": "cover_1", "analysis": "相对路径分析"}), encoding="utf-8",
    )
    _write_manifest(run, {
        "task_id": "cover_1", "type": "cover", "video_dir": "1_video",
        "result_path": "1_video/cover_analysis.json", "status": "pending",
    })
    monkeypatch.setattr("report_writer.generate_video_report", lambda *args, **kwargs: "report.md")

    mcp_integrator.cmd_apply(str(run))

    stats = json.loads((video / "stats.json").read_text(encoding="utf-8"))
    assert stats["mcp_analysis"]["cover"] == "相对路径分析"


def test_cmd_apply_accepts_legacy_cwd_relative_result_path(tmp_path, monkeypatch):
    run = tmp_path / "run"
    video = run / "1_video"
    video.mkdir(parents=True)
    (video / "stats.json").write_text(json.dumps({"video_info": {}}), encoding="utf-8")
    (video / "cover_analysis.json").write_text(
        json.dumps({"analysis": "旧清单分析"}), encoding="utf-8",
    )
    _write_manifest(run, {
        "task_id": "cover_1", "type": "cover", "video_dir": "1_video",
        "result_path": f"{tmp_path.name}/run/1_video/cover_analysis.json", "status": "pending",
    })
    monkeypatch.chdir(tmp_path.parent)
    monkeypatch.setattr("report_writer.generate_video_report", lambda *args, **kwargs: "report.md")

    mcp_integrator.cmd_apply(str(run))

    stats = json.loads((video / "stats.json").read_text(encoding="utf-8"))
    assert stats["mcp_analysis"]["cover"] == "旧清单分析"


def test_cmd_apply_rejects_mismatched_task_id(tmp_path, monkeypatch):
    run = tmp_path / "run"
    video = run / "1_video"
    video.mkdir(parents=True)
    (video / "stats.json").write_text(json.dumps({"video_info": {}}), encoding="utf-8")
    (video / "cover_analysis.json").write_text(
        json.dumps({"task_id": "cover_other", "analysis": "不应写入"}), encoding="utf-8",
    )
    _write_manifest(run, {
        "task_id": "cover_1", "type": "cover", "video_dir": "1_video",
        "result_path": "1_video/cover_analysis.json", "status": "pending",
    })
    monkeypatch.setattr("report_writer.generate_video_report", lambda *args, **kwargs: "report.md")

    mcp_integrator.cmd_apply(str(run))

    stats = json.loads((video / "stats.json").read_text(encoding="utf-8"))
    manifest = json.loads((run / "mcp_manifest.json").read_text(encoding="utf-8"))
    assert "mcp_analysis" not in stats
    assert manifest["tasks"][0]["status"] == "pending"
