package com.yolotouchhelp.aimbot.net

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 微验后台客户端：公告 + 版本更新。
 *
 * 加密方式按后台设置：RC4(hex + GBK)。公告接口直接用 app=APPID 明文提交；
 * 其余接口按「签名 + data 变量」方式提交（sign = md5(参数串 + APPKEY)，data = RC4(hex)）。
 */
object WeiyanClient {
    private const val TAG = "WeiyanClient"
    private const val TIMEOUT = 8000

    data class UpdateInfo(
        val version: String,
        val url: String,
        val log: String,
        val forced: Boolean
    )

    data class Notice(val text: String, val update: UpdateInfo?)

    /** 拉公告；若公告里带更新标记，也一并解析出来 */
    fun fetchNotice(): Notice? {
        return try {
            val body = post("/api/?id=${WeiyanConfig.NOTICE_API_ID}&app=${WeiyanConfig.APP_ID}", "app=${WeiyanConfig.APP_ID}")
            val json = parseDecrypted(body) ?: return null
            if (json.optInt("code", -1) != 200) return null
            val msg = json.optJSONObject("msg") ?: return null
            val raw = msg.optString("app_gg", "").trim()
            val (text, update) = splitUpdateMarker(raw)
            Notice(text, update)
        } catch (e: Exception) {
            Log.e(TAG, "公告获取失败: ${e.message}")
            null
        }
    }


    // -------------------------------------------------------------------------------------
    // V2 版本接口：POST {V2_HOST}{apitoken}，body = RC4(hex)("id=" + 调用ID)
    // 返回 msg.version / msg.updateshow / msg.updateurl / msg.updatemust
    // -------------------------------------------------------------------------------------
    fun fetchUpdateV2(): UpdateInfo? {
        if (WeiyanConfig.V2_API_TOKEN.isBlank() || WeiyanConfig.V2_UPDATE_CALL_ID.isBlank()) return null
        return try {
            // 按 V2 文档：body 直接就是加密后的串
            val body = rc4Hex("id=${WeiyanConfig.V2_UPDATE_CALL_ID}")
            val url = WeiyanConfig.V2_HOST + WeiyanConfig.V2_API_TOKEN
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT
                readTimeout = TIMEOUT
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("User-Agent", "DaFeiYu-Android")
            }
            val response = try {
                connection.outputStream.use { it.write(body.toByteArray()) }
                connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }
            val json = parseDecrypted(response) ?: return null
            if (json.optInt("code", -1) != 200) {
                Log.w(TAG, "V2 版本接口: ${json.optString("msg")}")
                return null
            }
            val msg = json.optJSONObject("msg") ?: return null
            val version = clean(msg.optString("version"))
            if (version.isBlank()) return null
            UpdateInfo(
                version = version,
                url = normalizeUrl(clean(msg.optString("updateurl"))),
                log = clean(msg.optString("updateshow")),
                forced = msg.optString("updatemust").equals("y", true)
            )
        } catch (e: Exception) {
            Log.e(TAG, "V2 版本获取失败: ${e.message}")
            null
        }
    }

    /** 拉版本信息；接口未配置或失败时返回 null */
    fun fetchUpdate(currentVersionCode: Long): UpdateInfo? {
        if (WeiyanConfig.UPDATE_API_ID.isBlank()) return null
        return try {
            val params = linkedMapOf(
                "app" to WeiyanConfig.APP_ID,
                "ver" to currentVersionCode.toString(),
                "t" to (System.currentTimeMillis() / 1000).toString()
            )
            val body = signedPost(WeiyanConfig.UPDATE_API_ID, params)
            val json = parseDecrypted(body) ?: return null
            if (json.optInt("code", -1) != 200) {
                Log.w(TAG, "版本接口返回 code=${json.optInt("code")} msg=${json.optString("msg")}")
                return null
            }
            val msg = json.optJSONObject("msg") ?: json
            val version = firstString(msg, "app_ver", "ver", "version", "app_version", "appVer")
            val url = firstString(msg, "app_url", "url", "down", "download", "appUrl")
            if (version.isBlank() || url.isBlank()) return null
            val log = firstString(msg, "app_log", "log", "content", "updlog", "appLog")
            val forced = firstBoolean(msg, "app_up", "force", "must", "appUp")
            UpdateInfo(version = version, url = url, log = log, forced = forced)
        } catch (e: Exception) {
            Log.e(TAG, "版本获取失败: ${e.message}")
            null
        }
    }

    // -------------------------------------------------------------------------------------
    // 公告里的更新标记（微验版本接口未配置时的备用通道）：
    // [update] 1.0.75 | https://下载地址 | 更新说明
    // -------------------------------------------------------------------------------------
    private fun splitUpdateMarker(raw: String): Pair<String, UpdateInfo?> {
        val lines = raw.split("\n").toMutableList()
        var update: UpdateInfo? = null
        val kept = mutableListOf<String>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[update]", ignoreCase = true)) {
                val rest = trimmed.removePrefix("[update]").trim().removePrefix("[UPDATE]").trim()
                val parts = rest.split("|").map { it.trim() }
                if (parts.size >= 2) {
                    update = UpdateInfo(
                        version = parts[0],
                        url = parts[1],
                        log = parts.getOrElse(2) { "" },
                        forced = true
                    )
                }
                continue
            }
            kept.add(line)
        }
        return kept.joinToString("\n").trim() to update
    }

    // -------------------------------------------------------------------------------------
    // 网络 + 加解密
    // -------------------------------------------------------------------------------------
    private fun signedPost(apiId: String, params: Map<String, String>): String {
        val sorted = params.entries.joinToString("&") { "${it.key}=${it.value}" }
        val sign = md5(sorted + WeiyanConfig.APP_KEY)
        val plain = "$sorted&sign=$sign"
        val data = rc4Hex(plain)
        return post("/api/?id=$apiId&app=${WeiyanConfig.APP_ID}", "&data=$data")
    }

    private fun post(path: String, body: String): String {
        val connection = (URL("http://${WeiyanConfig.HOST}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT
            readTimeout = TIMEOUT
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("User-Agent", "DaFeiYu-Android")
        }
        return try {
            connection.outputStream.use { it.write(body.toByteArray()) }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun parseDecrypted(body: String): JSONObject? {
        val text = body.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("{")) {
            // 出错时后台会直接返回明文 JSON
            return runCatching { JSONObject(text) }.getOrNull()
        }
        val plain = rc4Bytes(hexToBytes(text))
        val decoded = runCatching { String(plain, charset("GBK")) }
            .recoverCatching { String(plain, Charsets.UTF_8) }
            .getOrNull() ?: return null
        return runCatching { JSONObject(decoded.trim()) }.getOrNull()
    }

    private fun rc4Hex(plain: String): String = bytesToHex(rc4Bytes(plain.toByteArray(Charsets.UTF_8)))

    private fun rc4Bytes(data: ByteArray): ByteArray {
        val key = WeiyanConfig.RC4_KEY.toByteArray(Charsets.UTF_8)
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + key[i % key.size]) % 256
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (index in data.indices) {
            i = (i + 1) % 256
            j = (j + s[i]) % 256
            val t = s[i]; s[i] = s[j]; s[j] = t
            out[index] = (data[index].toInt() xor s[(s[i] + s[j]) % 256]).toByte()
        }
        return out
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val out = ByteArray(clean.length / 2)
        for (k in out.indices) {
            out[k] = ((Character.digit(clean[k * 2], 16) shl 4) + Character.digit(clean[k * 2 + 1], 16)).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val builder = StringBuilder(bytes.size * 2)
        for (b in bytes) builder.append(String.format("%02x", b.toInt() and 0xFF))
        return builder.toString()
    }

    private fun md5(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }

    /** 后台没填时会给 "0"，统一当成空 */
    private fun clean(value: String?): String {
        val text = value?.trim().orEmpty()
        return if (text == "0" || text.equals("null", true)) "" else text
    }

    /** 后台可能只填 www.xxx.com，补上协议头，否则系统找不到能打开的 App */
    private fun normalizeUrl(url: String): String {
        if (url.isBlank()) return ""
        if (url.startsWith("http://", true) || url.startsWith("https://", true)) return url
        return "https://$url"
    }

    private fun firstString(json: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = json.optString(key, "")
            if (value.isNotBlank() && value != "null") return value
        }
        return ""
    }

    private fun firstBoolean(json: JSONObject, vararg keys: String): Boolean {
        for (key in keys) {
            if (!json.has(key)) continue
            val value = json.optString(key, "")
            return value == "1" || value.equals("true", true)
        }
        return false
    }
}
