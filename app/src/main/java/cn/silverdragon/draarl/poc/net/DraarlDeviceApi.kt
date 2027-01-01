package cn.silverdragon.draarl.poc.net

import cn.silverdragon.draarl.poc.protocol.DraarlProtocol
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

sealed class PreCheckResult {
    data class Authenticated(val callsign: String) : PreCheckResult()
    data class NeedBind(val message: String) : PreCheckResult()
    data class Retry(val reason: String, val retryAfterSec: Int = 5) : PreCheckResult()
}

sealed class RequestCodeResult {
    data class Code(val dynamicCode: String, val expiresInSec: Int, val pollAfterSec: Int) : RequestCodeResult()
    data class AlreadyBound(val pollAfterSec: Int) : RequestCodeResult()
    data class Retry(val reason: String, val retryAfterSec: Int = 5) : RequestCodeResult()
}

sealed class ConfirmBindResult {
    data class Ready(val username: String, val devicePassword: String, val ssid: Int, val dmrId: Int) : ConfirmBindResult()
    data class Waiting(val bound: Boolean, val pollAfterSec: Int) : ConfirmBindResult()
    object Expired : ConfirmBindResult()
    data class Retry(val reason: String, val retryAfterSec: Int = 5) : ConfirmBindResult()
}

data class AccessPoint(
    val id: String,
    val displayName: String,
    val udpHost: String,
    val udpPort: Int,
    val priority: Int
)

sealed class AccessPointResult {
    data class Found(val items: List<AccessPoint>) : AccessPointResult()
    data class Retry(val reason: String, val retryAfterSec: Int = 5) : AccessPointResult()
}

data class DeviceSelfToken(
    val accessToken: String,
    val expiresInSec: Int,
    val deviceId: Int,
    val callsign: String,
    val ssid: Int,
    val groupId: Int
)

data class DeviceSelfStatus(
    val deviceId: Int,
    val name: String,
    val callsign: String,
    val ssid: Int,
    val devModel: Int,
    val groupId: Int,
    val groupName: String,
    val disableSend: Boolean,
    val disableRecv: Boolean,
    val disableSelfSwitch: Boolean = false
)

data class DeviceSelfGroup(
    val id: Int,
    val name: String,
    val type: Int,
    val onlineCount: Int,
    val isCurrent: Boolean
) {
    val isPrivate: Boolean get() = type == 2
}

data class DeviceSelfGroupsPage(
    val currentGroupId: Int,
    val disableSelfSwitch: Boolean,
    val items: List<DeviceSelfGroup>
)

data class DeviceSelfMember(
    val callsign: String,
    val ssid: Int,
    val name: String,
    val devModel: Int,
    val isSelf: Boolean
)

sealed class SelfApiResult<out T> {
    data class Ok<T>(val value: T) : SelfApiResult<T>()
    object Unauthorized : SelfApiResult<Nothing>()
    object Unsupported : SelfApiResult<Nothing>()
    data class Error(val message: String) : SelfApiResult<Nothing>()
}

data class HttpResponse(
    val statusCode: Int,
    val body: String,
    val retryAfterHeaderSec: Int? = null
)

/**
 * Lightweight zero-dependency HTTP client for DraARL ordinary device APIs.
 *
 * Uses `HttpURLConnection` directly (API 21+ supports TLS 1.2) so the APK stays
 * tiny and avoids OkHttp/AndroidX bloat on 1GB RAM devices like 和对讲 D11.
 */
object DraarlDeviceApi {
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 6_000
    private const val MAX_BODY_BYTES = 32 * 1024

    fun normalizeApiBase(raw: String): String {
        var base = raw.trim().trimEnd('/')
        if (base.isEmpty()) base = "https://ptt.4l2.cn"
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            base = "https://$base"
        }
        return if (base.endsWith("/api")) base else "$base/api"
    }

    fun preCheck(apiBase: String, mac: String, username: String, devicePassword: String): PreCheckResult {
        val payload = JSONObject()
            .put("mac", mac)
            .put("username", username)
            .put("device_password", devicePassword)
        val resp = request(normalizeApiBase(apiBase) + "/device/pre-check", "POST", payload.toString())
            ?: return PreCheckResult.Retry("网络不可达")
        return parsePreCheck(resp)
    }

    fun requestCode(apiBase: String, mac: String): RequestCodeResult {
        val payload = JSONObject().put("mac", mac)
        val resp = request(normalizeApiBase(apiBase) + "/device/request-code", "POST", payload.toString())
            ?: return RequestCodeResult.Retry("请求动态码失败")
        return parseRequestCode(resp)
    }

    fun confirmBind(apiBase: String, mac: String): ConfirmBindResult {
        val payload = JSONObject().put("mac", mac)
        val resp = request(normalizeApiBase(apiBase) + "/device/confirm-bind", "POST", payload.toString())
            ?: return ConfirmBindResult.Retry("查询绑定状态失败")
        return parseConfirmBind(resp)
    }

    fun discoverAccessPoints(apiBase: String, username: String, devicePassword: String): AccessPointResult {
        val base = normalizeApiBase(apiBase)
        val tokenBody = JSONObject()
            .put("username", username)
            .put("device_password", devicePassword)
        val tokenResp = request("$base/device/access-points/token", "POST", tokenBody.toString())
            ?: return AccessPointResult.Retry("获取接入点凭证失败")
        val token = parseAccessPointToken(tokenResp)
            ?: return AccessPointResult.Retry(
                reason = "接入点鉴权失败 (HTTP ${tokenResp.statusCode})",
                retryAfterSec = resolveRetryAfter(tokenResp)
            )
        val listResp = request("$base/access-points", "GET", null, bearerToken = token)
            ?: return AccessPointResult.Retry("读取接入点列表失败")
        return parseAccessPoints(listResp)
    }

    fun fetchSelfToken(
        apiBase: String,
        username: String,
        devicePassword: String,
        ssid: Int,
        mac: String
    ): SelfApiResult<DeviceSelfToken> {
        val body = JSONObject()
            .put("username", username)
            .put("device_password", devicePassword)
            .put("ssid", ssid)
            .put("mac", mac)
        val resp = request(normalizeApiBase(apiBase) + "/device/self/token", "POST", body.toString())
            ?: return SelfApiResult.Error("网络不可达")
        return parseSelfToken(resp)
    }

    fun fetchSelfStatus(apiBase: String, token: String): SelfApiResult<DeviceSelfStatus> {
        val resp = request(normalizeApiBase(apiBase) + "/device/self/status", "GET", null, bearerToken = token)
            ?: return SelfApiResult.Error("网络不可达")
        return parseSelfStatus(resp)
    }

    fun fetchSelfGroups(apiBase: String, token: String): SelfApiResult<DeviceSelfGroupsPage> {
        val resp = request(normalizeApiBase(apiBase) + "/device/self/groups", "GET", null, bearerToken = token)
            ?: return SelfApiResult.Error("网络不可达")
        return parseSelfGroups(resp)
    }

    fun switchSelfGroup(apiBase: String, token: String, groupId: Int): SelfApiResult<Pair<Int, String>> {
        val body = JSONObject().put("group_id", groupId)
        val resp = request(normalizeApiBase(apiBase) + "/device/self/group", "PUT", body.toString(), bearerToken = token)
            ?: return SelfApiResult.Error("网络不可达")
        return parseSwitchSelfGroup(resp)
    }

    fun fetchSelfGroupMembers(apiBase: String, token: String): SelfApiResult<List<DeviceSelfMember>> {
        val resp = request(normalizeApiBase(apiBase) + "/device/self/group/members", "GET", null, bearerToken = token)
            ?: return SelfApiResult.Error("网络不可达")
        return parseSelfGroupMembers(resp)
    }

    // --- Pure JSON parsers (unit-tested on JVM) ---

    fun parsePreCheck(resp: HttpResponse): PreCheckResult {
        if (resp.statusCode == 429) {
            return PreCheckResult.Retry("请求过于频繁", resolveRetryAfter(resp))
        }
        if (resp.statusCode !in 200..299) {
            return PreCheckResult.Retry("HTTP ${resp.statusCode}", resolveRetryAfter(resp))
        }
        return runCatching {
            val root = JSONObject(resp.body)
            val data = root.optJSONObject("data") ?: return PreCheckResult.Retry("响应缺少 data")
            when (data.optString("status")) {
                "authenticated" -> PreCheckResult.Authenticated(data.optString("call_sign").trim())
                "need_bind" -> PreCheckResult.NeedBind(data.optString("message").ifBlank { "请使用动态码绑定" })
                else -> PreCheckResult.Retry("未知 pre-check 状态")
            }
        }.getOrElse { PreCheckResult.Retry("解析响应失败") }
    }

    fun parseRequestCode(resp: HttpResponse): RequestCodeResult {
        if (resp.statusCode == 429) {
            return RequestCodeResult.Retry("请求过于频繁", resolveRetryAfter(resp))
        }
        if (resp.statusCode !in 200..299) {
            return RequestCodeResult.Retry("HTTP ${resp.statusCode}", resolveRetryAfter(resp))
        }
        return runCatching {
            val root = JSONObject(resp.body)
            val data = root.optJSONObject("data") ?: return RequestCodeResult.Retry("响应缺少 data")
            val pollAfter = data.optInt("poll_after", 5).coerceIn(1, 300)
            if (data.optBoolean("bound", false)) {
                RequestCodeResult.AlreadyBound(pollAfter)
            } else {
                val code = data.optString("dynamic_code").trim()
                val expiresIn = data.optInt("expires_in", 300).coerceIn(0, 3600)
                if (code.isEmpty() || expiresIn <= 0) {
                    RequestCodeResult.Retry("动态码为空或已过期", pollAfter)
                } else {
                    RequestCodeResult.Code(code, expiresIn, pollAfter)
                }
            }
        }.getOrElse { RequestCodeResult.Retry("解析动态码失败") }
    }

    fun parseConfirmBind(resp: HttpResponse): ConfirmBindResult {
        if (resp.statusCode == 404) return ConfirmBindResult.Expired
        if (resp.statusCode == 429) {
            return ConfirmBindResult.Retry("请求过于频繁", resolveRetryAfter(resp))
        }
        if (resp.statusCode !in 200..299) {
            return ConfirmBindResult.Retry("HTTP ${resp.statusCode}", resolveRetryAfter(resp))
        }
        return runCatching {
            val root = JSONObject(resp.body)
            val data = root.optJSONObject("data") ?: return ConfirmBindResult.Retry("响应缺少 data")
            val status = data.optString("status")
            if (status == "ready") {
                val username = data.optString("username").trim()
                val password = data.optString("device_password").trim()
                val ssid = data.optInt("ssid", -1)
                val dmrId = data.optInt("dmr_id", 0)
                if (username.isEmpty() || password.isEmpty() || !DraarlProtocol.isValidNormalSsid(ssid) || dmrId < 0) {
                    ConfirmBindResult.Retry("绑定凭据不完整")
                } else {
                    ConfirmBindResult.Ready(username, password, ssid, dmrId)
                }
            } else {
                ConfirmBindResult.Waiting(
                    bound = data.optBoolean("bound", false),
                    pollAfterSec = data.optInt("poll_after", 5).coerceIn(1, 300)
                )
            }
        }.getOrElse { ConfirmBindResult.Retry("解析绑定响应失败") }
    }

    fun parseAccessPointToken(resp: HttpResponse): String? {
        if (resp.statusCode !in 200..299) return null
        return runCatching {
            val root = JSONObject(resp.body)
            if (root.optInt("code") != 200) return null
            val token = root.optJSONObject("data")?.optString("access_token")?.trim().orEmpty()
            token.takeIf { it.isNotEmpty() && it.length <= 2048 }
        }.getOrNull()
    }

    fun parseAccessPoints(resp: HttpResponse): AccessPointResult {
        if (resp.statusCode == 429) {
            return AccessPointResult.Retry("请求过于频繁", resolveRetryAfter(resp))
        }
        if (resp.statusCode !in 200..299) {
            return AccessPointResult.Retry("HTTP ${resp.statusCode}", resolveRetryAfter(resp))
        }
        return runCatching {
            val root = JSONObject(resp.body)
            val data = root.optJSONObject("data") ?: return AccessPointResult.Retry("响应缺少 data")
            val array = data.optJSONArray("items") ?: return AccessPointResult.Retry("无可用接入点")
            val items = ArrayList<AccessPoint>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val host = obj.optString("udp_host").trim()
                val port = obj.optInt("udp_port", 0)
                if (host.isEmpty() || port !in 1..65535) continue
                items.add(
                    AccessPoint(
                        id = obj.optString("id").trim(),
                        displayName = obj.optString("display_name").trim().ifEmpty { host },
                        udpHost = host,
                        udpPort = port,
                        priority = obj.optInt("priority", 100)
                    )
                )
            }
            if (items.isEmpty()) {
                AccessPointResult.Retry("未返回有效 UDP 接入点")
            } else {
                items.sortBy { it.priority }
                AccessPointResult.Found(items)
            }
        }.getOrElse { AccessPointResult.Retry("解析接入点列表失败") }
    }

    fun parseSelfToken(resp: HttpResponse): SelfApiResult<DeviceSelfToken> {
        if (resp.statusCode == 404) return SelfApiResult.Unsupported
        if (resp.statusCode == 401) return SelfApiResult.Unauthorized
        if (resp.statusCode !in 200..299) {
            return SelfApiResult.Error(extractErrorMessage(resp, "获取设备凭证失败 (HTTP ${resp.statusCode})"))
        }
        return runCatching {
            val data = JSONObject(resp.body).optJSONObject("data")
                ?: return SelfApiResult.Error("响应缺少 data")
            val accessToken = data.optString("access_token").trim()
            if (accessToken.isEmpty()) return SelfApiResult.Error("响应缺少 access_token")
            SelfApiResult.Ok(
                DeviceSelfToken(
                    accessToken = accessToken,
                    expiresInSec = data.optInt("expires_in", 3600).coerceAtLeast(60),
                    deviceId = data.optInt("device_id", 0),
                    callsign = data.optString("callsign").trim(),
                    ssid = data.optInt("ssid", 0),
                    groupId = data.optInt("group_id", 0)
                )
            )
        }.getOrElse { SelfApiResult.Error("解析设备凭证失败") }
    }

    fun parseSelfStatus(resp: HttpResponse): SelfApiResult<DeviceSelfStatus> {
        if (resp.statusCode == 404) return SelfApiResult.Unsupported
        if (resp.statusCode == 401) return SelfApiResult.Unauthorized
        if (resp.statusCode !in 200..299) {
            return SelfApiResult.Error(extractErrorMessage(resp, "读取设备状态失败 (HTTP ${resp.statusCode})"))
        }
        return runCatching {
            val data = JSONObject(resp.body).optJSONObject("data")
                ?: return SelfApiResult.Error("响应缺少 data")
            SelfApiResult.Ok(
                DeviceSelfStatus(
                    deviceId = data.optInt("device_id", 0),
                    name = data.optString("name").trim(),
                    callsign = data.optString("callsign").trim(),
                    ssid = data.optInt("ssid", 0),
                    devModel = data.optInt("dev_model", 0),
                    groupId = data.optInt("group_id", 0),
                    groupName = data.optString("group_name").trim(),
                    disableSend = data.optBoolean("disable_send", false),
                    disableRecv = data.optBoolean("disable_recv", false),
                    disableSelfSwitch = data.optBoolean("disable_self_switch", false)
                )
            )
        }.getOrElse { SelfApiResult.Error("解析设备状态失败") }
    }

    fun parseSelfGroups(resp: HttpResponse): SelfApiResult<DeviceSelfGroupsPage> {
        if (resp.statusCode == 404) return SelfApiResult.Unsupported
        if (resp.statusCode == 401) return SelfApiResult.Unauthorized
        if (resp.statusCode !in 200..299) {
            return SelfApiResult.Error(extractErrorMessage(resp, "读取频道列表失败 (HTTP ${resp.statusCode})"))
        }
        return runCatching {
            val data = JSONObject(resp.body).optJSONObject("data")
                ?: return SelfApiResult.Error("响应缺少 data")
            val currentGroupId = data.optInt("current_group_id", 0)
            val disableSelfSwitch = data.optBoolean("disable_self_switch", false)
            val arr = data.optJSONArray("items")
                ?: return SelfApiResult.Ok(DeviceSelfGroupsPage(currentGroupId, disableSelfSwitch, emptyList()))
            val list = ArrayList<DeviceSelfGroup>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    DeviceSelfGroup(
                        id = obj.optInt("id", 0),
                        name = obj.optString("name").trim(),
                        type = obj.optInt("type", 0),
                        onlineCount = obj.optInt("online_count", 0),
                        isCurrent = obj.optBoolean("is_current", false)
                    )
                )
            }
            SelfApiResult.Ok(DeviceSelfGroupsPage(currentGroupId, disableSelfSwitch, list))
        }.getOrElse { SelfApiResult.Error("解析频道列表失败") }
    }

    fun parseSwitchSelfGroup(resp: HttpResponse): SelfApiResult<Pair<Int, String>> {
        if (resp.statusCode == 404) return SelfApiResult.Unsupported
        if (resp.statusCode == 401) return SelfApiResult.Unauthorized
        if (resp.statusCode !in 200..299) {
            return SelfApiResult.Error(extractErrorMessage(resp, "切换频道失败 (HTTP ${resp.statusCode})"))
        }
        return runCatching {
            val data = JSONObject(resp.body).optJSONObject("data")
                ?: return SelfApiResult.Error("响应缺少 data")
            SelfApiResult.Ok(data.optInt("group_id", 0) to data.optString("group_name").trim())
        }.getOrElse { SelfApiResult.Error("解析切组响应失败") }
    }

    fun parseSelfGroupMembers(resp: HttpResponse): SelfApiResult<List<DeviceSelfMember>> {
        if (resp.statusCode == 404) return SelfApiResult.Unsupported
        if (resp.statusCode == 401) return SelfApiResult.Unauthorized
        if (resp.statusCode !in 200..299) {
            return SelfApiResult.Error(extractErrorMessage(resp, "读取在线成员失败 (HTTP ${resp.statusCode})"))
        }
        return runCatching {
            val data = JSONObject(resp.body).optJSONObject("data")
                ?: return SelfApiResult.Error("响应缺少 data")
            val arr = data.optJSONArray("items") ?: return SelfApiResult.Ok(emptyList())
            val list = ArrayList<DeviceSelfMember>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    DeviceSelfMember(
                        callsign = obj.optString("callsign").trim(),
                        ssid = obj.optInt("ssid", 0),
                        name = obj.optString("name").trim(),
                        devModel = obj.optInt("dev_model", 0),
                        isSelf = obj.optBoolean("is_self", false)
                    )
                )
            }
            SelfApiResult.Ok(list)
        }.getOrElse { SelfApiResult.Error("解析在线成员失败") }
    }

    private fun extractErrorMessage(resp: HttpResponse, fallback: String): String = runCatching {
        JSONObject(resp.body).optString("message").trim().ifEmpty { fallback }
    }.getOrDefault(fallback)

    private fun resolveRetryAfter(resp: HttpResponse): Int {
        resp.retryAfterHeaderSec?.let { if (it in 1..3600) return it }
        return runCatching {
            val data = JSONObject(resp.body).optJSONObject("data")
            data?.optInt("retry_after", 10)?.coerceIn(1, 3600) ?: 10
        }.getOrDefault(10)
    }

    private fun request(
        urlString: String,
        method: String,
        jsonBody: String?,
        bearerToken: String? = null
    ): HttpResponse? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "close")
                if (!bearerToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $bearerToken")
                }
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val bytes = jsonBody.toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
            val status = conn.responseCode
            val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toIntOrNull()
            val stream = if (status in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.use { readBounded(it) }.orEmpty()
            HttpResponse(statusCode = status, body = body, retryAfterHeaderSec = retryAfter)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBounded(input: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        while (total < MAX_BODY_BYTES) {
            val read = input.read(buf, 0, minOf(buf.size, MAX_BODY_BYTES - total))
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toString("UTF-8")
    }
}
