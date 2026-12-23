package com.candy.githubrunner.data

import android.content.Context
import android.os.Build

/**
 * GitHub Self-hosted Runner 設定模型
 *
 * @property repoUrl 目標儲存庫或組織網址 (例如 https://github.com/owner/repo)
 * @property token GitHub 產生的短效 Registration Token
 * @property runnerName 顯示於 GitHub 網頁的 Runner 名稱
 * @property labels 自訂標籤 (逗號分隔，預設帶入 android,arm64)
 * @property autoStartOnBoot 是否在裝置開機時自動背景啟動 Runner
 */
data class RunnerConfig(
    val repoUrl: String = "",
    val token: String = "",
    val runnerName: String = "android-${Build.MODEL.replace(" ", "-").lowercase()}",
    val labels: String = "self-hosted,linux,arm64,android",
    val autoStartOnBoot: Boolean = false
)

/**
 * 負責將 Runner 設定持久化至 SharedPreferences
 */
object RunnerConfigStore {
    private const val PREF_NAME = "gh_runner_prefs"
    private const val KEY_REPO_URL = "repo_url"
    private const val KEY_TOKEN = "token"
    private const val KEY_RUNNER_NAME = "runner_name"
    private const val KEY_LABELS = "labels"
    private const val KEY_AUTO_START = "auto_start"

    fun load(context: Context): RunnerConfig {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val defaultName = "android-${Build.MODEL.replace(" ", "-").lowercase()}"
        return RunnerConfig(
            repoUrl = prefs.getString(KEY_REPO_URL, "")?.trim().orEmpty(),
            token = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty(),
            runnerName = prefs.getString(KEY_RUNNER_NAME, defaultName)?.trim().orEmpty()
                .ifEmpty { defaultName },
            labels = prefs.getString(KEY_LABELS, "self-hosted,linux,arm64,android")?.trim().orEmpty(),
            autoStartOnBoot = prefs.getBoolean(KEY_AUTO_START, false)
        )
    }

    fun save(context: Context, config: RunnerConfig) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_REPO_URL, config.repoUrl.trim())
            .putString(KEY_TOKEN, config.token.trim())
            .putString(KEY_RUNNER_NAME, config.runnerName.trim())
            .putString(KEY_LABELS, config.labels.trim())
            .putBoolean(KEY_AUTO_START, config.autoStartOnBoot)
            .apply()
    }
}
