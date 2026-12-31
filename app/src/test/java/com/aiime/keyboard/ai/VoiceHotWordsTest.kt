package com.aiime.keyboard.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 热词纠错纯读音比对辅助逻辑单测。
 * 注：公开入口 VoiceHotWords.correct 依赖 Android Context 读取 PinyinGuess assets，
 * 这里通过反射覆盖其纯 JVM 辅助函数 toneless / readingsOf / samePinyin。
 */
class VoiceHotWordsTest {

    private fun toneless(pinyin: String): String {
        val m = VoiceHotWords::class.java.getDeclaredMethod("toneless", String::class.java)
        m.isAccessible = true
        return m.invoke(VoiceHotWords, pinyin) as String
    }

    @Suppress("UNCHECKED_CAST")
    private fun readingsOf(span: String, table: Map<Char, List<String>>): List<Set<String>>? {
        val m = VoiceHotWords::class.java.getDeclaredMethod("readingsOf", String::class.java, Map::class.java)
        m.isAccessible = true
        return m.invoke(VoiceHotWords, span, table) as List<Set<String>>?
    }

    private fun samePinyin(
        word: String,
        spanReadings: List<Set<String>>,
        table: Map<Char, List<String>>
    ): Boolean {
        val m = VoiceHotWords::class.java.getDeclaredMethod(
            "samePinyin",
            String::class.java,
            List::class.java,
            Map::class.java
        )
        m.isAccessible = true
        return m.invoke(VoiceHotWords, word, spanReadings, table) as Boolean
    }

    @Test
    fun `toneless 去除声调数字并统一小写`() {
        assertEquals("zhong", toneless("zhong1"))
        assertEquals("tai", toneless("TAI4"))
        assertEquals("lv", toneless("lv3"))
        assertEquals("", toneless("123"))
    }

    @Test
    fun `readingsOf 遇未知字符或空读音列表返回 null`() {
        val table = mapOf(
            '充' to listOf("chong1"),
            '电' to listOf("dian4"),
            '宝' to listOf("bao3"),
            '空' to emptyList()
        )
        val ok = readingsOf("充电宝", table)
        assertNotNull(ok)
        assertEquals(listOf(setOf("chong"), setOf("dian"), setOf("bao")), ok)

        assertNull(readingsOf("充电A", table))
        assertNull(readingsOf("充空", table))
    }

    @Test
    fun `samePinyin 支持多音字且严格拒绝非同音字`() {
        val table = mapOf(
            '充' to listOf("chong1"),
            '电' to listOf("dian4"),
            '宝' to listOf("bao3"),
            '报' to listOf("bao4"),
            '包' to listOf("bao1"),
            '重' to listOf("zhong4", "chong2"),
            '庆' to listOf("qing4"),
            '行' to listOf("xing2", "hang2"),
            '好' to listOf("hao3")
        )
        val span = readingsOf("充电报", table)!!
        assertTrue(samePinyin("充电宝", span, table))
        assertTrue(samePinyin("充电包", span, table))
        assertFalse(samePinyin("充电好", span, table))

        // 多音字任一读音匹配即视为同音
        val multiSpan = readingsOf("重庆", table)!!
        assertTrue(samePinyin("充庆", multiSpan, table))
        assertFalse(samePinyin("行庆", multiSpan, table))
    }
}
