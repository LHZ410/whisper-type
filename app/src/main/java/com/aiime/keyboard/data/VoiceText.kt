package com.aiime.keyboard.data

/**
 * 语音识别文本的清洗与指令识别（纯函数，可独立单测）。
 *
 * 从 AiImeService 拆出：语音流处理只做「清洗 → 指令 → 标点 → 上屏」的编排，
 * 具体文本变换收在这里，方便为换机、测试和后续新增指令维护。
 */
object VoiceText {

    /** 语音说标点：说「逗号」直接出「，」，不用切到符号面板 */
    val SPOKEN_PUNCT = listOf(
        "逗号" to "，",
        "句号" to "。",
        "问号" to "？",
        "感叹号" to "！",
        "叹号" to "！",
        "顿号" to "、",
        "冒号" to "：",
        "分号" to "；",
        "省略号" to "……"
    )

    /** 去掉表情：按 Unicode 码点过滤（避免 JVM 正则把代理对解码成补充平面后匹配不到），同时保留扩展区汉字。 */
    fun stripEmoji(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        var prevSpace = false
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            if (isEmojiCodePoint(cp)) continue
            if (cp == ' '.code || cp == '\t'.code) {
                if (sb.isNotEmpty() && !prevSpace) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else {
                sb.appendCodePoint(cp)
                prevSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    private fun isEmojiCodePoint(cp: Int): Boolean =
        cp in 0x1F000..0x1FBFF || // 表情、符号、国旗、麻将、补充象形文字等
            cp in 0xE0020..0xE007F || // 地区旗帜 Tag 序列
            cp in 0x2600..0x27BF || // 杂项符号与装饰符
            cp in 0xFE00..0xFE0F || // 变体选择符
            cp in 0xD800..0xDFFF || // 孤立代理项
            cp == 0x200D || // ZWJ 连接符
            cp == 0x20E3 // 键帽组合符

    /** 去掉「嗯、啊、呃」等口头禅：句首和句中带标点的都删，避免留下双标点 */
    fun stripFillers(s: String): String {
        var t = s.trim()
        t = t.replace(Regex("^(嗯+|啊+|呃+|唔+|哦+|诶+|唉+|呀+)[，,、\\s]*"), "")
        // 句中语气词连同其后的标点一起删，否则会留下「，，」这种双标点
        t = t.replace(
            Regex("(?<=[，,。！？、,.!?\\s])(嗯+|啊+|呃+|唔+|哦+|诶+|唉+)[，,。！？、,.!?\\s]*"),
            ""
        )
        return t.trim()
    }

    /** 语音说标点：说「逗号」直接出「，」，不用切到符号面板；顺带合并连续标点 */
    fun applySpokenPunct(s: String): String {
        if (s.isEmpty()) return s
        var t = s
        SPOKEN_PUNCT.forEach { (word, mark) -> t = t.replace(word, mark) }
        // 替换可能制造连续标点（「，逗号，」→「，，，」），合并掉
        t = t.replace(Regex("([，。！？、：；])\\1+"), "$1")
        // 句首的孤立标点没有意义
        t = t.replace(Regex("^[，,。！？、：；\\s]+"), "")
        return t
    }

    /** 过滤噪声段：纯噪声会被识别成 "######" 之类，要求至少含一个汉字/字母/数字 */
    fun isMeaningful(text: String): Boolean = text.any { it.isLetterOrDigit() }

    /**
     * 语音指令：说完要执行动作而不是上屏。
     *
     * 只认完整短句（去掉标点后整段匹配），不做包含匹配，
     * 否则用户正常说「删除这个文件」会被误当成删除指令。
     *
     * @return 规范化指令名（ENTER / SPACE / CLEAR / UNDO）；不是指令返回 null
     */
    fun commandOf(text: String): String? {
        val t = text.replace(Regex("[\\s，。！？、,.!?]"), "")
        return when (t) {
            "换行", "回车", "下一行" -> "ENTER"
            "空格" -> "SPACE"
            "清空输入框", "全部删掉", "全部删除", "全删" -> "CLEAR"
            "删除刚才那句", "删掉刚才那句", "撤销" -> "UNDO"
            else -> null
        }
    }
}
