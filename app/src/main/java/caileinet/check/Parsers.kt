package caileinet.check

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * dumpsys / proc 输出解析器。按 AOSP 格式为主、关键字段容错；
 * 已按真机（ColorOS/Android 16）输出校准：估算耗电行为大写 "UID u0aXXX:"，
 * CPU 总量取 "Total cpu time: u=... s=..."（首个 "CPU:" 行属于 *wakelock* 伪进程，不能用），
 * 唤醒锁取 "TOTAL wake: ... full, ... blamed partial"。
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
    data class ProcCpu(val process: String, val userMs: Long?, val sysMs: Long?)
    data class Alarm(val name: String, val times: Int)
    data class Battery(
        val estimatedMah: Double?, val fgMah: Double?, val bgMah: Double?, val fgsMah: Double?,
        val cpuUserMs: Long?, val cpuSysMs: Long?,
        val wakeFullMs: Long?, val wakePartialMs: Long?,
        val cameraMs: Long?, val fgTimeMs: Long?, val fgsTimeMs: Long?, val runningMs: Long?,
        val procs: List<ProcCpu>, val alarms: List<Alarm>,
    )
    data class SysPower(val uidTag: String, val uid: Int?, val mah: Double, val fg: Double?, val bg: Double?, val fgs: Double?, val cached: Double?)
    data class SysMem(val pid: Int, val process: String, val pssKb: Long)
    data class Ram(val totalKb: Long?, val freeKb: Long?, val usedKb: Long?, val lostKb: Long?)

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
            // 原因名可能含嵌套括号（如 APP CRASH(EXCEPTION)），贪婪匹配到 ") subreason=" 前
            val reason = Regex("reason=\\d+ \\((.*)\\) subreason=").find(b)?.groupValues?.get(1) ?: "UNKNOWN"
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

    /** uid 标签（u0a366 / 1000 / u999a89）→ 数值 uid；isolated（u0iX）返回 null。 */
    fun uidTagToNumber(tag: String): Int? {
        tag.toIntOrNull()?.let { return it }
        val m = Regex("u(\\d+)a(\\d+)").matchEntire(tag) ?: return null
        val user = m.groupValues[1].toIntOrNull() ?: return null
        val app = m.groupValues[2].toIntOrNull() ?: return null
        return user * 100000 + 10000 + app
    }

    /** 估算耗电段的全部 UID 行（系统级耗电，含所有应用与系统 uid）。 */
    fun parseSystemPower(out: String): List<SysPower> {
        val result = mutableListOf<SysPower>()
        val re = Regex("^\\s*UID (\\S+): ([0-9.]+)(.*)$", RegexOption.MULTILINE)
        for (m in re.findAll(out)) {
            val tag = m.groupValues[1]
            val mah = m.groupValues[2].toDoubleOrNull() ?: continue
            val rest = m.groupValues[3]
            fun part(key: String): Double? =
                Regex("$key: ([0-9.]+)").find(rest)?.groupValues?.get(1)?.toDoubleOrNull()
            result.add(SysPower(tag, uidTagToNumber(tag), mah, part("fg"), part("bg"), part("fgs"), part("cached")))
        }
        return result
    }

    /** dumpsys batterystats --charged：目标 uid 的估算耗电 + 明细块。 */
    fun parseBattery(out: String, uid: Int?): Battery {
        val empty = Battery(null, null, null, null, null, null, null, null, null, null, null, null, emptyList(), emptyList())
        if (uid == null) return empty
        val uTag = "u0a${uid - 10000}"
        // 估算行（真机为大写 UID）：UID u0a366: 67.1 fg: 33.3 (13h ...) bg: ... fgs: ...
        val estLine = Regex("^\\s*UID $uTag: ([0-9.]+)(.*)$", RegexOption.MULTILINE).find(out)
        val mah = estLine?.groupValues?.get(1)?.toDoubleOrNull()
        val rest = estLine?.groupValues?.get(2) ?: ""
        fun part(key: String): Double? =
            Regex("$key: ([0-9.]+)").find(rest)?.groupValues?.get(1)?.toDoubleOrNull()
        // uid 明细块：从 "  u0aXXX:" 行到下一个同级 uid 行
        val start = Regex("^\\s*$uTag:\\s*$", RegexOption.MULTILINE).find(out) ?: return Battery(
            mah, part("fg"), part("bg"), part("fgs"), null, null, null, null, null, null, null, null, emptyList(), emptyList(),
        )
        val from = start.range.last + 1
        val next = Regex("^\\s*u\\d+[ai]\\d+:", RegexOption.MULTILINE).find(out, from)
        val block = out.substring(from, next?.range?.first ?: out.length)
        // CPU 总量（首个 "CPU:" 行属于 Proc *wakelock*，不能用）；时长含空格，需整段捕获
        val cpu = Regex("Total cpu time:\\s*u=(.*?)\\s+s=([^\\n]*)").find(block)
        val cpuUser = cpu?.let { parseDurMs(it.groupValues[1]) }
        val cpuSys = cpu?.let { parseDurMs(it.groupValues[2].trim()) }
        // TOTAL wake: 1h 15m 10s 754ms full, 3h 17m 25s 714ms blamed partial, ...
        val wake = Regex("TOTAL wake:\\s*(.*?)\\s*full,\\s*(.*?)\\s*blamed partial").find(block)
        val wakeFull = wake?.let { parseDurMs(it.groupValues[1]) }
        val wakePartial = wake?.let { parseDurMs(it.groupValues[2]) }
        val camera = Regex("Camera:\\s*(.+?)\\s*realtime").find(block)?.let { parseDurMs(it.groupValues[1]) }
        val fgTime = Regex("Foreground for:\\s*(.+)").find(block)?.let { parseDurMs(it.groupValues[1].trim()) }
        val fgsTime = Regex("Fg Service for:\\s*(.+)").find(block)?.let { parseDurMs(it.groupValues[1].trim()) }
        val running = Regex("Total running:\\s*(.+)").find(block)?.let { parseDurMs(it.groupValues[1].trim()) }
        // 分进程 CPU：Proc <name>: 换行 CPU: ... usr + ... krn（进程名本身含冒号，用非贪婪）
        val procs = mutableListOf<ProcCpu>()
        val procRe = Regex("Proc (.+?):\\s*\\n\\s*CPU:\\s*(.+?)\\s*usr\\s*\\+\\s*(.+?)\\s*krn")
        for (m in procRe.findAll(block)) {
            procs.add(ProcCpu(m.groupValues[1].trim(), parseDurMs(m.groupValues[2]), parseDurMs(m.groupValues[3])))
        }
        // 唤醒闹钟次数
        val alarms = mutableListOf<Alarm>()
        Regex("Wakeup alarm \\*walarm\\*:([^:]+): (\\d+) times").findAll(block).forEach {
            val n = it.groupValues[2].toIntOrNull() ?: return@forEach
            alarms.add(Alarm(it.groupValues[1].trim(), n))
        }
        return Battery(mah, part("fg"), part("bg"), part("fgs"), cpuUser, cpuSys, wakeFull, wakePartial, camera, fgTime, fgsTime, running, procs, alarms)
    }

    /** dumpsys meminfo（全量）：Total PSS by process 段 → 各进程 PSS；另取 RAM 汇总。 */
    fun parseSystemMeminfo(out: String): Pair<List<SysMem>, Ram> {
        val result = mutableListOf<SysMem>()
        val startIdx = out.indexOf("Total PSS by process:")
        if (startIdx >= 0) {
            val rowRe = Regex("^\\s*([\\d,]+)K:\\s+(\\S+)\\s+\\(pid\\s+(\\d+)")
            for (line in out.substring(startIdx).lineSequence().drop(1)) {
                if (line.isBlank()) break
                if (line.contains("Total PSS by")) break
                val m = rowRe.find(line) ?: continue
                val pss = m.groupValues[1].replace(",", "").toLongOrNull() ?: continue
                val pid = m.groupValues[3].toIntOrNull() ?: continue
                result.add(SysMem(pid, m.groupValues[2], pss))
            }
        }
        fun ram(key: String): Long? =
            Regex("$key:\\s*([\\d,]+)K").find(out)?.groupValues?.get(1)?.replace(",", "")?.toLongOrNull()
        return result to Ram(ram("Total RAM"), ram("Free RAM"), ram("Used RAM"), ram("Lost RAM"))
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