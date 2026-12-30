package com.wmx.sms.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * 新短信到达广播：先把服务拉起刷新本机可见列表，再触发一次后台增量同步。
 * 广播只做触发，不解析落库；短信条目可见性与上传成败完全解耦。
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        // 解析到达短信（校验广播来源合法）；列表由服务读取 Provider 后刷新。
        @Suppress("UNUSED_VARIABLE")
        val incoming = Telephony.Sms.Intents.getMessagesFromIntent(intent)

        val serviceIntent = Intent(context, SmsSyncService::class.java).apply {
            action = SmsSyncService.ACTION_RECEIVER_REFRESH
        }
        androidx.core.content.ContextCompat.startForegroundService(context, serviceIntent)
    }
}
