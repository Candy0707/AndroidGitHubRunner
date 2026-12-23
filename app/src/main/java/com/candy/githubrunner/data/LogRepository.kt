package com.candy.githubrunner.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全域即時日誌與服務狀態集中管理庫
 * 採用固定容量環形緩衝區避免長時間背景執行造成 OOM
 */
object LogRepository {
    private const val MAX_LINES = 800
    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    enum class RunnerState(val label: String) {
        IDLE("待機中 (IDLE)"),
        INSTALLING("環境初始化中..."),
        CONFIGURING("正在註冊 Runner..."),
        RUNNING("背景運行中 (ONLINE)"),
        STOPPING("正在停止..."),
        ERROR("發生錯誤")
    }

    private val _logs = MutableStateFlow("")
    val logs: StateFlow<String> = _logs.asStateFlow()

    private val _state = MutableStateFlow(RunnerState.IDLE)
    val state: StateFlow<RunnerState> = _state.asStateFlow()

    private val _installProgress = MutableStateFlow<Int?>(null)
    val installProgress: StateFlow<Int?> = _installProgress.asStateFlow()

    /**
     * 新增一筆帶時間戳的日誌並通知 UI 更新
     */
    fun append(message: String) {
        val timestamp = timeFormat.format(Date())
        val line = "[$timestamp] $message"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            _logs.value = buffer.joinToString("\n")
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = ""
        }
    }

    fun updateState(newState: RunnerState) {
        _state.value = newState
    }

    fun updateInstallProgress(percent: Int?) {
        _installProgress.value = percent
    }
}
