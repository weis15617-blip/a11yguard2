package com.merin.a11yguard2

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * 简易下载 + 解压工具（用于 Vosk 模型）。
 *
 * 特点：
 *   · 带进度回调
 *   · 断点续传（.part 文件）
 *   · 自动解压 zip 并展平掉顶层目录
 *   · 失败自动重试
 */
object Downloader {

    /**
     * 下载 zip 并解压到 targetDir。
     *
     * @param url       下载地址
     * @param targetDir 最终解压目录（会被清空重建）
     * @param workDir   临时文件目录（放 .part）
     * @param onProgress (百分比 0-100, 状态文字)
     * @return 成功?
     */
    fun downloadAndUnzip(
        url: String,
        targetDir: File,
        workDir: File,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        val zipFile = File(workDir, "vosk-model.zip")
        val partFile = File(workDir, "vosk-model.zip.part")

        try {
            // ── 1. 下载 ──
            if (!downloadWithResume(url, partFile, onProgress)) {
                Diag.log("vosk", "下载失败")
                return false
            }

            // 改名
            if (partFile.exists()) {
                if (zipFile.exists()) zipFile.delete()
                partFile.renameTo(zipFile)
            }

            // ── 2. 解压 ──
            onProgress(100, "正在解压…")
            if (targetDir.exists()) targetDir.deleteRecursively()
            targetDir.mkdirs()

            var count = 0
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val name = entry.name
                    // 展平顶层目录：vosk-model-small-cn-0.22/am/final.mdl → am/final.mdl
                    val rel = if (name.contains("/")) {
                        name.substringAfter("/")
                    } else {
                        name
                    }
                    if (rel.isNotEmpty() && !entry.isDirectory) {
                        val out = File(targetDir, rel)
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { fos ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                            }
                        }
                        count++
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            Diag.log("vosk", "解压完成: $count 个文件")
            onProgress(100, "解压完成（$count 个文件）")

            // ── 3. 清理 zip ──
            runCatching { zipFile.delete() }

            // ── 4. 校验 ──
            val hasModel = File(targetDir, "am/final.mdl").exists() ||
                File(targetDir, "am").isDirectory
            if (!hasModel) {
                Diag.log("vosk", "解压后缺少 am/ 目录，可能压缩包结构不对")
                return false
            }

            return true
        } catch (e: Exception) {
            Diag.log("vosk", "下载/解压异常: ${e.message}")
            return false
        }
    }

    /**
     * 带断点续传的下载。
     */
    private fun downloadWithResume(
        url: String,
        partFile: File,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        var have = if (partFile.exists()) partFile.length() else 0L

        repeat(3) { attempt ->
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                    if (have > 0) {
                        setRequestProperty("Range", "bytes=$have-")
                    }
                }

                val code = conn.responseCode
                if (code != 200 && code != 206) {
                    Diag.log("vosk", "HTTP $code（第 ${attempt + 1} 次）")
                    conn.disconnect()
                    return@repeat
                }

                val totalLen = if (code == 206) {
                    // 续传：Content-Range: bytes 123-456/789
                    val cr = conn.getHeaderField("Content-Range") ?: ""
                    cr.substringAfterLast("/").toLongOrNull() ?: 0L
                } else {
                    have = 0L   // 服务器不支持 Range，从头下
                    conn.contentLengthLong
                }

                conn.inputStream.use { ins ->
                    FileOutputStream(partFile, have > 0).use { fos ->
                        val buf = ByteArray(128 * 1024)
                        var lastReport = 0L
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            have += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 500) {
                                lastReport = now
                                val pct = if (totalLen > 0) {
                                    (have * 100 / totalLen).toInt().coerceIn(0, 99)
                                } else -1
                                onProgress(
                                    pct,
                                    if (totalLen > 0) {
                                        "下载中 %.1f / %.1f MB".format(
                                            have / 1024.0 / 1024,
                                            totalLen / 1024.0 / 1024
                                        )
                                    } else {
                                        "下载中 %.1f MB".format(have / 1024.0 / 1024)
                                    }
                                )
                            }
                        }
                    }
                }
                conn.disconnect()

                // 校验大小
                if (totalLen > 0 && partFile.length() < totalLen) {
                    Diag.log("vosk", "大小不足 ${partFile.length()}/$totalLen，续传（第 ${attempt + 1} 次）")
                    have = partFile.length()
                    return@repeat
                }

                onProgress(100, "下载完成")
                return true
            } catch (e: Exception) {
                Diag.log("vosk", "下载中断（第 ${attempt + 1} 次）: ${e.message}")
                have = if (partFile.exists()) partFile.length() else 0L
                Thread.sleep(1000)
            }
        }
        return false
    }
}
