package com.wjljh.andbna.local

import java.io.File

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
        tmp.writeText(text, Charsets.UTF_8)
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
