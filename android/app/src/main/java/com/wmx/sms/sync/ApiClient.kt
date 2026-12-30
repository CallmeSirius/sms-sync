package com.wmx.sms.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** refresh-status 响应：链路是否连接、网页是否请求同步、本次刷新时间戳。 */
data class RefreshStatus(
    val connected: Boolean,
    val requested: Boolean,
    val refreshAt: Long,
)

data class UploadResult(val uploaded: Int, val total: Int)

/**
 * 云端客户端，严格对接固定契约（路径与字段名不得改名）：
 * - GET  /api/ping                      公开连通检测，无鉴权
 * - GET  /api/sms/refresh-status?after=0 短信账号链路检测（带 x-token、x-device）
 * - POST /api/sms/heartbeat             心跳 { deviceId, sentAt }
 * - POST /api/sms/messages              备份 { deviceId, updatedAt, messages:[...] }
 * - GET  /api/sms/messages?limit=50     可选云端记录核对，失败不阻断本机备份
 *
 * 免登录模式：x-token 固定为轻量访问码 ACCESS_CODE，客户端不维护账号会话。
 */
class ApiClient(
    private val baseUrl: String = BASE,
    private val client: OkHttpClient = defaultClient(),
    private val gson: Gson = Gson(),
) {

    suspend fun pingReachable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url("$baseUrl$PING_PATH").get().build()
            client.newCall(request).execute().use { it.isSuccessful || it.code == 404 }
        }.getOrDefault(false)
    }

    /**
     * 短信账号链路检测：GET /api/sms/refresh-status?after=<lastRefreshAt>。
     * 2xx 解析 ok / requested / refreshAt；网络异常或非 2xx 返回 disconnected、无请求、时间戳 0。
     */
    suspend fun refreshStatus(deviceId: String, after: Long): RefreshStatus =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url("$baseUrl$REFRESH_STATUS_PATH?after=$after")
                    .headers(commonHeaders(deviceId))
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use RefreshStatus(false, false, 0L)
                    val root = parseJson(response.body?.string())
                        ?: return@use RefreshStatus(false, false, 0L)
                    RefreshStatus(
                        connected = root.get("ok")?.asBoolean ?: false,
                        requested = root.get("requested")?.asBoolean ?: false,
                        refreshAt = root.get("refreshAt")?.asLong ?: 0L,
                    )
                }
            }.getOrDefault(RefreshStatus(false, false, 0L))
        }

    /**
     * 心跳 / 回执上报：体 `{ deviceId, sentAt, summary, hasNew, uploaded, total, syncAt }`。
     * 兼容旧调用（默认空回执）；失败返回 false，不抛断同步流程。
     */
    suspend fun heartbeat(
        deviceId: String,
        summary: String = "",
        hasNew: Boolean = false,
        uploaded: Int = 0,
        total: Int = 0,
        syncAt: Long = 0L,
    ): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JsonObject().apply {
                    addProperty("deviceId", deviceId)
                    addProperty("sentAt", System.currentTimeMillis())
                    addProperty("summary", summary)
                    addProperty("hasNew", hasNew)
                    addProperty("uploaded", uploaded)
                    addProperty("total", total)
                    addProperty("syncAt", syncAt)
                }
                val request = buildJsonPost("$baseUrl$HEARTBEAT_PATH", body, deviceId)
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use false
                    val root = parseJson(response.body?.string()) ?: return@use false
                    root.get("ok")?.asBoolean == true
                }
            }.getOrDefault(false)
        }

    suspend fun upload(
        deviceId: String,
        messages: List<SmsMessage>,
    ): UploadResult = withContext(Dispatchers.IO) {
        if (messages.isEmpty()) return@withContext UploadResult(0, 0)
        val payload = JsonObject().apply {
            addProperty("deviceId", deviceId)
            addProperty("updatedAt", System.currentTimeMillis())
            val array = com.google.gson.JsonArray()
            messages.forEach { array.add(it.toUploadJson()) }
            add("messages", array)
        }
        val request = buildJsonPost("$baseUrl$MESSAGES_PATH", payload, deviceId)
        client.newCall(request).execute().use { response ->
            val root = parseJson(response.body?.string())
            if (!response.isSuccessful || root == null) {
                val error = root?.get("error")?.asString?.takeIf { it.isNotBlank() }
                throw SmsSyncException(response.code, error ?: "http_${response.code}")
            }
            val ok = root.get("ok")?.asBoolean ?: false
            if (!ok) {
                val error = root.get("error")?.asString?.takeIf { it.isNotBlank() } ?: "upload_failed"
                throw SmsSyncException(response.code, error)
            }
            UploadResult(
                uploaded = root.get("uploaded")?.asInt ?: messages.size,
                total = root.get("total")?.asInt ?: messages.size,
            )
        }
    }

    private fun buildJsonPost(
        url: String,
        body: JsonObject,
        deviceId: String,
    ): Request {
        val mediaType = JSON_MEDIA_TYPE
        val requestBody = gson.toJson(body).toRequestBody(mediaType)
        return Request.Builder()
            .url(url)
            .headers(commonHeaders(deviceId))
            .post(requestBody)
            .build()
    }

    private fun commonHeaders(deviceId: String): okhttp3.Headers =
        okhttp3.Headers.Builder()
            .add("x-token", ACCESS_CODE)
            .add("x-device", deviceId)
            .add("Content-Type", "application/json")
            .build()

    private fun parseJson(text: String?): JsonObject? = runCatching {
        if (text.isNullOrBlank()) null else JsonParser.parseString(text).asJsonObject
    }.getOrNull()

    companion object {
        /** 服务端基址与访问码来自 BuildConfig（local.properties 配置，见 app/build.gradle.kts）。 */
        const val BASE: String = BuildConfig.SMS_BASE_URL
        const val ACCESS_CODE: String = BuildConfig.SMS_ACCESS_CODE
        const val PING_PATH = "/api/ping"
        const val REFRESH_STATUS_PATH = "/api/sms/refresh-status"
        const val HEARTBEAT_PATH = "/api/sms/heartbeat"
        const val MESSAGES_PATH = "/api/sms/messages"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** 其他网络 / 服务端错误；message 为不含短信正文与访问码的本机安全提示。 */
class SmsSyncException(val code: Int, message: String) : Exception(message)
