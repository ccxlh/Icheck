package caileinet.check

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.shell.AdbShellPacket
import com.flyfishxu.kadb.shell.AdbShellStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 监控前台服务（独立于被监控应用，目标崩溃/被杀不影响采集）：
 * - 每 30 秒：ps 进程存活、/proc oom_score_adj 前后台状态、/proc/stat CPU 差分、
 *   dumpsys meminfo 内存分项、dumpsys activity services 服务快照、exit-info 退出事件增量；
 * - 每 5 分钟：dumpsys batterystats --charged 耗电（估算 mAh + CPU/wakelock 时长 + 原始 dump）；
 * - 常驻 logcat 流：按目标 pid 过滤写入崩溃上下文（含 AndroidRuntime/DEBUG/libc 崩溃标签）；
 * - 断连自动重连：mDNS 重发现端口；无线调试开关被关时通知提示用户重开，重开后自动恢复。
 */
class MonitorService : Service() {

    companion object {
        const val ACTION_START = "caileinet.check.action.START_MONITOR"
        const val ACTION_STOP = "caileinet.check.action.STOP_MONITOR"
        const val CHANNEL = "monitor"
        const val NOTIF = 2001
        const val SAMPLE_INTERVAL_MS = 30_000L
        const val BATTERY_INTERVAL_MS = 5L * 60_000
        const val SYSTEM_MEM_INTERVAL_MS = 60_000L

        @Volatile var running = false
        @Volatile var connected = false
        @Volatile var status = "未启动"
        @Volatile var lastSampleAt = 0L

        fun start(ctx: android.content.Context): Boolean = try {
            ctx.startForegroundService(Intent(ctx, MonitorService::class.java).setAction(ACTION_START))
            true
        } catch (e: Exception) {
            Logger.e("Monitor", "启动监控服务失败", e)
            false
        }

        fun stop(ctx: android.content.Context) {
            ctx.stopService(Intent(ctx, MonitorService::class.java))
        }
    }

    private val stopped = AtomicBoolean(false)
    @Volatile private var kadb: Kadb? = null
    // pid → 目标包名，供 logcat 过滤线程使用
    @Volatile private var pidMap: Map<Int, String> = emptyMap()
    // 崩溃进程 pid → 包名（含未选定应用，从 Process:/tombstone 行学习），用于崩溃堆栈按包名归档
    private val crashPidMap = HashMap<Int, String>()
    // 崩溃索引去重：同一进程同一崩溃只记一条
    private val crashIndexed = HashSet<String>()
    @Volatile private var selected: List<String> = emptyList()
    private var worker: Thread? = null
    private var logcatThread: Thread? = null
    private lateinit var store: MonitorStore
    private val cpuPrev = HashMap<Int, Pair<Long, Long>>() // pid → (ticks, wallMs)
    private var lastBatteryAt = 0L
    private var lastSystemMemAt = 0L
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreate() {
        super.onCreate()
        Logger.init(this)
        WirelessAdb.init(this)
        store = MonitorStore(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // intent 为 null：进程被系统回收后 START_STICKY 重启，自动恢复监控
        if (worker?.isAlive == true) return START_STICKY
        stopped.set(false)
        running = true
        status = "正在连接无线调试…"
        startForeground(NOTIF, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        selected = Prefs.selectedPackages(this)
        worker = Thread({ workerLoop() }, "monitor-worker").apply { isDaemon = true; start() }
        logcatThread = Thread({ logcatLoop() }, "monitor-logcat").apply { isDaemon = true; start() }
        Logger.i("Monitor", "监控服务启动，目标：${selected.joinToString()}")
        return START_STICKY
    }

    private fun workerLoop() {
        while (!stopped.get()) {
            val k = kadb
            if (k == null) {
                if (!connectWithRetry()) break
                continue
            }
            try {
                sampleCycle(k)
                lastSampleAt = System.currentTimeMillis()
            } catch (e: Exception) {
                if (stopped.get()) break
                Logger.e("Monitor", "采样失败，连接可能已断开", e)
                closeKadb()
                status = "连接断开，正在自动重连…"
                updateNotification()
                continue
            }
            sleepInterruptible(SAMPLE_INTERVAL_MS)
        }
        Logger.i("Monitor", "采样线程退出")
    }

    /** 连接（含重试）。仅当服务停止时返回 false。 */
    private fun connectWithRetry(): Boolean {
        while (!stopped.get()) {
            selected = Prefs.selectedPackages(this)
            if (!WirelessAdb.isPaired(this)) {
                status = "尚未配对：请返回应用点「配对无线调试」"
                updateNotification()
                sleepInterruptible(10_000)
                continue
            }
            if (!WirelessAdb.isWirelessDebuggingOn(this)) {
                status = "无线调试开关已关闭：请到开发者选项打开「无线调试」，打开后自动恢复"
                updateNotification()
                sleepInterruptible(10_000)
                continue
            }
            status = "正在查找无线调试端口…"
            updateNotification()
            val port = WirelessAdb.discoverPort(this, pairing = false, timeoutMs = 8000)
            if (stopped.get()) return false
            if (port == null) {
                status = "未发现无线调试端口，10 秒后重试（请确认无线调试已打开且连接着 WLAN）"
                updateNotification()
                sleepInterruptible(10_000)
                continue
            }
            try {
                val k = WirelessAdb.connect(port)
                WirelessAdb.exec(k, "echo ok")
                kadb = k
                connected = true
                cpuPrev.clear()
                Logger.i("Monitor", "无线调试已连接，端口 $port")
                status = "监控中"
                updateNotification()
                return true
            } catch (e: Exception) {
                if (stopped.get()) return false
                Logger.w("Monitor", "连接失败：${e.message}")
                status = "连接失败，10 秒后重试（若曾撤销配对授权，请重新配对）"
                updateNotification()
                sleepInterruptible(10_000)
            }
        }
        return false
    }

    private fun sampleCycle(k: Kadb) {
        if (selected.isEmpty()) {
            status = "未选择监控应用：请返回应用点「选择监控应用」勾选"
            updateNotification()
            return
        }
        val now = System.currentTimeMillis()
        val procs = Parsers.parsePs(WirelessAdb.exec(k, "ps -A -o PID,ARGS"), selected)
        pidMap = procs.associate { it.pid to it.pkg }
        val livePids = procs.map { it.pid }.toSet()
        cpuPrev.keys.retainAll(livePids)

        for (p in procs) {
            if (stopped.get()) return
            val statOut = try {
                WirelessAdb.exec(k, "cat /proc/${p.pid}/oom_score_adj /proc/${p.pid}/stat")
            } catch (_: Exception) {
                continue // 进程刚退出
            }
            val st = Parsers.parseStatAdj(statOut) ?: continue
            // CPU：两次 /proc/stat 差分，USER_HZ=100，百分比相对单核
            val prev = cpuPrev[p.pid]
            val cpu = if (prev != null && now > prev.second) {
                (st.ticks - prev.first).coerceAtLeast(0) * 10.0 / (now - prev.second) * 100.0
            } else null
            cpuPrev[p.pid] = st.ticks to now
            val mem = try {
                Parsers.parseMeminfo(WirelessAdb.exec(k, "dumpsys meminfo ${p.pid}"))
            } catch (_: Exception) {
                null
            }
            store.writeMetrics(p.pkg, now, p.pid, p.name, st.adj, Parsers.adjState(st.adj), cpu, st.startTicks, mem)
        }

        for (pkg in selected) {
            if (stopped.get()) return
            try {
                val svcs = Parsers.parseServices(WirelessAdb.exec(k, "dumpsys activity services $pkg"))
                store.writeServices(pkg, now, svcs)
            } catch (e: Exception) {
                Logger.w("Monitor", "$pkg 服务采集失败：${e.message}")
            }
            try {
                val exits = Parsers.parseExitInfo(WirelessAdb.exec(k, "dumpsys activity exit-info $pkg"))
                val last = Prefs.exitLast(this, pkg)
                for (e in exits.filter { it.ts > last }) store.writeExit(pkg, e)
                if (exits.isNotEmpty()) Prefs.setExitLast(this, pkg, exits.maxOf { it.ts })
            } catch (e: Exception) {
                Logger.w("Monitor", "$pkg 退出记录采集失败：${e.message}")
            }
        }

        // 系统级内存：全部进程 PSS（含包名）+ 整机 RAM 汇总，每 60 秒
        if (now - lastSystemMemAt >= SYSTEM_MEM_INTERVAL_MS) {
            lastSystemMemAt = now
            try {
                val (rows, ram) = Parsers.parseSystemMeminfo(WirelessAdb.exec(k, "dumpsys meminfo"))
                store.writeSystemMemory(now, rows, ram)
            } catch (e: Exception) {
                Logger.w("Monitor", "系统内存采集失败：${e.message}")
            }
        }

        // 耗电：全量 batterystats 一次调用，同时产出系统级（全部 uid 含包名）与目标应用明细
        if (now - lastBatteryAt >= BATTERY_INTERVAL_MS) {
            lastBatteryAt = now
            val uids = try {
                Parsers.parseUids(WirelessAdb.exec(k, "pm list packages -U"))
            } catch (_: Exception) {
                emptyMap()
            }
            try {
                val raw = WirelessAdb.exec(k, "dumpsys batterystats --charged")
                store.writeBatteryRaw(now, raw)
                val uidToPkgs = HashMap<Int, MutableList<String>>()
                for ((pkg, uid) in uids) uidToPkgs.getOrPut(uid) { mutableListOf() }.add(pkg)
                store.writeSystemBattery(now, Parsers.parseSystemPower(raw), uidToPkgs)
                for (pkg in selected) {
                    if (stopped.get()) return
                    store.writeBattery(pkg, now, uids[pkg], Parsers.parseBattery(raw, uids[pkg]))
                }
            } catch (e: Exception) {
                Logger.w("Monitor", "耗电采集失败：${e.message}")
            }
        }

        store.prune()
        val dead = selected.filter { pkg -> procs.none { it.pkg == pkg } }
        status = "监控中：${selected.size} 个应用 ${procs.size} 个进程" +
            if (dead.isNotEmpty()) "；未运行：${dead.joinToString()}" else ""
        updateNotification()
    }

    /** 常驻 logcat 流：按目标 pid 过滤 + 崩溃相关标签，写各包崩溃上下文。 */
    private fun logcatLoop() {
        val pidRe = Regex("\\(\\s*(\\d+)\\)")
        val tombRe = Regex(">>>\\s+(\\S+)\\s+<<<")
        while (!stopped.get()) {
            val k = kadb
            if (k == null) {
                sleepInterruptible(1000)
                continue
            }
            var stream: AdbShellStream? = null
            val pending = StringBuilder()
            try {
                // -T 1：从当前时刻开始跟随，不回灌历史缓冲区（真机实测历史崩溃循环可灌入数十 MB）
                stream = k.openShell("logcat -b main,crash -v time -T 1")
                while (!stopped.get() && kadb === k) {
                    when (val p = stream.read()) {
                        is AdbShellPacket.StdOut -> {
                            pending.append(String(p.payload))
                            var nl = pending.indexOf("\n")
                            while (nl >= 0) {
                                val line = pending.substring(0, nl)
                                pending.delete(0, nl + 1)
                                routeContextLine(line, pidRe, tombRe)
                                nl = pending.indexOf("\n")
                            }
                        }
                        is AdbShellPacket.StdError -> {}
                        is AdbShellPacket.Exit -> break
                    }
                }
            } catch (_: Exception) {
                // 连接断开/流关闭：退出本轮，稍后随新连接重开
            } finally {
                try { stream?.close() } catch (_: Exception) {}
            }
            if (!stopped.get()) sleepInterruptible(2000)
        }
        Logger.i("Monitor", "logcat 线程退出")
    }

    private fun routeContextLine(line: String, pidRe: Regex, tombRe: Regex) {
        if (line.isBlank()) return
        val pid = pidRe.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val pkg = pid?.let { pidMap[it] }
        if (pkg != null) {
            store.writeContext(pkg, line)
            // 选定应用的崩溃同样进全局索引，便于与其他应用对比
            if (line.contains("FATAL EXCEPTION") || line.contains("Fatal signal")) {
                val key = "${pid ?: -1}|${line.take(80)}"
                if (crashIndexed.size > 2000) crashIndexed.clear()
                if (crashIndexed.add(key)) store.writeCrashIndex(pkg, pid, line.trim())
            }
            return
        }
        // 非选定进程只保留真正的崩溃证据：E/F 级 AndroidRuntime、libc Fatal signal、DEBUG tombstone、crash_dump
        val m = Regex("([VDIWEF])/([^(:]+)\\(").find(line)
        val level = m?.groupValues?.get(1)
        val tag = m?.groupValues?.get(2)?.trim()
        val crashEvidence = when {
            tag == "AndroidRuntime" && (level == "E" || level == "F") -> true
            tag == "libc" && line.contains("Fatal signal") -> true
            tag == "DEBUG" || tag == "crash_dump32" || tag == "crash_dump64" -> true
            else -> false
        }
        if (!crashEvidence) return
        // 归属包名：已学习的崩溃 pid 映射 → Process: 行 → tombstone >>> 包名 <<<；都没有则归 _system
        var crashPkg = pid?.let { crashPidMap[it] }
        val procMatch = Regex("Process: (\\S+), PID: (\\d+)").find(line)
        if (procMatch != null) {
            val p = procMatch.groupValues[1].substringBefore(':')
            val pd = procMatch.groupValues[2].toIntOrNull()
            if (pd != null) {
                crashPidMap[pd] = p
                crashPkg = p
            }
        }
        val tombPkg = tombRe.find(line)?.groupValues?.get(1)
        if (tombPkg != null) {
            crashPkg = tombPkg.substringBefore(':')
            if (pid != null) crashPidMap[pid] = crashPkg!!
        }
        if (crashPidMap.size > 500) crashPidMap.clear()
        val dest = crashPkg ?: "_system"
        store.writeContext(dest, line)
        // 崩溃索引：每个进程每类崩溃记一条，便于横向对比
        if (line.contains("FATAL EXCEPTION") || line.contains("Fatal signal") || tombPkg != null) {
            val key = "${pid ?: -1}|${line.take(80)}"
            if (crashIndexed.size > 2000) crashIndexed.clear()
            if (crashIndexed.add(key)) {
                store.writeCrashIndex(dest, pid, line.trim())
            }
        }
    }

    private fun buildNotification(): Notification {
        val text = status + if (lastSampleAt > 0 && connected) "（最近采样 ${timeFmt.format(Date(lastSampleAt))}）" else ""
        val content = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPending = PendingIntent.getService(
            this, 1, Intent(this, MonitorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("应用监控 Icheck")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .setContentIntent(content)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "停止监控", stopPending
            ).build())
            .build()
    }

    private fun updateNotification() {
        if (!running) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun closeKadb() {
        val k = kadb
        kadb = null
        connected = false
        pidMap = emptyMap()
        try { k?.close() } catch (_: Exception) {}
    }

    private fun sleepInterruptible(ms: Long) {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (!stopped.get() && SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(minOf(500, deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1))
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    override fun onDestroy() {
        stopped.set(true)
        running = false
        connected = false
        status = "已停止"
        closeKadb()
        worker?.interrupt()
        logcatThread?.interrupt()
        Logger.i("Monitor", "监控服务停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}