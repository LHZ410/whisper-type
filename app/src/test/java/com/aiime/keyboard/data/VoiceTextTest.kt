package com.aiime.keyboard.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语音识别文本清洗与指令识别的纯函数单测。 */
class VoiceTextTest {

    @Test
    fun `stripEmoji 移除代理对与常见符号并折叠多余空格`() {
        assertEquals("你好 世界", VoiceText.stripEmoji("你好 😀 世界"))
        assertEquals("开心", VoiceText.stripEmoji("  ☀️开心❤️  "))
        assertEquals("普通文本", VoiceText.stripEmoji("普通文本"))
        assertEquals("", VoiceText.stripEmoji("😀👍🔥"))
    }

    @Test
    fun `stripFillers 移除句首与句中语气词且不留双标点`() {
        assertEquals("明天见", VoiceText.stripFillers("嗯，明天见"))
        assertEquals("我想问一下", VoiceText.stripFillers("啊我想问一下"))
        assertEquals("今天天气不错", VoiceText.stripFillers("呃 今天天气不错"))
        assertEquals("好的，没问题", VoiceText.stripFillers("好的，嗯，没问题"))
        assertEquals("你好。明天去", VoiceText.stripFillers("你好。啊！明天去"))
        assertEquals("直接说正事", VoiceText.stripFillers("直接说正事"))
        assertEquals("", VoiceText.stripFillers("嗯嗯"))
    }

    @Test
    fun `applySpokenPunct 替换口语标点并合并连续标点和去除句首标点`() {
        assertEquals("", VoiceText.applySpokenPunct(""))
        assertEquals("你好，世界。", VoiceText.applySpokenPunct("你好逗号世界句号"))
        assertEquals("真的吗？", VoiceText.applySpokenPunct("真的吗问号"))
        assertEquals("太好了！", VoiceText.applySpokenPunct("太好了感叹号"))
        assertEquals("注意！", VoiceText.applySpokenPunct("注意叹号"))
        assertEquals("苹果、香蕉：好；等等……", VoiceText.applySpokenPunct("苹果顿号香蕉冒号好分号等等省略号"))
        // 连续标点合并
        assertEquals("好，走吧", VoiceText.applySpokenPunct("好，逗号，走吧"))
        // 句首孤立标点去掉
        assertEquals("你好", VoiceText.applySpokenPunct("逗号，你好"))
        assertEquals("你好", VoiceText.applySpokenPunct("句号你好"))
    }

    @Test
    fun `isMeaningful 至少包含一个字母数字或汉字`() {
        assertTrue(VoiceText.isMeaningful("你好"))
        assertTrue(VoiceText.isMeaningful("a"))
        assertTrue(VoiceText.isMeaningful("123"))
        assertTrue(VoiceText.isMeaningful("...ok..."))
        assertFalse(VoiceText.isMeaningful(""))
        assertFalse(VoiceText.isMeaningful("   "))
        assertFalse(VoiceText.isMeaningful("######"))
        assertFalse(VoiceText.isMeaningful("，。！？"))
    }

    @Test
    fun `commandOf 只匹配完整短句指令而不误伤普通句子`() {
        assertEquals("ENTER", VoiceText.commandOf("换行"))
        assertEquals("ENTER", VoiceText.commandOf("回车。"))
        assertEquals("ENTER", VoiceText.commandOf(" 下一行！ "))
        assertEquals("SPACE", VoiceText.commandOf("空格"))
        assertEquals("CLEAR", VoiceText.commandOf("清空输入框"))
        assertEquals("CLEAR", VoiceText.commandOf("全部删掉，"))
        assertEquals("CLEAR", VoiceText.commandOf("全部删除"))
        assertEquals("CLEAR", VoiceText.commandOf("全删！"))
        assertEquals("UNDO", VoiceText.commandOf("删除刚才那句"))
        assertEquals("UNDO", VoiceText.commandOf("删掉刚才那句。"))
        assertEquals("UNDO", VoiceText.commandOf("撤销"))

        // 包含指令词但不等于完整短句时不能误触发
        assertNull(VoiceText.commandOf("帮我换行一下"))
        assertNull(VoiceText.commandOf("删除这个文件"))
        assertNull(VoiceText.commandOf("这里需要一个空格"))
        assertNull(VoiceText.commandOf("撤销刚才的申请"))
        assertNull(VoiceText.commandOf(""))
    }
}
