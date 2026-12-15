package caileinet.check

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 单页界面（纯代码布局，读屏友好，与 PhoneAudioLink 风格一致）：
 * 状态 → 配对引导 → 勾选监控应用（多选）→ 开始/停止 → 导出日志 → 后台设置 → 说明。
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var adbStatusView: TextView
    private lateinit var selectButton: Button
    private lateinit var actionButton: Button
    private val handler = Handler(Looper.getMainLooper())
    private var lastAnnounced: String? = null

    private val refreshTask = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        val scroll = ScrollView(this)
        scroll.addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = "应用监控 Icheck"
            textSize = 24f
        })

        statusView = TextView(this).apply {
            textSize = 17f
            setPadding(0, 24, 0, 8)
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(statusView)

        adbStatusView = TextView(this).apply { textSize = 15f }
        root.addView(adbStatusView)

        root.addView(button("打开开发者选项") {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (_: Exception) {
                toast("无法打开开发者选项，请手动到系统设置里打开")
            }
        })

        root.addView(button("配对无线调试") { startPairing() })

        selectButton = button("选择监控应用") { chooseApps() }
        root.addView(selectButton)

        actionButton = button("开始监控") { toggleMonitor() }
        root.addView(actionButton)

        root.addView(button("导出日志") { exportLogs() })
        root.addView(button("检查后台设置") { checkBackground() })
        root.addView(button("复制运行日志") { copySelfLogs() })

        root.addView(TextView(this).apply {
            textSize = 15f
            setPadding(0, 32, 0, 0)
            text = "使用说明：\n" +
                "1. 首次使用：点「打开开发者选项」，打开「无线调试」开关，点「使用配对码配对设备」；" +
                "再回到本应用点「配对无线调试」，下拉通知栏点「输入配对码」，输入读屏播报的 6 位码并发送（配对弹窗保持开着）。配对一次长期有效。\n" +
                "2. 点「选择监控应用」勾选要监控的应用（可多选），点「开始监控」。\n" +
                "3. 每 30 秒记录运行状态、内存、服务、CPU；每 5 分钟记录耗电；应用崩溃、被杀的原因与崩溃前日志自动保留。\n" +
                "4. 数据保存在本机 Android/data/caileinet.check/files/monitor 下，滚动保留最近 48 小时，点「导出日志」可打包分享。全程不联网上传。\n" +
                "5. 重启手机后无线调试开关会被系统关闭，到开发者选项重新打开即可，无需重新配对，监控自动恢复。\n" +
                "6. 建议点「检查后台设置」把本应用加入电池优化白名单，防止监控被系统查杀。"
        })

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 17f
            setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 16
            layoutParams = lp
        }

    private fun refreshStatus() {
        val paired = WirelessAdb.isPaired(this)
        val switchOn = WirelessAdb.isWirelessDebuggingOn(this)
        adbStatusView.text = "无线调试：配对${if (paired) "已完成" else "未完成"}，开关${if (switchOn) "已打开" else "已关闭"}"
        val s = if (MonitorService.running) MonitorService.status else "监控未启动"
        statusView.text = s
        if (s != lastAnnounced) {
            lastAnnounced = s
            statusView.announceForAccessibility(s)
        }
        actionButton.text = if (MonitorService.running) "停止监控" else "开始监控"
        val n = Prefs.selectedPackages(this).size
        selectButton.text = if (n > 0) "选择监控应用（已选 $n 个）" else "选择监控应用"
    }

    private fun startPairing() {
        if (!WirelessAdb.isWirelessDebuggingOn(this)) {
            AlertDialog.Builder(this)
                .setTitle("先打开无线调试")
                .setMessage("请先到开发者选项打开「无线调试」开关（需连接 WLAN），再回来点「配对无线调试」。")
                .setPositiveButton("打开开发者选项") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    } catch (_: Exception) {
                        toast("无法打开开发者选项，请手动打开")
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        if (AdbPairingService.start(this)) {
            toast("已发出配对通知：先在开发者选项点「使用配对码配对设备」，再下拉通知输入 6 位配对码")
        } else {
            toast("启动配对服务失败，请重试")
        }
    }

    private fun chooseApps() {
        val pm = packageManager
        val apps = pm.getInstalledApplications(0)
            .map { info ->
                val label = pm.getApplicationLabel(info).toString()
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                Triple(info.packageName, label, isSystem)
            }
            .sortedWith(compareBy({ it.third }, { it.second }))
        val labels = apps.map { (pkg, label, isSystem) ->
            (if (isSystem) "（系统）" else "") + label + "\n" + pkg
        }.toTypedArray()
        val current = Prefs.selectedPackages(this).toSet()
        val checked = BooleanArray(apps.size) { apps[it].first in current }
        AlertDialog.Builder(this)
            .setTitle("勾选要监控的应用（可多选）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("确定") { _, _ ->
                val sel = apps.filterIndexed { i, _ -> checked[i] }.map { it.first }.toSet()
                Prefs.setSelectedPackages(this, sel)
                toast("已选择 ${sel.size} 个应用")
                refreshStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleMonitor() {
        if (MonitorService.running) {
            MonitorService.stop(this)
            toast("已停止监控")
            handler.postDelayed({ refreshStatus() }, 500)
            return
        }
        if (!WirelessAdb.isPaired(this)) {
            toast("请先完成无线调试配对")
            startPairing()
            return
        }
        if (Prefs.selectedPackages(this).isEmpty()) {
            toast("请先勾选要监控的应用")
            chooseApps()
            return
        }
        if (MonitorService.start(this)) {
            toast("监控已启动，数据写入本机日志")
        } else {
            toast("启动监控服务失败，请重试")
        }
    }

    private fun exportLogs() {
        toast("正在打包日志…")
        Thread {
            val zip = MonitorStore(this).exportZip()
            runOnUiThread {
                if (zip == null) {
                    toast("暂无可导出的日志")
                    return@runOnUiThread
                }
                val uri = Uri.parse("content://caileinet.check.logfiles/export/" + zip.name)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("日志", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "导出监控日志"))
            }
        }.start()
    }

    private fun checkBackground() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("本应用已在电池优化白名单中")
            return
        }
        try {
            startActivity(Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            ))
        } catch (_: Exception) {
            toast("无法弹出白名单请求，请到系统设置的应用详情里把电池优化设为不限制")
        }
    }

    private fun copySelfLogs() {
        val (count, chars, text) = Logger.readAllSessions(this)
        if (count == 0) {
            toast("暂无运行日志")
            return
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Icheck运行日志", text))
        toast("已复制 $count 份日志共 $chars 字符到剪贴板")
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTask)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshTask)
    }
}