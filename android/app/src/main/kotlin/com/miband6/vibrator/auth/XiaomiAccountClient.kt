package com.miband6.vibrator.auth

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class XiaomiAuthException(message: String) : Exception(message)

/** 从小米云端设备列表解析出的已绑定设备。 */
data class CloudDevice(
    val name: String,
    val mac: String,
    val authKey: String,
)

/** 登录会话凭证（用于调用 Mi Fitness 云接口）。 */
data class XiaomiCredentials(
    var ssecurity: String = "",
    var serviceToken: String = "",
    var userId: String = "",
    var cUserId: String = "",
    var passToken: String = "",
    var deviceId: String = "",
    var nonce: Long = 0L,
    var location: String = "",
)

sealed class LoginStartResult {
    data class Success(val credentials: XiaomiCredentials) : LoginStartResult()
    data class Need2Fa(
        val notificationUrl: String,
        val deviceId: String,
        val credentials: XiaomiCredentials,
    ) : LoginStartResult()
}

/**
 * 小米账号登录与 Mi Fitness 云设备列表读取（Kotlin 移植自 huami_token + fetch_key.py）。
 * 二次验证由 App 内 WebView 完成：用户验证后 Cookie 中出现 serviceToken/cUserId，
 * 再通过 extension-pragma 响应头或 passToken 换取 ssecurity。
 */
class XiaomiAccountClient {

    /** 登录前两步；可能直接成功（无二次验证），也可能返回 Need2Fa。 */
    fun beginLogin(username: String, password: String): LoginStartResult {
        val deviceId = MiCrypto.generateDeviceId(username)

        // 1) GET serviceLogin 获取 _sign / qs / callback
        val step1Url = "https://account.xiaomi.com/pass/serviceLogin?" +
            encodeParams(linkedMapOf("_json" to "true", "sid" to SID, "_locale" to "en_US"))
        val r1 = httpRequest(
            "GET", step1Url, LOGIN_WEB_HEADERS,
            cookies = mapOf("userId" to username, "deviceId" to deviceId),
            followRedirects = true,
        )
        if (r1.status != 200) throw XiaomiAuthException("小米登录接口返回 HTTP ${r1.status}")
        val d1 = parseXiaomiJson(r1.body)
        val sign = d1.optString("_sign")
        val qs = d1.optString("qs")
        val callback = d1.optString("callback")
        if (sign.isBlank() || qs.isBlank() || callback.isBlank()) {
            throw XiaomiAuthException("小米登录接口缺少签名参数")
        }

        // 2) POST serviceLoginAuth2
        val passwordHash = MiCrypto.md5Hex(password).uppercase()
        val form = linkedMapOf(
            "qs" to qs,
            "callback" to callback,
            "_json" to "true",
            "_sign" to sign,
            "user" to username,
            "hash" to passwordHash,
            "sid" to SID,
            "_locale" to "en_US",
        )
        val r2 = httpRequest(
            "POST", "https://account.xiaomi.com/pass/serviceLoginAuth2", LOGIN_WEB_HEADERS,
            form = form,
            cookies = mapOf("deviceId" to deviceId),
            followRedirects = false,
        )
        if (r2.status != 200) throw XiaomiAuthException("小米登录认证请求失败 HTTP ${r2.status}")
        val d2 = parseXiaomiJson(r2.body)
        val code = optInt(d2, "code")
        if (code != 0) {
            val desc = d2.optString("description").ifBlank { d2.optString("code") }
            throw XiaomiAuthException("登录失败: $desc")
        }

        val creds = XiaomiCredentials(
            deviceId = deviceId,
            userId = d2.optString("userId"),
            cUserId = d2.optString("cUserId"),
            passToken = d2.optString("passToken"),
        )
        r2.cookies["passToken"]?.takeIf { it.isNotBlank() }?.let { creds.passToken = it }

        val ssecurity = d2.optString("ssecurity")
        val location = d2.optString("location")
        if (ssecurity.isNotBlank() && location.isNotBlank()) {
            creds.ssecurity = ssecurity
            creds.location = location
            creds.nonce = optLong(d2, "nonce")
            fetchServiceTokenAt(creds, location, r2.cookies.toMutableMap(), withClientSign = true)
            if (creds.serviceToken.isBlank()) throw XiaomiAuthException("未获取到 serviceToken")
            return LoginStartResult.Success(creds)
        }

        val notificationUrl = d2.optString("notificationUrl")
        if (notificationUrl.isNotBlank()) {
            return LoginStartResult.Need2Fa(notificationUrl, deviceId, creds)
        }
        throw XiaomiAuthException("未知登录响应")
    }

    /**
     * WebView 二次验证完成后调用：从 WebView Cookie 与可选的 extension-pragma / Auth2/end URL 中解析凭证。
     */
    fun complete2Fa(
        creds: XiaomiCredentials,
        webCookies: Map<String, String>,
        auth2EndUrl: String?,
        pragmaHeader: String?,
    ): XiaomiCredentials {
        val jar = LinkedHashMap<String, String>(webCookies)
        if (creds.deviceId.isNotBlank()) jar["deviceId"] = creds.deviceId
        applyCookies(creds, jar)

        // 方式一：JS 钩子捕获到的 extension-pragma 头
        if (creds.ssecurity.isBlank() && !pragmaHeader.isNullOrBlank()) {
            parsePragma(pragmaHeader)?.let { creds.ssecurity = it }
        }

        // 方式二：用 WebView Cookie 重放 Auth2/end 读取 extension-pragma 响应头
        if (creds.ssecurity.isBlank() && !auth2EndUrl.isNullOrBlank()) {
            try {
                var res = httpRequest("GET", auth2EndUrl, LOGIN_WEB_HEADERS, cookies = jar, followRedirects = false)
                if (res.status == 200 && res.body.contains("Xiaomi Account - Tips")) {
                    res = httpRequest("GET", auth2EndUrl, LOGIN_WEB_HEADERS, cookies = res.cookies, followRedirects = false)
                }
                jar.clear()
                jar.putAll(res.cookies)
                parsePragma(res.header("extension-pragma"))?.let { creds.ssecurity = it }
                val stsUrl = res.location
                if (!stsUrl.isNullOrBlank() && creds.serviceToken.isBlank()) {
                    val stsRes = try {
                        httpRequest("GET", stsUrl, LOGIN_WEB_HEADERS, cookies = jar, followRedirects = true)
                    } catch (_: Exception) {
                        null
                    }
                    if (stsRes != null) {
                        jar.clear()
                        jar.putAll(stsRes.cookies)
                    }
                }
            } catch (_: Exception) {
                // 失败后继续尝试 passToken 换取
            }
            applyCookies(creds, jar)
        }

        // 方式三：用 passToken 调 serviceLogin 换取 ssecurity + location
        if (creds.ssecurity.isBlank() && creds.passToken.isNotBlank()) {
            exchangePassToken(creds, jar)
        }

        if (creds.ssecurity.isBlank() || creds.serviceToken.isBlank() || creds.cUserId.isBlank()) {
            throw XiaomiAuthException(
                "未能获取完整登录凭证（ssecurity=${creds.ssecurity.isNotBlank()}, " +
                    "serviceToken=${creds.serviceToken.isNotBlank()}, cUserId=${creds.cUserId.isNotBlank()}）"
            )
        }
        return creds
    }

    /** 读取账号下已绑定设备的名称 / MAC / auth_key。 */
    fun fetchCloudDevices(creds: XiaomiCredentials, region: String): List<CloudDevice> {
        val path = "/app/v1/source/get_source_list"
        val url = "https://hlth.io.mi.com$path"
        val nonce = MiCrypto.generateNonce()
        val dataJson = """{"page_size":50,"status":1}"""
        val encrypted = MiCrypto.encryptParams(
            method = "POST",
            signingPath = path,
            params = mapOf("data" to dataJson),
            nonceB64 = nonce,
            ssecurityB64 = creds.ssecurity,
        )
        val cookies = mapOf(
            "cUserId" to creds.cUserId,
            "serviceToken" to creds.serviceToken,
            "locale" to "en_us",
        )
        val res = httpRequest(
            "POST", url, apiHeaders(region),
            form = encrypted,
            cookies = cookies,
            followRedirects = true,
        )
        if (res.status != 200) throw XiaomiAuthException("读取设备列表失败: HTTP ${res.status}")
        val plain = try {
            MiCrypto.decryptResponse(res.body.trim(), nonce, creds.ssecurity)
        } catch (e: Exception) {
            throw XiaomiAuthException("解密设备列表失败: ${e.message ?: e.javaClass.simpleName}")
        }
        val root = try {
            JSONObject(plain)
        } catch (e: Exception) {
            throw XiaomiAuthException("解析设备列表失败: ${e.message ?: e.javaClass.simpleName}")
        }
        val list: JSONArray = root.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
        val devices = ArrayList<CloudDevice>()
        for (i in 0 until list.length()) {
            val src = list.optJSONObject(i) ?: continue
            val name = src.optString("name").trim().ifBlank { "Unknown" }
            val detailObj: JSONObject? = when (val rawDetail = src.opt("detail")) {
                is JSONObject -> rawDetail
                is String -> try {
                    JSONObject(rawDetail)
                } catch (_: Exception) {
                    null
                }
                else -> null
            }
            val mac = (detailObj?.optString("mac")?.takeIf { it.isNotBlank() } ?: src.optString("mac"))
                .trim().uppercase()
            val key = detailObj?.optString("auth_key")?.trim().orEmpty()
            devices.add(CloudDevice(name = name, mac = mac, authKey = key))
        }
        return devices
    }

    // ---------- 内部流程 ----------

    private fun fetchServiceTokenAt(
        creds: XiaomiCredentials,
        location: String,
        cookies: MutableMap<String, String>,
        withClientSign: Boolean,
    ): String? {
        var url = location
        if (withClientSign && creds.nonce != 0L && creds.ssecurity.isNotBlank()) {
            val sep = if (location.contains("?")) "&" else "?"
            url = location + sep + "clientSign=" + urlEncode(MiCrypto.clientSign(creds.nonce, creds.ssecurity))
        }
        val res = httpRequest("GET", url, LOGIN_WEB_HEADERS, cookies = cookies, followRedirects = true)
        cookies.clear()
        cookies.putAll(res.cookies)
        applyCookies(creds, cookies)
        return creds.serviceToken
    }

    private fun exchangePassToken(creds: XiaomiCredentials, jar: MutableMap<String, String>) {
        val cookies = LinkedHashMap<String, String>()
        cookies["passToken"] = creds.passToken
        if (creds.userId.isNotBlank()) cookies["userId"] = creds.userId
        if (creds.deviceId.isNotBlank()) cookies["deviceId"] = creds.deviceId
        val url = "https://account.xiaomi.com/pass/serviceLogin?" +
            encodeParams(linkedMapOf("_json" to "true", "sid" to SID, "_locale" to "en_US"))
        val res = httpRequest("GET", url, LOGIN_WEB_HEADERS, cookies = cookies, followRedirects = false)
        val data = try {
            parseXiaomiJson(res.body)
        } catch (_: Exception) {
            JSONObject()
        }
        data.optString("ssecurity").takeIf { it.isNotBlank() }?.let { creds.ssecurity = it }
        if (creds.ssecurity.isBlank()) {
            parsePragma(res.header("extension-pragma"))?.let { creds.ssecurity = it }
        }
        data.optString("cUserId").takeIf { it.isNotBlank() }?.let { creds.cUserId = it }
        data.optString("userId").takeIf { it.isNotBlank() }?.let { creds.userId = it }
        data.optString("passToken").takeIf { it.isNotBlank() }?.let { creds.passToken = it }
        val nonce = optLong(data, "nonce")
        if (nonce != 0L) creds.nonce = nonce
        val location = data.optString("location")
        if (location.isNotBlank() && creds.ssecurity.isNotBlank()) {
            val sendCookies = LinkedHashMap<String, String>(jar)
            sendCookies.putAll(res.cookies)
            sendCookies["passToken"] = creds.passToken
            if (creds.userId.isNotBlank()) sendCookies["userId"] = creds.userId
            var token = try {
                fetchServiceTokenAt(creds, location, sendCookies, withClientSign = false)
            } catch (_: Exception) {
                null
            }
            if (token.isNullOrBlank()) {
                try {
                    fetchServiceTokenAt(creds, location, sendCookies, withClientSign = true)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun applyCookies(creds: XiaomiCredentials, jar: Map<String, String>) {
        jar["serviceToken"]?.takeIf { it.isNotBlank() }?.let { creds.serviceToken = it }
        jar["cUserId"]?.takeIf { it.isNotBlank() }?.let { creds.cUserId = it }
        jar["passToken"]?.takeIf { it.isNotBlank() }?.let { creds.passToken = it }
        jar["userId"]?.takeIf { it.isNotBlank() }?.let { if (creds.userId.isBlank()) creds.userId = it }
    }

    private fun parsePragma(header: String?): String? {
        if (header.isNullOrBlank()) return null
        return try {
            JSONObject(header).optString("ssecurity").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseXiaomiJson(text: String): JSONObject {
        var t = text.trim()
        if (t.startsWith(PREFIX)) t = t.removePrefix(PREFIX)
        return JSONObject(t)
    }

    private fun optInt(obj: JSONObject, key: String): Int {
        return when (val v = obj.opt(key)) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: -1
            else -> -1
        }
    }

    private fun optLong(obj: JSONObject, key: String): Long {
        return when (val v = obj.opt(key)) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    // ---------- HTTP ----------

    private data class HttpResult(
        val status: Int,
        val body: String,
        val headers: Map<String, List<String>>,
        val setCookies: List<String>,
        val location: String?,
        val cookies: Map<String, String>,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    }

    private fun httpRequest(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String>? = null,
        cookies: Map<String, String> = emptyMap(),
        followRedirects: Boolean = true,
    ): HttpResult {
        var currentUrl = url
        var currentMethod = method.uppercase()
        var currentForm = form
        val jar = LinkedHashMap<String, String>(cookies)
        val allSetCookies = ArrayList<String>()
        var redirects = 0
        try {
            while (true) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = currentMethod
                    connectTimeout = 20_000
                    readTimeout = 20_000
                    instanceFollowRedirects = false
                    useCaches = false
                    for ((k, v) in headers) setRequestProperty(k, v)
                    if (jar.isNotEmpty()) {
                        setRequestProperty("Cookie", jar.entries.joinToString("; ") { "${it.key}=${it.value}" })
                    }
                    if (currentForm != null && currentMethod != "GET") {
                        doOutput = true
                        if (headers.keys.none { it.equals("Content-Type", true) }) {
                            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                        }
                    }
                }
                if (currentForm != null && currentMethod != "GET") {
                    val body = encodeParams(currentForm)
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                val headerMap = LinkedHashMap<String, MutableList<String>>()
                for ((k, values) in conn.headerFields) {
                    if (k == null) continue
                    headerMap.getOrPut(k.lowercase()) { ArrayList() }.addAll(values)
                }
                val hopSetCookies = headerMap["set-cookie"] ?: emptyList()
                allSetCookies.addAll(hopSetCookies)
                mergeSetCookies(jar, hopSetCookies)
                val location = headerMap["location"]?.firstOrNull()
                conn.disconnect()

                if (followRedirects && status in listOf(301, 302, 303, 307, 308) && !location.isNullOrBlank()) {
                    redirects++
                    if (redirects > 8) throw XiaomiAuthException("重定向次数过多")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    if (status == 303 || ((status == 301 || status == 302) && currentMethod == "POST")) {
                        currentMethod = "GET"
                        currentForm = null
                    }
                    continue
                }
                return HttpResult(status, text, headerMap, allSetCookies, location, jar)
            }
        } catch (e: XiaomiAuthException) {
            throw e
        } catch (e: Exception) {
            throw XiaomiAuthException("网络请求失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun mergeSetCookies(target: MutableMap<String, String>, setCookies: List<String>) {
        for (sc in setCookies) {
            val first = sc.substringBefore(';').trim()
            val idx = first.indexOf('=')
            if (idx <= 0) continue
            val name = first.substring(0, idx).trim()
            val value = first.substring(idx + 1).trim()
            if (name.isNotEmpty()) target[name] = value
        }
    }

    private fun encodeParams(params: Map<String, String>): String =
        params.entries.joinToString("&") { "${urlEncode(it.key)}=${urlEncode(it.value)}" }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun apiHeaders(region: String): Map<String, String> = mapOf(
        "User-Agent" to API_UA,
        "region_tag" to region,
        "Content-Type" to "application/x-www-form-urlencoded",
    )

    companion object {
        private const val SID = "miothealth"
        private const val PREFIX = "&&&START&&&"
        private const val LOGIN_UA =
            "Mozilla/5.0 (Linux; Android 12; Pixel 4 Build/SP1A.210812.016.C1; wv) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.200 Mobile Safari/537.36"
        private const val API_UA = "Android-12-9.8.348i-google-Pixel 4"

        private val LOGIN_WEB_HEADERS = mapOf(
            "User-Agent" to LOGIN_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.5",
        )
    }
}
