package com.wmx.sms.sync

import com.google.gson.JsonObject
import java.security.MessageDigest

/** 一条本机短信的归一化模型；字段名与云端契约保持一致，不得改名。 */
data class SmsMessage(
    val id: String,
    val address: String,
    val body: String,
    /** 短信到达 / 发送时间戳（毫秒）。 */
    val date: Long,
    /** "in" 收件箱 / "out" 已发箱。 */
    val type: String,
    val otp: Boolean,
    val otpValue: String?,
    /** 正文开头 `【机构名】` 提取出的标题；无匹配为 null。仅用于本机展示，不上传 Worker 白名单索引。 */
    val title: String?,
) {
    fun toUploadJson(): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("address", address)
        addProperty("body", body)
        addProperty("date", date)
        addProperty("type", type)
        addProperty("otp", otp)
        if (otpValue != null) addProperty("otpValue", otpValue) else add("otpValue", null)
        if (title != null) addProperty("title", title) else add("title", null)
    }
}

/** 验证码识别结果。 */
data class OtpResult(
    val otp: Boolean,
    val otpValue: String?,
    val title: String?,
)

/**
 * 验证码识别。命中语境词且附近有 4–8 位独立数字（6 位优先），或正文独立出现 4–8 位连续数字。
 * 机构标题从正文开头 `【机构名】`（全角括号）提取。
 * 识别不准不影响上传：普通短信原样上传，otp=false、otpValue=null、title=null；不做关键词过滤或丢弃。
 */
object OtpDetector {
    private val TITLE_PATTERN = Regex("^\\s*【([^】]+)】")
    private val CONTEXT_WORD = Regex(
        "(验证码|校验码|动态口令|一次性密码|短信验证码登录|验证码登录|有效期|分钟内有效|过期|" +
            "verification\\s*code|otp|passcode|one[- ]?time\\s*code)",
        RegexOption.IGNORE_CASE,
    )
    private val DIGIT_GROUP = Regex("(?<![0-9])([0-9]{4,8})(?![0-9])")

    fun detect(body: String): OtpResult {
        val title = TITLE_PATTERN.find(body)?.groupValues?.getOrNull(1)?.trim()
            ?.takeUnless { it.isBlank() }
        if (body.isBlank()) return OtpResult(false, null, title)

        val matches = DIGIT_GROUP.findAll(body).toList()
        if (matches.isEmpty()) return OtpResult(false, null, title)

        val sixDigit = matches.firstOrNull { it.groupValues[1].length == 6 }
        val contextMatch = CONTEXT_WORD.containsMatchIn(body)
        val value = if (contextMatch) {
            val wordIndex = CONTEXT_WORD.find(body)?.range?.first ?: 0
            matches.firstOrNull { it.range.first > wordIndex }
                ?: sixDigit
                ?: matches.first()
        } else {
            sixDigit ?: matches.first()
        }.groupValues[1]

        return OtpResult(true, value, title)
    }
}

/** 无稳定 `_id` 时的兜底标识：address + date + body 的 SHA-256（hex）。 */
fun stableSmsId(address: String, date: Long, body: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val raw = "$address\u0000$date\u0000$body".toByteArray(Charsets.UTF_8)
    return digest.digest(raw).joinToString("") { "%02x".format(it) }
}
