package com.wmx.sms.sync

import android.content.Context
import android.net.Uri
import android.provider.Telephony.Sms
import android.database.Cursor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 通过短信 Provider 读取本机短信。查询集合覆盖 inbox、sent、draft、failed、queued、outbox
 * 与全部箱兜底；不按号段、关键词、已读状态、时间范围过滤，不丢弃广告 / 系统通知 / 验证码 / 聊天记录。
 *
 * - [readAllUnsynced]：上传队列，排除已上传 id；
 * - [readAll]：本机列表展示，不排除任何已上传记录；
 * 两者共用同一套 box 查询、长短信合并与去重逻辑。
 */
object SmsReader {
    const val BATCH_SIZE = 200
    private const val MAX_BODY_CHARS = 4096
    /** 同组相邻分段记录时间差 ≤ 该窗口（毫秒）视为同一条长短信的拆分。 */
    private const val MERGE_WINDOW_MS = 3_000L

    private val FULL_PROJECTION = arrayOf(
        Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.DATE_SENT, Sms.THREAD_ID, Sms.READ, Sms.TYPE,
    )
    private val MIN_PROJECTION = arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE)

    /** 读取诊断计数；界面展示用，日志只输出条数与原因分类，不打印号码正文。 */
    data class ReaderStats(
        val inbox: Int,
        val sent: Int,
        val draft: Int,
        val failed: Int,
        val queued: Int,
        val outbox: Int,
        val all: Int,
        val duplicated: Int,
        val emptyBody: Int,
        val missingId: Int,
        val merged: Int,
        val visible: Int,
    ) {
        fun label(): String =
            "本机读取 $visible 条（inbox $inbox / sent $sent / draft $draft / failed $failed / " +
                "queued $queued / outbox $outbox / all $all；重复 $duplicated / 空正文 $emptyBody / " +
                "缺ID $missingId / 合并 $merged）"
    }

    @Volatile
    var lastStats: ReaderStats = ReaderStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        private set

    suspend fun readAllUnsynced(
        context: Context,
        uploadedIds: Set<String>,
    ): List<SmsMessage> = readBoxes(context, uploadedIds, Int.MAX_VALUE)

    suspend fun readAll(context: Context, limit: Int = 500): List<SmsMessage> =
        readBoxes(context, emptySet(), limit)

    private suspend fun readBoxes(
        context: Context,
        uploadedIds: Set<String>,
        limit: Int,
    ): List<SmsMessage> = withContext(Dispatchers.IO) {
        val boxes = arrayOf(
            Sms.Inbox.CONTENT_URI to BoxKind.INBOX,
            Sms.Sent.CONTENT_URI to BoxKind.SENT,
            Sms.Draft.CONTENT_URI to BoxKind.DRAFT,
            Uri.parse("content://sms/failed") to BoxKind.FAILED,
            Uri.parse("content://sms/queued") to BoxKind.QUEUED,
            Sms.Outbox.CONTENT_URI to BoxKind.OUTBOX,
            Sms.CONTENT_URI to BoxKind.ALL,
        )
        val raw = ArrayList<RawRow>()
        val seen = HashSet<String>()
        var inbox = 0
        var sent = 0
        var draft = 0
        var failed = 0
        var queued = 0
        var outbox = 0
        var all = 0
        var duplicated = 0
        var emptyBody = 0
        var missingId = 0

        boxes.forEach { (uri, kind) ->
            val queryResult = queryBox(context, uri, seen, uploadedIds)
            raw.addAll(queryResult.rows)
            when (kind) {
                BoxKind.INBOX -> inbox = queryResult.readCount
                BoxKind.SENT -> sent = queryResult.readCount
                BoxKind.DRAFT -> draft = queryResult.readCount
                BoxKind.FAILED -> failed = queryResult.readCount
                BoxKind.QUEUED -> queued = queryResult.readCount
                BoxKind.OUTBOX -> outbox = queryResult.readCount
                BoxKind.ALL -> all = queryResult.readCount
            }
            duplicated += queryResult.duplicated
            emptyBody += queryResult.emptyBody
            missingId += queryResult.missingId
        }

        val (mergedRows, mergedParts) = mergeParts(raw, uploadedIds)
        val visible = mergedRows.size
        lastStats = ReaderStats(
            inbox, sent, draft, failed, queued, outbox, all,
            duplicated, emptyBody, missingId, mergedParts, visible,
        )
        mergedRows.sortedByDescending { it.date }.take(limit)
    }

    private enum class BoxKind { INBOX, SENT, DRAFT, FAILED, QUEUED, OUTBOX, ALL }

    private class RawRow(
        val rawId: String?,
        val threadId: Long?,
        val address: String,
        val body: String,
        val date: Long,
        val type: String,
    )

    private class BoxQueryResult(
        val rows: List<RawRow>,
        val readCount: Int,
        val duplicated: Int,
        val emptyBody: Int,
        val missingId: Int,
        val cursorNull: Boolean,
    )

    private fun queryBox(
        context: Context,
        uri: Uri,
        seen: HashSet<String>,
        uploadedIds: Set<String>,
    ): BoxQueryResult {
        val rows = ArrayList<RawRow>()
        var readCount = 0
        var duplicated = 0
        var emptyBody = 0
        var missingId = 0
        var cursorNull = false

        // 缺列时降级到最小投影；权限被收回（SecurityException）返回空结果，不抛到服务作用域。
        val cursor = try {
            try {
                context.contentResolver.query(uri, FULL_PROJECTION, null, null, "${Sms.DATE} DESC")
            } catch (_: IllegalArgumentException) {
                context.contentResolver.query(uri, MIN_PROJECTION, null, null, "${Sms.DATE} DESC")
            }
        } catch (_: SecurityException) {
            null
        }
        if (cursor == null) cursorNull = true

        // 游标完整遍历并由 use{} 关闭；循环内不提前 break，避免分页丢行。
        cursor?.use { c ->
            val idIdx = c.getColumnIndex(Sms._ID)
            val addressIdx = c.getColumnIndex(Sms.ADDRESS)
            val bodyIdx = c.getColumnIndex(Sms.BODY)
            val dateIdx = c.getColumnIndex(Sms.DATE)
            val dateSentIdx = c.getColumnIndex(Sms.DATE_SENT)
            val threadIdx = c.getColumnIndex(Sms.THREAD_ID)
            val typeIdx = c.getColumnIndex(Sms.TYPE)

            while (c.moveToNext()) {
                readCount++
                val rawId = if (idIdx >= 0) c.getString(idIdx) else null
                val address = if (addressIdx >= 0) c.getString(addressIdx)?.trim().orEmpty() else ""
                val body = if (bodyIdx >= 0) c.getString(bodyIdx)?.trim().orEmpty() else ""
                // 收件以 DATE（本机接收时间）为准；仅当 DATE <= 0 才回退 DATE_SENT。
                var date = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                if (date <= 0L && dateSentIdx >= 0) date = c.getLong(dateSentIdx)
                val threadId = if (threadIdx >= 0 && !c.isNull(threadIdx)) c.getLong(threadIdx) else null
                val typeRaw = if (typeIdx >= 0) c.getInt(typeIdx) else Sms.MESSAGE_TYPE_INBOX
                val type = mapType(typeRaw)

                if (body.isBlank()) emptyBody++
                val id = if (!rawId.isNullOrBlank()) {
                    "local:$rawId"
                } else {
                    missingId++
                    stableSmsId(address, date, body)
                }
                if (id in seen || id in uploadedIds) {
                    duplicated++
                    continue
                }
                seen.add(id)
                rows.add(RawRow(rawId, threadId, address, body.take(MAX_BODY_CHARS), date, type))
            }
        }
        return BoxQueryResult(rows, readCount, duplicated, emptyBody, missingId, cursorNull)
    }

    private fun mapType(raw: Int): String = when (raw) {
        Sms.MESSAGE_TYPE_SENT, Sms.MESSAGE_TYPE_OUTBOX -> "out"
        Sms.MESSAGE_TYPE_DRAFT -> "draft"
        Sms.MESSAGE_TYPE_FAILED -> "failed"
        Sms.MESSAGE_TYPE_QUEUED -> "queued"
        else -> "in"
    }

    /**
     * 分段合并：优先按 threadId 分组，无 threadId 时按号码；组内按 date/_ID 排序，
     * 相邻行时间差 ≤ [MERGE_WINDOW_MS] 的滑窗归并，不再使用整除时间桶。
     */
    private fun mergeParts(rows: List<RawRow>, uploadedIds: Set<String>): Pair<List<SmsMessage>, Int> {
        val groups = LinkedHashMap<String, MutableList<RawRow>>()
        rows.forEach { row ->
            val key = if (row.threadId != null && row.threadId >= 0L) {
                "t:${row.threadId}"
            } else {
                "a:${row.address}"
            }
            groups.getOrPut(key) { mutableListOf() }.add(row)
        }

        val out = ArrayList<SmsMessage>()
        var mergedCount = 0
        groups.values.forEach { group ->
            group.sortWith(compareBy({ it.date }, { it.rawId ?: "" }))
            val segments = ArrayList<MutableList<RawRow>>()
            group.forEach { part ->
                val last = segments.lastOrNull()
                if (last == null || part.date - last.last().date > MERGE_WINDOW_MS) {
                    segments.add(mutableListOf(part))
                } else {
                    last.add(part)
                }
            }
            segments.forEach { parts ->
                if (parts.size > 1) mergedCount++
                if (parts.size == 1) {
                    out.add(toMessage(parts.first(), uploadedIds))
                } else {
                    val mergedBody = parts.joinToString("") { it.body }
                    val first = parts.first()
                    val id = stableSmsId(first.address, first.date, mergedBody)
                    if (id in uploadedIds) return@forEach
                    val otp = OtpDetector.detect(mergedBody)
                    out.add(
                        SmsMessage(
                            id = id,
                            address = first.address,
                            body = mergedBody.take(MAX_BODY_CHARS),
                            date = first.date,
                            type = first.type,
                            otp = otp.otp,
                            otpValue = otp.otpValue,
                            title = otp.title,
                        ),
                    )
                }
            }
        }
        return out to mergedCount
    }

    private fun toMessage(row: RawRow, uploadedIds: Set<String>): SmsMessage {
        val id = if (!row.rawId.isNullOrBlank()) "local:${row.rawId}" else stableSmsId(row.address, row.date, row.body)
        val otp = OtpDetector.detect(row.body)
        return SmsMessage(
            id = id,
            address = row.address,
            body = row.body,
            date = row.date,
            type = row.type,
            otp = otp.otp,
            otpValue = otp.otpValue,
            title = otp.title,
        )
    }
}
