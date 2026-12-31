package com.aiime.keyboard.ai

import org.json.JSONArray
import org.json.JSONObject

/** 一行 SSE 数据被消费后的结果：跳过 / 有新内容 / 流结束。 */
internal enum class SseStep { SKIP, DELTA, DONE }

/** 规避 Android AOSP JSONObject.optString 对 JSON null 返回字面量 "null" 的坑。 */
internal fun optText(obj: JSONObject?, key: String, fallback: String = ""): String {
    if (obj == null || obj.isNull(key)) return fallback
    val value = obj.opt(key)
    return if (value == null || value === JSONObject.NULL) fallback else value.toString()
}

/** 规避 Android AOSP JSONArray.optString 对 JSON null 返回字面量 "null" 的坑。 */
internal fun optText(arr: JSONArray?, index: Int, fallback: String = ""): String {
    if (arr == null || index !in 0 until arr.length() || arr.isNull(index)) return fallback
    val value = arr.opt(index)
    return if (value == null || value === JSONObject.NULL) fallback else value.toString()
}

/**
 * 「先想后答」输出切分：把「思考：… 答案：…」拆成（思考, 正文）。
 * 流式帧可能把「答案：」拆到两帧里，所以只在累积后的完整文本上判断。
 */
internal object InlineThink {

    internal const val SEP_FULL = "答案："
    internal const val SEP_HALF = "答案:"
    internal val ANSWER_SEPS = arrayOf(SEP_FULL, SEP_HALF)
    private val HEAD_PREFIXES = arrayOf("思考：", "思考:", "思路：", "思路:", "思考过程：")

    internal fun cleanHead(rawHead: String): String {
        var head = rawHead.trim()
        for (p in HEAD_PREFIXES) head = head.removePrefix(p).trim()
        return head
    }

    internal fun cleanBody(rawBody: String): String {
        var body = rawBody
        for (p in HEAD_PREFIXES) {
            if (body.startsWith(p)) body = body.removePrefix(p).trimStart()
        }
        return body
    }

    fun split(raw: String): Pair<String, String> {
        for (sep in ANSWER_SEPS) {
            val i = raw.indexOf(sep)
            if (i >= 0) {
                return cleanHead(raw.substring(0, i)) to raw.substring(i + sep.length).trimStart()
            }
        }
        // 兜底：模型没按格式给「答案：」，那整段就是正文，顺手去掉残留的前缀
        return "" to cleanBody(raw)
    }
}

/**
 * OpenAI 兼容 SSE 流的增量解码器：逐行喂进去，累积出「思考全文 + 正文全文」。
 *
 * 抽出来的原因：这段是纯字符串/JSON 处理，却藏在 HTTP 连接里，一旦回归只能靠真机连网复现。
 * 现在可以按帧喂构造数据，覆盖 reasoning/reasoning_content 别名、坏帧、分隔符跨帧这些情况。
 *
 * @param inlineThink true 时模型走「先想后答」提示词，思考与正文要从同一段文本里切开
 */
internal class StreamReader(private val inlineThink: Boolean) {

    private val think = StringBuilder()
    private val content = StringBuilder()

    // inlineThink 增量切分缓存：每帧最多计算一次，且分隔符只扫描新增区间
    private var splitDirty = false
    private var cachedThink = ""
    private var cachedContent = ""
    private var fullSepIdx = -1
    private var halfSepIdx = -1
    private var headSepIdx = -1
    private var contentOffset = -1
    private var scannedLen = 0

    private fun ensureSplit() {
        if (!splitDirty) return
        splitDirty = false
        val sepIdx = if (fullSepIdx >= 0) fullSepIdx else halfSepIdx
        if (sepIdx >= 0) {
            val sepLen = if (fullSepIdx >= 0) InlineThink.SEP_FULL.length else InlineThink.SEP_HALF.length
            if (headSepIdx != sepIdx) {
                headSepIdx = sepIdx
                cachedThink = InlineThink.cleanHead(content.substring(0, sepIdx))
                contentOffset = -1
            }
            if (contentOffset < 0) {
                var pos = sepIdx + sepLen
                while (pos < content.length && content[pos].isWhitespace()) pos++
                if (pos < content.length) contentOffset = pos
                cachedContent = if (contentOffset >= 0) content.substring(contentOffset) else ""
            } else {
                cachedContent = content.substring(contentOffset)
            }
        } else {
            cachedThink = ""
            cachedContent = InlineThink.cleanBody(content.toString())
        }
    }

    /** 一次取出（思考全文, 正文全文），避免流式回调里重复切分。 */
    fun snapshot(): Pair<String, String> = if (inlineThink) {
        ensureSplit()
        cachedThink to cachedContent
    } else {
        think.toString() to content.toString()
    }

    /** 思考全文（inlineThink 时是从正文里切出来的那一段） */
    fun thinking(): String = if (inlineThink) {
        ensureSplit()
        cachedThink
    } else {
        think.toString()
    }

    /** 正文全文（已切掉思考部分） */
    fun content(): String = if (inlineThink) {
        ensureSplit()
        cachedContent
    } else {
        content.toString()
    }

    /** 最终答案：正文去首尾空白，供调用方判空 */
    fun answer(): String = content().trim()

    /**
     * 消费一行 SSE。
     * 非 data: 行、空 delta、坏 JSON 都返回 [SseStep.SKIP]——流里这类噪声很常见，不能让它们中断输出。
     */
    fun feed(line: String): SseStep {
        if (!line.startsWith("data:")) return SseStep.SKIP
        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") return SseStep.DONE
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return SseStep.SKIP
        val delta = json.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("delta") ?: return SseStep.SKIP
        val r = optText(delta, "reasoning_content").ifEmpty {
            // OpenRouter / 部分中转用 reasoning 而不是 reasoning_content
            optText(delta, "reasoning")
        }
        val c = optText(delta, "content")
        var changed = false
        if (r.isNotEmpty()) {
            think.append(r)
            changed = true
        }
        if (c.isNotEmpty()) {
            content.append(c)
            if (inlineThink) {
                val start = (scannedLen - (MAX_SEP_LEN - 1)).coerceAtLeast(0)
                if (fullSepIdx < 0) {
                    val f = content.indexOf(InlineThink.SEP_FULL, start)
                    if (f >= 0) fullSepIdx = f
                }
                if (fullSepIdx < 0 && halfSepIdx < 0) {
                    val h = content.indexOf(InlineThink.SEP_HALF, start)
                    if (h >= 0) halfSepIdx = h
                }
                scannedLen = content.length
                splitDirty = true
            }
            changed = true
        }
        return if (changed) SseStep.DELTA else SseStep.SKIP
    }

    private companion object {
        val MAX_SEP_LEN = InlineThink.ANSWER_SEPS.maxOf { it.length }
    }
}
