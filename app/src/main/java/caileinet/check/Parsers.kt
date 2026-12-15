package caileinet.check

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * dumpsys / proc 输出解析器。按 AOSP 格式为主，关键字段容错；
 * 解析失败返回空值而不抛异常，原始输出另有 raw 落盘保底。
 */
object Parsers {

    data class Proc(val pid: Int, val name: String, val pkg: String)
    data class StatAdj(val adj: Int, val ticks: Long, val startTicks: Long)
    data class Mem(
        val totalPss: Long?, val javaHeap: Long?, val nativeHeap: Long?, val code: Long?,
        val stack: Long?, val graphics: Long?, val privateOther: Long?, val system: Long?,
    )
    data class Svc(val name: String, val process: String, val foreground: Boolean, val createTime: String, val running: Boolean)
    data class Exit(val ts: Long, val pid: Int, val process: String, val reason: String, val description: String, val raw: String)
    data class Battery(val estimatedMah: Double?, val cpuUserMs: Long?, val cpuSysMs: Long?, val wakelockMs: Long?)

    /** ps -A -o PID,ARGS：匹配主进程与 :子进程。 */
    fun parsePs(out: String, pkgs: Collection<String>): List<Proc> {
        val result = mutableListOf<Proc>()
        for (line in out.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val parts = t.split(Regex("\\s+"), 2)
            if (parts.size < 2) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val args = parts[1].trim()
            for (pkg in pkgs) {
                if (args == pkg || args.startsWith("$pkg:")) {
                    result.add(Proc(pid, args, pkg))
                    break
                }
            }
        }
        return result
    }

    /** cat /proc/pid/oom_score_adj /proc/pid/stat 的拼接输出：第一行 adj，第二行 stat。 */
    fun parseStatAdj(out: String): StatAdj? {
        val lines = out.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.size < 2) return null
        val adj = lines[0].trim().toIntOrNull() ?: return null
        val stat = lines[1]
        val idx = stat.lastIndexOf(')')
        if (idx < 0) return null
        // ')' 之后从第 3 字段 state 开始：utime=第14字段→下标11，stime=15→12，starttime=22→19
        val rest = stat.substring(idx + 1).trim().split(Regex("\\s+"))
        if (rest.size < 20) return null
        val utime = rest[11].toLongOrNull() ?: return null
        val stime = rest[12].toLongOrNull() ?: return null
        val start = rest[19].toLongOrNull() ?: return null
        return StatAdj(adj, utime + stime, start)
    }

    /** oom_score_adj → 进程状态（AOSP ProcessList 标准档位）。 */
    fun adjState(adj: Int): String = when {
        adj <= 0 -> "前台"
        adj <= 100 -> "可见"
        adj <= 200 -> "可感知"
        adj <= 250 -> "可感知低"
        adj <= 300 -> "备份"
        adj <= 400 -> "重量级"
        adj <= 500 -> "服务"
        adj <= 600 -> "桌面"
        adj <= 700 -> "上一个应用"
        adj <= 800 -> "服务B"
        else -> "缓存"
    }

    /** dumpsys meminfo <pid>：优先 App Summary 的 PSS 分项，缺失时回退主表 TOTAL。 */
    fun parseMeminfo(out: String): Mem {
        val map = HashMap<String, Long>()
        var inSummary = false
        val rowRe = Regex("^\\s*(Java Heap|Native Heap|Code|Stack|Graphics|Private Other|System|TOTAL):\\s+(\\d+)")
        for (line in out.lineSequence()) {
            if (line.contains("App Summary")) {
                inSummary = true
                continue
            }
            if (inSummary) {
                rowRe.find(line)?.let { map[it.groupValues[1]] = it.groupValues[2].toLong() }
            }
        }
        var total = map["TOTAL"]
        if (total == null) {
            total = Regex("TOTAL PSS:\\s+(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull()
        }
        if (total == null) {
            total = Regex("^\\s*TOTAL\\s+(\\d+)", RegexOption.MULTILINE).find(out)?.groupValues?.get(1)?.toLongOrNull()
        }
        return Mem(
            total, map["Java Heap"], map["Native Heap"], map["Code"],
            map["Stack"], map["Graphics"], map["Private Other"], map["System"],
        )
    }

    /** dumpsys activity services <pkg>：ServiceRecord 块解析。 */
    fun parseServices(out: String): List<Svc> {
        val result = mutableListOf<Svc>()
        val recRe = Regex("ServiceRecord\\{\\S+\\s+u\\d+\\s+([^}]+)\\}")
        var name: String? = null
        var process = ""
        var foreground = false
        var createTime = ""
        var running = true
        fun flush() {
            val n = name ?: return
            result.add(Svc(n, process, foreground, createTime, running))
        }
        for (line in out.lineSequence()) {
            val m = recRe.find(line)
            if (m != null) {
                flush()
                name = m.groupValues[1].trim()
                process = ""
                foreground = false
                createTime = ""
                running = true
                continue
            }
            if (name == null) continue
            if (line.contains("isForeground=true")) foreground = true
            Regex("processName=(\\S+)").find(line)?.let { process = it.groupValues[1] }
            Regex("createTime=(\\S+)").find(line)?.let { createTime = it.groupValues[1] }
            if (line.trim().startsWith("app=")) running = !line.contains("app=null")
        }
        flush()
        return result
    }

    /** dumpsys activity exit-info <pkg>：历史退出记录（崩溃/ANR/低内存查杀等）。 */
    fun parseExitInfo(out: String): List<Exit> {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val result = mutableListOf<Exit>()
        val blocks = out.split(Regex("(?=ApplicationExitInfo #\\d+:)"))
        for (b in blocks) {
            if (!b.contains("ApplicationExitInfo #")) continue
            val tsStr = Regex("timestamp=(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})").find(b)?.groupValues?.get(1) ?: continue
            val ts = try { fmt.parse(tsStr)?.time ?: continue } catch (_: Exception) { continue }
            val pid = Regex("\\bpid=(\\d+)").find(b)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val process = Regex("process=(\\S+)").find(b)?.groupValues?.get(1) ?: ""
            val reason = Regex("reason=\\d+ \\(([^)]+)\\)").find(b)?.groupValues?.get(1) ?: "UNKNOWN"
            val desc = Regex("description=(.*)").find(b)?.groupValues?.get(1)?.trim() ?: ""
            result.add(Exit(ts, pid, process, reason, desc, b.trim()))
        }
        return result.sortedBy { it.ts }
    }

    /** pm list packages -U：包名 → uid。 */
    fun parseUids(out: String): Map<String, Int> {
        val map = HashMap<String, Int>()
        Regex("package:(\\S+) uid:(\\d+)").findAll(out).forEach {
            val uid = it.groupValues[2].toIntOrNull() ?: return@forEach
            map[it.groupValues[1]] = uid
        }
        return map
    }

    /** dumpsys batterystats --charged <pkg>：按 uid 提取估算耗电与 CPU/wakelock 时长。 */
    fun parseBattery(out: String, uid: Int?): Battery {
        if (uid == null) return Battery(null, null, null, null)
        val uTag = "u0a${uid - 10000}"
        var mah: Double? = null
        val estIdx = out.indexOf("Estimated power use (mAh)")
        if (estIdx >= 0) {
            val section = out.substring(estIdx, minOf(out.length, estIdx + 6000))
            mah = Regex("Uid $uTag:\\s*([0-9.]+)").find(section)?.groupValues?.get(1)?.toDoubleOrNull()
        }
        var cpuUser: Long? = null
        var cpuSys: Long? = null
        var wake: Long? = null
        // uid 明细块：从 "  u0aXXX:" 行到下一个同级 uid 行
        val startRe = Regex("^\\s*$uTag:\\s*$", RegexOption.MULTILINE)
        val start = startRe.find(out)
        if (start != null) {
            val from = start.range.last + 1
            val next = Regex("^\\s*u0[ai]\\d+:", RegexOption.MULTILINE).find(out, from)
            val block = out.substring(from, next?.range?.first ?: out.length)
            val cpu = Regex("CPU:\\s*(.+?)\\s*usr\\s*\\+\\s*(.+?)\\s*krn").find(block)
            if (cpu != null) {
                cpuUser = parseDurMs(cpu.groupValues[1])
                cpuSys = parseDurMs(cpu.groupValues[2])
            }
            val full = Regex("Total full wakelock time:\\s*(.+)").find(block)?.let { parseDurMs(it.groupValues[1]) }
            val partial = Regex("Total partial wakelock time:\\s*(.+)").find(block)?.let { parseDurMs(it.groupValues[1]) }
            wake = if (full == null && partial == null) null else (full ?: 0L) + (partial ?: 0L)
        }
        return Battery(mah, cpuUser, cpuSys, wake)
    }

    /** "1h 2m 3s 400ms" → 毫秒；无匹配返回 null。 */
    fun parseDurMs(s: String): Long? {
        var sum = 0L
        var matched = false
        Regex("(\\d+)(ms|h|m|s)").findAll(s).forEach {
            matched = true
            val v = it.groupValues[1].toLong()
            sum += when (it.groupValues[2]) {
                "h" -> v * 3600_000
                "m" -> v * 60_000
                "s" -> v * 1000
                else -> v
            }
        }
        return if (matched) sum else null
    }
}