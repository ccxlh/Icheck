package caileinet.check

import android.content.Context

/** 监控配置与采集断点持久化（SharedPreferences）。 */
object Prefs {
    private const val PREFS = "icheck"
    private const val KEY_SELECTED = "selected_packages"
    private const val KEY_EXIT_LAST = "exit_last_"

    fun selectedPackages(ctx: Context): List<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_SELECTED, emptySet())!!.sorted()

    fun setSelectedPackages(ctx: Context, pkgs: Set<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_SELECTED, pkgs).apply()
    }

    /** 已记录的最新退出事件时间戳（毫秒），用于 exit-info 增量比对。 */
    fun exitLast(ctx: Context, pkg: String): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_EXIT_LAST + pkg, 0L)

    fun setExitLast(ctx: Context, pkg: String, ts: Long) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_EXIT_LAST + pkg, ts).apply()
    }
}