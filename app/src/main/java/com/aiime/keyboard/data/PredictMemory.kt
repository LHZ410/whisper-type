package com.aiime.keyboard.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 记忆用户的联想选择习惯。
 *
 * 用户点某个联想候选上屏后，记录「前文 key → 选中的词 → 次数」。
 * 下次同一前文联想时，用户选过的词排到最前面（次数越多越靠前）。
 *
 * 用 JSON 存到 SharedPreferences，限制总量防止无限膨胀。
 */
object PredictMemory {

    private const val MAX_KEYS = 2000      // 最多记忆多少个前文 key
    private const val MAX_PER_KEY = 8      // 每个 key 最多记几个词
    private const val SAVE_DEBOUNCE_MS = 2000L

    private lateinit var sp: SharedPreferences

    /** 落盘线程：JSON 序列化不占主线程，并做防抖合并 */
    private val SAVER = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "predict-memory-save").apply { isDaemon = true }
    }

    // key -> 词 -> 次数
    private val cache = HashMap<String, MutableMap<String, Int>>()

    /** 保护 [cache] 与调度状态的锁；严禁在持 lock 时获取 writeLock */
    private val lock = Any()

    /** 串行化磁盘写入，保证 importRaw 不会被排队中的旧落盘任务覆盖（锁序：writeLock -> lock） */
    private val writeLock = Any()

    private var saveGen = 0L
    private var pendingSave: ScheduledFuture<*>? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (::sp.isInitialized) return
            sp = SecurePrefs.openWithFallback(
                context, "aiime_predict_memory_enc", "aiime_predict_memory"
            )
            loadLocked()
        }
    }

    private fun parseMemory(raw: String): HashMap<String, MutableMap<String, Int>> {
        val text = raw.trim().ifBlank { "{}" }
        val obj = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("联想记忆 JSON 格式无效", e)
        }
        val parsed = HashMap<String, MutableMap<String, Int>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val inner = obj.optJSONObject(key) ?: continue
            val m = HashMap<String, Int>()
            val innerKeys = inner.keys()
            while (innerKeys.hasNext()) {
                val w = innerKeys.next()
                m[w] = inner.optInt(w)
            }
            if (m.isNotEmpty()) parsed[key] = m
        }
        return parsed
    }

    private fun buildMemoryJson(snapshot: Map<String, Map<String, Int>>): String {
        val obj = JSONObject()
        val sortedKeys = snapshot.entries
            .sortedByDescending { it.value.values.sum() }
            .take(MAX_KEYS)
        for ((key, m) in sortedKeys) {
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
            cache.mapValues { HashMap(it.value) }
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
            pendingSave = SAVER.schedule({ flush(gen) }, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun flush(gen: Long) {
        // 快照交给落盘线程：主线程上屏那一帧不做任何 O(n) 遍历
        val snapshot = synchronized(lock) {
            if (!::sp.isInitialized || gen != saveGen) return
            cache.mapValues { HashMap(it.value) }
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

    /** 记录一次选择：前文 [prefix] 后选了 [word]。 */
    fun record(prefix: String, word: String) {
        if (prefix.isBlank() || word.isBlank()) return
        synchronized(lock) {
            val m = cache.getOrPut(prefix) { HashMap() }
            m[word] = (m[word] ?: 0) + 1
        }
        scheduleSave()
    }

    /**
     * 用户最常用的词（跨所有前文统计），给语音识别当热词用。
     * 自己常打的词就是最该被准确识别的词，比通用词表更有针对性。
     *
     * [minCount] 用来过滤只打过一次的偶发词：热词纠错会改字，
     * 只出现一次的词拿来改反而容易改错，默认只要 1 次（给在线 ASR 当提示词用），
     * 本地纠错那边会传 2。
     */
    fun hotWords(limit: Int = 30, minCount: Int = 1): List<String> {
        val counter = HashMap<String, Int>()
        synchronized(lock) {
            if (cache.isEmpty()) return emptyList()
            cache.values.forEach { m ->
                m.forEach { (raw, count) ->
                    // 联想词可能带前导空格（用户打字时常先敲空格），热词要去掉
                    val word = raw.trim()
                    if (word.length in 2..8) counter[word] = (counter[word] ?: 0) + count
                }
            }
        }
        return counter.entries
            .filter { it.value >= minCount }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    /**
     * 返回 [prefix] 下用户选过的词（按选择次数降序），最多 [limit] 条。
     * 供 PredictEngine 把用户习惯排在联想候选最前面。
     */
    fun topPicks(prefix: String, limit: Int = 4): List<String> {
        if (limit <= 0) return emptyList()
        synchronized(lock) {
            val m = cache[prefix] ?: return emptyList()
            if (m.isEmpty()) return emptyList()
            return m.entries.sortedByDescending { it.value }.take(limit).map { it.key }
        }
    }
}
