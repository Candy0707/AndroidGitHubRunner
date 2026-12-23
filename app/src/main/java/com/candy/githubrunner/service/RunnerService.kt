package com.candy.githubrunner.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.candy.githubrunner.MainActivity
import com.candy.githubrunner.R
import com.candy.githubrunner.data.LogRepository
import com.candy.githubrunner.data.LogRepository.RunnerState
import com.candy.githubrunner.data.RunnerConfig
import com.candy.githubrunner.data.RunnerConfigStore
import com.candy.githubrunner.env.ProotExecutor
import com.candy.githubrunner.env.RootfsInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * GitHub Self-hosted Runner 背景常駐前景服務
 *
 * 功能職責：
 * 1. 執行環境初始化 (ACTION_INSTALL_ENV)
 * 2. 自動註冊 config.sh 並背景循環執行 run.sh (ACTION_START_RUNNER / ACTION_RECONFIGURE)
 * 3. 異常斷線時採用指數退避 (5s -> 10s -> 20s -> 60s) 自動重連
 * 4. 持有 PARTIAL_WAKE_LOCK 與 WifiLock 確保螢幕關閉時不休眠、不斷網
 */
class RunnerService : Service() {

    companion object {
        const val ACTION_INSTALL_ENV = "com.candy.githubrunner.action.INSTALL_ENV"
        const val ACTION_START_RUNNER = "com.candy.githubrunner.action.START_RUNNER"
        const val ACTION_RECONFIGURE = "com.candy.githubrunner.action.RECONFIGURE"
        const val ACTION_STOP_RUNNER = "com.candy.githubrunner.action.STOP_RUNNER"

        private const val CHANNEL_ID = "github_runner_service_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var proot: ProotExecutor
    private lateinit var installer: RootfsInstaller

    private var activeJob: Job? = null
    @Volatile
    private var currentProcess: Process? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        proot = ProotExecutor(applicationContext)
        installer = RootfsInstaller(applicationContext, proot)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_INSTALL_ENV -> startInstallTask()
            ACTION_START_RUNNER -> startRunnerTask(forceReconfigure = false)
            ACTION_RECONFIGURE -> startRunnerTask(forceReconfigure = true)
            ACTION_STOP_RUNNER -> stopRunnerAndSelf()
        }
        // 若遭系統回收，待資源釋放後自動重新建立服務
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopCurrentProcess()
        releaseLocks()
        serviceScope.cancel()
        LogRepository.updateState(RunnerState.IDLE)
        super.onDestroy()
    }

    /**
     * 啟動環境安裝任務
     */
    private fun startInstallTask() {
        if (activeJob?.isActive == true) {
            LogRepository.append("已有任務執行中，請先停止後再操作。")
            return
        }

        promoteToForeground("正在初始化 Ubuntu 與 Runner 環境...")
        acquireLocks()

        activeJob = serviceScope.launch {
            try {
                LogRepository.updateState(RunnerState.INSTALLING)
                installer.installAll { pct ->
                    LogRepository.updateInstallProgress(pct)
                    updateNotification("環境初始化中：$pct%")
                }
                LogRepository.updateState(RunnerState.IDLE)
                updateNotification("環境初始化完成，等待啟動")
            } catch (e: CancellationException) {
                LogRepository.append("環境初始化已取消。")
                LogRepository.updateState(RunnerState.IDLE)
            } catch (e: Exception) {
                LogRepository.append("環境初始化失敗：${e.message}")
                LogRepository.updateState(RunnerState.ERROR)
            } finally {
                LogRepository.updateInstallProgress(null)
                releaseLocks()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    /**
     * 啟動或重新註冊 GitHub Runner 並進入背景常駐監控迴圈
     */
    private fun startRunnerTask(forceReconfigure: Boolean) {
        if (activeJob?.isActive == true) {
            LogRepository.append("Runner 正在運行中。")
            return
        }

        val config = RunnerConfigStore.load(applicationContext)
        if (!installer.isEnvironmentReady()) {
            LogRepository.append("尚未完成環境初始化，請先點擊「初始化環境」。")
            LogRepository.updateState(RunnerState.ERROR)
            stopSelf()
            return
        }

        val needConfig = forceReconfigure || !installer.isRunnerConfigured()
        if (needConfig && (config.repoUrl.isBlank() || config.token.isBlank())) {
            LogRepository.append("首次啟動或重新註冊必須填寫 Repository URL 與 Registration Token。")
            LogRepository.updateState(RunnerState.ERROR)
            stopSelf()
            return
        }

        promoteToForeground("GitHub Runner 啟動中...")
        acquireLocks()

        activeJob = serviceScope.launch {
            try {
                // 若尚未註冊或使用者要求重新註冊，先執行 ./config.sh
                if (needConfig) {
                    LogRepository.updateState(RunnerState.CONFIGURING)
                    updateNotification("正在註冊 Runner：${config.runnerName}")
                    runConfigureScript(config)
                }

                // 進入背景保活主迴圈，異常結束時自動退避重啟
                var backoffSeconds = 5L
                while (isActive) {
                    LogRepository.updateState(RunnerState.RUNNING)
                    updateNotification("Runner 運行中：${config.runnerName}")
                    LogRepository.append("啟動 ./run.sh，等待 GitHub Actions 派發任務...")

                    val startTime = System.currentTimeMillis()
                    val exitCode = runRunnerDaemon()
                    val ranDurationSec = (System.currentTimeMillis() - startTime) / 1000

                    if (!isActive) break

                    LogRepository.append("Runner 程序結束 (exitCode=$exitCode，已運行 ${ranDurationSec}s)")
                    // 若穩定運行超過 60 秒才中斷，重置退避時間
                    if (ranDurationSec > 60) {
                        backoffSeconds = 5L
                    }

                    updateNotification("連線中斷，${backoffSeconds} 秒後自動重啟...")
                    LogRepository.append("${backoffSeconds} 秒後嘗試自動重啟 Runner...")
                    delay(backoffSeconds * 1000)
                    backoffSeconds = (backoffSeconds * 2).coerceAtMost(60L)
                }
            } catch (e: CancellationException) {
                LogRepository.append("已收到停止指令，Runner 已關閉。")
                LogRepository.updateState(RunnerState.IDLE)
            } catch (e: Exception) {
                LogRepository.append("Runner 發生異常：${e.message}")
                LogRepository.updateState(RunnerState.ERROR)
            } finally {
                stopCurrentProcess()
                releaseLocks()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    /**
     * 執行 ./config.sh --unattended --replace
     * 透過環境變數傳入 URL/Token/Name/Labels 避免單引號跳脫或指令注入問題
     */
    private fun runConfigureScript(config: RunnerConfig) {
        LogRepository.append("執行 config.sh 註冊至 ${config.repoUrl} ...")
        val env = mapOf(
            "GH_CFG_URL" to config.repoUrl,
            "GH_CFG_TOKEN" to config.token,
            "GH_CFG_NAME" to config.runnerName,
            "GH_CFG_LABELS" to config.labels
        )
        val cmd = """
            cd /root/actions-runner
            ./config.sh --unattended \
                --url "${'$'}GH_CFG_URL" \
                --token "${'$'}GH_CFG_TOKEN" \
                --name "${'$'}GH_CFG_NAME" \
                --labels "${'$'}GH_CFG_LABELS" \
                --work _work \
                --replace
        """.trimIndent()

        val process = proot.buildCommand(cmd, "/root/actions-runner", env).start()
        currentProcess = process
        process.inputStream.bufferedReader().use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                LogRepository.append("[config] ${line!!}")
            }
        }
        val exitCode = process.waitFor()
        currentProcess = null
        if (exitCode != 0) {
            throw RuntimeException("Runner 註冊失敗 (exitCode=$exitCode)，請確認 Token 是否過期。")
        }
        LogRepository.append("Runner 註冊成功！")
    }

    /**
     * 執行 ./run.sh 並串流輸出執行日誌
     */
    private fun runRunnerDaemon(): Int {
        val process = proot.buildCommand(
            shellCommand = "cd /root/actions-runner && ./run.sh",
            workDir = "/root/actions-runner"
        ).start()
        currentProcess = process

        process.inputStream.bufferedReader().use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                LogRepository.append(line!!)
            }
        }
        val code = process.waitFor()
        currentProcess = null
        return code
    }

    /**
     * 停止目前執行的任務與子程序，並結束前景服務
     */
    private fun stopRunnerAndSelf() {
        LogRepository.updateState(RunnerState.STOPPING)
        LogRepository.append("正在停止 Runner 服務...")
        stopCurrentProcess()
        activeJob?.cancel()
        activeJob = null
        releaseLocks()
        stopForegroundCompat()
        LogRepository.updateState(RunnerState.IDLE)
        stopSelf()
    }

    private fun stopCurrentProcess() {
        val proc = currentProcess ?: return
        currentProcess = null
        try {
            proc.destroy()
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "GitHubRunner::WorkerWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }

            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockMode, "GitHubRunner::WifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (e: Exception) {
            LogRepository.append("取得喚醒鎖失敗：${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun promoteToForeground(contentText: String) {
        val notification = buildNotification(contentText)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RunnerService::class.java).apply { action = ACTION_STOP_RUNNER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, "停止 Runner", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }
}
