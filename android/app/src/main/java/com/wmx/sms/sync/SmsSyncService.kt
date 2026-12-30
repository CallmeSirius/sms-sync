package com.wmx.sms.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 前台常驻服务：持有 IO 协程作用域与互斥锁，负责 10 秒级轮询、网页触发同步、本机增量短信上传。
 * Activity 停止后轮询仍在服务内继续；失败批次不标记已上传，保留下一轮自动 / 手动重试。
 */
class SmsSyncService : Service() {

    private lateinit var prefs: AppPrefs
    private lateinit var api: ApiClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var observer: ContentObserver? = null
    private var notifyTarget: SmsMessage? = null
    private var notifyTitle: String = "短信同步器"

    companion object {
        const val ACTION_MANUAL_SYNC = "com.wmx.sms.sync.MANUAL_SYNC"
        const val ACTION_RECEIVER_REFRESH = "com.wmx.sms.sync.RECEIVER_REFRESH"
        const val EXTRA_SMS_ID = "com.wmx.sms.sync.EXTRA_SMS_ID"
        const val EXTRA_SMS_ADDRESS = "com.wmx.sms.sync.EXTRA_SMS_ADDRESS"
        const val EXTRA_SMS_DATE = "com.wmx.sms.sync.EXTRA_SMS_DATE"
        const val EXTRA_SMS_OTP = "com.wmx.sms.sync.EXTRA_SMS_OTP"
        const val EXTRA_SMS_TITLE = "com.wmx.sms.sync.EXTRA_SMS_TITLE"
        const val EXTRA_SMS_BODY = "com.wmx.sms.sync.EXTRA_SMS_BODY"
        private const val CHANNEL_ID = "sms_sync_channel"
        private const val NOTIF_ID = 1001
        private const val POLL_INTERVAL_MS = 30_000L
        private val OBSERVER_URI: Uri = Uri.parse("content://sms")

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, SmsSyncService::class.java))
        }

        /** 手动兜底 / 重试：触发一次本机 LOCAL 增量同步。 */
        fun startManual(context: Context) {
            val intent = Intent(context, SmsSyncService::class.java).apply { action = ACTION_MANUAL_SYNC }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        api = ApiClient()
        createChannel()
        startForegroundWithNotice("短信同步备份运行中")
        scope.launch {
            reloadMessages()
            pollLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotice("短信同步备份运行中")
        ensureObserver()
        when (intent?.action) {
            ACTION_MANUAL_SYNC -> scope.launch { performSync(SyncReason.LOCAL, hasOtp = false) }
            ACTION_RECEIVER_REFRESH -> scope.launch { reloadAndSync() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        observer = null
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureObserver() {
        if (observer != null) return
        observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scope.launch { reloadAndSync() }
            }
        }
        contentResolver.registerContentObserver(OBSERVER_URI, true, observer!!)
    }

    private suspend fun reloadMessages() {
        val list = SmsReader.readAll(this)
        SyncStateHolder.messages.value = list
        SyncStateHolder.statsLabel.value = SmsReader.lastStats.label()
    }

    private suspend fun reloadAndSync() {
        reloadMessages()
        performSync(SyncReason.LOCAL, hasOtp = false)
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            delay(POLL_INTERVAL_MS)

            // 网页触发检测：requested=true 时执行本次 WEB 同步，并更新本地刷新水位避免重复触发。
            val status = api.refreshStatus(prefs.deviceId, after = prefs.lastRefreshAt)
            SyncStateHolder.linkConnected.value = status.connected
            if (status.refreshAt > 0L) prefs.lastRefreshAt = status.refreshAt
            if (status.requested) {
                performSync(SyncReason.WEB, hasOtp = false)
            }

            // 本机增量：存在未上传短信则执行 LOCAL 同步。
            val unsynced = SmsReader.readAllUnsynced(this, prefs.uploadedIds())
            if (unsynced.isNotEmpty()) {
                performSync(SyncReason.LOCAL, hasOtp = unsynced.any { it.otp })
            }
        }
    }

    private suspend fun performSync(reason: SyncReason, hasOtp: Boolean) {
        mutex.withLock {
            val deviceId = prefs.deviceId
            val unsynced = SmsReader.readAllUnsynced(this, prefs.uploadedIds())

            // 空队列：不沉默等待，记录空闲回执并上报心跳。
            if (unsynced.isEmpty()) {
                val now = System.currentTimeMillis()
                val summary = "没有新的短信"
                notifyTarget = null
                notifyTitle = "短信同步器"
                SyncStateHolder.phase.value = SyncPhase.IDLE
                SyncStateHolder.summary.value = summary
                SyncStateHolder.progressUploaded.value = 0
                SyncStateHolder.progressTotal.value = 0
                prefs.lastSyncTime = now
                SyncStateHolder.lastSyncTime.value = now
                reloadMessages()
                updateNotification(summary)
                api.heartbeat(
                    deviceId, summary = summary, hasNew = false,
                    uploaded = 0, total = 0, syncAt = now,
                )
                return
            }

            val total = unsynced.size
            val effectiveOtp = if (reason == SyncReason.LOCAL) unsynced.any { it.otp } else hasOtp
            val startText = startText(reason, effectiveOtp)
            val first = unsynced.first()
            notifyTarget = first
            notifyTitle = if (reason == SyncReason.WEB) "短信同步器" else orgName(first, effectiveOtp)

            SyncStateHolder.phase.value = SyncPhase.SYNCING
            SyncStateHolder.progressTotal.value = total
            SyncStateHolder.progressUploaded.value = 0
            SyncStateHolder.summary.value = startText
            updateNotification(startText)

            var uploaded = 0
            try {
                unsynced.chunked(SmsReader.BATCH_SIZE).forEach { batch ->
                    val result = api.upload(deviceId, batch)
                    // 每批成功后才记录已上传 id；失败批次保留，等待重试。
                    prefs.markUploaded(batch.map { it.id })
                    uploaded += result.uploaded
                    SyncStateHolder.progressUploaded.value = uploaded
                    updateNotification("正在同步 $uploaded / $total 条")
                }

                val summary = "已备份 $uploaded / $total 条"
                val now = System.currentTimeMillis()
                notifyTitle = "短信同步器"
                SyncStateHolder.phase.value = SyncPhase.SUCCESS
                SyncStateHolder.summary.value = summary
                SyncStateHolder.progressUploaded.value = uploaded
                prefs.lastBackupSummary = summary
                prefs.lastSyncTime = now
                SyncStateHolder.lastSyncTime.value = now
                reloadMessages()
                updateNotification(summary)
                api.heartbeat(
                    deviceId, summary = summary, hasNew = total > 0,
                    uploaded = uploaded, total = total, syncAt = now,
                )
            } catch (e: SmsSyncException) {
                val summary = "备份失败：HTTP ${e.code} · ${e.message ?: "未知错误"}"
                SyncStateHolder.phase.value = SyncPhase.FAILED
                SyncStateHolder.summary.value = summary
                updateNotification(summary)
                reportFailure(deviceId, summary, uploaded, total)
            } catch (e: Exception) {
                val summary = "备份失败：${e.message ?: "未知错误"}"
                SyncStateHolder.phase.value = SyncPhase.FAILED
                SyncStateHolder.summary.value = summary
                updateNotification(summary)
                reportFailure(deviceId, summary, uploaded, total)
            }
        }
    }

    private suspend fun reportFailure(deviceId: String, summary: String, uploaded: Int, total: Int) {
        val now = System.currentTimeMillis()
        api.heartbeat(
            deviceId, summary = summary, hasNew = false,
            uploaded = uploaded, total = total, syncAt = now,
        )
    }

    private fun startText(reason: SyncReason, hasOtp: Boolean): String = when (reason) {
        SyncReason.WEB -> "网页端请求同步，正在同步"
        SyncReason.LOCAL -> if (hasOtp) "收到验证码，正在同步" else "发现新的短信，正在同步"
    }

    private fun orgName(msg: SmsMessage, hasOtp: Boolean): String {
        val org = msg.title?.takeIf { it.isNotBlank() }
            ?: msg.address.takeIf { it.isNotBlank() }
            ?: "短信"
        return if (hasOtp) "$org 验证码 · 正在同步" else "$org · 正在同步"
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "短信同步备份",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "短信自动备份常驻通知"
                setShowBadge(false)
                setSound(null, null)
                vibrationPattern = null
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotice(body: String) {
        val notification = buildNotification(body, notifyTitle)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
    }

    private fun updateNotification(body: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(body, notifyTitle))
    }

    private fun buildNotification(body: String, title: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            notifyTarget?.let { target ->
                putExtra(EXTRA_SMS_ID, target.id)
                putExtra(EXTRA_SMS_ADDRESS, target.address)
                putExtra(EXTRA_SMS_DATE, target.date)
                putExtra(EXTRA_SMS_OTP, target.otp)
                putExtra(EXTRA_SMS_TITLE, target.title)
                putExtra(EXTRA_SMS_BODY, target.body.take(120))
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_sms_sync)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }
}
