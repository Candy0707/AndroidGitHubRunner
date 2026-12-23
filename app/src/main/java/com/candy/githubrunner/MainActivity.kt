package com.candy.githubrunner

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.candy.githubrunner.data.LogRepository
import com.candy.githubrunner.data.RunnerConfig
import com.candy.githubrunner.data.RunnerConfigStore
import com.candy.githubrunner.databinding.ActivityMainBinding
import com.candy.githubrunner.env.ProotExecutor
import com.candy.githubrunner.env.RootfsInstaller
import com.candy.githubrunner.service.RunnerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 主介面：提供設定輸入、環境初始化、背景服務啟停、電池最佳化豁免、
 * 即時終端日誌檢視，以及動態執行 Ubuntu PRoot 指令（例如 apt install）
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var proot: ProotExecutor
    private lateinit var installer: RootfsInstaller

    /** 追蹤目前正在執行的動態終端機指令任務，避免同時重複送出 */
    private var shellCmdJob: Job? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, "建議授予通知權限以穩定顯示背景執行狀態", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        proot = ProotExecutor(applicationContext)
        installer = RootfsInstaller(applicationContext, proot)

        requestNotificationPermissionIfNeeded()
        loadSavedConfigToUi()
        setupListeners()
        observeStateAndLogs()
        refreshEnvStatusText()
    }

    override fun onResume() {
        super.onResume()
        refreshEnvStatusText()
    }

    private fun loadSavedConfigToUi() {
        val cfg = RunnerConfigStore.load(this)
        binding.etRepoUrl.setText(cfg.repoUrl)
        binding.etToken.setText(cfg.token)
        binding.etRunnerName.setText(cfg.runnerName)
        binding.etLabels.setText(cfg.labels)
        binding.switchAutoStart.isChecked = cfg.autoStartOnBoot
    }

    private fun saveUiConfig(): RunnerConfig {
        val cfg = RunnerConfig(
            repoUrl = binding.etRepoUrl.text?.toString().orEmpty().trim(),
            token = binding.etToken.text?.toString().orEmpty().trim(),
            runnerName = binding.etRunnerName.text?.toString().orEmpty().trim(),
            labels = binding.etLabels.text?.toString().orEmpty().trim(),
            autoStartOnBoot = binding.switchAutoStart.isChecked
        )
        RunnerConfigStore.save(this, cfg)
        return cfg
    }

    private fun setupListeners() {
        binding.btnInstallEnv.setOnClickListener {
            saveUiConfig()
            dispatchServiceAction(RunnerService.ACTION_INSTALL_ENV)
        }

        binding.btnStart.setOnClickListener {
            saveUiConfig()
            dispatchServiceAction(RunnerService.ACTION_START_RUNNER)
        }

        binding.btnReconfig.setOnClickListener {
            saveUiConfig()
            dispatchServiceAction(RunnerService.ACTION_RECONFIGURE)
        }

        binding.btnStop.setOnClickListener {
            dispatchServiceAction(RunnerService.ACTION_STOP_RUNNER)
        }

        binding.switchAutoStart.setOnCheckedChangeListener { _, _ ->
            saveUiConfig()
        }

        binding.btnBatteryOpt.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }

        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("GitHubRunnerLog", binding.tvLog.text))
            Toast.makeText(this, "已複製日誌至剪貼簿", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLog.setOnClickListener {
            LogRepository.clear()
        }

        // 動態指令執行按鈕
        binding.btnRunCmd.setOnClickListener {
            executeDynamicShellCommand()
        }

        // 支援鍵盤按下「傳送 / Enter」直接執行指令
        binding.etShellCmd.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                executeDynamicShellCommand()
                true
            } else {
                false
            }
        }
    }

    /**
     * 在 Ubuntu PRoot 環境內動態執行使用者輸入的 bash 指令
     * 即使 Runner 正在背景運行中也可獨立執行（例如動態補裝 apt 套件或清理 _work 目錄）
     */
    private fun executeDynamicShellCommand() {
        val command = binding.etShellCmd.text?.toString()?.trim().orEmpty()
        if (command.isEmpty()) return

        if (!installer.isEnvironmentReady()) {
            Toast.makeText(this, "請先完成「初始化環境」後再執行指令", Toast.LENGTH_SHORT).show()
            return
        }

        if (shellCmdJob?.isActive == true) {
            Toast.makeText(this, "上一筆指令仍在執行中，請稍候", Toast.LENGTH_SHORT).show()
            return
        }

        binding.etShellCmd.setText("")
        binding.btnRunCmd.isEnabled = false
        binding.btnRunCmd.text = "執行中..."
        LogRepository.append("$ $command")

        shellCmdJob = lifecycleScope.launch {
            try {
                val exitCode = withContext(Dispatchers.IO) {
                    proot.runAndWait(
                        shellCommand = command,
                        workDir = "/root"
                    ) { line ->
                        LogRepository.append("[sh] $line")
                    }
                }
                LogRepository.append("[sh] 指令完成 (exitCode=$exitCode)")
            } catch (e: Exception) {
                LogRepository.append("[sh] 執行失敗：${e.message}")
            } finally {
                binding.btnRunCmd.isEnabled = true
                binding.btnRunCmd.text = "執行"
            }
        }
    }

    private fun observeStateAndLogs() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LogRepository.state.collect { state ->
                        binding.tvStatus.text = "狀態：${state.label}"
                        val isBusy = state == LogRepository.RunnerState.INSTALLING ||
                            state == LogRepository.RunnerState.CONFIGURING ||
                            state == LogRepository.RunnerState.RUNNING
                        binding.btnInstallEnv.isEnabled = !isBusy
                        binding.btnStart.isEnabled = !isBusy
                        binding.btnReconfig.isEnabled = !isBusy
                        binding.btnStop.isEnabled = isBusy
                        refreshEnvStatusText()
                    }
                }

                launch {
                    LogRepository.installProgress.collect { pct ->
                        if (pct == null) {
                            binding.progressInstall.visibility = View.GONE
                        } else {
                            binding.progressInstall.visibility = View.VISIBLE
                            binding.progressInstall.progress = pct
                        }
                    }
                }

                launch {
                    LogRepository.logs.collect { logText ->
                        binding.tvLog.text = logText
                        binding.scrollLog.post {
                            binding.scrollLog.fullScroll(ScrollView.FOCUS_DOWN)
                        }
                    }
                }
            }
        }
    }

    private fun refreshEnvStatusText() {
        val prootOk = proot.checkProotBinaries().isSuccess
        val envReady = installer.isEnvironmentReady()
        val configured = installer.isRunnerConfigured()

        binding.tvEnvStatus.text = when {
            !prootOk -> "執行環境：缺少 libproot.so（請透過 CI 建置 APK）"
            !envReady -> "執行環境：PRoot 就緒，尚未初始化 Ubuntu / Runner"
            !configured -> "執行環境：Ubuntu + Runner 就緒（尚未註冊）"
            else -> "執行環境：就緒且已完成註冊（可直接啟動）"
        }
    }

    private fun dispatchServiceAction(action: String) {
        val intent = Intent(this, RunnerService::class.java).apply {
            this.action = action
        }
        if (action == RunnerService.ACTION_STOP_RUNNER) {
            startService(intent)
        } else {
            ContextCompat.startForegroundService(this, intent)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "已加入電池最佳化豁免清單", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}
