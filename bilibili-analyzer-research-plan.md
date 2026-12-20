# Bilibili Analyzer 研究分析路线：情感与反讽

核查日期：2026-12-19
计划实施日：2026-12-20

## 建议方向

先建立 B 站评论人工标注集和本地评测工具，回答两个独立问题：现有方法对 B 站评论的情感判断有多准；加入反讽标签后，模型能否识别“字面夸赞、实际批评”等表达。第一轮不训练 7B 模型，也不把任何模型输出当作真值。先用现有词典、已有 LLM 标注和一个轻量开源情感模型与人工标签对比，再决定是否投入 CogPEFT-Sarc 微调。

## 已核实的候选资源

| 资源 | 可用之处 | 主要限制 | 建议 |
| --- | --- | --- | --- |
| [CogPEFT-Sarc](https://github.com/DylanWang2094/CogPEFTSarc) | Qwen2.5-7B-Instruct + LoRA；训练目标含反差强度、实际极性、反讽类型；输入支持话题和评论。 | 仓库没有预训练权重或 GitHub release；README 没有公布基准分数。默认 BF16、多随机种子训练，依赖 PyTorch、Transformers、PEFT，并需要自行准备训练/验证/测试数据。其 teacher 脚本会调用 DeepSeek 生成辅助标签。 | 作为第二阶段研究实现。优先用人工标注的 B 站训练集；不要让 teacher 生成的测试标签参与评测。先确认本机 GPU 和标注量。 |
| [Comment1000](https://github.com/LIUZIPEI-RYUSHIHAI/comment1000) | 中文反讽标签和表情评论，可用于了解反讽表达、检查分类标签设计。README 声明 CC BY-NC 4.0。 | 数据来自微博，不含 README 所述 CogPEFT 格式中的 topic。仓库 API 的 SPDX 许可证为 NOASSERTION。实际三个 CSV 行数合计 17,028，与 README 的 17,030 不符。最关键的是 1000_for_test.csv 的 1,000 条评论全部逐字出现在 emoji_comments.csv 或 puretext_comments.csv 中，因此它不是这两个文件之外的独立测试集。 | 不用其 1,000 条文件报告测试成绩。若只做非商业的本地研究，先按 README 归属、署名和 NC 条件处理，不提交或再分发原始数据；作为微博域外诊断时与 B 站成绩分开报告。 |
| [CEmotion](https://github.com/Cyberbolt/Cemotion) | BERT 中文情感分数，支持批量输入；README 定位为通用中文情感分析，仓库声明 MIT。 | 输出是 0–1 的单一极性分数，不识别反讽，也没有中性类别；依赖 PyTorch、Transformers、ModelScope，可能带来较大的安装和模型下载成本。模型权重的单独许可仍需在引入时检查。 | 第一轮可作为通用情感基线，放在单独虚拟环境中；只用开发集确定正/中/负映射阈值。 |
| [PaddleNLP Taskflow](https://github.com/PaddlePaddle/PaddleNLP/blob/develop/paddlenlp/taskflow/sentiment_analysis.py) | 官方 Taskflow 有 SKEP 二分类情感，也有 UIE 方面、观点和情感抽取示例。 | SKEP 示例为正/负二分类，不解决反讽。Paddle 的运行环境和模型下载会增加独立依赖维护。 | 第一轮暂缓；若 CEmotion 与现有词典差距很小，或需要方面级观点抽取，再独立评估 SKEP/UIE。 |

核验方式：读取四个仓库的 README、仓库元数据、CogPEFT 配置/依赖、Comment1000 三个 CSV 的表头/行数和评论文本重复情况，以及 PaddleNLP Taskflow 源码。上述结果是仓库当前内容核查，不代表模型效果已经在 B 站语料上验证。

## 人工标注和样本设计

标注的核心单位是一条评论及其视频标题。标题作为 topic 上下文，避免把脱离视频内容的短句误判为反讽。建议保留以下字段：

- run_id、aid、rpid、topic、comment、sampling_stratum
- gold_sentiment、sarcasm、literal_polarity、intended_polarity
- sarcasm_type、contrast_strength、confidence、adjudicated

gold_sentiment 为 positive / neutral / negative，标注评论者表达的实际态度。sarcasm 为 yes / no / uncertain。literal_polarity 与 intended_polarity 使用 positive / negative / neutral / mixed / unclear，描述字面意思和实际表达的反差。sarcasm_type 对齐 CogPEFT：none / polarity_clash / mock_praise / mock_complaint / situational_irony / rhetorical_sarcasm / other。contrast_strength 对齐 CogPEFT：none / weak / medium / strong。

先双人独立标注 200 条试点，讨论分歧并修订标注规范。主集先从至少 3 期、多个视频按 aid 分层抽样；目标初始为 1,200 条代表性样本，另建约 300 条反讽挑战样本（反差词、疑似假夸赞/假抱怨、反问、表情、短梗）。试点后按实际反讽率调整规模，最终测试集中尽量积累至少 100 条反讽阳性；达不到时，把反讽结果标成探索性结论。

训练/验证/测试按视频 aid 分组，避免同一视频或同一刷屏模板跨集合。若有多个期数，优先把较新的整期作为时间外测试。代表性样本与刻意富集的挑战样本分开统计；只有保存抽样概率并做加权时才合并估计整体表现。原始评论文本和人工标签先放在本地忽略目录 research_private/，不要随代码提交。

若有两位标注者，试点和测试集独立双标，并报告 Cohen's kappa、分歧率和仲裁比例。若只能单人标注，对随机抽取的至少 20% 做第二人复核；没有双标时不宣称有可靠的标注者间一致性结果。

## 比较顺序和指标

1. **现有词典法**：用项目已有情感分析作为零成本基线。
2. **现有 LLM 情感标注**：复用已缓存、模型与 prompt 版本一致的三分类结果；这只能评测情感，不能评测反讽识别。模型输出不得充当 gold。
3. **CEmotion**：在独立环境运行。用验证集将连续分数映射为三类，阈值锁定后只评一次测试集。
4. **CogPEFT-Sarc**：试点和基线结果说明人工语料足够后，再训练 LoRA；按其 SCD-3 辅助标签对齐标注格式，报告训练资源、随机种子和版本。
5. **Paddle SKEP/UIE**：只有前三个基线暴露出具体需求时才加，避免一开始维护两个大型深度学习环境。

情感报告 accuracy、macro-F1、每类 precision/recall/F1、混淆矩阵。反讽报告阳性 precision/recall/F1、PR-AUC、不同类型的召回率，并单列反讽挑战集成绩。模型间差异按视频分组 bootstrap 给置信区间；同时报告代表性集和挑战集，不能只挑总体准确率。误差分析重点看短梗、表情、语境依赖、重复模板和“字面极性与实际态度相反”的评论。

## 2026-12-20 实施顺序与完成条件

1. 在当前本地提交上开研究分支；创建 research_private/ 忽略规则和标注规范初稿，不导入或提交 Comment1000 原始数据。
2. 添加本地抽样清单工具：从用户指定的已有运行目录读取评论和视频标题；按期数、aid、文本重复簇和采样层记录稳定样本。新增独立评测输出，避免改动现有周报产物。
3. 添加标注 CSV/JSONL schema 校验和评测器，先对词典法跑通；模型输出与人工 gold 通过 rpid 对齐。
4. 用 200 条试点验证标注规范和抽样/评测流水线。CEmotion 先单独环境做小批量 smoke test，不把它加进项目核心 requirements。
5. 输出 pilot 的类别数量、双标一致性、各基线混淆矩阵及是否扩充样本的建议。达到这些条件后，第二阶段才训练 CogPEFT；若无 CUDA 环境或反讽阳性样本不足，则先用上下文 LLM prompt 做对照，不启动 Qwen 微调。

## 2026-12-20 实施状态

研究分支已实现抽样与标注 schema、评论来源对齐、词典/缓存 LLM 评测、按 aid 跨运行切分、重复文本泄漏审计、双标 Cohen's kappa、仲裁导出及将仲裁结果合并为最终金标的 `finalize` 命令、外部模型评测 CLI，以及 CEmotion 独立适配器。没有修改原周报统计路径。CEmotion 依赖单独锁在 `requirements-research-cemotion.txt`，因为其 PyPI 2.2.3 要求 Python <3.11；主项目环境不安装该依赖。

可复现的主要入口见项目 README：`research_cli.py sample/validate/agreement/finalize/split/evaluate/evaluate-predictions`。CEmotion 支持无校准二分类（明确无中性）和只用 validation 拟合三分类阈值；校准集与推理集不能共享 aid 或归一化评论文本。反讽模型的外部预测接口已预留，但目前没有 CogPEFT 权重、金标或真实语料成绩。

已通过 B 站公开接口从最近四期「每周必看」各随机抽取 10 个视频，匿名采到 235 条首屏评论，并生成 200 条待标注清单，schema 校验通过。视频在编辑精选榜单内抽样；评论只含最新评论和最热首屏，不能代表全站视频或随机评论。当前还没有人工金标，因此双标一致性、词典/CEmotion 对金标评测和 Qwen 微调尚未执行；现有参考仅为一次 Codex 主观判断。不能据此宣称任何候选模型在 B 站上表现更好。

### 同模型标题语境消融试点

在无金标条件下，完成了 Qwen2.5-0.5B-Instruct 的本地配对推理：固定 revision `7ae557604adf67be50417f59c2c2f167def9a775`，同一模型实例、贪心解码、JSON Schema 约束，每批 5 条；标题+评论与纯评论各 200 条，三元键完整一致。置信度限制为 0.25、0.5、0.75、1.0 四档。预测和逐条报告仅保存在 git 忽略的 `research_private/`。

这次轻量模型的输出有明显限制：标题组和纯评论组都没有输出 neutral 或 uncertain，情感仅分成 positive/negative；模型说“语境充分”的比例分别为 62.5% 和 64.5%，却仍未将任何情感/反讽标签标成 uncertain。加入标题后，情感改变 7/200 条、反讽改变 5/200 条；语境充分度 4 条从 true 变 false，没有条目从 false 变 true。与一次主观参考的情感意见一致分别为 41/200 与 42/200；参考反讽确定的 170 条中分别为 65/170 与 64/170。以上是描述性一致率，不是准确率，也不能说明标题提升或降低真实质量。

因此，Qwen2.5-0.5B 只验证了本地推理、严格输出、配对对照和私有结果汇总的工程路线，不能用来推出项目情感结论。下一阶段优先比较更强的本地模型（先做固定样本、固定 prompt 的小批消融），重点检查 neutral/uncertain 是否有实际覆盖及是否改善与主观参考的分歧；若仍缺少可解释的增益，转向积累双人标注并在按 aid 分组的训练/验证集上试 CogPEFT-Sarc LoRA。验证/测试必须独立，单次主观参考不得改称金标。
