package com.aiime.keyboard.ime

/**
 * 表情搜索框的输入规则：只收字母、数字和汉字，上限 20 个字符，退格删一个。
 * 上游仓库只有测试和 README 提到这个类、源码缺失，这里按测试补齐。
 */
object EmojiQuery {
    const val MAX_LENGTH = 20

    fun append(current: String, input: String): String {
        val filtered = input.filter { it.isLetterOrDigit() }
        return (current + filtered).take(MAX_LENGTH)
    }

    fun dropLast(current: String): String = current.dropLast(1)
}
