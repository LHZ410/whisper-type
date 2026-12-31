package com.aiime.keyboard.ai

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 百度「手写文字识别」。
 * 文档：https://ai.baidu.com/ai-doc/OCR/hk3h7y2qq
 * AK/SK 换取 access_token（有效期 30 天，这里内存缓存）。
 */
object BaiduOcr {

    private const val TOKEN_URL = "https://aip.baidubce.com/oauth/2.0/token"
    private const val HANDWRITING_URL = "https://aip.baidubce.com/rest/2.0/ocr/v1/handwriting"

    private val tokenLock = Any()
    private var tokenKey: Pair<String, String>? = null
    private var token: String? = null
    private var tokenTime: Long = 0L

    private const val TOKEN_TTL_MS = 25L * 24 * 60 * 60 * 1000

    suspend fun recognize(ak: String, sk: String, bitmap: Bitmap): String = withContext(Dispatchers.IO) {
        require(ak.isNotBlank() && sk.isNotBlank()) { "未配置手写识别的 API Key" }
        val access = ensureToken(ak, sk)

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        val body = "image=" + URLEncoder.encode(b64, "UTF-8") +
            "&detect_direction=true"

        val encodedToken = URLEncoder.encode(access, "UTF-8")
        val json = post("$HANDWRITING_URL?access_token=$encodedToken", body)
        if (json.has("error_code")) {
            // token 失效时清缓存，让下次重新取
            if (json.optInt("error_code") in listOf(110, 111)) {
                synchronized(tokenLock) {
                    if (tokenKey == (ak to sk) && token == access) {
                        tokenKey = null
                        token = null
                        tokenTime = 0L
                    }
                }
            }
            throw IllegalStateException("识别失败：${optText(json, "error_msg")} (${json.optInt("error_code")})")
        }
        val results = json.optJSONArray("results") ?: return@withContext ""
        val sb = StringBuilder()
        for (i in 0 until results.length()) {
            sb.append(optText(results.optJSONObject(i), "words"))
        }
        sb.toString()
    }

    private fun ensureToken(ak: String, sk: String): String {
        val key = ak to sk
        synchronized(tokenLock) {
            val cached = token
            if (cached != null && tokenKey == key && System.currentTimeMillis() - tokenTime < TOKEN_TTL_MS) {
                return cached
            }
        }

        val encodedAk = URLEncoder.encode(ak, "UTF-8")
        val encodedSk = URLEncoder.encode(sk, "UTF-8")
        val url = "$TOKEN_URL?grant_type=client_credentials&client_id=$encodedAk&client_secret=$encodedSk"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val text = try {
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        } finally {
            conn.disconnect()
        }
        val json = runCatching { JSONObject(text) }
            .getOrElse { throw IllegalStateException("获取 token 失败") }
        if (json.has("error")) {
            throw IllegalStateException("获取 token 失败：${optText(json, "error_description")}")
        }
        val value = optText(json, "access_token")
        if (value.isBlank()) throw IllegalStateException("获取 token 失败")
        synchronized(tokenLock) {
            tokenKey = key
            token = value
            tokenTime = System.currentTimeMillis()
        }
        return value
    }

    private fun post(url: String, body: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            runCatching { JSONObject(text) }
                .getOrElse { throw IllegalStateException("识别失败（HTTP $code）") }
        } finally {
            conn.disconnect()
        }
    }
}
