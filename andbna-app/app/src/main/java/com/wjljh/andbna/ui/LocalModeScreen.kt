package com.wjljh.andbna.ui

import android.content.Context

/** 极简 prefs 封装 */
object Prefs {
    private fun sp(ctx: Context) =
        ctx.getSharedPreferences("andbna_local", Context.MODE_PRIVATE)

    fun get(ctx: Context, key: String): String =
        sp(ctx).getString(key, "") ?: ""

    fun put(ctx: Context, key: String, value: String) {
        sp(ctx).edit().putString(key, value.trim()).apply()
    }
}
