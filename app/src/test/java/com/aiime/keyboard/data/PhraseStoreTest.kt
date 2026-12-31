package com.aiime.keyboard.data

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 自定义短语存储与匹配单测。 */
class PhraseStoreTest {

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
        PhraseStore.save(emptyList())
    }

    @Test
    fun `add 规范化编码 去重并置顶且忽略空值`() {
        PhraseStore.add("  Addr ", "  北京市朝阳区  ")
        PhraseStore.add("mail", "a@example.com")
        PhraseStore.add("  ", "无效")
        PhraseStore.add("tel", "   ")
        PhraseStore.add("addr", "新地址")

        assertEquals(
            listOf(Phrase("addr", "新地址"), Phrase("mail", "a@example.com")),
            PhraseStore.all()
        )
    }

    @Test
    fun `remove 删除指定编码`() {
        PhraseStore.add("a", "甲")
        PhraseStore.add("b", "乙")
        PhraseStore.remove("a")
        assertEquals(listOf(Phrase("b", "乙")), PhraseStore.all())
    }

    @Test
    fun `match 支持完全匹配与双向包含前缀且最多返回 3 条`() {
        PhraseStore.add("ab", "短")
        PhraseStore.add("abc", "中")
        PhraseStore.add("abcd", "长")
        PhraseStore.add("abcde", "超长")
        PhraseStore.add("xyz", "无关")

        assertTrue(PhraseStore.match("   ").isEmpty())
        val got = PhraseStore.match("  ABC  ")
        assertEquals(3, got.size)
        assertTrue(got.none { it.code == "xyz" })
    }

    @Test
    fun `save 超过 200 条时截断`() {
        val many = (1..250).map { Phrase("c$it", "文本$it") }
        PhraseStore.save(many)
        assertEquals(200, PhraseStore.all().size)
        assertEquals("c1", PhraseStore.all().first().code)
        assertEquals("c200", PhraseStore.all().last().code)
    }

    @Test
    fun `invalidate 后重新读取外部修改的 phrasesRaw`() {
        PhraseStore.add("old", "旧短语")
        assertEquals(listOf(Phrase("old", "旧短语")), PhraseStore.all())

        Prefs.phrasesRaw = """[{"code":"new","text":"新短语"}]"""
        // 未失效前仍命中缓存
        assertEquals(listOf(Phrase("old", "旧短语")), PhraseStore.all())

        PhraseStore.invalidate()
        assertEquals(listOf(Phrase("new", "新短语")), PhraseStore.all())
    }
}
