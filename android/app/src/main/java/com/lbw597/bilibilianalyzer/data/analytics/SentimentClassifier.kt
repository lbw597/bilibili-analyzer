package com.lbw597.bilibilianalyzer.data.analytics

/** Dictionary sentiment semantics ported from the desktop stats.py lexicon. */
object SentimentClassifier {
    private val emojiRegex = Regex("\\[([^\\[\\]\\s]{1,24})\\]")
    private val hanRegex = Regex("[\\p{IsHan}]+")
    private val asciiWordRegex = Regex("[A-Za-z0-9]+")

    private val positiveWords = setOf(
        "respect", "yyds", "一气呵成", "一骑绝尘", "三连", "上档次", "下次一定", "不错", "专业", "享受", "优秀", "优雅",
        "值得", "入木三分", "关注", "出神入化", "到位", "化腐朽为神奇", "厉害", "可以", "可爱", "叹为观止", "名作", "吹爆",
        "喜欢", "喜闻乐见", "四两拨千斤", "国士无双", "大快人心", "天下第一", "太强", "太棒", "好", "好听", "好活", "好玩",
        "好看", "好评", "学到了", "安利", "完美", "封神", "已投", "帅", "帅气", "干货", "开心", "当赏", "心动", "快乐",
        "惊艳", "感动", "感谢", "投币", "拍案叫绝", "挺好", "推荐", "支持", "无人能及", "无敌", "暖心", "有意思", "有才",
        "有趣", "棒", "正道的光", "永远的神", "沸腾", "治愈", "泪奔", "泪目", "满分", "激动", "炉火纯青", "炸裂", "点赞",
        "热血", "燃", "燃爆", "爱了", "爽", "牛", "牛逼", "用心", "登峰造极", "真实", "真香", "破防", "硬币", "硬核",
        "确实", "神作", "稳", "精彩", "细节", "经典", "绝了", "美", "美丽", "致敬", "舒服", "良心", "行云流水", "谢谢",
        "赞", "赞不绝口", "赞美", "起飞", "超神", "辛苦了", "还原", "还行", "追番", "震撼", "鞭辟入里",
    )

    private val negativeWords = setOf(
        "下头", "不好", "不知所云", "不行", "不适", "东施效颦", "举报", "什么鬼", "以偏概全", "低俗", "低级", "假", "傻",
        "反感", "受不了", "同质化", "吐了", "坑", "垃圾", "失望", "审美疲劳", "尴尬", "差", "差劲", "差评", "广告", "引流",
        "恰饭", "恶俗", "恶心", "扁平化", "抄袭", "抵制", "拉胯", "拉黑", "排斥", "敷衍", "断章取义", "无聊", "无语",
        "标题党", "毁三观", "气", "水", "没意思", "注水", "浪费时间", "混淆视听", "滥竽充数", "炒作", "烂", "烦", "片面",
        "牵强附会", "狗尾续貂", "生搬硬套", "画质差", "离谱", "粗制滥造", "粗糙", "绷不住", "翻车", "莫名其妙", "营销号", "蠢",
        "讨厌", "误导", "质量差", "踩", "辣眼睛", "迷惑", "退步", "配音像摔炮", "配音烂", "阴乐", "阴间", "难听", "难看",
    )

    private val negationWords = setOf(
        "一点也不", "一点都不", "不", "不够", "不太", "不怎么", "不是", "不算", "从不", "别", "并不", "并非", "毫不", "没",
        "没有", "没那么", "绝不",
    )

    private val negationSkipWords = setOf(
        "也", "咋", "够", "太", "很", "怎么", "是", "有些", "有点", "特别", "真", "真的", "算", "这么", "那么",
        "都", "非常",
    )

    private val degreePrefixes = setOf(
        "太", "好", "实在", "巨", "很", "挺", "最", "特别", "真", "真的", "蛮", "贼", "超", "超级", "非常",
    )

    private val tailSuffixes = setOf(
        "了", "吧", "呀", "哇", "哦", "啊", "啦", "死了", "的",
    )

    private val positiveEmoji = setOf(
        "三连", "哦呼", "喜极而泣", "喜欢", "大笑", "太好了", "妙啊", "惊喜", "打call", "抱拳", "拥抱", "支持", "星星眼",
        "比心", "点赞", "爱心", "给心心", "胜利", "赞", "鼓掌",
    )

    private val negativeEmoji = setOf(
        "吐", "嫌弃", "怒", "抓狂", "无语", "生气", "辣眼睛", "鄙视",
    )

    private val knownNeutralWords = setOf(
        "up", "up主", "一样", "一键三连", "三角洲行动", "下次一定", "不一样", "不愧", "中国", "中国人", "乐正绫", "他们",
        "但是", "你们", "初音未来", "前方高能", "名场面", "因为", "她们", "如果", "它们", "崩坏星穹铁道", "差不多", "弹幕护体",
        "愧是", "我们", "所以", "明日方舟", "星尘", "星穹铁道", "是", "有点意思", "水平", "洛天依", "然后", "王者荣耀", "真",
        "第五人格", "终末地", "绝区零", "美国", "美国人", "英雄联盟", "虽然", "蛋仔派对", "视频", "言和", "这", "这个", "那",
        "那个", "野生字幕君", "镜音双子", "高", "鸣潮", "黑神话",
    )

    private val phraseTerms = (positiveWords.map { it to 1 } + negativeWords.map { it to -1 })
        .filter { it.first.length >= 3 }
        .sortedByDescending { it.first.length }
    private val multiTerms = (positiveWords + negativeWords + negationWords + negationSkipWords +
        degreePrefixes + tailSuffixes + knownNeutralWords)
        .filter { it.length > 1 }
        .distinct()
        .sortedByDescending { it.length }

    fun classify(input: String): String {
        var positive = 0
        var negative = 0
        var text = input
        for (match in emojiRegex.findAll(input)) {
            val name = match.groupValues[1].substringAfterLast('_')
            if (name in positiveEmoji) positive++
            if (name in negativeEmoji) negative++
        }
        text = emojiRegex.replace(text, "，")
        for ((phrase, polarity) in phraseTerms) {
            val hits = countOccurrences(text, phrase)
            if (hits > 0) {
                if (polarity > 0) positive += hits else negative += hits
                text = text.replace(phrase, "，")
            }
        }
        val tokens = tokenize(text)
        for (index in tokens.indices) {
            val (polarityRaw, alreadyNegated) = tokenPolarity(tokens[index])
            if (polarityRaw == 0) continue
            var polarity = polarityRaw
            var negated = alreadyNegated
            if (!negated) {
                for (previous in (maxOf(0, index - 3) until index).reversed()) {
                    val token = tokens[previous]
                    if (token in negationWords) {
                        negated = true
                        break
                    }
                    if (token !in negationSkipWords && token !in degreePrefixes && token !in tailSuffixes) break
                }
            }
            if (negated) polarity = -polarity
            if (polarity > 0) positive++ else negative++
        }
        return when {
            positive > negative -> "positive"
            negative > positive -> "negative"
            else -> "neutral"
        }
    }

    private fun countOccurrences(text: String, phrase: String): Int {
        var count = 0
        var start = 0
        while (true) {
            val index = text.indexOf(phrase, start)
            if (index < 0) return count
            count++
            start = index + phrase.length
        }
    }

    private fun tokenize(text: String): List<String> {
        val output = mutableListOf<String>()
        val unknown = StringBuilder()
        fun flushUnknown() {
            if (unknown.isNotEmpty()) {
                output += unknown.toString()
                unknown.setLength(0)
            }
        }
        var index = 0
        while (index < text.length) {
            val term = multiTerms.firstOrNull { text.startsWith(it, index, ignoreCase = true) }
            if (term != null) {
                flushUnknown()
                output += term
                index += term.length
                continue
            }
            val char = text[index]
            val single = when {
                positiveWords.contains(char.toString()) -> char.toString()
                negativeWords.contains(char.toString()) -> char.toString()
                negationWords.contains(char.toString()) -> char.toString()
                negationSkipWords.contains(char.toString()) -> char.toString()
                degreePrefixes.contains(char.toString()) -> char.toString()
                tailSuffixes.contains(char.toString()) -> char.toString()
                else -> null
            }
            val nextIsHan = index + 1 < text.length && isHan(text[index + 1])
            val previousIsHan = index > 0 && isHan(text[index - 1])
            val mayTakeSingle = single != null &&
                (single in negationWords || single in negationSkipWords || single in degreePrefixes ||
                    single in tailSuffixes || (!nextIsHan && !previousIsHan) ||
                    output.lastOrNull()?.let { it in degreePrefixes || it in negationWords ||
                        it in negationSkipWords } == true)
            if (mayTakeSingle && single != null) {
                flushUnknown()
                output += single
                index++
                continue
            }
            if (char.isWhitespace() || char in "，。！？、,.!?;；:：()（）") {
                flushUnknown()
                index++
                continue
            }
            unknown.append(char)
            index++
        }
        flushUnknown()
        return output
    }

    private fun isHan(char: Char): Boolean = char.code in 0x3400..0x9FFF

    private fun tokenPolarity(token: String): Pair<Int, Boolean> {
        val candidates = mutableListOf(token)
        for (suffix in tailSuffixes.sortedByDescending { it.length }) {
            if (token.length > suffix.length && token.endsWith(suffix)) {
                candidates += token.dropLast(suffix.length)
                break
            }
        }
        for (base in candidates.toList()) {
            for (prefix in degreePrefixes.sortedByDescending { it.length }) {
                if (base.length > prefix.length && base.startsWith(prefix)) {
                    candidates += base.drop(prefix.length)
                    break
                }
            }
        }
        for (candidate in candidates) {
            if (candidate in positiveWords) return 1 to false
            if (candidate in negativeWords) return -1 to false
        }
        for (prefix in listOf("不", "没")) {
            if (token.length > prefix.length && token.startsWith(prefix)) {
                val base = token.drop(prefix.length)
                if (base in positiveWords) return 1 to true
                if (base in negativeWords) return -1 to true
            }
        }
        return 0 to false
    }
}
