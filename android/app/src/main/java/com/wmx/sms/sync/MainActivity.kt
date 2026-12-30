package com.wmx.sms.sync

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var prefs: AppPrefs
    private lateinit var api: ApiClient

    private val smsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        smsGranted = result[android.Manifest.permission.READ_SMS] == true
        notifGranted = result[android.Manifest.permission.POST_NOTIFICATIONS] == true
    }

    private var smsGranted by mutableStateOf(false)
    private var notifGranted by mutableStateOf(false)
    private var batteryWhitelisted by mutableStateOf(false)
    private var highlightId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        api = ApiClient()
        SyncStateHolder.lastDetectTime.value = prefs.lastDetectTime
        SyncStateHolder.lastSyncTime.value = prefs.lastSyncTime
        SyncStateHolder.summary.value = prefs.lastBackupSummary
        highlightId = intent.getStringExtra(SmsSyncService.EXTRA_SMS_ID)

        requestPermissions()
        loadMessages()
        SmsSyncService.start(this)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(
                        smsGranted = smsGranted,
                        notifGranted = notifGranted,
                        batteryWhitelisted = batteryWhitelisted,
                        highlightId = highlightId,
                        onDetect = ::runDetect,
                        onBackup = { SmsSyncService.startManual(this@MainActivity) },
                        onRequestBattery = ::requestIgnoreBatteryOptimizations,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        smsGranted = checkSelfPermission(android.Manifest.permission.READ_SMS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        notifGranted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        batteryWhitelisted = batteryIgnoringOptimization()
    }


    private fun batteryIgnoringOptimization(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
        }
    }

    private fun requestPermissions() {
        val needed = mutableListOf(android.Manifest.permission.READ_SMS)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            needed += android.Manifest.permission.POST_NOTIFICATIONS
        }
        smsPermissionLauncher.launch(needed.toTypedArray())
    }

    private fun loadMessages() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                if (smsGranted) SmsReader.readAll(this@MainActivity) else emptyList()
            }
            SyncStateHolder.messages.value = list
        }
    }

    private fun runDetect() {
        lifecycleScope.launch {
            val reach = api.pingReachable()
            SyncStateHolder.reachable.value = reach
            if (!reach) {
                SyncStateHolder.linkConnected.value = false
            } else {
                val status = api.refreshStatus(prefs.deviceId, prefs.lastRefreshAt)
                SyncStateHolder.linkConnected.value = status.connected
                if (status.refreshAt > 0L) prefs.lastRefreshAt = status.refreshAt
                if (status.connected) api.heartbeat(prefs.deviceId)
            }
            val now = System.currentTimeMillis()
            prefs.lastDetectTime = now
            SyncStateHolder.lastDetectTime.value = now
        }
    }

    @Composable
    private fun MainScreen(
        smsGranted: Boolean,
        notifGranted: Boolean,
        batteryWhitelisted: Boolean,
        highlightId: String?,
        onDetect: () -> Unit,
        onBackup: () -> Unit,
        onRequestBattery: () -> Unit,
    ) {
        val reachable by SyncStateHolder.reachable
        val linkConnected by SyncStateHolder.linkConnected
        val phase by SyncStateHolder.phase
        val progressUploaded by SyncStateHolder.progressUploaded
        val progressTotal by SyncStateHolder.progressTotal
        val summary by SyncStateHolder.summary
        val lastDetectTime by SyncStateHolder.lastDetectTime
        val lastSyncTime by SyncStateHolder.lastSyncTime
        val messages by SyncStateHolder.messages
        val statsLabel by SyncStateHolder.statsLabel

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("短信同步器", style = MaterialTheme.typography.headlineSmall)

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PermissionRow("读取短信 (READ_SMS)", smsGranted)
                    PermissionRow("通知权限 (POST_NOTIFICATIONS)", notifGranted)
                    PermissionRow("电池不优化 (后台保活)", batteryWhitelisted)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onRequestBattery) { Text("电池优化") }
                    }
                    Text(
                        "后台常驻说明：① 允许后台常驻 / 自启动；② 电池与电源管理设为不优化（解除后台限制）；" +
                            "③ 授予短信与通知权限。后台同步由前台常驻通知、短信广播与数据库监听维持；" +
                            "国产 ROM 自启动无统一公开接口，请在系统电池与后台管理中手动允许。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("连通检测", style = MaterialTheme.typography.titleMedium)
                    Text("网络状态：${if (reachable) "可达" else "不可达"}")
                    Text("短信链路：${describeLink(lastDetectTime > 0L, linkConnected)}")
                    if (lastDetectTime > 0L) {
                        Text("最近检测时间：${formatTime(lastDetectTime)}")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = onDetect) { Text("检测连通") }
                        if (phase == SyncPhase.SYNCING) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("本机短信（${messages.size}）", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.weight(1f))
                        Button(onClick = onBackup, enabled = phase != SyncPhase.SYNCING) {
                            Text(buttonLabel(phase))
                        }
                    }
                    if (summary.isNotBlank()) Text(summary)
                    if (phase == SyncPhase.SYNCING && progressTotal > 0) {
                        Text("正在同步 $progressUploaded / $progressTotal 条")
                    }
                    if (lastSyncTime > 0L) {
                        Text("最近同步时间：${formatTime(lastSyncTime)}")
                    }
                    if (statsLabel.isNotBlank()) Text(statsLabel)
                    if (!smsGranted) {
                        Text(
                            "未授予短信权限，本机短信列表暂不可见",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(messages) { sms ->
                    SmsRow(sms, highlightId)
                }
            }
        }
    }

    @Composable
    private fun PermissionRow(label: String, granted: Boolean) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label)
            Text(
                if (granted) "已授权" else "已拒绝",
                color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }

    @Composable
    private fun SmsRow(sms: SmsMessage, highlightId: String?) {
        val highlighted = highlightId != null && sms.id == highlightId
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (highlighted) Color(0xFFE3F0FF) else MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text(if (sms.address.isBlank()) "未知号码" else sms.address, style = MaterialTheme.typography.titleSmall)
                    Text(if (sms.type == "out") "已发出" else "收件", style = MaterialTheme.typography.bodySmall)
                }
                if (!sms.title.isNullOrBlank()) {
                    Text("【${sms.title}】", style = MaterialTheme.typography.bodySmall)
                }
                Text(formatTime(sms.date), style = MaterialTheme.typography.bodySmall)
                Text(sms.body.take(120), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    private fun describeLink(detected: Boolean, connected: Boolean): String = when {
        !detected -> "未检测"
        connected -> "已连接"
        else -> "网络·服务异常"
    }

    private fun buttonLabel(phase: SyncPhase): String = when (phase) {
        SyncPhase.SYNCING -> "同步中…"
        SyncPhase.FAILED -> "重试备份"
        SyncPhase.SUCCESS, SyncPhase.IDLE -> "备份到云端"
    }

    private fun formatTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
}
