package caileinet.check

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 采集数据落盘：Android/data/caileinet.check/files/monitor/
 * 目标应用目录 <目标包名>/：
 * - metrics-YYYYMMDD-HH.csv   运行状态/内存/CPU（每 30 秒）
 * - services-YYYYMMDD-HH.csv  服务快照；events-*.log 服务启停差分
 * - battery-YYYYMMDD-HH.csv   耗电（含包名、估算 mAh、前后台分项、CPU、唤醒锁、相机等）
 * - battery-process-*.csv     分进程 CPU；battery-alarm-*.csv 唤醒闹钟次数
 * - exits-YYYYMMDD-HH.log     应用退出事件（崩溃/ANR/查杀原因）
 * - context-YYYYMMDD-HH.log   目标进程全量 logcat（单小时上限 50MB，防崩溃循环刷爆存储）
 * 系统级目录 _system/：
 * - system-battery-*.csv      全部应用/系统 uid 耗电（含包名映射，每 5 分钟）
 * - system-memory-*.csv       全部进程 PSS（含包名，每 60 秒）；system-ram-*.csv 整机内存汇总
 * - raw/battery-*.txt         batterystats 全量原始 dump（每 5 分钟一份，全局共用）
 * - crashes-*.log             全部应用崩溃事件索引（含未选定应用，便于对比排查）
 * - context-*.log             无法归属包名的崩溃证据（仅 E/F 级 AndroidRuntime、Fatal signal、tombstone，单小时上限 20MB）
 * 未选定应用发生崩溃时，崩溃堆栈同样按包名归档到 monitor/<该包名>/context-*.log（仅崩溃证据，不含全量日志）。
 * 按小时分文件，统一滚动保留最近 48 小时。全程本地写入，无网络传输。
 */
class MonitorStore(private val ctx: Context) {

    val base: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "monitor")
    private val lock = Any()
    private val hourFmt = SimpleDateFormat("yyyyMMdd-HH", Locale.US)
    private val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val rawFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private val lastServices = HashMap<String, Set<String>>()
    // context 文件当前小时已写字节数（避免每行 stat），超限标记集合
    private val ctxSizes = HashMap<String, Long>()
    private val ctxCapped = HashSet<String>()

    companion object {
        // 崩溃证据上限放宽到 20MB/小时（用户要求便于对比排查）；目标应用全量日志 50MB/小时
        const val SYSTEM_CTX_CAP = 20L * 1024 * 1024
        const val TARGET_CTX_CAP = 50L * 1024 * 1024
    }

    private fun pkgDir(pkg: String): File = File(base, pkg).apply { if (!exists()) mkdirs() }

    private fun hourly(pkg: String, prefix: String, ext: String, now: Long): File =
        File(pkgDir(pkg), "$prefix-${hourFmt.format(Date(now))}.$ext")

    private fun csv(file: File, header: String, row: String) {
        synchronized(lock) {
            try {
                if (!file.exists()) file.writeText(header + "\n")
                file.appendText(row + "\n")
            } catch (e: Exception) {
                Logger.w("Store", "写 CSV 失败 ${file.name}: ${e.message}")
            }
        }
    }

    private fun append(file: File, text: String) {
        synchronized(lock) {
            try {
                file.appendText(text)
            } catch (e: Exception) {
                Logger.w("Store", "写日志失败 ${file.name}: ${e.message}")
            }
        }
    }

    private fun cell(s: String): String =
        if (s.contains(',') || s.contains('"')) "\"" + s.replace("\"", "\"\"") + "\"" else s

    fun writeMetrics(
        pkg: String, now: Long, pid: Int, proc: String, adj: Int, state: String,
        cpuPercent: Double?, startTicks: Long, mem: Parsers.Mem?,
    ) {
        val uptimeS = SystemClock.elapsedRealtime() / 1000 - startTicks / 100
        val row = listOf(
            tsFmt.format(Date(now)), pid.toString(), cell(proc), adj.toString(), state,
            cpuPercent?.let { String.format(Locale.US, "%.1f", it) } ?: "",
            uptimeS.toString(),
            mem?.totalPss?.toString() ?: "", mem?.javaHeap?.toString() ?: "", mem?.nativeHeap?.toString() ?: "",
            mem?.code?.toString() ?: "", mem?.stack?.toString() ?: "", mem?.graphics?.toString() ?: "",
            mem?.privateOther?.toString() ?: "", mem?.system?.toString() ?: "",
        ).joinToString(",")
        csv(
            hourly(pkg, "metrics", "csv", now),
            "time,pid,process,oom_adj,state,cpu_percent,uptime_s,pss_total_kb,java_heap_kb,native_heap_kb,code_kb,stack_kb,graphics_kb,private_other_kb,system_kb",
            row,
        )
    }

    fun writeServices(pkg: String, now: Long, svcs: List<Parsers.Svc>) {
        val ts = tsFmt.format(Date(now))
        val file = hourly(pkg, "services", "csv", now)
        for (s in svcs) {
            csv(
                file, "time,service,process,is_foreground,create_time",
                listOf(ts, cell(s.name), cell(s.process), s.foreground.toString(), cell(s.createTime)).joinToString(","),
            )
        }
        // 服务启停差分（首轮只建基线不报事件）
        val names = svcs.map { it.name }.toSet()
        val prev = lastServices[pkg]
        if (prev != null) {
            val ev = hourly(pkg, "events", "log", now)
            for (n in names - prev) append(ev, "$ts 服务启动 $n\n")
            for (n in prev - names) append(ev, "$ts 服务停止 $n\n")
        }
        lastServices[pkg] = names
    }

    fun writeExit(pkg: String, e: Parsers.Exit) {
        val f = hourly(pkg, "exits", "log", e.ts)
        append(f, e.raw + "\n----\n")
        Logger.i("Monitor", "$pkg 退出事件：${e.reason} ${e.process} pid=${e.pid} ${e.description}")
    }

    fun writeBattery(pkg: String, now: Long, uid: Int?, b: Parsers.Battery) {
        csv(
            hourly(pkg, "battery", "csv", now),
            "time,package,uid,estimated_mah,fg_mah,bg_mah,fgs_mah,cpu_user_ms,cpu_sys_ms,wakelock_full_ms,wakelock_partial_ms,camera_ms,fg_time_ms,fgs_time_ms,total_running_ms",
            listOf(
                tsFmt.format(Date(now)), pkg, uid?.toString() ?: "",
                b.estimatedMah?.toString() ?: "", b.fgMah?.toString() ?: "", b.bgMah?.toString() ?: "", b.fgsMah?.toString() ?: "",
                b.cpuUserMs?.toString() ?: "", b.cpuSysMs?.toString() ?: "",
                b.wakeFullMs?.toString() ?: "", b.wakePartialMs?.toString() ?: "",
                b.cameraMs?.toString() ?: "", b.fgTimeMs?.toString() ?: "", b.fgsTimeMs?.toString() ?: "", b.runningMs?.toString() ?: "",
            ).joinToString(","),
        )
        val procFile = hourly(pkg, "battery-process", "csv", now)
        for (p in b.procs) {
            csv(
                procFile, "time,process,cpu_user_ms,cpu_sys_ms",
                listOf(tsFmt.format(Date(now)), cell(p.process), p.userMs?.toString() ?: "", p.sysMs?.toString() ?: "").joinToString(","),
            )
        }
        val alarmFile = hourly(pkg, "battery-alarm", "csv", now)
        for (a in b.alarms) {
            csv(
                alarmFile, "time,alarm,times",
                listOf(tsFmt.format(Date(now)), cell(a.name), a.times.toString()).joinToString(","),
            )
        }
    }

    /** 系统级耗电：全部 uid（含包名映射），每 5 分钟一轮。 */
    fun writeSystemBattery(now: Long, rows: List<Parsers.SysPower>, uidToPkgs: Map<Int, List<String>>) {
        val ts = tsFmt.format(Date(now))
        val file = hourly("_system", "system-battery", "csv", now)
        for (r in rows.sortedByDescending { it.mah }) {
            val pkgs = r.uid?.let { uidToPkgs[it] }?.joinToString("|") ?: ""
            csv(
                file, "time,uid,uid_tag,packages,estimated_mah,fg_mah,bg_mah,fgs_mah,cached_mah",
                listOf(
                    ts, r.uid?.toString() ?: "", r.uidTag, cell(pkgs), r.mah.toString(),
                    r.fg?.toString() ?: "", r.bg?.toString() ?: "", r.fgs?.toString() ?: "", r.cached?.toString() ?: "",
                ).joinToString(","),
            )
        }
    }

    /** 系统级内存：全部进程 PSS（含包名），每 60 秒一轮。 */
    fun writeSystemMemory(now: Long, rows: List<Parsers.SysMem>, ram: Parsers.Ram) {
        val ts = tsFmt.format(Date(now))
        val file = hourly("_system", "system-memory", "csv", now)
        for (r in rows.sortedByDescending { it.pssKb }) {
            // 进程名冒号前缀即包名；原生进程（无点号）包名留空
            val pkg = r.process.substringBefore(':').takeIf { it.contains('.') } ?: ""
            csv(
                file, "time,pid,process,package,pss_kb",
                listOf(ts, r.pid.toString(), cell(r.process), pkg, r.pssKb.toString()).joinToString(","),
            )
        }
        csv(
            hourly("_system", "system-ram", "csv", now),
            "time,total_ram_kb,free_ram_kb,used_ram_kb,lost_ram_kb",
            listOf(ts, ram.totalKb?.toString() ?: "", ram.freeKb?.toString() ?: "", ram.usedKb?.toString() ?: "", ram.lostKb?.toString() ?: "").joinToString(","),
        )
    }

    /** batterystats 全量原始 dump：全局一份（含全部 uid 估算段与目标明细块）。 */
    fun writeBatteryRaw(now: Long, raw: String) {
        val dir = File(pkgDir("_system"), "raw").apply { if (!exists()) mkdirs() }
        try {
            File(dir, "battery-${rawFmt.format(Date(now))}.txt").writeText(raw)
        } catch (e: Exception) {
            Logger.w("Store", "写耗电原始 dump 失败: ${e.message}")
        }
    }

    /** 崩溃事件索引（全部应用，含未选定的）：每小时一份，便于横向对比排查。 */
    fun writeCrashIndex(pkg: String, pid: Int?, summary: String) {
        val ts = tsFmt.format(Date(System.currentTimeMillis()))
        append(hourly("_system", "crashes", "log", System.currentTimeMillis()), "$ts $pkg pid=${pid ?: "?"} $summary\n")
    }

    /** logcat 上下文：选定应用全量（上限 50MB/小时）；其余应用仅崩溃证据，按包名归档（上限 50MB/小时），无包名的归 _system（上限 20MB/小时）。 */
    fun writeContext(pkg: String, line: String) {
        if (line.isBlank()) return
        val file = hourly(pkg, "context", "log", System.currentTimeMillis())
        val cap = if (pkg == "_system") SYSTEM_CTX_CAP else TARGET_CTX_CAP
        synchronized(lock) {
            val key = file.absolutePath
            val size = ctxSizes[key] ?: file.length().also { ctxSizes[key] = it }
            if (size >= cap) {
                if (ctxCapped.add(key)) {
                    try {
                        file.appendText("== 本小时上下文已达上限 ${cap / 1024 / 1024}MB，后续行丢弃（防崩溃循环刷爆存储） ==\n")
                    } catch (_: Exception) {
                    }
                }
                return
            }
            try {
                file.appendText(line + "\n")
                ctxSizes[key] = size + line.length + 1
            } catch (e: Exception) {
                Logger.w("Store", "写上下文失败 ${file.name}: ${e.message}")
            }
        }
    }

    /** 删除文件名时间戳早于 48 小时的采集文件（应用运行时滚动清理，属产品需求）。 */
    fun prune() {
        val cutoff = System.currentTimeMillis() - 48L * 3600_000
        val hourRe = Regex("-\\d{8}-\\d{2}\\.")
        val rawRe = Regex("-\\d{8}-\\d{6}\\.")
        try {
            base.walkTopDown().filter { it.isFile }.forEach { f ->
                val ts = when {
                    rawRe.containsMatchIn(f.name) ->
                        runCatching { rawFmt.parse(f.name.dropWhile { it != '-' }.drop(1).take(15))?.time }.getOrNull()
                    hourRe.containsMatchIn(f.name) ->
                        runCatching { hourFmt.parse(f.name.dropWhile { it != '-' }.drop(1).take(11))?.time }.getOrNull()
                    else -> null
                } ?: return@forEach
                if (ts < cutoff) f.delete()
            }
        } catch (_: Exception) {
        }
        synchronized(lock) {
            ctxSizes.clear()
            ctxCapped.clear()
        }
    }

    /** 打包全部采集数据 + 监控器自身日志为 zip，返回导出文件；无数据返回 null。 */
    fun exportZip(): File? {
        val exportDir = File(ctx.filesDir, "export").apply { if (!exists()) mkdirs() }
        // 清理 5 分钟前的旧导出，防止接收应用仍在读取时被删
        val now = System.currentTimeMillis()
        exportDir.listFiles { f -> f.isFile && f.name.startsWith("icheck-logs-") }?.forEach {
            if (now - it.lastModified() >= 5L * 60_000) it.delete()
        }
        val sources = listOf(base to "monitor", File(ctx.filesDir, "logs") to "logs")
            .filter { it.first.exists() }
        val files = sources.flatMap { (dir, prefix) ->
            dir.walkTopDown().filter { it.isFile && it.length() > 0 }.map { it to prefix + "/" + it.relativeTo(dir).path.replace('\\', '/') }
        }
        if (files.isEmpty()) return null
        val out = File(exportDir, "icheck-logs-${rawFmt.format(Date(now))}.zip")
        return try {
            ZipOutputStream(FileOutputStream(out)).use { zos ->
                for ((f, entryName) in files) {
                    zos.putNextEntry(ZipEntry(entryName))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            out
        } catch (e: Exception) {
            Logger.e("Store", "导出 zip 失败", e)
            null
        }
    }
}