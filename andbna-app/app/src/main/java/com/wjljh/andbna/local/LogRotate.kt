package com.wjljh.andbna.local

import java.io.File

/**
 * Kotlin 侧日志文件封顶轮转（与 Python 侧 local_bot.log 同口径：单份上限 2MB，保留 1 份 .1，共 ≤4MB）。
 */
object LogRotate {

    const val MAX_BYTES = 2L * 1024L * 1024L
    private val lock = Any()

    /** 超过 [maxBytes] 时滚动到 `<file>.1`（覆盖旧 `.1`），适合无常驻 fd 的日志文件。 */
    fun rotateIfNeeded(file: File, maxBytes: Long = MAX_BYTES) {
        synchronized(lock) {
            rotateLocked(file, maxBytes)
        }
    }

    /**
     * 超过 [maxBytes] 时先拷贝到 `<file>.1` 再原地截断（copytruncate），
     * 适合外部常驻进程以 `>>` 持有 fd 写入的日志（如 autopull.run.log）。
     */
    fun copyTruncateIfNeeded(file: File, maxBytes: Long = MAX_BYTES) {
        synchronized(lock) {
            runCatching {
                if (!file.isFile || file.length() < maxBytes) return
                val backup = File(file.parentFile, file.name + ".1")
                file.copyTo(backup, overwrite = true)
                file.writeText("")
            }
        }
    }

    /** 先按上限轮转，再追加一行（自动补换行）。任何 IO 错误静默吞掉，不拖垮调用方。 */
    fun appendLine(file: File, line: String, maxBytes: Long = MAX_BYTES) {
        synchronized(lock) {
            runCatching {
                file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                rotateLocked(file, maxBytes)
                file.appendText(if (line.endsWith('\n')) line else line + "\n")
            }
        }
    }

    private fun rotateLocked(file: File, maxBytes: Long) {
        runCatching {
            if (!file.isFile || file.length() < maxBytes) return
            val backup = File(file.parentFile, file.name + ".1")
            if (backup.exists()) backup.delete()
            if (!file.renameTo(backup)) {
                file.writeText("")
            }
        }
    }
}
