package com.wmx.sms.sync

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/**
 * 本机设备标识与增量去重缓存（免登录模式：无账号会话、无令牌存储）。
 *
 * - 设备 ID 首次启动生成随机 UUID 并持久化；
 * - 已上传短信 id 集合用于增量去重；
 * - 不存储访问码，不写入日志、不在界面展示凭据。
 */
class AppPrefs(context: Context) {

    private val store: SharedPreferences =
        context.getSharedPreferences(STORE_NAME, Context.MODE_PRIVATE)

    var deviceId: String
        get() {
            val existing = store.getString(KEY_DEVICE_ID, "").orEmpty().trim()
            if (existing.isNotBlank()) return existing
            val generated = UUID.randomUUID().toString()
            store.edit().putString(KEY_DEVICE_ID, generated).apply()
            return generated
        }
        set(value) = store.edit().putString(KEY_DEVICE_ID, value.trim()).apply()

    var lastDetectTime: Long
        get() = store.getLong(KEY_LAST_DETECT, 0L)
        set(value) = store.edit().putLong(KEY_LAST_DETECT, value).apply()

    var lastRefreshAt: Long
        get() = store.getLong(KEY_LAST_REFRESH, 0L)
        set(value) = store.edit().putLong(KEY_LAST_REFRESH, value).apply()

    var lastSyncTime: Long
        get() = store.getLong(KEY_LAST_SYNC_TIME, 0L)
        set(value) = store.edit().putLong(KEY_LAST_SYNC_TIME, value).apply()

    var lastBackupSummary: String
        get() = store.getString(KEY_BACKUP_SUMMARY, "").orEmpty()
        set(value) = store.edit().putString(KEY_BACKUP_SUMMARY, value).apply()

    fun uploadedIds(): MutableSet<String> =
        store.getStringSet(KEY_UPLOADED_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun saveUploadedIds(ids: Set<String>) {
        store.edit().putStringSet(KEY_UPLOADED_IDS, ids).apply()
    }

    fun markUploaded(ids: Collection<String>) {
        val current = uploadedIds()
        current.addAll(ids)
        saveUploadedIds(current)
    }

    /** 清空本机缓存（已上传记录、检测/同步时间、备份摘要）；不删除远端数据。 */
    fun clearLocalCache() {
        store.edit()
            .remove(KEY_UPLOADED_IDS)
            .remove(KEY_LAST_DETECT)
            .remove(KEY_LAST_REFRESH)
            .remove(KEY_LAST_SYNC_TIME)
            .remove(KEY_BACKUP_SUMMARY)
            .apply()
    }

    companion object {
        private const val STORE_NAME = "sms_sync_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_UPLOADED_IDS = "uploaded_ids"
        private const val KEY_LAST_DETECT = "last_detect_time"
        private const val KEY_LAST_REFRESH = "last_refresh_at"
        private const val KEY_LAST_SYNC_TIME = "last_sync_time"
        private const val KEY_BACKUP_SUMMARY = "backup_summary"
    }
}
