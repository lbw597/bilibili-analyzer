# B 站评论人工标注指南（试点版）

版本：0.1；适用于研究抽样工具生成的 JSONL/CSV 清单。首轮 200 条试点完成后，应根据分歧记录修订版本并冻结测试集规范。

## 标注原则

以评论者在当前上下文中**实际表达的态度**为准。topic 是视频标题，可帮助理解指代和反讽；没有足够上下文时不要自行补剧情。用户名、点赞数和评论发布时间不作为情感证据。反讽判断不足时可标 sarcasm=uncertain，字面/实际极性不清时用 unclear。若实际情感暂时无法判断，保留 gold_sentiment 空值并维持 pending，讨论或仲裁后再完成；不要把“不确定”映射为 neutral。

刷屏、抽奖和单纯复读按一条评论标注；仍需依据该条文字实际表达区分态度。表情参与语义判断，但单独的 [doge]、[笑哭] 等多义表情不足以决定情感或反讽。

## 字段填写

| 字段 | 允许值 | 判定方式 |
| --- | --- | --- |
| gold_sentiment | positive / neutral / negative；未决时留空 | 评论的实际表达。赞赏、支持、被内容打动为正面；陈述、提问、无明确立场为中性；批评、抱怨、失望或嘲讽为负面。确实没有明确正负立场时标 neutral；判断证据不足时留空，状态保持 pending。 |
| sarcasm | yes / no / uncertain | yes 表示有证据显示表面说法与实际意图相反或借反话讽刺；仅有夸张、玩梗或负面情绪不自动算反讽。信息不足写 uncertain。 |
| literal_polarity | positive / negative / neutral / mixed / unclear | 只读字面措辞呈现的立场，不先考虑反讽。无法建立稳定字面解释写 unclear。 |
| intended_polarity | 同上 | 评论者实际传达的态度。应与 gold_sentiment 对齐；不清楚或多义时可写 mixed / unclear。 |
| sarcasm_type | none / polarity_clash / mock_praise / mock_complaint / situational_irony / rhetorical_sarcasm / other | none 用于非反讽；polarity_clash 用于明显正负反差；mock_praise 为假夸赞；mock_complaint 为假抱怨；situational_irony 依赖事件反差；rhetorical_sarcasm 以反问等形式表达讥讽；无法归类的反讽用 other。sarcasm=no 时填 none。 |
| contrast_strength | none / weak / medium / strong | none 表示非反讽；weak 依赖语境或轻微语气线索；medium 有较明显反差；strong 文本和上下文明显相反。 |
| confidence | 0 到 1；未决时可留空 | 对已填写判断的整体把握。低把握时照实记录；实际情感尚未确定时 gold_sentiment 留空、状态保持 pending，不用置信分数替代标签。 |
| adjudicated | 空 / yes | 独立标注后发生分歧，经讨论或第三人裁决后填 yes。不要覆盖原始双人文件；将仲裁结果写到单独副本。 |

annotation_status 初始为 pending。完成一位标注者的整条记录后改为 annotated；仲裁完成后改为 adjudicated；确认数据无法使用并记录原因后改为 excluded。

## 判定顺序与例子

1. 先读视频标题和评论，写字面立场与实际立场。
2. 检查是否存在反话、极性冲突、反问讽刺或依赖视频情境的反差证据。
3. 没有明确反差时标 sarcasm=no、类型和强度均为 none。纯粹好笑、夸张或网络梗不必标反讽。
4. 反讽证据不足时标 uncertain，不要按个人喜好推断；实际情感证据不足时保留空值，annotation_status=pending。

以下是虚构示例，仅用于说明标签：

| topic | comment | gold_sentiment | sarcasm | literal_polarity | intended_polarity | type | strength |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 视频剪辑很流畅 | 剪得真好，转场全靠黑屏，太专业了。 | negative | yes | positive | negative | mock_praise | strong |
| 视频分享演出经历 | 这个现场真的太棒了。 | positive | no | positive | positive | none | none |
| 视频内容未知 | 好好好。 | （空，pending） | uncertain | unclear | unclear | other | weak |
| 视频讲解更新 | 请问下一期什么时候发？ | neutral | no | neutral | neutral | none | none |
| 视频吐槽糟糕天气 | 天气真是好极了，雨把鞋都灌满了。 | negative | yes | positive | negative | situational_irony | medium |

## 双标、仲裁与质量检查

- 试点至少 200 条由两人独立标注；标注者不看对方答案，也不看模型预测。先导出两个独立文件，再用研究一致性工具对齐。
- 逐字段报告原始一致率和 Cohen's kappa。`uncertain` 不应默认删除：主报告将它作为显式类别；可另报告忽略 uncertain 后的敏感性结果，并说明分母变化。空标签进入未决仲裁清单，不参与 κ 分母。
- 对 gold_sentiment、sarcasm、sarcasm_type 的每项分歧生成仲裁清单。仲裁者查看标题和原文，记录理由后只在仲裁副本填写最终值及 adjudicated=yes。
- 检查每类数量、缺失标签、低置信度、同一重复文本的标签冲突，以及是否有用户名/UID等不必要个人信息混入 comment。不得为追求一致而隐去合理歧义。
- 正式训练/验证/测试按 aid 跨运行全局分组；重复文本簇也要做泄漏检查。代表性样本和富集的反讽挑战样本分开报告。

此版本不是已验证的最终标注协议。200 条试点后应审阅分歧，并在扩充数据前冻结正式版。
