package com.aiime.keyboard.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 记住「同一个编码下用户点了哪个候选」，下次同编码把这个词排到第一位。
 *
 * 为什么不靠 librime 自带的用户词典学习：本项目的词库是手工加权过的（品牌词抬到 1e9），
 * 用户词典每次上屏只加几十的权重，永远追不上词库里的大权重，所以选过的字不会浮上来。
 * 排序只能由界面层自己做。
 *
 * key = 方案 + 编码（preedit），value = 词 -> 选择次数。
 * 次数多的在前，同次数按最近选择在前（LinkedHashMap 重插实现）。
 */
object CandidateMemory {

    private const val MAX_KEYS = 2000      // 最多记忆多少个编码
    private const val MAX_PER_KEY = 12     // 每个编码最多记几个词
    private const val SAVE_DEBOUNCE_MS = 2000L

    private lateinit var sp: SharedPreferences

    /** 保护 cache / blocked / 调度状态的锁；严禁在持 lock 时获取 writeLock */
    private val lock = Any()

    /** 串行化磁盘写入，保证 importRaw 与后台落盘不会乱序覆盖（锁序：writeLock -> lock） */
    private val writeLock = Any()

    /** 落盘线程：快照深拷贝与 JSON 序列化均不占主线程，并做防抖合并 */
    private val SAVER = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "cand-memory-save").apply { isDaemon = true }
    }

    // schema|code -> (词 -> 次数)，内部顺序 = 旧的在前、最近选的在后
    private val cache = HashMap<String, LinkedHashMap<String, Int>>()
    private var saveGen = 0L
    private var pendingSave: ScheduledFuture<*>? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (::sp.isInitialized) return
            sp = SecurePrefs.openWithFallback(
                context, "aiime_candidate_memory_enc", "aiime_candidate_memory"
            )
            loadLocked()
            loadBlockedLocked()
        }
    }

    private fun keyOf(schema: String, code: String): String = "$schema|$code"

    private fun parseMemory(raw: String): HashMap<String, LinkedHashMap<String, Int>> {
        val text = raw.trim().ifBlank { "{}" }
        val obj = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("候选记忆 JSON 格式无效", e)
        }
        val parsed = HashMap<String, LinkedHashMap<String, Int>>()
        val objKeys = obj.keys()
        while (objKeys.hasNext()) {
            val key = objKeys.next()
            val inner = obj.optJSONObject(key) ?: continue
            val pairs = ArrayList<Pair<String, Int>>()
            val innerKeys = inner.keys()
            while (innerKeys.hasNext()) {
                val w = innerKeys.next()
                pairs.add(w to inner.optInt(w))
            }
            if (pairs.isNotEmpty()) {
                // JSONObject 不保证顺序，按次数升序灌入以得到稳定的初始顺序
                pairs.sortBy { it.second }
                val m = LinkedHashMap<String, Int>(pairs.size)
                for ((w, n) in pairs) m[w] = n
                parsed[key] = m
            }
        }
        return parsed
    }

    private fun buildMemoryJson(snapshot: Map<String, Map<String, Int>>): String {
        val obj = JSONObject()
        snapshot.entries
            .sortedByDescending { e -> e.value.values.sum() }
            .take(MAX_KEYS)
            .forEach { (key, m) ->
                val inner = JSONObject()
                m.entries.sortedByDescending { it.value }.take(MAX_PER_KEY)
                    .forEach { inner.put(it.key, it.value) }
                obj.put(key, inner)
            }
        return obj.toString()
    }

    private fun loadLocked() {
        cache.clear()
        val raw = sp.getString("memory", "{}") ?: "{}"
        runCatching { cache.putAll(parseMemory(raw)) }
    }

    /** 导出学习数据（整体 JSON 字符串），用于换机备份 */
    fun exportRaw(): String {
        val snapshot = synchronized(lock) {
            if (!::sp.isInitialized) return "{}"
            cache.mapValues { LinkedHashMap(it.value) }
        }
        return buildMemoryJson(snapshot)
    }

    /** 覆盖导入学习数据：先校验 JSON，再取消旧的防抖写盘并同步落盘 */
    fun importRaw(raw: String) {
        val parsed = parseMemory(raw)
        val normalized = buildMemoryJson(parsed)
        synchronized(writeLock) {
            val prefs = synchronized(lock) {
                if (!::sp.isInitialized) return
                saveGen++
                pendingSave?.cancel(false)
                pendingSave = null
                cache.clear()
                cache.putAll(parsed)
                sp
            }
            prefs.edit().putString("memory", normalized).commit()
        }
    }

    private fun scheduleSave() {
        synchronized(lock) {
            if (!::sp.isInitialized) return
            val gen = ++saveGen
            pendingSave?.cancel(false)
            pendingSave = SAVER.schedule({ flushMemory(gen) }, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun flushMemory(gen: Long) {
        val snapshot = synchronized(lock) {
            if (!::sp.isInitialized || gen != saveGen) return
            cache.mapValues { LinkedHashMap(it.value) }
        }
        runCatching {
            val encoded = buildMemoryJson(snapshot)
            synchronized(writeLock) {
                val currentGen = synchronized(lock) {
                    if (!::sp.isInitialized) return
                    saveGen
                }
                if (gen != currentGen) return
                sp.edit().putString("memory", encoded).apply()
            }
        }
    }

    /** 记录一次选择：编码 [code] 下选了 [word]。 */
    fun remember(schema: String, code: String, word: String) {
        if (code.isBlank() || word.isBlank()) return
        synchronized(lock) {
            val m = cache.getOrPut(keyOf(schema, code)) { LinkedHashMap() }
            // 先删再插，等于把它挪到队尾，用来表达「最近选过」
            val n = (m.remove(word) ?: 0) + 1
            m[word] = n
        }
        scheduleSave()
    }

    /** 该编码下用户选过的词：次数多的在前，同次数最近选的在前，最多 [limit] 条。 */
    fun picks(schema: String, code: String, limit: Int = 6): List<String> {
        if (code.isBlank() || limit <= 0) return emptyList()
        synchronized(lock) {
            val m = cache[keyOf(schema, code)] ?: return emptyList()
            if (m.isEmpty()) return emptyList()
            if (m.size == 1) return listOf(m.keys.first())
            // 直接维护前 limit 个最优词（次数降序，同次数按最近插入优先），避免 reversed+全量排序+map 多轮分配
            val cap = minOf(limit, m.size)
            val bestWords = arrayOfNulls<String>(cap)
            val bestCounts = IntArray(cap)
            var size = 0
            for ((word, count) in m) {
                var pos = size
                while (pos > 0 && count >= bestCounts[pos - 1]) {
                    if (pos < cap) {
                        bestWords[pos] = bestWords[pos - 1]
                        bestCounts[pos] = bestCounts[pos - 1]
                    }
                    pos--
                }
                if (pos < cap) {
                    bestWords[pos] = word
                    bestCounts[pos] = count
                    if (size < cap) size++
                }
            }
            return List(size) { bestWords[it]!! }
        }
    }

    // region 候选屏蔽（长按候选「不再推荐」）

    /** schema|code -> 被屏蔽的词。和选择记忆分开存，用户清空学习记录时不至于连屏蔽一起忘了。 */
    private val blocked = HashMap<String, MutableSet<String>>()
    private var blockedGen = 0L
    private var pendingBlockedSave: ScheduledFuture<*>? = null

    private fun loadBlockedLocked() {
        blocked.clear()
        runCatching {
            val obj = JSONObject(sp.getString("blocked", "{}") ?: "{}")
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val arr = obj.optJSONArray(key) ?: continue
                val set = LinkedHashSet<String>()
                for (i in 0 until arr.length()) set.add(arr.optString(i))
                if (set.isNotEmpty()) blocked[key] = set
            }
        }
    }

    private fun scheduleBlockedSave() {
        synchronized(lock) {
            if (!::sp.isInitialized) return
            val gen = ++blockedGen
            pendingBlockedSave?.cancel(false)
            pendingBlockedSave = SAVER.schedule({ flushBlocked(gen) }, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun flushBlocked(gen: Long) {
        val snapshot = synchronized(lock) {
            if (!::sp.isInitialized || gen != blockedGen) return
            blocked.mapValues { LinkedHashSet(it.value) }
        }
        runCatching {
            val obj = JSONObject()
            snapshot.forEach { (key, set) ->
                val arr = JSONArray()
                set.forEach { arr.put(it) }
                obj.put(key, arr)
            }
            val encoded = obj.toString()
            synchronized(writeLock) {
                val currentGen = synchronized(lock) {
                    if (!::sp.isInitialized) return
                    blockedGen
                }
                if (gen != currentGen) return
                sp.edit().putString("blocked", encoded).apply()
            }
        }
    }

    /** 这个词在这个编码下被用户长按删掉过：候选里不再出现。 */
    fun isBlocked(schema: String, code: String, word: String): Boolean {
        if (code.isBlank() || word.isBlank()) return false
        synchronized(lock) {
            return blocked[keyOf(schema, code)]?.contains(word) == true
        }
    }

    /**
     * 长按候选「不再推荐」：把这个词从该编码下屏蔽掉，同时清掉它的选择次数，
     * 否则下次排序又会把它顶到第一。
     */
    fun block(schema: String, code: String, word: String) {
        if (code.isBlank() || word.isBlank()) return
        val key = keyOf(schema, code)
        synchronized(lock) {
            blocked.getOrPut(key) { LinkedHashSet() }.add(word)
            cache[key]?.remove(word)
        }
        scheduleBlockedSave()
        scheduleSave()
    }
}
