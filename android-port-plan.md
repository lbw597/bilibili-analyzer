# Android 移植实施方案

Android 维护线使用 Kotlin + Jetpack Compose 原生采集与离线报告。采集协议、分页、protobuf、统计和报告契约迁移到 Kotlin；Python 继续作为桌面端与研究实验环境。移动端首版聚焦 B 站周榜/指定视频、评论/弹幕、断点以外的作业恢复、核心统计和本地报告历史，不移植训练环境与桌面 HTML。

本文基于 2026-12-23 的源码盘点、本机测试和 Android CI。共享 JSON v1.0 仍由 Python exporter 产生；Android 原生采集在有 insights 时写入 v1.1，decoder 兼容 v1.0/v1.1。源码现包含登录、原生采集、WorkManager 任务/逐视频、评论页和弹幕分段恢复、加密凭证、本机历史、视频排行、每期汇总和跨期趋势。v1.1 新增高频片段/表情、弹幕情感时间线和上海时区评论小时分布；实际时间线 cap 为 160 桶，配合 200 视频/8 MiB 文件限制与 JSON parser 节点预算。提交 `06d55d7` 的 Android CI [51365194693](https://github.com/lbw597/bilibili-analyzer/actions/runs/51365194693) 通过 134 个 JVM 测试，失败/错误/跳过均为 0，debug APK 构建成功。后续加入报告重试幂等、网页登录入口和评论页预算后的当前源码已通过本机 JDK 17 + Gradle 8.9 wrapper 全量验证：21 个套件、145 个测试、失败/错误/跳过均为 0，debug APK 构建成功；该最新源码的远程 CI 仍待结果。网页登录 WebView 在 API 37 模拟器加载到 70% 后没有渲染登录控件，45 秒无完成时显示重试/备用扫码提示；未用账号尝试登录，网页登录待真机验证。最终 APK 已在 `Medium_Phone_API_37.0` 模拟器安装并成功启动，`NativeActivity` 处于前台，导出的 UI hierarchy 确认页面含一个扫码登录按钮；真机、实际扫码登录和 release 签名构建均未验。列表示例仍是独立合成样本。

## 1. 已有代码与可复用边界

| 现有模块/产物 | 当前行为 | Android 侧用途与边界 |
| --- | --- | --- |
| [main.py](main.py)、[pipeline.py](pipeline.py) | 命令行协调采集、重试、断点、统计、报告；包含同步网络请求与长时间冷却 | 保留在桌面/服务端，不从 Activity 或后台 Worker 直接调用 |
| [comments.py](comments.py)、[danmaku.py](danmaku.py)、[bili_auth.py](bili_auth.py)、[wbi.py](wbi.py) | Cookie 登录、接口调用、评论翻页、弹幕解析与请求参数处理 | MVP 不重写；手机不保存 B 站 Cookie |
| [stats.py](stats.py)、[report_writer.py](report_writer.py) | jieba 词频、词典情感、曲线/峰值、跨视频评分、Matplotlib 图表 | Python 计算，手机读取数值；原生端只做排序、显示格式和图表布局 |
| [weekly_report.py](weekly_report.py) 的 `build_report_data()` | 读取原始评论/弹幕及统计文件，重新计算展示模型；可含评论摘录、缩略图、时间分布、模型对照 | 最接近移动端读模型，建议由单独 exporter 调用并按白名单转换 |
| `weekly_report.html` | 单文件内嵌 CSS、JS、JSON 和已取得的缩略图；JSON 在 `script#data` 中 | 可作首轮产品验证；原生正式导入使用 JSON，不解析任意外来 HTML |
| `weekly_summary.json` | `generate_weekly_report()` 同时写出的期摘要，包括完成/计划数、指标、看点、热门视频 | 可做报告列表和跨期趋势的输入；不是完整详情 |
| `summary.json` | `build_cross_video_comparison()` 的 `rankings`、`overall_scores`；不是 `all_stats` 原样导出 | 只能做排行页；缺少完整视频指标、正文、采集说明与模型信息 |
| 单视频 `stats.json` | 统计、`video_info`、`video_specs`、采集元信息，可含本机媒体路径 | 可补充来源/采集完整性；不能把路径直接交给手机打开 |
| `comments.json`、`danmaku.json` | 原始数据，包含 UID/昵称/回复或 `mid_hash`；部分时间是无时区 ISO 字符串 | 仅在 Python 侧生成聚合与有限摘录；MVP 不复制到手机 |
| [dashboard.py](dashboard.py) | `127.0.0.1` 上的临时 `ThreadingHTTPServer` 与 `/status`，没有移动端认证/报告资源协议 | 可复用状态计算思路，不直接作为手机 API 部署 |
| `research_*.py`、[llm_sentiment.py](llm_sentiment.py) | 可选 CEmotion/BERT/Transformers/GGUF 研究推理、评估或远程模型请求 | 继续留在桌面/服务端；研究预测不会自动成为生产周报的情感来源 |

重要口径：`stats.json.comments.total_replies` 是已保存的预览回复数；周报 `sub_replies` 汇总的是一级评论上的接口 `rcount`，两者不能互换。周报比例一般是 0～1，跨视频排行的正面比例值是 0～100。移动契约优先传计数和带单位字段，避免混用。

## 2. 当前 Android 功能与边界

当前源码包含原生首页（SESSDATA 输入、清除和登录检查，扫码登录，周榜与指定 aid/BV，评论采集模式）、报告概览与视频详情、本地报告历史、导入/删除/导出、按期数字汇总和相邻期趋势。采集任务使用 WorkManager 前台服务通知运行，可观察进度、取消任务并保存部分结果；网络/限流任务最多尝试三次，同一 Worker UUID 的已成功弹幕段原子缓存并校验 CRC32。分段缓存每段最多 4 MiB、每任务最多 32 MiB/512 段；完成/终态失败清理，显式取消会删除并阻止竞态写回，系统停止保留缓存。完整报告使用 Work UUID 派生稳定身份，Worker 重试可从已保存的完整报告恢复成功结果；报告索引查询失败最多重试三次且始终保留采集 checkpoint；partial 与 complete 仍可能作为两条独立快照存在。报告和凭证保存在 app-private 目录，SESSDATA 由 AndroidKeyStore AES/GCM 加密。SAF 导入限 8 MiB，decoder 检查 schema 版本与业务不变量；导出回到 SAF。评论页 checkpoint 恢复与显式取消清理已实现，并随最新本机测试通过；系统中断恢复仍需真机验收。

桌面功能还未完整移植。Android 当前加入 token/ngram 高频片段与表情计数、弹幕情感曲线、评论小时分布、视频 metric 排行、跨期平均评论/弹幕及已分类负面占比趋势；没有声称与 jieba 分词等价。仍缺评论/弹幕主题差异、模式/颜色/完整热度图展示、梗雷达、观众重合、封面/截图、可选研究模型、MCP 提示词及桌面 Markdown/HTML/PNG 导出。还没有由 `weekly_summary.json` 驱动的服务端列表 API。

采集策略未知时应显示“未知”；词典结果与模型弃答/未处理分开；研究模型尚未接入生产报告默认情感路径。视频投稿者名称会保留；评论摘录是用户原文，分享前仍要人工检查个人信息。

## 3. Compose 与 WebView 的取舍

| 路线 | 复用内容 | 主要工作/成本 | 结论 |
| --- | --- | --- | --- |
| Kotlin + Compose | Python 产生的读模型、指标和文案 | 导入校验、Room/文件缓存、列表与少量 Canvas 图表；无需移植 Python | 推荐作为维护主线，适合离线与系统文件选择器 |
| WebView + 项目自带模板 | `report_templates/` 的布局和交互 | 导航、文件导入、WebView 生命周期及信任边界；大 JSON/base64 的解析和内存仍需实测 | 可做短期演示或高级报告页，不作为数据处理层 |
| 手机内置 Python/完整研究环境 | 部分现有 Python 文件 | httpx/jieba/Pillow/Matplotlib 与 torch/Transformers 的打包、ABI、体积、热量和后台限制 | 当前投入高，先不走此路 |
| 手机离线小模型 | 未来经过量化/导出并验证的单一模型 | 转换、tokenizer、算子、标签空间和真机性能验证 | 独立实验路线；不能由桌面可运行推断手机可用 |

如果先用 WebView，只加载随 App 打包的模板，通过 `WebViewAssetLoader` 提供本地 HTTPS 来源；由 App 校验 JSON 后供模板读取。禁用文件访问和 JavaScript 原生桥，拦截任意网络/页面跳转，外链仅接受经过校验的 B 站 HTTPS 视频链接。不要直接执行用户导入 HTML 中的脚本。现有单文件 HTML 可以由用户在浏览器手动查看，但它缺少独立版本契约，也可能包含评论摘录。

## 4. 统一离线/API 数据契约

首版使用 UTF-8 单文件 `*.bili-report.json`，建议 MIME 为 `application/json`。文件内容是 [mobile-report-v1.schema.json](contracts/mobile-report-v1.schema.json) 定义的完整对象；`GET /v1/reports/{report_id}` 以后返回同一个对象，避免客户端维护两种解析方式。示例全部为合成数据，没有真实评论或凭证。

核心约定：

- `schema_version` 固定为 `1.0`；新导出器先使用不可变 v1，破坏性变更另发主版本。客户端拒绝未知主版本，不猜字段含义。`contracts/examples/mobile-report-list-v1.example.json` 只展示建议的列表响应形状；当前没有将 `weekly_summary.json` 转换成该响应的实现。
- `report_id` 是服务端/导出器分配的稳定标识，不是客户端可指定的文件系统路径；同一次导出重复导入可幂等更新。修改原运行数据后导出新 `report_id`，避免静默覆盖旧快照。
- `exported_at` 必须带时区的 RFC 3339 时间。旧 `generated_at` 原文单独放入 `source.generated_at_raw`；无法证实旧数据时区时 `source.timezone=null`，不要根据手机时区重算历史小时分布。
- `aid` 使用十进制字符串，`bvid` 可为 `null`；避免后续经过 JS 时发生大整数精度损失。计数为非负整数，密度为“条/分钟”，时长与峰值时间为秒。
- `source.collector_status` 和完成/计划视频数描述运行状态；单视频 `collection.completeness` 描述采集器记录的评论完成情况。二者不能互相推断，也不代表平台所有历史评论均可见。
- 情感 `counts` 只含正/中/负三类，`classified_comments` 是三类之和，`abstained_comments` 是分类器明确弃答，`unprocessed_comments` 是未输入分类器的评论；三者相加不得超过 `total_comments`，覆盖剩余项时归入未处理。`coverage_ratio=classified_comments/total_comments`，分母为零时为 0。UI 如展示正面率，分母明确为 `classified_comments`。词典规则没有显式弃答能力，因此它的弃答数应为 0。
- 每个情感结果携带 `method`、`model_id`、`model_revision`、`context`。词典标记为 `dictionary`；缺失标记为 `unavailable`，计数与覆盖均为 0；不能把 CEmotion 二分类结果擅自补成中立或反讽。
- 首版不含评论者 UID、评论者昵称、`mid_hash`、凭证、本机绝对路径、任意 HTML、任意模型请求或原始评论全集；视频投稿者名称会保留。评论摘录最多三条、每条最多 140 字；高潮样本最多五个区间、每区间四条且每条最多 24 字。导出前仍需人工检查评论和弹幕文本中可能自带的联系方式或其他个人信息。
- v1 不携带媒体，减少内存与路径处理工作。后续媒体协议应另定义受限相对路径清单、文件类型/数量/体积和校验值，再决定压缩包格式，不能直接打包整个运行目录。

Schema 负责字段类型、枚举、最大长度及条数；导出器和导入器还需验证业务不变量：`summary.videos=len(videos)`、aid 无重复、汇总计数等于各视频之和、情感三类之和等于 `classified_comments`、分类数+弃答数+未处理数等于总数、覆盖率一致、完成数不大于计划数。JSON Schema 本身不计算这些和式。

## 5. 从现有产物生成契约的准确映射

`export_mobile_report.py` 已实现为独立模块：只读运行目录，调用现有周报读模型，再把白名单字段投影到新文件；Android 无需猜旧目录结构。CLI 示例：`python export_mobile_report.py bilibili_output/20260913_155601 -o bilibili_output/20260913_155601/mobile-report-v1.json`。导出器将 series 自动补名设为离线模式，missing series name 保留空字符串。优先在 Python 3.10+ 的主项目环境运行；本轮检查使用已有 Python 3.14 环境，默认系统 Python 3.9 不适合直接导入当前使用联合类型标注的主模块。

| 契约字段 | 现有来源 | 转换/缺失规则 |
| --- | --- | --- |
| `source.run_id`、`source.series` | `build_report_data()` 的 `run_dir`、`series` | 仅 basename；期号缺失为 null、期名缺失为空字符串 |
| `source.generated_at_raw` | 同一期 `weekly_summary.json.generated_at` | 保留原文；有明确时区偏移才填 timezone；缺文件/缺值保持 null |
| `source.collector_status`、`completed_videos`、`planned_videos` | `resume_state.json`、`_run_completion()` 思路 | 没有断点元数据时三者为 unknown/null/null，不把 0/0 当已完成 |
| `summary` | 周报 `summary` 的 videos/comments/sub_replies/danmaku/views | 导出前与单视频总和对齐 |
| 视频身份与基础指标 | 周报 video 的 aid/bvid/title/owner/view/comments/sub_replies/danmaku/danmaku_density/duration | `aid` 转字符串，空 bvid 转 null，duration 缺失为 null；view 映射为 `metrics.views` |
| `collection.strategy` | 周报 video.comment_strategy，回退 `stats.comment_collection.strategy`，再回退显式 `collection_metadata.comment_strategy` | 支持 full/maximized/time；其他统一 unknown，不能从文件条数猜全量 |
| `collection.completeness` | `collection_metadata.comment_complete`，缺失时回退 `comment_collection.complete` | 有明确 false 为 partial；明确 true 为 complete；缺失为 unknown；UI 注明是采集器口径 |
| `sentiment`（默认） | 周报 video.sentiment 与 comments | method=dictionary，context=comment_only；不是研究模型最终结果。v1 要分开弃答与未处理；dictionary 没有弃答，未覆盖分类数归 `unprocessed_comments` |
| `sentiment`（模型，可选） | 有确切模型来源的 video.llm 或未来单独适配器 | 使用其实际 n/counts；未标注、弃答不能计为中立；只有已记录 revision 才填 revision |
| `top_comments` | 周报 video.top_comments | `like` 改名 likes；白名单 text/likes/replies，不复制用户标识 |
| `peaks` | 周报 video.peaks | second/density/samples/link，density 改为 `density_per_6_seconds`；保留现有多 P 链接换算结果 |

不要从 `weekly_report.html` 正则抓取 DOM 作为长期导出方案。已有 HTML 的 `script#data` 可用于兼容性研究，正式 `export_mobile_report.py` 直接调用 `build_report_data()` 并关闭媒体/网络补全，避免读写 HTML 再解析。`_complete_series()` 在有期号但缺期名时可能联网补充；导出器已保留空期名，运行中不发网络请求。

本地现有匿名抽样目录包含 40 个 `stats.json`，已检查的示例只有 video_info/collection_metadata/selection，没有完整统计，也没有已生成的周报或摘要。它适合研究样本，不足以声称移动报告已在这批真实数据上验证。因此本轮只用现有周报函数加合成运行目录验证可导出字段，不对真实视频重新采集。

## 6. 后续只读 API

以下接口尚未实现。服务端可以先做读取已导出的 JSON 文件的薄适配器，不把采集生命周期耦合进第一个 API。

| 接口 | 响应/用途 |
| --- | --- |
| `GET /v1/reports?cursor=...&limit=20` | `{items:[{report_id,exported_at,source,summary}],next_cursor}`；按导出时间倒序，游标不暴露路径 |
| `GET /v1/reports/{report_id}` | 完整 v1 契约；支持 ETag/If-None-Match，304 复用缓存 |
| `GET /v1/health` | 服务可用性与支持的契约主版本；不返回目录、Cookie、环境变量或模型密钥 |

初期 API 只读。后续若支持启动采集，另设 jobs 权限、请求幂等键、额度/并发限制、状态和取消语义，前端只提交受限采集参数；服务端仍按原有自适应限流执行。不要暴露任意 shell、输出目录、Python 模块名、模型 URL 或凭证文件路径。

Android 使用 OkHttp/Retrofit 与 kotlinx.serialization；连接与读取超时分开设置。401 清理会话并显示重新配对入口，403 显示访问不足，404 保留缓存并提示服务端已移除。429 遵守 Retry-After；可重试的 GET 用有上限的退避，离线显示缓存和最后同步时间。服务端分页，客户端不在每次页面切换时重下整个报告。

手机的 127.0.0.1 是手机自身。局域网试用需要可达的服务地址和认证；不要把现有 `dashboard.py` 改绑 `0.0.0.0` 就当作产品 API。开发期可用明确配置的本地连接，正式连接使用 HTTPS，关闭 cleartext；不忽略证书校验。

## 7. 凭证处理

离线版没有任何账号凭证。B 站 SESSDATA 和模型 API key 留在运行 Python 的机器，移动导出始终按字段白名单，排除 `.sessdata`、`.deepseek_key`、请求头和日志。现有 `.gitignore` 已排除这些文件，但 `.gitignore` 不能替代导出白名单。

联网版只保存本项目服务的短期、只读令牌。配对时用短期一次性码交换令牌；具体身份机制使用成熟服务端认证实现。令牌不放 URL、二维码长期文本、普通 DataStore、日志或导出备份。Android 通过 Keystore 管理的密钥加密保存令牌；DataStore 仅放服务地址、筛选条件等非敏感设置。支持解除配对、撤销和到期，App 清除数据后凭证失效。

## 8. Android 网络、存储与资源上限

- 通过 Storage Access Framework 的系统文件选择器读取 JSON；只申请用户选中文件的权限，不申请所有文件访问。不依赖桌面路径，不递归扫描手机目录。
- 首版文件最大 8 MiB、视频最多 2000 条；流式读取并在超限时停止，不只信任文件元数据。最大嵌套深度建议 32；拒绝重复键、NaN/Infinity、尾随垃圾及未知主版本。
- 先写 app 私有临时文件，解析及业务校验通过后原子替换；取消或失败时保留上一份报告。Room 存元数据/排序索引，大 JSON 存私有文件，避免全量 JSON 塞进导航参数或 Bundle。
- JSON 中的文字按纯文本渲染。URL 仅接受明确的 HTTPS B 站视频地址，交给系统外部 Intent；不跟随 JSON 中的任意 URL 获取图片或执行命令。
- 同一 report_id 和内容的重复导入幂等；同一 id 但内容不同需要明确提示冲突或另存快照。删除报告时同步清除对应缓存。报告可能含评论摘录，默认不纳入云备份，并提供一键清除。
- 联网按需刷新；后续定时同步才使用 WorkManager 及网络约束。采集、整批推理和常驻轮询仍在 Python 端；手机休眠不影响服务器任务。
- 图表数据按已约定的桶宽绘制；首版不重算情感、半衰期或密度。缺时长的密度显示“来源缺失/不可计算”，不要用最后一条弹幕时间代替视频时长。

## 9. 分阶段里程碑与验收

M0 导出器已实现初版；下表记录其当前验证状态和后续未实施阶段。真机适配和发布审查另计。

| 阶段 | 预计工作量 | 可交付物 | 验收条件 |
| --- | --- | --- | --- |
| M0：导出器 | 已完成 | 独立 exporter、v1 schema、完整报告/周报列表合成示例、CLI；不改采集核心 | 已验证稳定内容 hash、JSON Schema 边界、情感分类/弃答/未处理分母、空目录和旧格式、采集状态、collection_metadata 回退、缺失时长为 null、8 MiB 上限且超限不覆盖、运行目录输出保护和离线期名处理；Android 导入性能和真机 UI 尚未测量 |
| M1：契约与离线报告 | 源码已有；Android CI 已通过 | v1 decoder/encoder、SAF 导入导出、加密 history、每视频 insights、排行和报告详情 | v1.0兼容、v1.1 schema/fixture、200视频×160桶压力测试、提交 `06d55d7` 的 134 个 JVM 测试与 `assembleDebug` 已通过；最新登录与采样改动的本机验证为 145 项全过、远程 CI 待跑；真机测量待做 |
| M2：原生采集闭环 | 源码已有；Android CI 已通过 | 周榜/指定视频、网页登录/扫码备用/高级SESSDATA、评论模式及页数预算、弹幕采集、统计、后台作业、局部报告和分段缓存恢复 | 3次有界网络/限流重试；缓存按UUID/aid/cid/segment隔离、CRC与容量限制；评论页恢复本机已测；提交 `06d55d7` 的 CI 已通过，最新改动的 CI 待跑；扫码与真机仍待验 |
| M3：恢复与真机可靠性 | 评论页和完整报告重试幂等已通过本机测试；真机待测 | 逐视频、弹幕段及评论页 checkpoint；低电量/进程结束恢复策略 | 当前源码本机 145 个测试及 `assembleDebug` 已通过；完整报告以 Work UUID 作为稳定身份，partial 与 complete 可能保留为两条快照；最新登录与采样改动的远程 CI 待跑；Android 8+真机覆盖前后台/飞行模式/412/403/系统杀进程，并检查缓存续采 |
| M4：展示与研究路线 | 部分原生趋势与排行；余项待规划 | 评论/弹幕主题差异、模式/颜色/密度图、梗雷达、受众重合、可选模型、截图/MCP、正式签名 APK/Release | 定义 Python合成 golden fixture 并逐指标比对；模型能力/质量/许可单独决策；正式发布只用签名 release variant |

M0 的结构/业务契约由 Python jsonschema 测试验证，Android Kotlin fixture 会被同一 Schema 检查。Android 工程固定 AGP 8.7.3、Kotlin/Compose 2.2.10、Gradle 8.9、JDK 17 和 SDK 35；新增 wrapper 已成功执行完整构建。Windows 本机现有 Android Studio 2026.2.3、JDK 17 和 SDK 35；Studio 自带 JBR 25.0.4.1 会使当前 Kotlin 工具链报版本解析错误，需在 Gradle JDK 设置中选择 JDK 17。提交 `06d55d7` 对应远程 run 51365194693 通过 20 个套件、134 个测试及 `assembleDebug`；之后报告幂等变更在本机有 145 项测试全通过、`assembleDebug` 成功，最新登录与采样改动的远程 CI 待跑。完整报告以 Work UUID 派生稳定 ID 并由 Worker 重试复用；partial 和 complete 可能是两个快照。最终 APK 已在 Medium_Phone_API_37.0 模拟器安装并启动，`NativeActivity` 处于前台；导出的 UI hierarchy 检查到一个扫码登录按钮。M1 真机目标为 Android 8.0+、4 GB RAM、200 视频/不超过 8 MiB；导入到列表 3 秒内、滚动无持续卡顿，目前没有真机测量。真实扫码登录及 WorkManager 的系统中断恢复/显式取消仍需真机验收。

## 10. 优先风险与决策门槛

| 优先级 | 风险 | 实施时的处理 |
| --- | --- | --- |
| P1 | 现有周报与研究预测不是同一个生产数据通道，容易把实验胜出当已接入 | exporter 先只传真实来源，模型接入单独适配并比对覆盖/弃答 |
| P1 | 原始评论包含可识别信息，直接压缩运行目录会携带凭证/日志/路径 | 独立白名单 JSON，无目录整包导出；合成泄漏测试 |
| P1 | “完成”混淆运行完成、样本翻页完成和全量可见评论 | 两层状态分开；元数据缺失为 unknown；展示采集器口径 |
| P1 | 无时区时间与不同回复计数/比例口径造成手机报表变化 | Python 统一口径，手机不重新解释旧时间；契约带单位/来源 |
| P1 | 为手机访问而暴露现有本地看板 | 新增受认证的只读适配器，保留本地看板默认绑定 |
| P2 | 媒体/base64/长热度数组导致解析和页面内存激增 | v1 无媒体，聚合文件上限；高级展示先实测再开放 |
| P2 | 一开始追求手机离线 LLM 拖慢交付 | 先用读取现成报告验证需求；模型需单独证明质量、体积、延迟和热量可接受 |
| P2 | 过早让服务端作业控制替代现有 CLI | M0/M1 完成后再决定；先 API 只读，job 状态/权限另设计 |

当前已从离线阅读器扩展到原生扫码登录、直接 B 站 API、评论/弹幕采集、核心统计、持久报告作业及报告期级聚合；这仍不是与桌面所有可选功能等价。评论页恢复、完整报告 Work UUID 幂等、网页登录 UI 与评论页预算已通过最新本机全量验证：145 个测试全部通过；partial 与 complete 可能保留为两条快照。采样预算限 TIME/MAXIMIZED，每种排序可选 20/50/100 页、默认 20；FULL 保持完整模式。API 37 模拟器的网页登录 WebView 加载到 70% 后仍未渲染登录控件，45 秒超时提示和扫码入口作为备用，网页登录仍待设备验证。提交 `06d55d7` 的远程 Android CI 已通过 134 个测试及 `assembleDebug`，最新网页登录与采样预算代码的远程 CI 仍待结果；Android 8+ 真机体验、实际扫码登录流程和正式 Release 构建尚待实施与验收。
