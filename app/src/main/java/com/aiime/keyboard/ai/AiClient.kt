package com.aiime.keyboard.ai

import com.aiime.keyboard.BuildConfig
import com.aiime.keyboard.Diag
import com.aiime.keyboard.data.AccountInfo
import com.aiime.keyboard.data.Provider
import com.aiime.keyboard.data.ProviderType
import com.aiime.keyboard.data.UsageStats
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

class AiException(message: String) : Exception(message)

/**
 * 极薄的 OpenAI 兼容 HTTP 客户端，不引第三方网络库。
 * 三家都是 /chat/completions，账号信息则按各家能力走。
 */
object AiClient {

    private const val TIMEOUT_CONNECT = 12_000
    private const val TIMEOUT_READ = 60_000
    private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024

    fun chat(
        provider: Provider,
        system: String,
        user: String,
        maxTokens: Int = 600,
        temperature: Double = 0.75,
        readTimeoutMs: Int = TIMEOUT_READ
    ): String {
        val body = JSONObject().apply {
            put("model", provider.model)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", system))
                put(JSONObject().put("role", "user").put("content", user))
            })
            put("temperature", temperature)
            put("max_tokens", maxTokens)
            put("stream", false)
            reasoningJson(provider, provider.model, thinking = false)?.let { extra ->
                extra.keys().forEach { k -> put(k, extra.get(k)) }
            }
        }
        val payload = body.toString()
        val raw = post(
            provider.baseUrl.trimEnd('/') + "/chat/completions",
            provider.apiKey,
            payload,
            readTimeoutMs
        )
        if (BuildConfig.DEBUG) {
            Diag.d(
                "chat: model=${provider.model} thinking=${if (supportsNativeThinking(provider, provider.model)) "off" else "n/a"}" +
                    " bodyLen=${payload.length}"
            )
        }
        val json = runCatching { JSONObject(raw) }.getOrElse { throw AiException("返回内容不是 JSON") }
        val choices = json.optJSONArray("choices")
            ?: throw AiException(optText(json.optJSONObject("error"), "message").ifBlank { "返回格式异常" })
        if (choices.length() == 0) throw AiException("模型没有返回内容")
        val content = optText(choices.optJSONObject(0)?.optJSONObject("message"), "content")
        if (content.isBlank()) throw AiException("模型返回为空")
        UsageStats.record(provider.id)
        return content
    }

    /**
     * 是否是会先输出「思考过程」的推理模型。
     * Qwen3 / GLM-4.5+ / DeepSeek-R1 这类：默认会先吐几百字内心戏再给答案，
     * 实测 Qwen3-8B 从 1.2 秒拖到 22 秒。输入法要的是秒回，必须关掉。
     *
     * UI 也要用它判断「这个模型到底有没有思考过程可看」，所以是 public。
     */
    fun isThinkingModel(model: String): Boolean {
        val m = model.lowercase()
        return m.contains("qwen3") || m.contains("qwen4") ||
            m.contains("glm-4.5") || m.contains("glm-4.6") || m.contains("glm-5") ||
            m.contains("deepseek-r1") || m.contains("mimo") || m.contains("hy4") ||
            m.contains("muse-glimmer") || m.contains("reasoner") || m.contains("thinking")
    }

    /** AMD 预置和手填 AMD 地址都走同一套参数适配，避免用户改成自定义后失效。 */
    internal fun isAmd(provider: Provider): Boolean =
        provider.type == ProviderType.AMD ||
            provider.baseUrl.contains("developer.amd.com.cn/radeon", ignoreCase = true)

    /**
     * 模型本身是否支持原生思考开关。AMD 的 DeepSeek-V4 / Gemma / MiniCPM-V
     * 默认不思考，但显式传参后可以真正打开，不必再走提示词版「先想后答」。
     */
    internal fun supportsNativeThinking(provider: Provider, model: String): Boolean {
        if (isThinkingModel(model)) return true
        if (!isAmd(provider)) return false
        val m = model.lowercase()
        return m.contains("deepseek-v4") || m.contains("gemma-4") ||
            m.contains("minicpm-v") || m.contains("rocm-handbook")
    }

    /**
     * 按服务商生成思考开关参数；null 表示不传，交给服务端默认。
     *
     * AMD Token Factory 的网关会丢弃顶层 enable_thinking，必须用 reasoning_effort：
     * - 关闭：多数模型用 none；GLM-5.3 / Qwen3.8-27B 不接受 none，MiMo / Muse
     *   传 none 也关不掉，这几类退到 low，至少把思考压到最短。
     * - 打开：medium 是 AMD 目录里各模型都接受的档位；low 会让 Hy4.1 报 400，
     *   high 会让 Qwen3.8-27B 报 400，xhigh 会让 GLM-5.3 报 422。
     * - MiniCPM-V / Gemma-4 是例外，用 chat_template_kwargs.enable_thinking。
     */
    internal fun reasoningJson(provider: Provider, model: String, thinking: Boolean): JSONObject? {
        if (isAmd(provider)) {
            val m = model.lowercase()
            return when {
                m.contains("minicpm-v") || m.contains("gemma-4") -> JSONObject().put(
                    "chat_template_kwargs",
                    JSONObject().put("enable_thinking", thinking)
                )
                // MiniCPM5-2B 不返回分离思考内容，reasoning_effort 对它不适用。
                m.contains("minicpm5") -> null
                thinking -> JSONObject().put("reasoning_effort", "medium")
                m.contains("glm-5") || m.contains("qwen3.8-27b") ||
                    m.contains("mimo") || m.contains("muse-glimmer") ->
                    JSONObject().put("reasoning_effort", "low")
                supportsNativeThinking(provider, model) ->
                    JSONObject().put("reasoning_effort", "none")
                else -> null
            }
        }
        if (!isThinkingModel(model)) return null
        val host = provider.baseUrl.lowercase()
        return when {
            // 智谱：GLM-4.5 起用 thinking.type
            host.contains("bigmodel") -> JSONObject().put(
                "thinking", JSONObject().put("type", if (thinking) "enabled" else "disabled")
            )
            host.contains("siliconflow") || host.contains("dashscope") ->
                JSONObject().put("enable_thinking", thinking)
            // 其他 OpenAI 兼容实现关思考常用 enable_thinking；打开时不乱传未知字段，
            // DeepSeek 官方 reasoner、vLLM / Ollama 等默认就吐 reasoning_content。
            !thinking -> JSONObject().put("enable_thinking", false)
            else -> null
        }
    }

    /** 非推理模型走「先想后答」时的格式要求，只加一次请求，不额外发第二次 */
    private const val INLINE_THINK_RULE =
        "输出格式要求：先在「思考：」后面用一到两句话写出你的解题思路（不超过 60 字，不要复述问题），" +
            "然后另起一行，用「答案：」引出给用户的最终回答。"

    /**
     * 流式对话：边收边回调，让用户看到「正在写」而不是干等。
     *
     * 思考过程有两条路，对外都是同一个 (思考, 正文) 回调：
     * - 推理模型（qwen3 / glm-4.5 / r1…）：thinking=true 时保留服务端推来的 reasoning_content；
     * - 普通模型（glm-4-flash、deepseek-chat 这类根本没有内心戏）：thinking=true 时改用
     *   「先想后答」提示词，一次请求里让模型先写思路再写答案，本地按「答案：」切开。
     *   所以任何模型点开开关都能看到思考区，而不是一片空白。
     *
     * @param thinking true 时展示思考过程；false 时推理模型关闭思考，直接出正文
     * @param turns    多轮对话历史（见 [AiMemory]），按时间顺序，最后一条应是本轮提问
     * @param onDelta  (思考全文, 正文全文)，在 IO 线程回调，调用方自行切主线程
     * @return 最终正文
     */
    fun streamChat(
        provider: Provider,
        system: String,
        turns: List<AiTurn>,
        maxTokens: Int = 500,
        temperature: Double = 0.6,
        thinking: Boolean = false,
        imageModel: String = "",
        readTimeoutMs: Int = TIMEOUT_READ,
        isCancelled: () -> Boolean = { false },
        onDelta: (thinkingSoFar: String, contentSoFar: String) -> Unit
    ): String {
        // 带图片时改用视觉模型：同一个 Key/Base URL，只是模型 ID 不同
        val model = imageModel.ifBlank { provider.model }
        val nativeThink = supportsNativeThinking(provider, model)
        val inlineThink = thinking && !nativeThink
        val sys = if (inlineThink) "$system\n\n$INLINE_THINK_RULE" else system
        val limit = if (inlineThink) maxTokens + 200 else maxTokens
        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sys))
                turns.forEach { t -> put(t.toMessageJson()) }
            })
            put("temperature", temperature)
            put("max_tokens", limit)
            put("stream", true)
            reasoningJson(provider, model, thinking)?.let { extra ->
                extra.keys().forEach { k -> put(k, extra.get(k)) }
            }
        }
        val url = provider.baseUrl.trimEnd('/') + "/chat/completions"
        if (BuildConfig.DEBUG) {
            Diag.d(
                "chat stream: model=$model thinking=$thinking native=$nativeThink " +
                    "inline=$inlineThink turns=${turns.size} images=${turns.sumOf { it.images.size }}"
            )
        }
        val checkCancelled = {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                throw CancellationException("请求已取消")
            }
        }
        checkCancelled()
        val conn = openHttpConnection(url)
        var shouldDisconnect = true
        try {
            configureConnection(
                conn = conn,
                method = "POST",
                apiKey = provider.apiKey,
                accept = "text/event-stream",
                readTimeoutMs = readTimeoutMs,
                body = body.toString()
            )
            checkCancelled()

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = readAll(conn.errorStream, throwOnOverflow = false)
                throw AiException(friendly(code, err, conn.getHeaderField("Retry-After")))
            }

            val decoder = StreamReader(inlineThink)
            var reachedEof = false
            BufferedReader(conn.inputStream.reader(Charsets.UTF_8)).use { reader ->
                while (true) {
                    checkCancelled()
                    val line = reader.readLine()
                    if (line == null) {
                        reachedEof = true
                        break
                    }
                    when (decoder.feed(line)) {
                        SseStep.DONE -> break
                        SseStep.DELTA -> {
                            val (thinkingText, contentText) = decoder.snapshot()
                            onDelta(thinkingText, contentText)
                        }
                        SseStep.SKIP -> Unit
                    }
                }
            }
            if (reachedEof) shouldDisconnect = false
            val answer = decoder.answer()
            if (answer.isBlank()) throw AiException("模型返回为空")
            UsageStats.record(provider.id)
            return answer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw mapNetworkError(e)
        } finally {
            if (shouldDisconnect) conn.disconnect()
        }
    }

    /** 单轮流式对话（无历史）：一次性、无上下文的场景用这个。 */
    fun streamChat(
        provider: Provider,
        system: String,
        user: String,
        maxTokens: Int = 500,
        temperature: Double = 0.6,
        thinking: Boolean = false,
        imageModel: String = "",
        readTimeoutMs: Int = TIMEOUT_READ,
        isCancelled: () -> Boolean = { false },
        onDelta: (thinkingSoFar: String, contentSoFar: String) -> Unit
    ): String = streamChat(
        provider, system, listOf(AiTurn("user", user)),
        maxTokens, temperature, thinking, imageModel, readTimeoutMs, isCancelled, onDelta
    )

    /**
     * 图片提问用哪个模型。优先用户设置；否则按服务商推断一个免费/常见的视觉模型。
     * 模型名本身已是视觉模型（qwen-vl / gpt-4o / gemini …）时直接用，不额外换。
     */
    fun visionModel(provider: Provider, configured: String = ""): String {
        if (configured.isNotBlank()) return configured.trim()
        val model = provider.model.lowercase(Locale.ROOT)
        if (listOf("vl", "vision", "4v", "4o", "gemini", "step-1v", "deepseek-v4.1", "mimo", "minicpm-v", "gemma-4")
                .any { model.contains(it) }) {
            return provider.model
        }
        val host = provider.baseUrl.lowercase(Locale.ROOT)
        return when {
            isAmd(provider) -> "DeepSeek-V4.1-Flash"
            host.contains("bigmodel") -> "glm-4v-flash"
            host.contains("dashscope") -> "qwen-vl-max-latest"
            host.contains("api.openai.com") -> "gpt-4o-mini"
            host.contains("generativelanguage") -> "gemini-2.0-flash"
            else -> provider.model
        }
    }

    /**
     * OpenAI 兼容协议的多模态 content：文本 + 若干 image_url。
     * 纯文字轮次仍发字符串，保证不破坏现有的纯文本服务商。
     */
    private fun AiTurn.toMessageJson(): JSONObject = JSONObject()
        .put("role", role)
        .put("content", if (images.isEmpty()) {
            content
        } else {
            JSONArray().apply {
                put(JSONObject().put("type", "text").put("text", content))
                images.forEach { url ->
                    put(JSONObject().put("type", "image_url")
                        .put("image_url", JSONObject().put("url", url)))
                }
            }
        })

    fun testConnection(provider: Provider): String {
        val reply = chat(provider, "只回复 pong", "ping", maxTokens = 12, temperature = 0.0)
        return reply.trim().take(40).ifBlank { "pong" }
    }

    /**
     * 账号信息：能查余额的走远端（DeepSeek），其余返回本地调用统计。
     * 自定义中转站若在 /user/balance 或 /me 返回 username / balance 字段也会被识别。
     */
    fun fetchAccount(provider: Provider): AccountInfo {
        if (provider.apiKey.isBlank() && !provider.type.keyOptional) {
            return AccountInfo(provider.id, note = "未填写 API Key")
        }
        val paths = when {
            provider.type.balancePath != null -> listOf(provider.type.balancePath)
            provider.type == ProviderType.CUSTOM -> listOf("/me")
            else -> emptyList()
        }
        var lastError: String? = null
        for (path in paths) {
            val url = provider.baseUrl.trimEnd('/') + path
            val result = runCatching { get(url, provider.apiKey) }
            result.onSuccess { body ->
                parseAccount(provider, body)?.let { return it }
            }.onFailure { e ->
                lastError = e.message
            }
        }
        return AccountInfo(
            provider.id,
            balanceText = null,
            remote = false,
            note = if (paths.isEmpty()) "该服务未开放余额接口，显示本地调用统计" else lastError
        )
    }

    internal fun parseAccount(provider: Provider, body: String): AccountInfo? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val user = listOf("username", "name", "email", "nickname", "display_name", "displayName")
            .firstNotNullOfOrNull { key -> optText(json, key).takeIf { it.isNotBlank() } }

        val balance = parseBalance(json)
        if (user == null && balance == null) return null
        val amdRemaining = json.optDouble("daily_cost_remaining_usd", Double.NaN)
        val note = when {
            !amdRemaining.isNaN() && amdRemaining <= 0.0 -> "今日额度已用完，北京时间 0 点重置"
            json.has("rpm_limit") -> "限流 ${json.optInt("rpm_limit")} 次/分钟"
            json.has("is_available") && !json.optBoolean("is_available", true) -> "余额不足"
            else -> null
        }
        return AccountInfo(
            providerId = provider.id,
            userName = user,
            balanceText = balance,
            remote = true,
            note = note
        )
    }

    private fun parseBalance(json: JSONObject): String? {
        // AMD Token Factory: daily_cost_*_usd 字段名带 usd，实际单位是每日 pts，
        // 不是美元，也不是 GPU 积分。优先展示“剩余/上限”，避免误读成余额充值。
        if (json.has("daily_cost_remaining_usd")) {
            val remaining = json.optDouble("daily_cost_remaining_usd", Double.NaN)
            if (!remaining.isNaN()) {
                val limit = json.optDouble("daily_cost_limit_usd", Double.NaN)
                return if (!limit.isNaN() && limit > 0.0) {
                    "今日剩余 ${formatPoints(remaining)}/${formatPoints(limit)} pts"
                } else {
                    "今日剩余 ${formatPoints(remaining)} pts"
                }
            }
        }
        // DeepSeek: { is_available, balance_infos: [{ currency, total_balance }] }
        json.optJSONArray("balance_infos")?.let { arr ->
            val info = if (arr.length() > 0) arr.optJSONObject(0) else null
            if (info != null) {
                val currency = optText(info, "currency", "CNY").ifBlank { "CNY" }
                val value = optText(info, "total_balance").ifBlank {
                    optText(info, "topped_up_balance")
                }
                if (value.isNotBlank()) return formatMoney(currency, value)
            }
        }
        for (key in listOf("balance", "total_balance", "credits", "points", "quota", "remain", "remain_point")) {
            if (json.has(key) && !json.isNull(key)) {
                return json.opt(key)?.toString()
            }
        }
        return null
    }

    private fun formatPoints(value: Double): String =
        if (value == value.toLong().toDouble()) value.toLong().toString()
        else String.format(Locale.ROOT, "%.4f", value).trimEnd('0').trimEnd('.')

    private fun formatMoney(currency: String, value: String): String {
        val symbol = when (currency.uppercase(Locale.ROOT)) {
            "CNY", "RMB" -> "¥"
            "USD" -> "$"
            else -> "$currency "
        }
        val number = value.toDoubleOrNull()
        return if (number != null) symbol + String.format(Locale.ROOT, "%.2f", number) else symbol + value
    }

    private fun post(url: String, apiKey: String, body: String, readTimeoutMs: Int = TIMEOUT_READ): String =
        request(url, apiKey, "POST", body, readTimeoutMs)

    private fun get(url: String, apiKey: String, readTimeoutMs: Int = TIMEOUT_READ): String =
        request(url, apiKey, "GET", null, readTimeoutMs)

    private fun openHttpConnection(url: String): HttpURLConnection {
        val parsed = try {
            URL(url)
        } catch (e: Exception) {
            throw AiException("接口地址无效：$url")
        }
        val scheme = parsed.protocol.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw AiException("接口地址必须使用 http 或 https：$url")
        }
        return try {
            parsed.openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw AiException("接口地址无效：$url")
        }
    }

    private fun configureConnection(
        conn: HttpURLConnection,
        method: String,
        apiKey: String,
        accept: String,
        readTimeoutMs: Int,
        body: String?
    ) {
        conn.requestMethod = method
        conn.connectTimeout = TIMEOUT_CONNECT
        conn.readTimeout = readTimeoutMs
        if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.setRequestProperty("Accept", accept)
        conn.setRequestProperty("User-Agent", "AiIme/1.0 (Android)")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
    }

    private fun mapNetworkError(e: Exception): AiException = when (e) {
        is AiException -> e
        is SocketTimeoutException -> AiException("请求超时，请检查网络或接口地址")
        is UnknownHostException -> AiException("域名解析失败，请检查网络")
        is SSLException -> AiException("HTTPS 连接失败：${e.message ?: "证书错误"}")
        else -> AiException(e.message ?: "网络请求失败")
    }

    private fun request(
        url: String,
        apiKey: String,
        method: String,
        body: String?,
        readTimeoutMs: Int
    ): String {
        if (BuildConfig.DEBUG) Diag.d("$method $url")
        val conn = openHttpConnection(url)
        var shouldDisconnect = true
        try {
            configureConnection(conn, method, apiKey, "application/json", readTimeoutMs, body)
            val code = conn.responseCode
            val ok = code in 200..299
            val text = readAll(if (ok) conn.inputStream else conn.errorStream, throwOnOverflow = ok)
            if (!ok) {
                if (BuildConfig.DEBUG) Diag.d("HTTP $code ${text.take(300)}")
                throw AiException(friendly(code, text, conn.getHeaderField("Retry-After")))
            }
            shouldDisconnect = false
            if (BuildConfig.DEBUG) Diag.d("HTTP $code ${text.length} chars")
            return text
        } catch (e: Exception) {
            throw mapNetworkError(e)
        } finally {
            if (shouldDisconnect) conn.disconnect()
        }
    }

    private fun readAll(stream: InputStream?, throwOnOverflow: Boolean = true): String {
        if (stream == null) return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_RESPONSE_BYTES) {
                    if (throwOnOverflow) throw AiException("响应内容过大")
                    val remaining = MAX_RESPONSE_BYTES - (total - n)
                    if (remaining > 0) out.write(buf, 0, remaining)
                    break
                }
                out.write(buf, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    internal fun friendly(code: Int, body: String, retryAfter: String? = null): String {
        val detail = runCatching {
            val root = JSONObject(body)
            optText(root.optJSONObject("error"), "message")
                .ifBlank { optText(root.optJSONObject("detail"), "message") }
                .ifBlank { optText(root, "message") }
                .ifBlank { optText(root, "detail") }
        }.getOrDefault("")
        val suffix = if (detail.isBlank()) "" else "：$detail"
        val retry = retryAfter?.trim()?.takeIf { it.isNotBlank() }?.let {
            if (it.all(Char::isDigit)) "，约 $it 秒后再试" else "，Retry-After: $it"
        }.orEmpty()
        return when (code) {
            400 -> "请求参数有误$suffix"
            401, 403 -> "API Key 无效或无权限$suffix"
            402 -> "账户余额不足$suffix"
            404 -> "接口不存在，请检查 Base URL 是否需要带 /v1$suffix"
            429 -> "请求过于频繁$retry$suffix"
            in 500..599 -> "服务端异常（$code）$suffix"
            else -> "请求失败（$code）$suffix"
        }
    }
}
