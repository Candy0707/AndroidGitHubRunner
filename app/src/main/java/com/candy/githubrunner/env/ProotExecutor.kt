package com.candy.githubrunner.env

import android.content.Context
import java.io.File

/**
 * 封裝 libproot.so 呼叫邏輯
 *
 * 核心避坑設計：
 * 1. 從 nativeLibraryDir 呼叫偽裝成 .so 的 proot 執行檔，繞過 Android 10+ W^X 限制
 * 2. 外層設定 LD_LIBRARY_PATH 讓 proot 能載入 libtalloc.so 與 libandroid-shmem.so
 * 3. 內層使用 `/usr/bin/env -i` 徹底清空 Android 環境變數，避免 Bionic .so 汙染 Ubuntu glibc
 * 4. 注入 .NET 專用的 PRoot 防崩潰參數 (DOTNET_EnableWriteXorExecute=0 與 GCHeapHardLimit)
 */
class ProotExecutor(private val context: Context) {

    /** Ubuntu rootfs 根目錄 */
    val rootfsDir: File
        get() = File(context.filesDir, "ubuntu-rootfs")

    /** PRoot 專用暫存目錄 (必須可寫) */
    private val prootTmpDir: File
        get() = File(context.cacheDir, "proot_tmp").apply { mkdirs() }

    /** APK 解壓出的原生函式庫目錄 */
    private val nativeLibDir: String
        get() = context.applicationInfo.nativeLibraryDir

    /**
     * 檢查 jniLibs 中的 proot 與所有相依函式庫是否皆已就緒
     */
    fun checkProotBinaries(): Result<Unit> {
        val proot = File(nativeLibDir, "libproot.so")
        val loader = File(nativeLibDir, "libproot_loader.so")
        val talloc = File(nativeLibDir, "libtalloc.so")
        val shmem = File(nativeLibDir, "libandroid-shmem.so")

        val missing = listOf(proot, loader, talloc, shmem).filterNot { it.exists() }
        return if (missing.isEmpty()) {
            Result.success(Unit)
        } else {
            Result.failure(
                IllegalStateException(
                    "缺少必要原生執行檔：${missing.joinToString { it.name }}。" +
                        "請確認是否透過 GitHub Actions 建置或已手動放入 jniLibs/arm64-v8a/"
                )
            )
        }
    }

    /**
     * 建立一個在 Ubuntu PRoot 環境內執行 bash 指令的 ProcessBuilder
     *
     * @param shellCommand 欲在 Ubuntu 內執行的 bash 指令字串
     * @param workDir Ubuntu 內部的工作目錄 (預設 /root)
     * @param extraGuestEnv 額外傳遞給 Ubuntu 內部程式的環境變數
     */
    fun buildCommand(
        shellCommand: String,
        workDir: String = "/root",
        extraGuestEnv: Map<String, String> = emptyMap()
    ): ProcessBuilder {
        val prootBin = File(nativeLibDir, "libproot.so").absolutePath
        val prootLoader = File(nativeLibDir, "libproot_loader.so").absolutePath

        // 確保共享記憶體對應目錄存在
        File(rootfsDir, "tmp").mkdirs()

        val cmd = mutableListOf(
            prootBin,
            "--kill-on-exit",            // 父程序結束時自動清理所有子程序
            "--link2symlink",            // 將硬連結轉換為軟連結，避免 apt/dpkg 在 Android 失敗
            "-0",                        // 模擬 root (uid=0, gid=0)
            "-r", rootfsDir.absolutePath,
            "-w", workDir,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${rootfsDir.absolutePath}/tmp:/dev/shm"
        )

        // 使用 env -i 清空外層 Android 變數，建立乾淨的 Linux Guest 環境
        cmd += listOf(
            "/usr/bin/env", "-i",
            "HOME=/root",
            "USER=root",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
            "DEBIAN_FRONTEND=noninteractive",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            // 允許 GitHub Actions Runner 以 root 身分執行
            "RUNNER_ALLOW_RUNASROOT=1",
            // 關鍵：關閉 .NET Write-Xor-Execute 避免在 Android/PRoot 觸發 Segfault
            "DOTNET_EnableWriteXorExecute=0",
            // 關鍵：限制 .NET GC 堆積上限為 512MB，避免 Android 殺背景進程
            "DOTNET_GCHeapHardLimit=0x20000000",
            // 避免部分 ARM64 核心下 ICU 載入異常時直接崩潰
            "DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=false"
        )

        // 附加額外的 Guest 環境變數
        extraGuestEnv.forEach { (k, v) ->
            cmd += "$k=$v"
        }

        // 交由 Ubuntu 內的 bash 執行實際腳本
        cmd += listOf("/bin/bash", "-lc", shellCommand)

        return ProcessBuilder(cmd).apply {
            redirectErrorStream(true)
            // 設定外層 Host (Android) 專供 proot 本身使用的環境變數
            environment().apply {
                put("LD_LIBRARY_PATH", nativeLibDir)
                put("PROOT_LOADER", prootLoader)
                put("PROOT_TMP_DIR", prootTmpDir.absolutePath)
                // 關閉 seccomp 加速可大幅提升跨 Android 機型與核心版本的相容性
                put("PROOT_NO_SECCOMP", "1")
            }
        }
    }

    /**
     * 同步執行單次 PRoot 指令並逐行回傳輸出
     *
     * @return 指令結束碼 (0 表示成功)
     */
    fun runAndWait(
        shellCommand: String,
        workDir: String = "/root",
        extraGuestEnv: Map<String, String> = emptyMap(),
        onOutputLine: (String) -> Unit
    ): Int {
        val process = buildCommand(shellCommand, workDir, extraGuestEnv).start()
        process.inputStream.bufferedReader().use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                onOutputLine(line!!)
            }
        }
        return process.waitFor()
    }
}
