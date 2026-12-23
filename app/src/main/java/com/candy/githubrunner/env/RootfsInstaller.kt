package com.candy.githubrunner.env

import android.content.Context
import android.system.Os
import com.candy.githubrunner.data.LogRepository
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 負責首次部署完整 Linux 執行環境：
 * 步驟 1：下載 Ubuntu 24.04 ARM64 Base rootfs
 * 步驟 2：解壓至 App 私有目錄並寫入 DNS 與 apt 相容設定
 * 步驟 3：透過 PRoot 執行 apt 安裝 .NET / GitHub Runner 必要套件
 * 步驟 4：查詢 GitHub API 下載最新版 actions-runner-linux-arm64 並解壓
 */
class RootfsInstaller(
    private val context: Context,
    private val proot: ProotExecutor
) {
    companion object {
        private const val UBUNTU_RELEASE_BASE =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"
        private const val UBUNTU_FALLBACK_URL =
            "https://partner-images.canonical.com/oci/noble/current/ubuntu-noble-oci-arm64-root.tar.gz"
        private const val GITHUB_RUNNER_API =
            "https://api.github.com/repos/actions/runner/releases/latest"
    }

    private val readyMarkerFile: File
        get() = File(proot.rootfsDir, "root/actions-runner/.env_ready")

    /** 檢查完整環境（Ubuntu + Runner 執行檔）是否已安裝完成 */
    fun isEnvironmentReady(): Boolean {
        val runSh = File(proot.rootfsDir, "root/actions-runner/run.sh")
        return readyMarkerFile.exists() && runSh.exists()
    }

    /** 檢查 Runner 是否已完成 ./config.sh 註冊 */
    fun isRunnerConfigured(): Boolean {
        return File(proot.rootfsDir, "root/actions-runner/.runner").exists()
    }

    /**
     * 執行完整四階段環境建置
     */
    fun installAll(onProgress: (Int) -> Unit) {
        proot.checkProotBinaries().getOrThrow()

        val rootfs = proot.rootfsDir
        val downloadDir = File(context.cacheDir, "downloads").apply { mkdirs() }
        val rootfsTar = File(downloadDir, "ubuntu-arm64.tar.gz")

        // === 階段 1：下載 Ubuntu 24.04 ARM64 Rootfs (0% ~ 25%) ===
        onProgress(2)
        val ubuntuUrl = resolveUbuntuBaseUrl()
        LogRepository.append("步驟 1/4：下載 Ubuntu 24.04 ARM64 Rootfs...")
        LogRepository.append("來源：$ubuntuUrl")
        downloadFile(ubuntuUrl, rootfsTar) { dlPct ->
            onProgress(2 + (dlPct * 0.23).toInt())
        }

        // === 階段 2：解壓 Rootfs 並寫入基礎系統設定 (25% ~ 50%) ===
        LogRepository.append("步驟 2/4：解壓 Ubuntu 檔案系統 (請稍候)...")
        if (rootfs.exists()) {
            rootfs.deleteRecursively()
        }
        rootfs.mkdirs()

        TarExtractor.extractTarGz(rootfsTar, rootfs) { entries ->
            // Ubuntu Base 約 4000~5000 個項目，用來粗估進度條
            val pct = 25 + ((entries.coerceAtMost(4500) / 4500.0) * 23).toInt()
            onProgress(pct)
        }
        rootfsTar.delete() // 釋放快取空間

        configureBaseSystemFiles(rootfs)
        onProgress(50)

        // === 階段 3：安裝 .NET 與 GitHub Runner 依賴套件 (50% ~ 80%) ===
        LogRepository.append("步驟 3/4：透過 PRoot 安裝系統依賴 (ca-certificates, curl, git, libicu, libssl)...")
        val aptScript = """
            set -e
            apt-get update -y
            apt-get install -y --no-install-recommends \
                ca-certificates \
                curl \
                git \
                jq \
                tar \
                gzip \
                unzip \
                libicu74 \
                libssl3t64 \
                libkrb5-3 \
                zlib1g \
                liblttng-ust1t64 \
                python3 \
                bash
            apt-get clean
            rm -rf /var/lib/apt/lists/*
        """.trimIndent()

        val aptExit = proot.runAndWait(aptScript) { line ->
            LogRepository.append("[apt] $line")
        }
        if (aptExit != 0) {
            throw RuntimeException("apt 安裝依賴失敗，結束碼：$aptExit")
        }
        onProgress(80)

        // === 階段 4：下載最新版 GitHub actions/runner (80% ~ 100%) ===
        LogRepository.append("步驟 4/4：查詢最新版 GitHub Actions Runner (linux-arm64)...")
        val runnerDownloadUrl = resolveLatestRunnerUrl()
        LogRepository.append("下載 Runner：$runnerDownloadUrl")

        val runnerTar = File(downloadDir, "actions-runner.tar.gz")
        downloadFile(runnerDownloadUrl, runnerTar) { dlPct ->
            onProgress(80 + (dlPct * 0.15).toInt())
        }

        val runnerDir = File(rootfs, "root/actions-runner").apply { mkdirs() }
        LogRepository.append("正在解壓 actions-runner...")
        TarExtractor.extractTarGz(runnerTar, runnerDir)
        runnerTar.delete()

        // 確保關鍵腳本具備可執行權限
        listOf("config.sh", "run.sh", "run-helper.sh.template", "env.sh").forEach { scriptName ->
            val f = File(runnerDir, scriptName)
            if (f.exists()) {
                try {
                    Os.chmod(f.absolutePath, 0x1ED) // 0755
                } catch (_: Exception) {
                }
            }
        }

        // 寫入完成標記
        readyMarkerFile.writeText("ok")
        onProgress(100)
        LogRepository.append("環境建置全部完成！請填寫 Repo URL 與 Token 後啟動 Runner。")
    }

    /**
     * 寫入 DNS 與 apt PRoot 相容設定
     */
    private fun configureBaseSystemFiles(rootfs: File) {
        // 1. 強制覆寫 /etc/resolv.conf (先刪除可能存在的壞掉 symlink)
        val resolvFile = File(rootfs, "etc/resolv.conf")
        resolvFile.parentFile?.mkdirs()
        try {
            Os.remove(resolvFile.absolutePath)
        } catch (_: Exception) {
            resolvFile.delete()
        }
        resolvFile.writeText(
            """
            nameserver 8.8.8.8
            nameserver 1.1.1.1
            """.trimIndent() + "\n"
        )

        // 2. 寫入 /etc/hosts 確保 localhost 解析正常
        val hostsFile = File(rootfs, "etc/hosts")
        hostsFile.writeText("127.0.0.1 localhost\n::1 localhost\n")

        // 3. 關閉 apt 的 _apt 使用者沙盒降權，避免 PRoot 下權限報錯
        val aptSandboxConf = File(rootfs, "etc/apt/apt.conf.d/99proot-sandbox")
        aptSandboxConf.parentFile?.mkdirs()
        aptSandboxConf.writeText("APT::Sandbox::User \"root\";\n")
    }

    /**
     * 動態解析 Ubuntu 24.04 最新小版號的 arm64 rootfs 下載網址
     */
    private fun resolveUbuntuBaseUrl(): String {
        return try {
            val sumsText = httpGetText("${UBUNTU_RELEASE_BASE}SHA256SUMS")
            val regex = Regex("""(ubuntu-base-24\.04(?:\.\d+)?-base-arm64\.tar\.gz)""")
            val match = regex.find(sumsText)
            if (match != null) {
                UBUNTU_RELEASE_BASE + match.groupValues[1]
            } else {
                UBUNTU_FALLBACK_URL
            }
        } catch (e: Exception) {
            LogRepository.append("查詢 Ubuntu 版本索引失敗，改用備援映像檔：${e.message}")
            UBUNTU_FALLBACK_URL
        }
    }

    /**
     * 透過 GitHub Release API 取得最新 linux-arm64 actions-runner 下載網址
     */
    private fun resolveLatestRunnerUrl(): String {
        val jsonStr = httpGetText(GITHUB_RUNNER_API)
        val root = JSONObject(jsonStr)
        val assets = root.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.getString("name")
            if (name.startsWith("actions-runner-linux-arm64-") && name.endsWith(".tar.gz") && !name.contains("noexternals")) {
                return asset.getString("browser_download_url")
            }
        }
        throw IllegalStateException("在 GitHub Release 中找不到 actions-runner-linux-arm64 套件")
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "AndroidGitHubRunner/1.0")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw RuntimeException("HTTP 錯誤 ${conn.responseCode}: $urlStr")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFile(urlStr: String, destFile: File, onProgress: (Int) -> Unit) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "AndroidGitHubRunner/1.0")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw RuntimeException("下載失敗 HTTP ${conn.responseCode}: $urlStr")
            }
            val totalBytes = conn.contentLengthLong
            var downloadedBytes = 0L
            var lastReportedPct = -1

            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(65536)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        if (totalBytes > 0) {
                            val pct = ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            onProgress(100)
        } finally {
            conn.disconnect()
        }
    }
}
