package com.yolotouchhelp.aimbot.ai

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Talks to DeepSeek with the user's own API key: the balance of the account that key belongs to, and
 * the chat completions endpoint. Nothing is sent anywhere else, and the key only ever leaves the
 * phone for api.deepseek.com.
 */
object DeepSeekClient {

    private const val BASE = "https://api.deepseek.com"
    private const val MODEL = "deepseek-chat"

    /** A failure worth showing to the user: the API's own message when it gave one. */
    class ApiError(message: String) : Exception(message)

    /** What the account can still spend, as DeepSeek reports it. */
    data class Balance(
        val available: Boolean,
        val currency: String,
        val total: String,
        val granted: String,
        val toppedUp: String,
    )

    fun balance(apiKey: String): Balance {
        val json = JSONObject(request("$BASE/user/balance", apiKey, null))
        val infos = json.optJSONArray("balance_infos")
        val first = if (infos != null && infos.length() > 0) infos.getJSONObject(0) else JSONObject()
        fun text(key: String, fallback: String) = first.optString(key).takeIf { it.isNotBlank() } ?: fallback
        return Balance(
            available = json.optBoolean("is_available", false),
            currency = text("currency", "CNY"),
            total = text("total_balance", "-"),
            granted = text("granted_balance", "-"),
            toppedUp = text("topped_up_balance", "-"),
        )
    }

    /** One answer to the conversation so far. Each pair is a role ("user" or "assistant") and its text. */
    fun chat(apiKey: String, history: List<Pair<String, String>>): String {
        val messages = JSONArray()
        history.forEach { (role, content) ->
            messages.put(JSONObject().put("role", role).put("content", content))
        }
        val payload = JSONObject()
            .put("model", MODEL)
            .put("messages", messages)
            .put("stream", false)
        val json = JSONObject(request("$BASE/chat/completions", apiKey, payload.toString()))
        val answer = json.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
        if (answer.isBlank()) {
            throw ApiError("DeepSeek 返回了空回复")
        }
        return answer
    }

    private fun request(url: String, apiKey: String, payload: String?): String {
        val text = kotlin.runCatching { httpRequest(url, apiKey, payload) }
            .getOrElse { error ->
                throw ApiError(
                    when (error) {
                        is ApiError -> error.message ?: "请求失败"
                        else -> "网络错误：${error.message ?: error.javaClass.simpleName}"
                    },
                )
            }
        return text
    }

    private fun httpRequest(url: String, apiKey: String, payload: String?): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = if (payload == null) "GET" else "POST"
            connectTimeout = 20_000
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Accept", "application/json")
            if (payload != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (payload != null) {
                connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            if (code !in 200..299) {
                throw ApiError(messageOf(body, code))
            }
            return body
        } finally {
            connection.disconnect()
        }
    }

    private fun messageOf(body: String, code: Int): String {
        val fromApi = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")
        }.getOrNull()
        return fromApi?.takeIf { it.isNotBlank() } ?: "HTTP $code"
    }
}
