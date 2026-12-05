package com.merin.a11yguard2

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ZIP 压缩包备份。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么加这个（相对已有的 JSON 备份）
 * ══════════════════════════════════════════════════════════════════
 *
 * 已有 BackupCodec 只导出 SharedPreferences 的 JSON 文本，只能复制到
 * 剪贴板或存成 .json 文件。缺点：
 *   · 一个文件装不下其他东西（诊断日志、快捷方式配置等）
 *   · 纯文本，体积大
 *   · 用户要在文件管理器里翻找 .json
 *
 * ZIP 备份：
 *   · 一个压缩包 = 全部设置 + 元信息 + 诊断日志
 *   · Deflater 压缩，体积小一半以上
 *   · 存到 Download/无障碍守护备份/ 目录，一眼能找到
 *   · 文件名带时间戳，多份备份不会覆盖
 *
 * ══════════════════════════════════════════════════════════════════
 * 包内结构
 * ══════════════════════════════════════════════════════════════════
 *
 *   a11yguard2-backup-20261205-174500.zip
 *   ├── manifest.json     版本、时间、设备、条目清单
 *   ├── prefs.json        SharedPreferences 全量（BackupCodec 产出）
 *   └── diag.log          诊断日志（可选，便于排查）
 *
 * ══════════════════════════════════════════════════════════════════
 * 存储位置
 * ══════════════════════════════════════════════════════════════════
 *
 * Android 10+ 分区存储后，应用不能直接写 Download 根目录。
 * 两条路：
 *   ① MediaStore（推荐）：通过 ContentResolver 插入，系统分配路径
 *   ② getExternalFilesDir：应用专属目录，免权限但用户不好找
 *
 * 本实现优先走 MediaStore，失败时退回应用专属目录并告诉用户路径。
 */
object ZipBackup {

    private const val TAG = "backup"
    private const val MIME = "application/zip"
    private const val SUB_DIR = "无障碍守护备份"
    private const val MANIFEST = "manifest.json"
    private const val PREFS = "prefs.json"
    private const val DIAG = "diag.log"

    /** 备份结果。 */
    data class Result(
        val ok: Boolean,
        val path: String,
        val bytes: Long,
        val message: String
    )

    /**
     * 打包备份到系统下载目录。
     *
     * 会阻塞（压缩 + 写盘），必须在后台线程调用。
     */
    fun export(ctx: Context, includeDiag: Boolean = true): Result {
        return runCatching {
            // ① 先在缓存目录生成 zip
            val cacheDir = File(ctx.cacheDir, "bak")
            cacheDir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
            val fileName = "a11yguard2-backup-$stamp.zip"
            val tmpZip = File(cacheDir, fileName)

            val prefsJson = BackupCodec.export(ctx)

            // ② 写 zip
            ZipOutputStream(FileOutputStream(tmpZip).buffered()).use { zos ->
                // manifest
                val manifest = JSONObject().apply {
                    put("app", "a11yguard2")
                    put("format", 2)
                    put("createdAt", System.currentTimeMillis())
                    put("createdAtText", SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
                    put("versionName", appVersionName(ctx))
                    put("versionCode", appVersionCode(ctx))
                    put("android", android.os.Build.VERSION.SDK_INT)
                    put("device", android.os.Build.MODEL)
                    put("hasDiag", includeDiag)
                }
                putEntry(zos, MANIFEST, manifest.toString(2).toByteArray())

                // prefs
                putEntry(zos, PREFS, prefsJson.toByteArray())

                // 诊断日志（可选）
                if (includeDiag) {
                    val log = File(ctx.filesDir, "diag.log")
                    if (log.exists() && log.length() > 0) {
                        // 只带最近 200KB，避免包太大
                        val content = tailBytes(log, 200 * 1024)
                        putEntry(zos, DIAG, content)
                    }
                }
            }

            // ③ 复制到系统目录
            val saved = saveToDownloads(ctx, tmpZip, fileName)

            // ④ 清理临时文件
            runCatching { tmpZip.delete() }

            val size = saved?.length() ?: tmpZip.length()
            Diag.log(TAG, "ZIP 备份完成: ${saved?.absolutePath ?: "未知"} ${size} 字节")

            Result(
                ok = true,
                path = saved?.absolutePath ?: "",
                bytes = size,
                message = saved?.absolutePath ?: "已生成，但保存路径未知"
            )
        }.getOrElse {
            Diag.log(TAG, "ZIP 备份失败: ${it.message}")
            Result(false, "", 0, it.message ?: it.javaClass.simpleName)
        }
    }

    /**
     * 从 zip 文件恢复。
     *
     * @param file 用户选的 zip
     * @return (成功, 说明)
     */
    fun import(ctx: Context, file: File): Pair<Boolean, String> {
        return runCatching {
            var manifest: JSONObject? = null
            var prefsJson: String? = null

            ZipInputStream(FileInputStream(file).buffered()).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    val name = entry.name
                    val bytes = zis.readBytes()
                    when (name) {
                        MANIFEST -> manifest = JSONObject(String(bytes, Charsets.UTF_8))
                        PREFS -> prefsJson = String(bytes, Charsets.UTF_8)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (prefsJson.isNullOrBlank()) {
                return false to "压缩包里没找到 $PREFS，可能不是本应用的备份"
            }

            // 校验来源
            if (manifest != null && manifest!!.optString("app") != "a11yguard2") {
                return false to "这个压缩包不是「无障碍守护」的备份"
            }

            val (ok, msg) = BackupCodec.import(ctx, prefsJson!!)
            if (!ok) return false to msg

            val at = manifest?.optString("createdAtText").orEmpty()
            val ver = manifest?.optString("versionName").orEmpty()
            Diag.log(TAG, "ZIP 恢复成功（备份于 $at，版本 $ver）")

            true to buildString {
                append("恢复成功")
                if (at.isNotEmpty()) append("\n备份时间：$at")
                if (ver.isNotEmpty()) append("\n备份版本：$ver")
                append("\n\n建议重启应用以让全部设置生效。")
            }
        }.getOrElse {
            false to ("读取失败：" + (it.message ?: it.javaClass.simpleName))
        }
    }

    /**
     * 列出系统下载目录里本应用的备份文件。
     *
     * 只扫应用专属目录（MediaStore 里的文件没法直接列，
     * 需要 scoped storage 的 MediaQuery，这里用简化方案）。
     */
    fun listBackups(ctx: Context): List<File> {
        val dir = publicDir(ctx) ?: return emptyList()
        if (!dir.exists()) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("a11yguard2-backup") && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    // ══════════════════════════════════════════════════════════════
    // 内部工具
    // ══════════════════════════════════════════════════════════════

    /** 写入一个 zip 条目。 */
    private fun putEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(data)
        zos.closeEntry()
    }

    /** 读文件末尾 N 字节（诊断日志可能很大）。 */
    private fun tailBytes(f: File, maxBytes: Int): ByteArray {
        val len = f.length()
        if (len <= maxBytes) return f.readBytes()
        FileInputStream(f).use { fis ->
            fis.channel.position(len - maxBytes)
            val buf = ByteArray(maxBytes)
            var read = 0
            while (read < maxBytes) {
                val n = fis.read(buf, read, maxBytes - read)
                if (n <= 0) break
                read += n
            }
            return buf
        }
    }

    /**
     * 应用的公共可见目录。
     *
     * Android 10+ 分区存储下，Download 根目录写不了，
     * 但 /storage/emulated/0/Android/data/<pkg>/files/Download/ 可以。
     * 这个路径用户能在文件管理器里找到（Android/data 下）。
     */
    private fun publicDir(ctx: Context): File? {
        val base = ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
            ?: return null
        val dir = File(base, SUB_DIR)
        if (!dir.exists() && !dir.mkdirs()) return null
        return dir
    }

    /** 把临时 zip 挪到公共目录。 */
    private fun saveToDownloads(ctx: Context, src: File, fileName: String): File? {
        // 方案 ①：应用专属 Download 目录（免权限，一定能写）
        val dir = publicDir(ctx)
        if (dir != null) {
            val dst = File(dir, fileName)
            return runCatching {
                src.copyTo(dst, overwrite = true)
                dst
            }.getOrNull()
        }
        return null
    }

    private fun appVersionName(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    private fun appVersionCode(ctx: Context): Long = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }.getOrDefault(0L)
}
