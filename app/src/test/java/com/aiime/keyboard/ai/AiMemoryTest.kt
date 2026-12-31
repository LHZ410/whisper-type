package com.aiime.keyboard.ai

import android.content.SharedPreferences
import com.aiime.keyboard.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 多轮对话记忆：30 分钟过期、轮数上限、单条截断、总长度淘汰。 */
class AiMemoryTest {

    private class FakeSharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }

    @Before
    fun setUp() {
        val field = Prefs::class.java.getDeclaredField("sp")
        field.isAccessible = true
        field.set(Prefs, FakeSharedPreferences())
        AiMemory.clear()
    }

    @Test
    fun `新增与读取保持顺序并统计 user 轮数`() {
        AiMemory.add("user", "  赵本山最近的歌  ")
        AiMemory.add("assistant", "是《……》")
        AiMemory.add("user", "   ") // 空白应忽略
        AiMemory.add("user", "他还有别的吗")

        val snap = AiMemory.snapshot()
        assertEquals(3, snap.size)
        assertEquals(AiTurn("user", "赵本山最近的歌"), snap[0])
        assertEquals(AiTurn("assistant", "是《……》"), snap[1])
        assertEquals(AiTurn("user", "他还有别的吗"), snap[2])
        assertEquals(2, AiMemory.userTurns())
    }

    @Test
    fun `超过 30 分钟后读取自动清空`() {
        AiMemory.add("user", "今天天气")
        AiMemory.add("assistant", "晴")
        Prefs.chatMemoryAt = System.currentTimeMillis() - AiMemory.EXPIRE_MS - 1_000L

        assertTrue(AiMemory.snapshot().isEmpty())
        assertEquals(0, AiMemory.userTurns())
        assertEquals("", Prefs.chatMemoryRaw)
        assertEquals(0L, Prefs.chatMemoryAt)
    }

    @Test
    fun `未超过 30 分钟仍保留记忆`() {
        AiMemory.add("user", "记得我")
        Prefs.chatMemoryAt = System.currentTimeMillis() - AiMemory.EXPIRE_MS + 10_000L

        assertEquals(1, AiMemory.snapshot().size)
    }

    @Test
    fun `超过 12 条只保留最近 12 条`() {
        for (i in 1..15) {
            AiMemory.add(if (i % 2 == 1) "user" else "assistant", "消息$i")
        }
        val snap = AiMemory.snapshot()
        assertEquals(12, snap.size)
        assertEquals("消息4", snap.first().content)
        assertEquals("消息15", snap.last().content)
    }

    @Test
    fun `单条超长保留首尾各 400 字`() {
        val head = "A".repeat(400)
        val mid = "M".repeat(200)
        val tail = "Z".repeat(400)
        AiMemory.add("user", head + mid + tail)

        val got = AiMemory.snapshot().single().content
        assertEquals(head + "\n……\n" + tail, got)
    }

    @Test
    fun `总长度超 4000 字时从最旧开始丢弃但至少保留 2 条`() {
        for (i in 1..8) {
            AiMemory.add(if (i % 2 == 1) "user" else "assistant", "$i".repeat(700))
        }
        val snap = AiMemory.snapshot()
        val total = snap.sumOf { it.content.length }
        assertTrue("总长度 $total 不应超过 4000", total <= 4000)
        assertEquals(5, snap.size)
        assertEquals("4".repeat(700), snap.first().content)
        assertEquals("8".repeat(700), snap.last().content)
    }

    @Test
    fun `损坏 JSON 安全回退为空列表`() {
        Prefs.chatMemoryRaw = "{broken json"
        Prefs.chatMemoryAt = System.currentTimeMillis()
        assertTrue(AiMemory.snapshot().isEmpty())
    }
}
