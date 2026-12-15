package com.hypergym.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hypergym.data.TrainingDay

/**
 * App 级 UI 状态（由 MainActivity 持有并更新，Compose 订阅渲染）。
 * 手环联通逻辑仍全部在 MainActivity，这里只负责展示。
 */
class UiState {
    /** 连接状态（P 码流程文本） */
    var status by mutableStateOf("等待连接...")

    /** 存储后端描述 + 已存天数 */
    var storage by mutableStateOf("存储: 初始化中...")

    /** true=SAF 目录模式（安全），false=内部存储（卸载会丢） */
    var storageSafe by mutableStateOf(false)

    /** 已解析的训练日数据（数据页图表/列表用） */
    var days by mutableStateOf<List<TrainingDay>>(emptyList())

    /** 调试日志（最新在前） */
    val logLines = mutableStateListOf<String>()

    /** 最近收到的原始 JSON 消息（最新在前） */
    val receivedLines = mutableStateListOf<String>()

    /** intervals.icu 同步配置（由 MainActivity 从 SharedPreferences 载入 / 写回） */
    var intervalsKey by mutableStateOf("")
    var intervalsAthlete by mutableStateOf("0")
    var intervalsAuto by mutableStateOf(true)

    /** App 是否内置了 intervals.icu 的 API key（内置时界面不再出现输入框） */
    var intervalsBuiltin by mutableStateOf(false)

    /** intervals.icu 同步状态文案（未配置 / 已配置 / 最近一次结果） */
    var intervalsStatus by mutableStateOf("")

    /** 小米运动健康：是否已登录（已存凭据）+ 状态文案 */
    var miLogin by mutableStateOf(false)
    var miStatus by mutableStateOf("未登录小米账号")
    var miSyncInfo by mutableStateOf("")
    var miAuto by mutableStateOf(true)
}

/** 传输页按钮的回调（由 MainActivity 提供实现） */
data class AppCallbacks(
    val onClear: () -> Unit,
    val onReconnect: () -> Unit,
    val onSendTest: () -> Unit,
    val onPickFolder: () -> Unit,
    val onReload: () -> Unit,
    val onDeleteDay: (String) -> Unit,
    val onIntervalsConfig: (apiKey: String, athleteId: String, auto: Boolean) -> Unit,
    val onIntervalsBackfill: () -> Unit,
    val onMiLogin: () -> Unit,
    val onMiProbe: () -> Unit,
    val onMiShareProbe: () -> Unit,
    val onMiSyncNow: () -> Unit,
    val onMiBackfill: () -> Unit,
    val onMiAutoChange: (Boolean) -> Unit,
)
