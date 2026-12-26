# B站每周必看分析器

采集 B站「每周必看」榜单（或指定视频）的评论与弹幕，生成统计数据和 Markdown 报告：

- **评论**：双排序（时间 + 热度）采集去重、情感分布、高频词、UP 主回复率
- **弹幕**：密度热力图、类型/颜色分布、情感时间曲线、高潮时刻检测（支持多分P）
- **内容**：视频参数、封面、弹幕高潮时刻的画面截图，并生成供多模态模型分析的提示词
- **汇总**：同一期视频的横向排行与综合评分

## 安装

需要 Python 3.10+。

```bash
pip install -r requirements.txt
```

## 登录凭证（必需）

未登录时 B站每个视频每种排序只返回约 3 条评论，评论数据会严重不全。任选一种方式配置 `SESSDATA`：

- 环境变量 `BILI_SESSDATA=<你的 SESSDATA>`
- 或在项目根目录创建 `.sessdata` 文件，写入 SESSDATA 的值（已在 `.gitignore` 中忽略）

最方便的是**扫码登录**：运行下面的命令，用 B站 App 扫描弹出的二维码并确认，程序会自动把新凭证写入 `.sessdata`（凭证不会显示在屏幕上）：

```bash
python bili_auth.py --login
```

也可以手动获取：浏览器登录 B站 → 开发者工具 → Cookie → 复制 `SESSDATA`。SESSDATA 会过期，程序启动时会检查登录状态；全量采集和评论重采在未登录时会拒绝运行。自检：

```bash
python bili_auth.py
```

## 用法

```bash
# 最新一期，全部视频
python main.py

# 指定期号，只处理前 5 个视频，评论每种排序最多 10 页（每页 20 条）
python main.py -s 377 -n 5 -l 10

# 列出最近的期号
python main.py --list

# 单个视频（cid、时长会自动获取）
python main.py --aid 47126553
```

| 参数 | 说明 |
| --- | --- |
| `-s, --series` | 期号，不指定则为最新一期 |
| `-n, --number` | 最多处理的视频数量（默认全部） |
| `-l, --limit` | 评论每种排序最多采集的页数（默认 100） |
| `-o, --output` | 输出根目录（默认 `./bilibili_output`） |
| `--aid / --cid / --duration / --title` | 直接分析指定视频 |
| `--no-content` | 跳过内容分析（视频参数、封面、高潮截图） |
| `--no-frames` | 保留封面，不截取高潮画面 |
| `--no-checkpoint` | 不做断点续传，每次新建目录 |
| `--no-adaptive` | 关闭自适应限流，使用固定延迟 |
| `--no-maximize-comments` | 只按时间排序采集评论 |
| `--full-comments` | 全量采集一级评论：按时间排序翻到最后一页（忽略 `-l`），耗时很长 |
| `--comments-only` | 只重新采集最近一次运行中已完成视频的评论（支持中断后继续） |
| `--rebuild [RUN_DIR]` | 离线重建：用已保存的评论/弹幕重新统计并生成报告，不联网 |
| `--log-file PATH` | 输出同时追加写入日志文件（UTF-8），适合长时间运行 |
| `--run-name NAME` | 指定运行目录名（如 `20260911_180000`）；目录已存在时接着其中的进度继续；配合 `--comments-only` 表示重采该目录 |

### 断点续传与失败重试

同一期的采集中断后再次运行，会自动复用该期未完成的目录并跳过已完成的视频。评论或弹幕采集失败的视频会在本次运行末尾补采；仍然失败的记为 `failed`，下次运行时重新采集。

### 评论采集量

默认每个视频按「最新 + 最热」两种排序各采最多 100 页（每页 20 条）并去重。样本是最新和最热的评论，不是随机抽样；想要完整数据时使用全量模式：

```bash
python main.py --comments-only --full-comments   # 为最近一次运行的视频补采全部一级评论
```

- 接口给出的评论总数**包含楼中楼回复**，全量采到的一级评论通常只占总数的一部分；楼中楼只保存每条评论附带的少量预览回复。
- 实测每页约 2～3 秒，一期几十个视频全量采集需要数小时。每个视频采完即记录到运行目录的 `comments_recollect.json`，中断后重新运行同一命令会跳过已完成的视频。
- 耗时较长，建议在独立的终端窗口运行，并加上 `--log-file` 保存日志：`python main.py --comments-only --full-comments --log-file recollect.log`
- 网络出错（超时、SSL 断连等）时自动重试同一页，最多约 12 分钟，已采到的进度不丢。
- 某个视频最终失败时保留原有数据、不记为完成，冷却 5 分钟后继续下一个；连续 3 个视频失败会自动暂停，确认网络正常后重新运行同一命令即可继续。

### 进度看板

长时间运行时，可以在浏览器里实时查看进度（只读，不影响采集）：

```bash
python main.py -s 389 --full-comments --run-name 20260911_180000 --log-file bilibili_output/20260911_180000/run.log
python dashboard.py bilibili_output/20260911_180000          # 另开一个终端，然后打开 http://127.0.0.1:8765
```

看板显示已完成视频数、按评论量计的进度、当前视频所处阶段和翻页进度、网络重试/失败事件、预计剩余时间，以及每个视频的评论数和弹幕数。完整采集和 `--comments-only` 评论重采都支持。连续 3 个视频失败时程序会自动暂停。

### 本地桌面 GUI（可选）

项目提供轻量的 Tkinter 桌面壳，用来选择运行目录、查看离线采集进度，并打开或生成周报。采集仍在单独的终端运行，GUI 与 Android、研究模型依赖保持独立。

    python gui_app.py
    python gui_app.py bilibili_output/20260911_180000
    python -m gui

选择运行目录后，窗口每 5 秒刷新状态。点击周报链接会用默认浏览器离线打开本地 HTML；“生成并打开”会在后台生成周报；“导出 Android JSON…”会打开另存为对话框，并在后台生成移动端 v1 JSON，完成或失败都会在窗口显示状态。两种任务互不占用按钮状态，切换运行目录后旧目录结果会被丢弃。无需额外 pip 依赖，Python 安装需带 tkinter 组件（Linux 发行版可能需要另装系统 tkinter 包）。

### 移动端报告导出（实验性）

Android 端当前包含原生周榜/指定视频读取、加密 SESSDATA、评论和弹幕采集、基础统计、后台任务和本地报告库。桌面端仍可把已有运行目录导出为共享 v1 JSON；输出标记采集状态 complete、partial 或 unknown：

    python export_mobile_report.py bilibili_output/20260911_180000
    python export_mobile_report.py bilibili_output/20260911_180000 -o exports/report.json --report-id issue-389-v1

导出只读取本地运行数据并生成白名单 JSON，不发送网络请求，也不复制 comments.json / danmaku.json 原始全集。每条视频最多带 3 条评论摘录（每条最多 140 字）和 5 个高潮区间的弹幕样本（每区间最多 4 条、每条最多 24 字）；不包含 Cookie、评论者 UID/昵称、mid_hash、本机绝对路径或图片。导出上限为 8 MiB、2000 条视频，超限时拒绝写文件。评论和弹幕摘录是原始用户文本，分享前请人工检查；视频投稿者名称仍会保留。Android 核心功能详见 [android/README.md](android/README.md)。桌面 HTML、跨周复杂报告和研究模型/标注并非 Android 当前功能。Android CLI/Worker 最近一次 CI 构建仍待本轮变更触发。

### 周报网页

每期采集（或评论重采、离线重建）完成后，会在运行目录生成 `weekly_report.html`：单个文件，图片和数据都内嵌，离线双击即可打开。也可以手动生成：

```bash
python weekly_report.py bilibili_output/20260913_155601                     # 自动与上一期对比
python weekly_report.py bilibili_output/20260913_155601 --compare bilibili_output/20260911_011803
python weekly_report.py --all                                              # 重新生成所有期的周报
```

补采了中间某一期后，更晚一期的周报会自动改为与它对比。

每次生成周报时还会刷新输出目录下的**总览页** `bilibili_output/index.html`：每期一张卡片（关键数字、看点、热梗、常用表情，点击进入该期周报），以及跨期趋势图、梗的时间线和多期上榜的 UP 主。还在采集中的期会标注出来，不计入趋势。

页面包括：

- **本期看点**：最受好评、争议最大、弹幕名场面、热度最持久、深夜党最多、本周热梗、观众重合最高，每条附证据
- **视频一览**：封面卡片墙，可按播放、评论、弹幕密度、好评率、争议指数、评论半衰期排序；点开是详情页——可悬停的弹幕热度曲线、名场面截图（可跳到 B站 对应时刻）、评论走势、「观众在说什么」关键词与原文
- **梗雷达**：在多个视频里出现、比上一期明显变多的词；以及上期流行本期降温的词
- **观众重合**：评论者群体最接近的几组视频（只做整体统计）
- **热度寿命与活跃时段**、**和上期比**、**上榜常客**

默认全部使用统计规则；做过大模型情感标注（见下节）的期会多出「大模型情感分析」一节。指标定义见页面底部「数据与方法」。

### 大模型情感分析（可选，按量付费）

词典方法读不懂反讽和 B站 用语（例如「绷不住了」「好好好」「下次一定」）。可以用 DeepSeek 大模型逐条标注评论的情感（正面/中性/负面）和类型（夸赞、批评、玩梗、讨论、提问、抽奖打卡），周报里会和词典方法并排对比，并列出两者判断不同的高赞评论。

```bash
python llm_sentiment.py --set-key                     # 在自己的终端里粘贴 API key（不回显），保存到 .deepseek_key
python llm_sentiment.py --check                       # 检查 key 和账户余额
python llm_sentiment.py bilibili_output/20260928_192613             # 每个视频随机抽 300 条
python llm_sentiment.py bilibili_output/20260928_192613 --sample 1000
python llm_sentiment.py --all --full --max-cost 80    # 所有期、全部评论，花费上限 80 元
```

- API key 也可以用环境变量 `DEEPSEEK_API_KEY` 提供；`.deepseek_key` 已加入 `.gitignore`。**不要把 key 发到聊天或提交到仓库。**
- 只发送评论正文，不发送用户名、UID。相同的文字（比如刷屏模板）只发送一次。
- 结果按评论 ID 缓存在各视频目录的 `llm_sentiment.json`，中断或达到花费上限后重新运行同样的命令会接着标注；加大 `--sample` 时原有样本保留、只补新增的。
- 运行前会打印预计花费，结束时打印实际 token 用量和费用（按 `llm_sentiment.py` 顶部的单价估算，价格变动时改那里）。
- 标注完成后自动重新生成对应周报。

### 研究分析路线：人工标注与基线评测

研究工具读取已有运行目录中的标题与评论，默认把分析放入 .gitignore 忽略的 research_private/。有双人/仲裁标签时可沿用正式金标路径；现实试点只有一次上下文审阅时，也可以运行非金标参考对照。参考意见不是金标，指标不是准确率；评论短、标题不含完整视频和楼层上下文时，可以明确输出 uncertain。CEmotion 使用独立环境，其兼容版本和 ModelScope 缺失的导入依赖固定在专用 requirements 文件中。

自行判断的参考文件可跑本地词典，也可传入外部模型预测 JSONL/CSV。两者通过 run_id/aid/rpid 严格对齐；参考文件须含 codex_sentiment、codex_sarcasm 与 judgement_source。报告把结果明确标作主观非金标描述，不读取 gold_sentiment 或 sarcasm 作为参考，缺预测和 uncertain 不计为成功命中。输出目录必须不存在，避免覆盖已有分析。

    python research_cli.py compare-reference research_private/pilot-200/codex-review-not-gold.jsonl --model dictionary --output-dir research_private/pilot-200/dictionary-reference-comparison
    python research_cli.py compare-reference research_private/pilot-200/codex-review-not-gold.jsonl --predictions research_private/pilot-200/context-model-predictions.jsonl --model context-model --output-dir research_private/pilot-200/context-model-reference-comparison

要比较标题语境的作用，用同一批样本分别导出含视频标题和仅评论的配对请求。推理在本机完成，不发送 API 请求或产生按量费用；首次运行会下载固定 revision 的 Qwen2.5-0.5B-Instruct。可使用独立 CPU 环境，或在 RTX 50 系列显卡上用 CUDA 12.8 环境。受约束 JSON Schema 让每个固定大小批次输出完整 JSON 数组；置信度为四档主观把握，不生成理由。它只保证输出字段与类型，不保证判断正确。

    python research_cli.py export-context research_private/pilot-200/codex-review-not-gold.jsonl --context-mode title --batch-size 5 --output-dir research_private/pilot-200/context-with-title
    python research_cli.py export-context research_private/pilot-200/codex-review-not-gold.jsonl --context-mode comment --batch-size 5 --output-dir research_private/pilot-200/context-comment-only

```powershell
# CPU 环境
py -3.9 -m venv .venv-context-cpu
.venv-context-cpu\Scripts\python.exe -m pip install -r requirements-research-context-llm.txt
```

```powershell
# 或者改用 RTX 50 系列显卡和 CUDA 12.8 驱动；不要同时创建 CPU 环境
py -3.9 -m venv .venv-context-cuda
.venv-context-cuda\Scripts\python.exe -m pip install -r requirements-research-context-llm-cuda.txt

.venv-context-cuda\Scripts\python.exe research_context_llm.py `
  --title-requests research_private/pilot-200/context-with-title/requests.jsonl `
  --comment-requests research_private/pilot-200/context-comment-only/requests.jsonl `
  --output-dir research_private/pilot-200/qwen-context-paired

python research_context_compare.py `
  --title-predictions research_private/pilot-200/qwen-context-paired/title-predictions.jsonl `
  --comment-predictions research_private/pilot-200/qwen-context-paired/comment-only-predictions.jsonl `
  --reference research_private/pilot-200/codex-review-not-gold.jsonl `
  --output-dir research_private/pilot-200/qwen-context-comparison
```

`--device auto` 默认优先用 CUDA，没有时使用 CPU。试运行可传 `--max-batches 1`；输出会标记覆盖不完整。两组会在同一个进程、同一固定模型 revision 和同一贪心解码设置下按行配对。比较报告把与一次主观参考意见的一致性标作描述性结果，不当成准确率；逐条差异和生成结果留在忽略目录，不入库。当前 200 条探索性试点中，0.5B 模型未输出任何 neutral 或 uncertain 标签，加入标题只改变 7 条情感判断，且与一次主观情感参考意见的一致率约 20%。这些结果说明此轻量模型适合验证配对流程，不适合直接作为项目的情感结论来源。详细限制见研究计划。

另有固定 revision 的中文三分类 BERT 基线 `senlou/weibo-sentiment-chinese-bert`（Apache-2.0，训练域为微博）。`research_context_classifier.py` 用 softmax 置信度低于 0.60 标成 `uncertain`；这个阈值尚未在 B 站金标集校准。它能分正面/中性/负面，但不判断反讽，也不预测语境是否充分。200 条同批试点首次运行耗时 22.3 秒，能力字段和截断记录修正后复跑耗时 22.6 秒；标题版和纯评论版各完整覆盖 200 条。与一次主观非金标意见的一致率分别为 53.5% 和 61.8%，加入标题后 73 条改变情感标签。该结果支持把 BERT 作为当前更实用的本地研究基线，但不支持把标题版或其输出直接当作项目情感事实。

首次推理会从 Hugging Face 下载固定 revision 的分类器权重（约 409 MB）。它复用上面独立 CPU 环境里的 PyTorch 和 Transformers 版本；若在 RTX 50 系列显卡运行，则复用 CUDA 12.8 环境。

适配器会记录每条输入的 token 数、512-token 上限以及截断数量；当前 200 条试点的标题版最大 301 token、纯评论最大 281 token，两组都没有截断。反讽和语境充分度以未建模能力保存，不会显示成模型给出的 uncertain 或“不充分”结论。

推理命令使用独立模型环境，比较与评测命令使用已安装主项目依赖的 Python 3.10+ 环境。两类环境分开使用，避免把仅用于模型兼容的 Python 3.9 当作主项目运行环境。

```powershell
.venv-context-cpu\Scripts\python.exe research_context_classifier.py `
  --title-requests research_private/pilot-200/context-with-title/requests.jsonl `
  --comment-requests research_private/pilot-200/context-comment-only/requests.jsonl `
  --output-dir research_private/pilot-200/weibo-classifier-paired --device cpu --threads 4

python research_context_compare.py `
  --title-predictions research_private/pilot-200/weibo-classifier-paired/title-predictions.jsonl `
  --comment-predictions research_private/pilot-200/weibo-classifier-paired/comment-only-predictions.jsonl `
  --reference research_private/pilot-200/codex-review-not-gold.jsonl `
  --expected-rows 200 --output-dir research_private/pilot-200/weibo-classifier-comparison
```

模型低置信度输出的 `uncertain` 会作为弃答单独统计，不会映射成正面、中性或负面。与正式双人复核 gold 文件评测时，报告会列出弃答数和已确定预测覆盖率，分类指标只对已确定预测计算；当前 200 条试点的主观参考仍不是正式 gold。

实测中，CEmotion 在相同 200 条上的 CPU 推理耗时为 141.2 秒，没有中性或反讽类别；评论-only 与标题版的主观参考一致率为 31% 和 30%。其 128-token 右截断影响 7 条超长评论：唯一源评论尾部共 505 token，每种模式分别记录丢失 505 token，两份预测文件合计 1010 次截断记录。标题预算修复避免标题挤掉未超限评论，但无法恢复本来就超过上限的评论尾部。因此保留为二分类消融基线，不作为默认分析器。

同一批评论还用本机 Qwen2.5-0.5B Q4_K_M GGUF 完成了 llama.cpp 配对运行：标题和纯评论各 200 条，共耗时 750.6 秒。标题组输出中性 179 条、正面 16 条、负面 5 条；纯评论组中性 183 条、正面 16 条、负面 1 条。相对一次主观非金标参考的整体同标签数为 121/200 和 115/200，但 45 条负向参考中只有 4 条和 1 条被预测为负向；反讽标签有 124/200 和 162/200 条为 uncertain。这个分布不适合直接作为项目结论。GGUF 与 Transformers 版使用不同运行时、量化、提示词和单条/批量 JSON 协议，差异不能归因于某个单一因素。当前本机未找到 7B GGUF。

`research_context_llama_cpp.py` 仅加载已有的固定 Q4_K_M 文件，检查 revision 对应的文件大小与 SHA-256，不自动下载模型。测试过的 CPU 运行时固定在 `requirements-research-llama-cpp.txt`；与其他模型环境分开安装。模型来源为 [Qwen2.5-0.5B-Instruct-GGUF 的固定 revision](https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/tree/9217f5db79a29953eb74d5343926648285ec7e67)，使用其中 `qwen2.5-0.5b-instruct-q4_k_m.gguf`（约 491 MB）。

```powershell
py -3.9 -m venv .venv-gguf
.venv-gguf\Scripts\python.exe -m pip install -r requirements-research-llama-cpp.txt
.venv-gguf\Scripts\python.exe research_context_llama_cpp.py `
  --title-requests research_private/pilot-200/context-with-title/requests.jsonl `
  --comment-requests research_private/pilot-200/context-comment-only/requests.jsonl `
  --model-file <已有的 qwen2.5-0.5b-instruct-q4_k_m.gguf 路径> `
  --threads 4 --output-dir research_private/pilot-200/qwen-gguf-paired
```

想复现实测的标题预算策略，可在前面创建的独立 CEmotion 环境运行：

```powershell
.venv-cemotion\Scripts\python.exe research_context_cemotion_pair.py `
  --title-requests research_private/pilot-200/context-with-title/requests.jsonl `
  --comment-requests research_private/pilot-200/context-comment-only/requests.jsonl `
  --cache-dir <已有 CEmotion 缓存目录> `
  --output-dir research_private/pilot-200/cemotion-paired
```


```bash
# 按运行目录和视频分层，稳定抽取最多 200 条试点评论
python research_cli.py sample bilibili_output/<运行目录> --output research_private --per-video 50 --total 200 --seed 42

# 人工填写 gold_sentiment、sarcasm 等字段后校验
python research_cli.py validate research_private/annotation.jsonl

# 评估词典法，以及运行目录中已有的 LLM 标签
python research_cli.py evaluate research_private/annotation.jsonl --run-dir bilibili_output/<运行目录> --bootstrap 500
```

标注记录包含视频标题上下文、aid/rpid、抽样层、三分类实际情感和反讽字段。训练、验证、测试应按视频 aid 分组，避免同一视频或刷屏模板泄漏。Comment1000 来自微博，且其 1000_for_test.csv 与另外两个文件有重复，不能直接当作独立 B 站测试集；原始数据也不要提交到仓库。完整研究设计见 [bilibili-analyzer-research-plan.md](bilibili-analyzer-research-plan.md)；标注规范见 [research-annotation-guide.md](research-annotation-guide.md)。

双人独立标注完成后，可计算每个字段的 Cohen's kappa，并生成待仲裁表。`uncertain` 默认作为显式标签参与主结果；若要做敏感性分析，可在 Python API 中传入 `ignore_values=("", "uncertain")`。

```bash
python research_cli.py agreement research_private/rater-a.csv research_private/rater-b.csv --output-dir research_private/agreement
```

仲裁表中一致的字段会预填 `adjudicated_*`；请在 Excel/CSV 编辑器里补齐仍为空的争议或未决标签，然后从原始清单和已审核仲裁 CSV 生成最终金标。定稿器会检查键、原文上下文和全部标签；缺项时不写输出，已有输出也不会覆盖。

```bash
python research_cli.py finalize research_private/annotation.jsonl research_private/agreement/arbitration.csv research_private/gold.jsonl
```

正式建模前按 aid 跨运行全局分组切分。重复文本簇只要跨集合就会写入审计报告，并让命令以非零状态结束，需检查后再做模型评测。少于三个视频时需显式允许空集合。

```bash
python research_cli.py split research_private/annotation.jsonl --output-dir research_private/splits --seed 42
python research_cli.py split research_private/annotation.jsonl --output-dir research_private/small-splits --allow-empty
```

外部模型（如独立环境中的 CEmotion 或 CogPEFT-Sarc）可导出包含 `run_id/aid/rpid/sentiment_pred` 的 JSONL/CSV，再和金标按键严格对齐后评估。带反讽标签的模型还可提供 `sarcasm_pred`（yes/no）和连续 `sarcasm_score`。

```bash
python research_cli.py evaluate-predictions research_private/test.jsonl research_private/model-predictions.jsonl --model cogpeft-sarc --sentiment-field sentiment_pred --bootstrap 1000 --output research_private/cogpeft-test.json
```

CEmotion 是可选的独立情感基线，不是反讽检测器。上游 2.2.3 限定 Python 3.7–3.10 且依赖较重；不要装进项目主环境。固定阈值模式只输出正/负两类并明确标记“无中性”。如需三分类，在独立的 `split=validation` 文件上拟合两条阈值，再把阈值应用到单独的推理文件；工具会拒绝 aid 或归一化评论文本重合。

```powershell
py -3.9 -m venv .venv-cemotion
.venv-cemotion\Scripts\python.exe -m pip install -r requirements-research-cemotion.txt
.venv-cemotion\Scripts\python.exe research_cemotion.py research_private/test.jsonl --output research_private/cemotion-test-predictions.jsonl
.venv-cemotion\Scripts\python.exe research_cemotion.py research_private/test.jsonl --calibration research_private/validation.jsonl --calibration-output research_private/cemotion-thresholds.json --output research_private/cemotion-test-calibrated.jsonl
python research_cli.py evaluate-predictions research_private/test.jsonl research_private/cemotion-test-calibrated.jsonl --model cemotion-calibrated --output research_private/cemotion-test-metrics.json
```

若使用已校准阈值，请传 `--thresholds research_private/cemotion-thresholds.json`，推理输入不能包含 validation 行。每种模式会旁写 JSON 元数据，记录模型版本、任务能力和阈值来源。CEmotion 分数不能用于 sarcasm 或 PR-AUC。

### 离线重建

升级统计算法后，或需要修复旧版本报告的图片链接时：

```bash
python main.py --rebuild                                  # 重建 bilibili_output 下的全部运行
python main.py --rebuild bilibili_output/20260911_214129  # 只重建一次运行
```

只读取 `comments.json` / `danmaku.json`，会**重写** `stats.json`、`report.md`、`charts/` 以及汇总文件。旧版本数据中重复的评论会被去除；旧版本没有保存评论者 mid，UP 主回复率沿用原值。

## 输出结构

```
bilibili_output/
└── 20260911_214129/              # 一次运行
    ├── resume_state.json         # 断点续传清单
    ├── summary.json / report.md  # 跨视频对比与汇总报告
    ├── mcp_manifest.json         # 画面分析任务清单
    └── {aid}_{标题}/
        ├── comments.json / danmaku.json   # 原始数据
        ├── stats.json                     # 统计结果
        ├── llm_sentiment.json             # 大模型情感标注（可选）
        ├── report.md + charts/            # 报告与图表
        ├── cover.jpg + frames/            # 封面与高潮截图
        └── content_prompts.json           # 画面分析提示词
```

## 画面分析（可选）

采集完成后，封面和高潮截图可交给多模态模型分析，结果合并回报告：

```bash
python mcp_integrator.py --list  bilibili_output/<运行目录>   # 查看待分析任务
# 由 agent 按清单调用图像分析工具，把结果写入各任务的 result_path
python mcp_integrator.py --apply bilibili_output/<运行目录>   # 合并结果并重新生成报告
```

## 发布

带版本号的 Git tag 会触发 [Release workflow](.github/workflows/release.yml)，它在发布源码归档的同时生成签名 Android APK/AAB 和 SHA-256 清单。Android tag 必须与 `android/app/build.gradle.kts` 的 `versionName` 一致；签名密钥配置和发布步骤见 [RELEASE.md](RELEASE.md)。

## 许可证

本项目原创源码使用 [Apache License 2.0](LICENSE)。仓库中的 Python、Android SDK 和 Gradle 第三方依赖仍遵循各自许可证；研究数据集与模型权重不随本项目发布或再许可。

## 开发

```bash
pip install -r requirements-dev.txt
python -m pytest
```

测试不发网络请求。项目结构：

| 模块 | 职责 |
| --- | --- |
| `main.py` | 命令行入口：参数解析、登录检查，分派到下面的模块 |
| `pipeline.py` | 采集流程：单个视频（评论、弹幕、统计、内容分析、报告）与整期采集 `run_series`，失败重试 |
| `recollect.py` | 评论重采（支持中断后继续） |
| `runs.py` | 运行目录管理：断点续传清单、可续跑目录查找、评论重采进度 |
| `ranking.py` | 每周必看期号与视频列表 |
| `comments.py` / `danmaku.py` | 评论、弹幕采集与 JSON 还原 |
| `content_analyzer.py` | 视频参数、封面、高潮截图、画面分析提示词 |
| `stats.py` | 统计分析（情感、词频、热力图、高潮检测、跨视频对比） |
| `report_writer.py` | 图表与 Markdown 报告 |
| `rebuild.py` | 离线重建 |
| `dashboard.py` | 采集进度看板 |
| `weekly_report.py` / `report_templates/` | 周报网页与总览页（`common.css` / `common.js` 为两者共用的样式和图表） |
| `llm_sentiment.py` | 大模型情感标注（DeepSeek，可选） |
| `research_sampling.py` / `research_evaluation.py` | 人工标注清单抽样、schema 校验与基线评测 |
| `research_cli.py` | 研究抽样、校验和评测的统一命令行入口 |
| research_reference.py | 对主观非金标意见作描述性对照，并导出带或不带标题的上下文请求 |
| `checkpoint_manager.py` / `adaptive_retry.py` | 断点续传清单、自适应限流与重试队列 |
| `wbi.py` / `bili_auth.py` / `bili_http.py` | WBI 签名、登录凭证、公共请求配置 |

## 已知限制

- 情感分析默认基于词典和否定词规则，适合看整体倾向，不适合逐条精确判断；需要更准时用大模型标注。
- 大模型标注默认是抽样，全期比例按各视频评论数加权推算；抽样 300 条时单个视频的比例误差约 ±5 个百分点。
- 多分P视频需要视频参数（默认开启）才能逐P采集弹幕；使用 `--no-content` 时只采集主分P。
- 高潮截图来自 B站缩略图拼图，分辨率较低，时间点为近似位置。
