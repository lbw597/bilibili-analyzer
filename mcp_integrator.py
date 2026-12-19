"""
MCP 内容分析桥接模块

两阶段工作流:
  Phase 1 (Python 采集):  生成 mcp_manifest.json 任务清单
  Phase 2 (Agent 分析):   读取 manifest，引导 agent 调用 MCP 工具分析图像，
                          结果回写 JSON，最后合并到 stats 和报告

CLI 用法:
  python mcp_integrator.py --generate <output_base>  生成 manifest
  python mcp_integrator.py --list <output_base>      列出待分析项
  python mcp_integrator.py --apply <output_base>     合并 MCP 结果到 stats + 重生成报告
"""
import os
import sys
import json
import argparse
from datetime import datetime

from json_utils import atomic_write_json, load_json

# 确保 Windows GBK 终端能输出 emoji
if sys.stdout.encoding != "utf-8":
    sys.stdout.reconfigure(encoding="utf-8")
if sys.stderr.encoding != "utf-8":
    sys.stderr.reconfigure(encoding="utf-8")

# 确保能找到模块
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))


def _root_path(output_base: str) -> str:
    return os.path.realpath(os.path.abspath(output_base))


def _safe_under_root(root: str, value: str, *, allow_root: bool = False) -> str | None:
    """Resolve a manifest path and reject traversal, outside paths and symlink escapes."""
    if not isinstance(value, str) or not value:
        return None
    candidate_input = value if os.path.isabs(value) else os.path.join(root, value)
    candidate = os.path.realpath(os.path.abspath(candidate_input))
    try:
        inside = os.path.commonpath((root, candidate)) == root
    except ValueError:
        inside = False
    if not inside or (candidate == root and not allow_root):
        return None
    return candidate


def _safe_video_dir(root: str, value: str) -> str | None:
    """Video directories in a manifest must be direct children of the run root."""
    if not isinstance(value, str) or not value or os.path.isabs(value):
        return None
    candidate = _safe_under_root(root, value)
    if not candidate or os.path.dirname(candidate) != root:
        return None
    return candidate


def _safe_result_path(root: str, video_dir: str, value: str) -> str | None:
    """Resolve a result path while keeping it inside its video directory.

    New manifests store paths relative to the run root. Older manifests made
    with a relative output_base stored paths relative to the process CWD;
    try that legacy form only after the root-relative form, and apply the same
    realpath boundary check to both candidates.
    """
    if not isinstance(value, str) or not value:
        return None
    candidates = [value] if os.path.isabs(value) else [
        os.path.join(root, value),
        os.path.abspath(value),  # legacy CWD-relative manifest
    ]
    for raw in candidates:
        candidate = os.path.realpath(os.path.abspath(raw))
        try:
            if (os.path.commonpath((root, candidate)) != root or
                    os.path.commonpath((video_dir, candidate)) != video_dir):
                continue
        except ValueError:
            continue
        return candidate
    return None


def cmd_generate(output_base: str) -> str | None:
    """扫描输出目录生成 MCP 任务清单"""
    from content_analyzer import generate_mcp_task_list
    path = generate_mcp_task_list(output_base)
    if path:
        print(f"✅ MCP 分析清单已生成: {path}")
        # 读取并打印统计
        with open(path, "r", encoding="utf-8") as f:
            manifest = json.load(f)
        print(f"   总任务: {manifest['total_tasks']} "
              f"(待处理: {manifest['pending_tasks']}, "
              f"已完成: {manifest['completed_tasks']})")
    else:
        print("⚠️ 无待分析内容（缺少封面/帧截图或 content_prompts.json）")
    return path


def cmd_list(output_base: str):
    """列出待分析的 MCP 任务"""
    manifest_path = os.path.join(output_base, "mcp_manifest.json")
    if not os.path.isfile(manifest_path):
        print(f"⚠️ 清单不存在: {manifest_path}")
        print("  请先运行: python mcp_integrator.py --generate <output_base>")
        return

    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest = json.load(f)

    pending = [t for t in manifest["tasks"] if t["status"] == "pending"]
    completed = [t for t in manifest["tasks"] if t["status"] == "completed"]

    print(f"\n📋 MCP 分析清单: {manifest_path}")
    print(f"   总任务: {manifest['total_tasks']}")
    print(f"   ✅ 已完成: {len(completed)}")
    print(f"   ⏳ 待处理: {len(pending)}")

    if pending:
        print(f"\n{'─' * 60}")
        print("⏳ 待处理任务 (供 agent 执行):")
        print(f"{'─' * 60}")
        for i, task in enumerate(pending, 1):
            print(f"\n  [{i}/{len(pending)}] {task['type']}: {task['title'][:35]}")
            print(f"    task_id: {task['task_id']}")
            print(f"    image: {task['image_path']}")
            print(f"    prompt: {task['prompt'][:120]}...")
            print(f"    → 结果将写入: {task['result_path']}")

    if completed:
        print(f"\n{'─' * 60}")
        print(f"✅ 已完成任务 ({len(completed)} 项)")

    if pending:
        print(f"\n{'─' * 60}")
        print("🤖 Agent 执行指令:")
        print(f"{'─' * 60}")
        print("对于每个待处理任务，调用:")
        print('  mcp__glm-visual__analyze_image(')
        print('    image_source=task["image_path"],')
        print('    prompt=task["prompt"]')
        print('  )')
        print('然后将结果写入 task["result_path"] 对应的 JSON 文件')
        print('格式: {"task_id": "...", "analysis": "分析结果文本", "completed_at": "ISO8601"}')


def cmd_apply(output_base: str):
    """读取 MCP 分析结果，合并到 stats.json 并重新生成报告"""
    root = _root_path(output_base)
    manifest_path = os.path.join(root, "mcp_manifest.json")
    if _safe_under_root(root, manifest_path) != manifest_path:
        print(f"⚠️ 清单路径越界或为外部符号链接: {manifest_path}")
        return
    if not os.path.isfile(manifest_path):
        print(f"⚠️ 清单不存在: {manifest_path}")
        return

    manifest = load_json(manifest_path, None)
    if not isinstance(manifest, dict) or not isinstance(manifest.get("tasks"), list):
        print(f"⚠️ 清单格式无效: {manifest_path}")
        return

    # 按 video_dir 分组
    from collections import defaultdict
    video_results = defaultdict(lambda: {"cover": None, "frames": []})

    for task in manifest["tasks"]:
        if not isinstance(task, dict):
            continue
        task_type = task.get("type")
        if task_type not in ("cover", "frame"):
            continue
        video_dir = _safe_video_dir(root, task.get("video_dir", ""))
        result_path = _safe_result_path(root, video_dir, task.get("result_path", "")) if video_dir else None
        result_name = os.path.basename(result_path or "")
        if (not result_path or os.path.dirname(result_path) != video_dir or
                (task_type == "cover" and result_name != "cover_analysis.json") or
                (task_type == "frame" and not (result_name.startswith("frame_")
                                                and result_name.endswith("_analysis.json")))):
            result_path = None
        if not video_dir or not result_path or not os.path.isfile(result_path):
            if task.get("result_path"):
                print(f"⚠️ 跳过越界或不存在的 MCP 结果路径: {task.get('result_path')}")
            continue

        result = load_json(result_path, None)
        if not isinstance(result, dict):
            continue
        result_task_id = result.get("task_id")
        if result_task_id is not None and result_task_id != task.get("task_id"):
            print(f"⚠️ MCP 结果 task_id 不匹配，跳过: {task.get('task_id')}")
            continue
        analysis = result.get("analysis", result.get("description"))
        if not isinstance(analysis, str):
            print(f"⚠️ MCP 结果缺少字符串 analysis，跳过: {task.get('task_id')}")
            continue
        normalized = dict(result)
        normalized["analysis"] = analysis

        if task["type"] == "cover":
            video_results[task["video_dir"]]["cover"] = (id(task), normalized)
        elif task["type"] == "frame":
            video_results[task["video_dir"]]["frames"].append({
                "task_id": id(task),
                "time": task.get("time", ""),
                "density": task.get("density", 0),
                "analysis": analysis,
            })

    # 合并到 stats.json 并重新生成报告
    from report_writer import generate_video_report

    updated = 0
    applied_tasks = set()
    for entry_name, vr in video_results.items():
        video_dir = _safe_video_dir(root, entry_name)
        stats_path = os.path.join(video_dir, "stats.json") if video_dir else ""
        prompts_path = os.path.join(video_dir, "content_prompts.json") if video_dir else ""
        if _safe_under_root(root, stats_path) != stats_path:
            print(f"  ⚠️ 跳过越界 stats.json 符号链接: {stats_path}")
            continue
        if _safe_under_root(root, prompts_path) != prompts_path:
            print(f"  ⚠️ 跳过越界 content_prompts.json 符号链接: {prompts_path}")
            continue
        if not os.path.isfile(stats_path):
            continue

        stats = load_json(stats_path, None)
        if not isinstance(stats, dict):
            continue

        # 合并 MCP 结果
        if "mcp_analysis" not in stats:
            stats["mcp_analysis"] = {}
        if vr["cover"]:
            stats["mcp_analysis"]["cover"] = vr["cover"][1]["analysis"]
        if vr["frames"]:
            stats["mcp_analysis"]["frames"] = [
                {k: frame[k] for k in ("time", "density", "analysis")}
                for frame in vr["frames"]
            ]

        # 保存
        atomic_write_json(stats_path, stats)
        if vr["cover"]:
            applied_tasks.add(vr["cover"][0])
        applied_tasks.update(frame["task_id"] for frame in vr["frames"])

        # 重新生成报告（需要 title 和 content_prompts）
        title = entry_name.split("_", 1)[1] if "_" in entry_name else entry_name
        content_prompts = {}
        if os.path.isfile(prompts_path):
            content_prompts = load_json(prompts_path, {}) or {}

        try:
            report_path = generate_video_report(stats, video_dir, title, content_prompts)
            if report_path:
                updated += 1
        except Exception as e:
            print(f"  ⚠️ 重新生成报告失败 [{entry_name}]: {e}")

    print(f"\n✅ MCP 结果已合并: 更新了 {updated} 个视频的报告")

    # 更新 manifest 状态
    for task in manifest["tasks"]:
        if id(task) in applied_tasks:
            task["status"] = "completed"
    manifest["last_applied"] = datetime.now().isoformat()
    atomic_write_json(manifest_path, manifest)


def main():
    parser = argparse.ArgumentParser(
        description="MCP 内容分析桥接 — 管理封面/帧的 AI 分析工作流"
    )
    parser.add_argument("--generate", type=str, default=None, metavar="OUTPUT_BASE",
                        help="扫描输出目录，生成 mcp_manifest.json")
    parser.add_argument("--list", type=str, default=None, metavar="OUTPUT_BASE",
                        help="列出待分析的 MCP 任务")
    parser.add_argument("--apply", type=str, default=None, metavar="OUTPUT_BASE",
                        help="读取 MCP 分析结果，合并到 stats 并重生成报告")
    args = parser.parse_args()

    if args.generate:
        cmd_generate(args.generate)
    elif args.list:
        cmd_list(args.list)
    elif args.apply:
        cmd_apply(args.apply)
    else:
        parser.print_help()


if __name__ == "__main__":
    main()
