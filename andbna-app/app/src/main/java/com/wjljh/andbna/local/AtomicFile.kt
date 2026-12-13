package com.wjljh.andbna.local

import java.io.File
import java.io.FileOutputStream

/**
 * 原子写盘收口：同目录 .tmp → rename。
 *
 * 目录不存在先 mkdirs；rename 失败（目标被占）就删旧的再试一次。
 * 进程被杀只会留下 .tmp，不会留下半截 JSON。
 */
object AtomicFile {
    fun write(f: File, text: String): Boolean = try {
        val dir = f.parentFile
        if (dir != null && !dir.exists()) dir.mkdirs()
        val tmp = File(dir, f.name + ".tmp")
        // 必须先 fsync 再改名：只写进页缓存就 rename，断电/进程被杀会留下
        // 「长度对、内容全 0」的文件（2026-12-13 本机 bot 清单就是这么坏的）。
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        replace(tmp, f)
    } catch (_: Exception) {
        false
    }

    /** 只做换名：rename 失败就删掉目标再试一次（内容由调用方先写进 tmp）。 */
    fun replace(tmp: File, target: File): Boolean =
        tmp.renameTo(target) || run {
            target.delete()
            tmp.renameTo(target)
        }
}
