"""标准库 Tkinter 桌面壳：选择运行目录、查看进度、生成并打开离线周报。"""

from __future__ import annotations

from pathlib import Path
from queue import Empty, Queue
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, ttk

from .core import generate_report, load_progress, normalize_run_dir, open_offline_report, progress_text, report_path


class AnalyzerApp:
    refresh_ms = 5000

    def __init__(self, root: tk.Tk, initial_run_dir: str | None = None):
        self.root = root
        self.root.title("B站每周必看分析器")
        self.root.minsize(720, 430)
        self.directory = tk.StringVar(value=str(initial_run_dir or ""))
        self.summary = tk.StringVar(value="请选择运行目录")
        self.detail = tk.StringVar(value="读取本地采集日志和断点清单，每 5 秒刷新")
        self.report_label = tk.StringVar(value="尚未生成周报")
        self.mobile_export_label = tk.StringVar(value="Android JSON 尚未导出")
        self._messages: Queue = Queue()
        self._mobile_export_messages: Queue = Queue()
        self._report_running = False
        self._mobile_export_running = False
        self._linked_report: Path | None = None
        self._report_generation = 0
        self._directory_value = self.directory.get()
        self._build_widgets()
        self.directory.trace_add("write", self._directory_changed)
        self.root.protocol("WM_DELETE_WINDOW", self._close_window)
        if initial_run_dir:
            self.refresh()
        self.root.after(self.refresh_ms, self._scheduled_refresh)
        self.root.after(100, self._poll_messages)

    def _build_widgets(self):
        outer = ttk.Frame(self.root, padding=14)
        outer.pack(fill="both", expand=True)
        outer.columnconfigure(1, weight=1)
        outer.rowconfigure(3, weight=1)

        ttk.Label(outer, text="运行目录").grid(row=0, column=0, sticky="w", padx=(0, 8), pady=(0, 8))
        ttk.Entry(outer, textvariable=self.directory).grid(row=0, column=1, sticky="ew", pady=(0, 8))
        ttk.Button(outer, text="选择…", command=self.choose_directory).grid(row=0, column=2, padx=(8, 0), pady=(0, 8))
        ttk.Button(outer, text="刷新", command=self.refresh).grid(row=0, column=3, padx=(8, 0), pady=(0, 8))

        status_box = ttk.LabelFrame(outer, text="采集进度", padding=12)
        status_box.grid(row=1, column=0, columnspan=4, sticky="ew", pady=(0, 10))
        ttk.Label(status_box, textvariable=self.summary, wraplength=670).pack(anchor="w")
        ttk.Label(status_box, textvariable=self.detail, wraplength=670).pack(anchor="w", pady=(6, 0))

        report_box = ttk.LabelFrame(outer, text="离线周报", padding=12)
        report_box.grid(row=2, column=0, columnspan=4, sticky="ew", pady=(0, 10))
        report_box.columnconfigure(0, weight=1)
        self.report_link = ttk.Label(report_box, textvariable=self.report_label, foreground="#0a72b5", wraplength=500)
        self.report_link.grid(row=0, column=0, sticky="w")
        self.report_link.bind("<Button-1>", lambda _event: self.open_report())
        self.generate_button = ttk.Button(report_box, text="生成并打开", command=self.generate_report)
        self.generate_button.grid(row=0, column=1, padx=(8, 0))
        self.export_button = ttk.Button(
            report_box, text="导出 Android JSON…", command=self.export_mobile_json,
        )
        self.export_button.grid(row=0, column=2, padx=(8, 0))
        ttk.Label(report_box, textvariable=self.mobile_export_label, wraplength=670).grid(
            row=1, column=0, columnspan=3, sticky="w", pady=(8, 0),
        )

        event_box = ttk.LabelFrame(outer, text="最近事件", padding=8)
        event_box.grid(row=3, column=0, columnspan=4, sticky="nsew")
        event_box.rowconfigure(0, weight=1)
        event_box.columnconfigure(0, weight=1)
        self.events = tk.Text(event_box, height=9, wrap="word", state="disabled")
        self.events.grid(row=0, column=0, sticky="nsew")
        scrollbar = ttk.Scrollbar(event_box, orient="vertical", command=self.events.yview)
        scrollbar.grid(row=0, column=1, sticky="ns")
        self.events.configure(yscrollcommand=scrollbar.set)

    def _set_events(self, text: str):
        self.events.configure(state="normal")
        self.events.delete("1.0", "end")
        self.events.insert("1.0", text)
        self.events.configure(state="disabled")

    def _set_report_link(self, path: Path | None):
        self._linked_report = path
        self.report_label.set(f"打开：{path}" if path else "尚未生成周报")
        self.report_link.configure(cursor="hand2" if path else "arrow")

    def _directory_changed(self, *_args):
        """Invalidate pending report results as soon as the selected path changes."""
        current = self.directory.get()
        if current == self._directory_value:
            return
        self._directory_value = current
        self._report_generation += 1
        self._set_report_link(None)
        if self._mobile_export_running:
            self.mobile_export_label.set("运行目录已更改；旧目录 Android JSON 导出结果将丢弃")
        if self._report_running:
            self.report_label.set("运行目录已更改；旧目录报告完成后将丢弃结果")

    def choose_directory(self):
        selected = filedialog.askdirectory(title="选择 B站分析运行目录")
        if selected:
            self.directory.set(selected)
            self.refresh()

    def refresh(self):
        try:
            directory = normalize_run_dir(self.directory.get())
            status = load_progress(directory)
            self.summary.set(progress_text(status))
            if status.get("log_age") is None:
                self.detail.set("尚未找到 run.log 或 recollect.log；显示断点清单中已有的视频")
            else:
                self.detail.set(f"{directory.name} · 日志 {max(0, round(status['log_age']))} 秒前更新 · 每 5 秒刷新")
            self._set_events("\n".join(status.get("events") or []) or "暂无事件")
            if not self._report_running:
                self._set_report_link(report_path(directory))
        except Exception as exc:
            self.summary.set(f"读取进度失败：{exc}")
            self.detail.set("请选择有效运行目录；已有采集进程可继续在终端运行")
            self._set_events("暂无可读取的进度")
            if not self._report_running:
                self._set_report_link(None)

    def _scheduled_refresh(self):
        if self.directory.get().strip():
            self.refresh()
        self.root.after(self.refresh_ms, self._scheduled_refresh)

    def _close_window(self):
        """Keep the window alive until a background report write has finished."""
        if self._report_running or self._mobile_export_running:
            messagebox.showinfo(
                "后台任务仍在运行",
                "周报或 Android JSON 正在后台生成，请等待任务完成后再关闭窗口。",
                parent=self.root,
            )
            return
        self.root.destroy()

    def open_report(self):
        try:
            if self._linked_report is None:
                raise FileNotFoundError("尚未找到周报，请先生成周报")
            open_offline_report(self._linked_report.parent)
        except (OSError, ValueError) as exc:
            messagebox.showinfo("离线周报", str(exc), parent=self.root)

    def generate_report(self):
        if self._report_running:
            return
        try:
            directory = normalize_run_dir(self.directory.get())
        except (OSError, ValueError) as exc:
            messagebox.showerror("生成周报", str(exc), parent=self.root)
            return
        self._report_running = True
        generation = self._report_generation
        self._linked_report = None
        self.report_label.set("正在生成周报…")
        self.generate_button.configure(state="disabled")

        def worker():
            try:
                generated = generate_report(directory)
                self._messages.put((generation, generated, None))
            except Exception as exc:
                self._messages.put((generation, None, str(exc)))

        # Non-daemon: closing the window must not interrupt an active report write.
        try:
            threading.Thread(target=worker, daemon=False, name="weekly-report").start()
        except Exception as exc:
            # A failed thread start must restore both the action button and close path.
            self._report_running = False
            self.generate_button.configure(state="normal")
            self.report_label.set(f"无法启动周报生成：{exc}")
            messagebox.showerror("生成周报失败", str(exc), parent=self.root)

    def export_mobile_json(self):
        """Export the selected run to a user-chosen v1 JSON file off the Tk thread."""
        if self._mobile_export_running:
            return
        try:
            directory = normalize_run_dir(self.directory.get())
        except (OSError, ValueError) as exc:
            messagebox.showerror("导出 Android JSON", str(exc), parent=self.root)
            return
        selected = filedialog.asksaveasfilename(
            title="导出 Android 离线报告",
            initialdir=str(directory),
            initialfile="mobile-report-v1.json",
            defaultextension=".json",
            filetypes=(("Android JSON 报告", "*.json"), ("所有文件", "*.*")),
        )
        if not selected:
            return
        output_path = Path(selected).expanduser().resolve()
        self._mobile_export_running = True
        generation = self._report_generation
        self.mobile_export_label.set("正在导出 Android JSON…")
        self.export_button.configure(state="disabled")

        def worker():
            try:
                # Import lazily so opening the GUI does not eagerly load the report stack.
                from export_mobile_report import export_report

                export_report(directory, output_path)
                self._mobile_export_messages.put((generation, output_path, None))
            except Exception as exc:
                self._mobile_export_messages.put((generation, None, str(exc)))

        try:
            threading.Thread(target=worker, daemon=False, name="mobile-json-export").start()
        except Exception as exc:
            self._mobile_export_running = False
            self.export_button.configure(state="normal")
            self.mobile_export_label.set(f"无法启动 Android JSON 导出：{exc}")
            messagebox.showerror("导出 Android JSON 失败", str(exc), parent=self.root)

    def _poll_messages(self):
        try:
            generation, report, error = self._messages.get_nowait()
        except Empty:
            pass
        else:
            self._report_running = False
            self.generate_button.configure(state="normal")
            if generation != self._report_generation:
                # The user selected another directory while the worker was running.
                # Its output may exist on disk, but it must not replace/open this run's report.
                self.report_label.set("所选目录已更改；旧目录生成结果已丢弃")
            elif error:
                self._set_report_link(None)
                self.report_label.set(f"周报生成失败：{error}")
                messagebox.showerror("生成周报失败", error, parent=self.root)
            else:
                # The picker may have changed while the report was being generated.
                # Refresh the selected run, then open the report requested earlier.
                self.refresh()
                try:
                    open_offline_report(report.parent)
                except OSError as exc:
                    messagebox.showerror("打开周报失败", str(exc), parent=self.root)

        try:
            generation, output_path, error = self._mobile_export_messages.get_nowait()
        except Empty:
            pass
        else:
            self._mobile_export_running = False
            self.export_button.configure(state="normal")
            if generation != self._report_generation:
                self.mobile_export_label.set("所选目录已更改；旧目录 Android JSON 导出结果已丢弃")
            elif error:
                self.mobile_export_label.set(f"Android JSON 导出失败：{error}")
                messagebox.showerror("导出 Android JSON 失败", error, parent=self.root)
            else:
                self.mobile_export_label.set(f"Android JSON 已导出：{output_path}")
        self.root.after(100, self._poll_messages)


def run(initial_run_dir: str | None = None):
    root = tk.Tk()
    AnalyzerApp(root, initial_run_dir)
    root.mainloop()
