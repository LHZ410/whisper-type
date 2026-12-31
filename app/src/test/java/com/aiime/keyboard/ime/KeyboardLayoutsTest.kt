package com.aiime.keyboard.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 键盘布局纯数据约束：权重和严格对齐、网格尺寸固定、动作语义与键面分离。 */
class KeyboardLayoutsTest {

    private fun RowSpec.weightSum(): Float = keys.fold(0f) { acc, k -> acc + k.weight }

    @Test
    fun `全键盘四行权重和全部为 10`() {
        val rows = KeyboardLayouts.letterRows(shift = false, chinese = true, enterLabel = "发送")
        assertEquals(4, rows.size)
        rows.forEachIndexed { idx, row ->
            assertEquals("第 $idx 行权重和应为 10", 10f, row.weightSum(), 0.001f)
        }
        assertEquals(10f, KeyboardLayouts.bottomRowKeys(chinese = false, enterLabel = "换行").sumOf { it.weight.toDouble() }.toFloat(), 0.001f)
    }

    @Test
    fun `全键盘字母键面恒为大写而动作值为小写`() {
        val q = KeyboardLayouts.charKey('q')
        assertEquals("Q", q.label)
        assertEquals(KeyAction.Text("q"), q.action)

        val shifted = KeyboardLayouts.letterRows(shift = true, chinese = true, enterLabel = "确定")
        assertTrue(shifted[2].keys.first().highlight)
        val unshifted = KeyboardLayouts.letterRows(shift = false, chinese = false, enterLabel = "确定")
        assertFalse(unshifted[2].keys.first().highlight)
    }

    @Test
    fun `逗号句号键面随中英模式切换而动作值保持半角`() {
        assertEquals("，", KeyboardLayouts.punctLabel(",", chinese = true))
        assertEquals("。", KeyboardLayouts.punctLabel(".", chinese = true))
        assertEquals(",", KeyboardLayouts.punctLabel(",", chinese = false))
        assertEquals(".", KeyboardLayouts.punctLabel(".", chinese = false))

        val cnBottom = KeyboardLayouts.bottomRowKeys(chinese = true, enterLabel = "发送")
        assertEquals("，", cnBottom[1].label)
        assertEquals(KeyAction.Text(","), cnBottom[1].action)
        assertEquals("。", cnBottom[3].label)
        assertEquals(KeyAction.Text("."), cnBottom[3].action)
        assertTrue(cnBottom[4].highlight)
        assertEquals("发送", cnBottom[5].label)
        assertTrue(cnBottom[5].accent)
    }

    @Test
    fun `九宫格五行三列等比对齐`() {
        val rows = KeyboardLayouts.t9Rows(chinese = true, enterLabel = "发送")
        assertEquals(5, rows.size)
        rows.forEachIndexed { idx, row ->
            assertEquals("第 $idx 行应为 3 键", 3, row.keys.size)
            assertEquals("第 $idx 行权重和应为 3", 3f, row.weightSum(), 0.001f)
            row.keys.forEach { assertEquals(1f, it.weight, 0.001f) }
        }
        assertEquals("，", rows[0].keys[0].label)
        assertEquals("。", rows[3].keys[0].label)
        assertEquals(KeyAction.ToSymbols(SymbolGroup.DIGIT), rows[4].keys[0].action)
        assertEquals(KeyAction.Space, rows[4].keys[1].action)
        assertEquals(KeyAction.Enter, rows[4].keys[2].action)
        assertTrue(rows[4].keys[2].accent)

        val enRows = KeyboardLayouts.t9Rows(chinese = false, enterLabel = "回车")
        assertEquals(",", enRows[0].keys[0].label)
        assertEquals(".", enRows[3].keys[0].label)
    }

    @Test
    fun `所有符号分类均为 4 行且底栏权重和为 10`() {
        val recent = listOf("©", "®", "™")
        SymbolGroup.entries.forEach { group ->
            val rows = KeyboardLayouts.symbolRows(group, recent)
            assertEquals("${group.name} 应为 4 行", 4, rows.size)
            rows.forEachIndexed { idx, row ->
                val expected = when {
                    idx == 3 -> 10f
                    group == SymbolGroup.ENGLISH && idx == 2 -> 11f
                    group == SymbolGroup.MATH && (idx == 1 || idx == 2) -> 9f
                    else -> 10f
                }
                assertEquals("${group.name} 第 $idx 行权重和应为 $expected", expected, row.weightSum(), 0.001f)
            }
            val tabs = rows.last().keys.filter { it.action is KeyAction.SymbolTab }
            assertEquals(SymbolGroup.entries.size, tabs.size)
            assertEquals(1, tabs.count { it.highlight })
            assertEquals(KeyAction.SymbolTab(group), tabs.first { it.highlight }.action)
        }
    }

    @Test
    fun `最近符号空状态 补齐与上限截断`() {
        val emptyRows = KeyboardLayouts.symbolRows(SymbolGroup.RECENT, emptyList())
        assertTrue(emptyRows[0].keys.any { it.action is KeyAction.Noop })
        assertTrue(emptyRows[1].keys.all { it.action is KeyAction.Spacer })
        assertTrue(emptyRows[2].keys.all { it.action is KeyAction.Spacer })

        val partial = (1..12).map { "s$it" }
        val partialRows = KeyboardLayouts.symbolRows(SymbolGroup.RECENT, partial)
        val picked = partialRows.take(3).flatMap { it.keys }.filter { it.action is KeyAction.Text }
        assertEquals(12, picked.size)
        assertEquals(18, partialRows.take(3).flatMap { it.keys }.count { it.action is KeyAction.Spacer })

        val overflow = (1..40).map { "x$it" }
        val overflowRows = KeyboardLayouts.symbolRows(SymbolGroup.RECENT, overflow)
        val capped = overflowRows.take(3).flatMap { it.keys }.filter { it.action is KeyAction.Text }
        assertEquals(30, capped.size)
        assertEquals("x1", capped.first().label)
        assertEquals("x30", capped.last().label)
    }

    @Test
    fun `易被渲染成彩图的特殊符号键面带 U+FE0E 而输出值保持原字符`() {
        val special = KeyboardLayouts.symbolRows(SymbolGroup.SPECIAL, emptyList())
        val heart = special.take(3).flatMap { it.keys }.first { it.action == KeyAction.Text("♥") }
        assertEquals("♥\uFE0E", heart.label)
        assertEquals(KeyAction.Text("♥"), heart.action)

        val star = special.take(3).flatMap { it.keys }.first { it.action == KeyAction.Text("★") }
        assertEquals("★", star.label)
    }

    @Test
    fun `表情页网格与底栏返回箭头分类`() {
        val rows = KeyboardLayouts.emojiRows()
        assertEquals(4, rows.size)
        rows.forEachIndexed { idx, row ->
            assertEquals("第 $idx 行权重和应为 10", 10f, row.weightSum(), 0.001f)
        }
        rows.take(3).forEach { row ->
            assertEquals(10, row.keys.size)
            assertTrue(row.keys.all { it.action is KeyAction.EmojiPick })
        }
        val tabRow = rows.last()
        assertEquals(KeyAction.ToSymbols(SymbolGroup.ARROW), tabRow.keys.first().action)
        val highlighted = tabRow.keys.filter { it.highlight }
        assertEquals(1, highlighted.size)
        assertEquals(KeyAction.SymbolTab(SymbolGroup.EMOJI), highlighted.first().action)
    }

    @Test
    fun `SymbolGroup fromId 匹配与回退`() {
        assertEquals(SymbolGroup.MATH, SymbolGroup.fromId("MATH"))
        assertEquals(SymbolGroup.EMOJI, SymbolGroup.fromId("EMOJI"))
        assertEquals(SymbolGroup.CHINESE, SymbolGroup.fromId("UNKNOWN"))
        assertEquals(SymbolGroup.CHINESE, SymbolGroup.fromId(""))
    }
}
