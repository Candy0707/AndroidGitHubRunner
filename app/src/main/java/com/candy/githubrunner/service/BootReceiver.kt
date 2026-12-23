package com.candy.githubrunner.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.candy.githubrunner.data.LogRepository
import com.candy.githubrunner.data.RunnerConfigStore
import com.candy.githubrunner.env.ProotExecutor
import com.candy.githubrunner.env.RootfsInstaller

/**
 * 監聽系統開機完成廣播，若使用者已開啟「開機自動啟動」且 Runner 已註冊，
 * 自動在背景拉起 RunnerService。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }

        val config = RunnerConfigStore.load(context)
        if (!config.autoStartOnBoot) return

        val installer = RootfsInstaller(context, ProotExecutor(context))
        if (installer.isEnvironmentReady() && installer.isRunnerConfigured()) {
            LogRepository.append("偵測到系統開機，自動背景啟動 GitHub Runner...")
            val serviceIntent = Intent(context, RunnerService::class.java).apply {
                this.action = RunnerService.ACTION_START_RUNNER
            }
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }
}
