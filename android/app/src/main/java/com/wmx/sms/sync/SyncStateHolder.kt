package com.wmx.sms.sync

import androidx.compose.runtime.mutableStateOf

/** 同步阶段状态：空闲 / 同步中 / 成功 / 失败（失败批次保留，下一轮轮询或手动重试自动上传）。 */
enum class SyncPhase { IDLE, SYNCING, SUCCESS, FAILED }

/** 本次同步触发来源：网页端请求 / 本机发现新短信。 */
enum class SyncReason { WEB, LOCAL }

/**
 * 轻量可观察状态持有器（单例）：前台服务写入，Activity 通过 Comppose `mutableStateOf` 观察。
 * 不绑定复杂 Binder；所有字段为主线程安全的 Compose 状态。
 */
object SyncStateHolder {
    val reachable = mutableStateOf(false)
    val linkConnected = mutableStateOf(false)
    val phase = mutableStateOf(SyncPhase.IDLE)
    val progressUploaded = mutableStateOf(0)
    val progressTotal = mutableStateOf(0)
    val summary = mutableStateOf("")
    val lastDetectTime = mutableStateOf(0L)
    val lastSyncTime = mutableStateOf(0L)
    val messages = mutableStateOf<List<SmsMessage>>(emptyList())
    val statsLabel = mutableStateOf("")
}
