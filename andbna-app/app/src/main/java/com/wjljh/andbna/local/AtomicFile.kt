package com.wjljh.andbna.local

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * 原子写盘收口：同目录唯一临时文件 → fsync → 原子替换 → 父目录 fsync。
 *
 * 使用随机唯一临时名避免多线程/跨语言并发抢写同一个 .tmp；
 * 替换失败时绝不删除目标文件，确保已有完好数据不会因竞态丢失。
 */
object AtomicFile {
    fun write(f: File, text: String): Boolean = writeBytes(f, text.toByteArray(Charsets.UTF_8))

    fun writeBytes(f: File, bytes: ByteArray): Boolean {
        val dir = f.parentFile ?: File(".")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return false
        val prefix = (f.name + ".").let { if (it.length < 3) "af_$it" else it }
        var tmp: File? = null
        var renamed = false
        return try {
            tmp = File.createTempFile(prefix, ".tmp", dir)
            // 必须先 fsync 再改名：只写进页缓存就 rename，断电/进程被杀会留下
            // 「长度对、内容全 0」的文件（2026-12-13 本机 bot 清单就是这么坏的）。
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            renamed = replace(tmp, f)
            if (renamed) syncDir(dir)
            renamed
        } catch (_: Exception) {
            false
        } finally {
            if (!renamed) {
                runCatching { tmp?.delete() }
            }
        }
    }

    /** POSIX 原子换名覆盖目标；失败时绝不删除 target，防止并发场景误删完好文件。 */
    fun replace(tmp: File, target: File): Boolean {
        if (!tmp.isFile) return false
        return try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            tmp.renameTo(target)
        } catch (_: Exception) {
            false
        }
    }

    private fun syncDir(dir: File) {
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { ch ->
                ch.force(true)
            }
        }
    }
}
