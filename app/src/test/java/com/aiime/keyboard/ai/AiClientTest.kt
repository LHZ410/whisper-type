package com.aiime.keyboard.ai

import com.aiime.keyboard.data.Provider
import com.aiime.keyboard.data.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiClientTest {

    private val amd = Provider(type = ProviderType.AMD, apiKey = "rc-test")

    @Test
    fun `AMD默认模型关闭思考用reasoning_effort none`() {
        val json = AiClient.reasoningJson(amd, "DeepSeek-V4-Flash", thinking = false)
        assertEquals("none", json?.optString("reasoning_effort"))
        assertFalse(json?.has("enable_thinking") ?: true)
    }

    @Test
    fun `AMD不能完全关思考的模型退到low`() {
        listOf("GLM-5.3-Flash", "Qwen3.8-27B", "MiMo-V2.6-Flash", "Muse-Glimmer-1.5-30B")
            .forEach { model ->
                val json = AiClient.reasoningJson(amd, model, thinking = false)
                assertEquals(model, "low", json?.optString("reasoning_effort"))
            }
    }

    @Test
    fun `AMD打开思考统一用medium`() {
        listOf("DeepSeek-V4.1-Flash", "Qwen4-35B-A3B", "GLM-5.3-Flash", "Hy4.1-flash")
            .forEach { model ->
                val json = AiClient.reasoningJson(amd, model, thinking = true)
                assertEquals(model, "medium", json?.optString("reasoning_effort"))
            }
    }

    @Test
    fun `AMD的MiniCPM和Gemma用chat_template_kwargs`() {
        val off = AiClient.reasoningJson(amd, "MiniCPM-V-4.7-35B-A3B", thinking = false)
        assertFalse(off!!.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))

        val on = AiClient.reasoningJson(amd, "Gemma-4-31B-IT", thinking = true)
        assertTrue(on!!.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        assertNull(AiClient.reasoningJson(amd, "MiniCPM5-2B", thinking = false))
    }

    @Test
    fun `手填AMD地址也识别为AMD通道`() {
        val custom = Provider(
            type = ProviderType.CUSTOM,
            baseUrl = "https://developer.amd.com.cn/radeon/api/v1",
            model = "Qwen4-35B-A3B",
            apiKey = "rc-test"
        )
        assertTrue(AiClient.isAmd(custom))
        assertEquals(
            "none",
            AiClient.reasoningJson(custom, custom.model, thinking = false)
                ?.optString("reasoning_effort")
        )
    }

    @Test
    fun `AMD用量字段按pts展示而不是美元`() {
        val info = AiClient.parseAccount(
            amd,
            """{"rpm_limit":20,"daily_cost_limit_usd":1,"daily_cost_used_usd":0.1234,"daily_cost_remaining_usd":0.8766}"""
        )
        assertEquals("今日剩余 0.8766/1 pts", info?.balanceText)
        assertEquals("限流 20 次/分钟", info?.note)
    }

    @Test
    fun `429错误带Retry-After`() {
        val message = AiClient.friendly(
            429,
            """{"detail":{"message":"rate limit exceeded"}}""",
            "17"
        )
        assertTrue(message.contains("约 17 秒后再试"))
        assertTrue(message.contains("rate limit exceeded"))
    }
}
