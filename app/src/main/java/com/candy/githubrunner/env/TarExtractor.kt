package com.candy.githubrunner.env

import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 專為 Android 設計的 .tar.gz 解壓工具
 * 完整支援：
 * 1. POSIX 檔案權限還原 (確保 /bin/sh、apt、run.sh 具備執行權限)
 * 2. Symbolic Link 還原 (透過 android.system.Os.symlink)
 * 3. Hard Link 還原 (若檔案系統不支援硬連結則自動降級為軟連結或檔案複製)
 * 4. 跳過字元/區塊裝置檔避免非 Root 環境權限報錯
 */
object TarExtractor {

    /**
     * 解壓 .tar.gz 至目標目錄
     *
     * @param tarGzFile 來源壓縮檔
     * @param destDir 解壓目標根目錄
     * @param onProgress 回報已處理的檔案項目數量
     */
    fun extractTarGz(
        tarGzFile: File,
        destDir: File,
        onProgress: ((extractedEntries: Int) -> Unit)? = null
    ) {
        if (!destDir.exists()) {
            destDir.mkdirs()
        }

        val canonicalDestPath = destDir.canonicalPath
        var entryCount = 0

        FileInputStream(tarGzFile).use { fis ->
            BufferedInputStream(fis, 65536).use { bis ->
                GzipCompressorInputStream(bis).use { gzis ->
                    TarArchiveInputStream(gzis).use { tais ->
                        var entry: TarArchiveEntry? = tais.nextEntry
                        val copyBuffer = ByteArray(65536)

                        while (entry != null) {
                            val name = entry.name.removePrefix("./").removePrefix("/")
                            if (name.isEmpty()) {
                                entry = tais.nextEntry
                                continue
                            }

                            val outFile = File(destDir, name)
                            // 防範 Zip Slip 路徑遍歷攻擊
                            if (!outFile.canonicalPath.startsWith(canonicalDestPath)) {
                                throw SecurityException("偵測到非法解壓路徑: ${entry.name}")
                            }

                            when {
                                // 跳過裝置節點與 FIFO (非 Root 無法建立)
                                entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> {
                                    // 刻意忽略
                                }

                                entry.isDirectory -> {
                                    if (!outFile.exists()) {
                                        outFile.mkdirs()
                                    }
                                    applyModeSafe(outFile, entry.mode)
                                }

                                entry.isSymbolicLink -> {
                                    outFile.parentFile?.mkdirs()
                                    deleteExistingSafe(outFile)
                                    // 保留原始相對或絕對連結目標，由 PRoot 內部解析
                                    Os.symlink(entry.linkName, outFile.absolutePath)
                                }

                                entry.isLink -> {
                                    // 處理硬連結
                                    outFile.parentFile?.mkdirs()
                                    deleteExistingSafe(outFile)
                                    val targetName = entry.linkName.removePrefix("./").removePrefix("/")
                                    val linkTarget = File(destDir, targetName)
                                    try {
                                        Os.link(linkTarget.absolutePath, outFile.absolutePath)
                                    } catch (_: Exception) {
                                        // 部分 Android 檔案系統不允許硬連結，降級為複製實體檔案
                                        if (linkTarget.exists() && linkTarget.isFile) {
                                            linkTarget.copyTo(outFile, overwrite = true)
                                            applyModeSafe(outFile, entry.mode)
                                        }
                                    }
                                }

                                entry.isFile -> {
                                    outFile.parentFile?.mkdirs()
                                    deleteExistingSafe(outFile)
                                    FileOutputStream(outFile).use { fos ->
                                        var bytesRead: Int
                                        while (tais.read(copyBuffer).also { bytesRead = it } != -1) {
                                            fos.write(copyBuffer, 0, bytesRead)
                                        }
                                    }
                                    applyModeSafe(outFile, entry.mode)
                                }
                            }

                            entryCount++
                            if (entryCount % 250 == 0) {
                                onProgress?.invoke(entryCount)
                            }
                            entry = tais.nextEntry
                        }
                    }
                }
            }
        }
        onProgress?.invoke(entryCount)
    }

    /**
     * 安全刪除已存在的檔案或失效的軟連結
     * 注意：Java File.exists() 對壞掉的 symlink 會回傳 false，因此直接使用 Os.remove
     */
    private fun deleteExistingSafe(file: File) {
        try {
            Os.remove(file.absolutePath)
        } catch (_: Exception) {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    /**
     * 還原 POSIX 檔案權限，並確保擁有者至少具備讀寫權限以便後續操作
     */
    private fun applyModeSafe(file: File, mode: Int) {
        try {
            // 僅保留 rwx 權限位元 (0777)，忽略 setuid/setgid 避免非 Root 報錯
            val cleanMode = (mode and 0x1FF) or 0x180 // 至少保證 0600 (rw-------)
            Os.chmod(file.absolutePath, cleanMode)
        } catch (_: Exception) {
            // 忽略少數系統不支援 chmod 的情況
        }
    }
}
