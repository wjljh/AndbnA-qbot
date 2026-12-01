package com.wjljh.andbna.ui

import com.wjljh.andbna.local.RootHost

/** 直接读 /proc，不引第三方库 */
object RootStats {

    fun read(): List<Pair<String, String>> {
        val r = RootHost.sh(
            "cat /proc/meminfo; echo '@@'; cat /proc/loadavg; echo '@@'; nproc; " +
                "echo '@@'; cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null",
            timeoutMs = 6000,
        )
        if (!r.ok) return emptyList()
        val seg = r.out.split("@@")
        if (seg.size < 3) return emptyList()

        val out = ArrayList<Pair<String, String>>()

        // 内存
        val mem = seg[0]
        val totalKb = mem.lineSequence()
            .firstOrNull { it.startsWith("MemTotal:") }
            ?.filter { it.isDigit() }?.toLongOrNull()
        val availKb = mem.lineSequence()
            .firstOrNull { it.startsWith("MemAvailable:") }
            ?.filter { it.isDigit() }?.toLongOrNull()
        if (totalKb != null && availKb != null && totalKb > 0) {
            val usedKb = totalKb - availKb
            val pct = (usedKb * 100 / totalKb).toInt()
            out += "内存" to "${gb(usedKb)} / ${gb(totalKb)}（${pct}%）"
            out += "可用" to gb(availKb)
        }

        // 负载
        val load = seg[1].trim().split(" ").take(3)
        if (load.size == 3) out += "负载" to load.joinToString(" / ")

        // 核数
        seg[2].trim().toIntOrNull()?.let { out += "CPU" to "$it 核" }

        // 温度（有的机器 thermal_zone0 不是 CPU，读不到就不显示）
        seg.getOrNull(3)?.trim()?.toLongOrNull()?.let { t ->
            if (t in 1000..150000) out += "温度" to "%.1f ℃".format(t / 1000.0)
        }

        return out
    }

    private fun gb(kb: Long): String =
        "%.1f GB".format(kb / 1024.0 / 1024.0)
}
