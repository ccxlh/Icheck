# Icheck 应用监控

通过无线调试「自己调试自己」，对指定应用做运行监控的独立 Android 应用。无 Root、不依赖电脑、不装 Shizuku，数据全部本地写日志，无任何外网传输。

- 包名：`caileinet.check`
- 平台：Android 14（API 34）及以上
- 远端仓库：`ssh://gitea/ccxlhq/Icheck.git`（master 分支）

## 功能

1. 检测已安装应用，界面勾选要监控的应用，支持多选（含系统应用，带标记）。
2. 每 30 秒采集：进程存活与前后台状态（ps + /proc oom_score_adj）、内存分项（dumpsys meminfo 的 PSS/Java/Native/Graphics 等）、服务快照与启停差分（dumpsys activity services）、CPU 占用（/proc/stat 差分）。
3. 每 5 分钟采集耗电：dumpsys batterystats --charged 按 UID 的估算 mAh、CPU 用户态/内核态时长、wakelock 时长，原始 dump 同步落盘。
4. 应用退出事件（dumpsys activity exit-info）：崩溃、ANR、低内存查杀等原因增量记录。
5. 崩溃上下文：常驻 logcat 流按目标 pid 过滤落盘（含 AndroidRuntime/DEBUG/libc 崩溃标签）。
6. 数据滚动保留最近 48 小时，按小时分文件；「导出日志」打包 zip 经系统分享。
7. 系统级监控（vc3）：全部应用/系统 uid 耗电（system-battery.csv，含包名映射，每 5 分钟）；全部进程内存 PSS（system-memory.csv，含包名，每 60 秒）+ 整机 RAM 汇总（system-ram.csv）。
8. 监控跑在独立前台服务（specialUse）+ 电池优化白名单引导，目标应用崩溃/被杀不影响监控。
9. 断连自动重连（mDNS 重发现端口）；无线调试开关被关（重启手机/ROM 省电）时通知提示重开，重开后自动恢复，配对凭据不丢。

## 首次使用

启动后自动按顺序检测并弹框引导（每步本次启动只自动弹一次，手动按钮可随时重查）：

1. 通知权限（配对码经通知栏输入，最先保证）。
2. 忽略电池优化（防监控被杀）。
3. 读取应用列表：QUERY_ALL_PACKAGES 为安装时自动授予的普通权限，静默校验，无需弹窗。
4. 无线调试配对（开发者选项与配对合并为一步）：弹框给出步骤 → 点「去开发者选项」同时通知栏挂出「输入配对码」按钮 → 开启开发者选项 → 打开无线调试 → 点「使用配对码配对设备」→ 不关配对对话框直接下拉通知栏输入 6 位码发送 → 配对成功后自动返回应用并气泡提示「已配对成功」（个别系统拦截后台拉起界面时，点成功通知即回）。

配对一次长期有效。界面保留手动按钮：「开启无线调试并配对」（合并入口，与自动引导同流程）、选择监控应用、开始/停止、导出日志、检查后台设置、复制运行日志。

配对与连接实现与 PhoneAudioLink 同源：纯 Kotlin ADB 客户端 Kadb（SPAKE2 配对 + TLS）+ NsdManager mDNS + 通知栏 RemoteInput 配对码。

## 数据位置

`/storage/emulated/0/Android/data/caileinet.check/files/monitor/`

目标应用目录 `<目标包名>/`：

- `metrics-YYYYMMDD-HH.csv`：time,pid,process,oom_adj,state,cpu_percent,uptime_s,pss_total_kb,java_heap_kb,native_heap_kb,code_kb,stack_kb,graphics_kb,private_other_kb,system_kb
- `services-YYYYMMDD-HH.csv`：服务快照；`events-*.log`：服务启停差分
- `battery-YYYYMMDD-HH.csv`：time,package,uid,estimated_mah,fg_mah,bg_mah,fgs_mah,cpu_user_ms,cpu_sys_ms,wakelock_full_ms,wakelock_partial_ms,camera_ms,fg_time_ms,fgs_time_ms,total_running_ms
- `battery-process-*.csv`：分进程 CPU（含 :子进程与 *wakelock* 伪进程）；`battery-alarm-*.csv`：唤醒闹钟次数
- `exits-*.log`：退出事件原始块；`context-*.log`：目标进程全量 logcat（单小时上限 50MB）

系统级目录 `_system/`：

- `system-battery-*.csv`：time,uid,uid_tag,packages,estimated_mah,fg_mah,bg_mah,fgs_mah,cached_mah（全部 uid 按耗电降序，packages 为共享该 uid 的包名，| 分隔）
- `system-memory-*.csv`：time,pid,process,package,pss_kb（全部进程按 PSS 降序）；`system-ram-*.csv`：整机 RAM 汇总
- `raw/battery-*.txt`：batterystats 全量原始 dump（每 5 分钟一份，全局共用）
- `crashes-*.log`：全部应用崩溃事件索引（含未选定应用，时间+包名+pid+摘要，便于对比排查）
- `context-*.log`：无法归属包名的崩溃证据（仅 E/F 级 AndroidRuntime、libc Fatal signal、tombstone；单小时上限 20MB）

未选定应用发生崩溃时，堆栈同样按包名归档到 `monitor/<该包名>/context-*.log`（仅崩溃证据，不含全量日志；包名从 Process:/tombstone 行自动学习）。

CPU 百分比相对单核（USER_HZ=100 差分）；mAh 为系统功耗模型估算值（自上次满电累计），适合时段/版本间相对比较。耗电解析已按真机校准：大写 "UID u0aXXX:" 估算行、"Total cpu time" 总量（首个 CPU: 行属 *wakelock* 伪进程）、"TOTAL wake" 唤醒锁。logcat 以 -T 1 从当前时刻跟随，不回灌历史缓冲区。

## 构建（本机）

- JAVA_HOME：`D:\AI\VisualStudio\Shared\Android\openjdk\jdk-21.0.8`
- GRADLE_USER_HOME：`D:\AI\.gradle`
- SDK：`local.properties` 指向 `D:\AI\VisualStudio\Shared\Android\android-sdk`（不入库）
- 命令：`D:\AI\gradle-8.14\bin\gradle.bat -p D:\AI\check assembleRelease`
- 产物：`app\build\outputs\apk\release\app-release.apk`，交付复制到 `dist\`（不入库）

构建链与 PhoneAudioLink 一致：AGP 8.11.1 / Kotlin 2.4.20 / compileSdk 37（Kadb 要求）/ targetSdk 34 / Kadb 2.1.5（jitpack 传递 spake2-java）。

## 正式签名

- 使用用户既有密钥库 `D:\AI\key\cailei-release.keystore`（PKCS12，别名 cailei），与 PhoneAudioLink 同一签名，不得另行创建新密钥。
- 口令配置：`keystore.properties`（不入库，模板见 `keystore.properties.example`）。
- 证书 SHA-256：`7e48a45c0e9a4bd66e4fadbf5f06a8e156adfa22c6c63728c84e00bc63917483`（CN=cailei）。

## 版本规则

- versionName 未经用户明确指示不得提升（当前 1.0.0）。
- versionCode 随修复自动递增（当前 4）。

## 状态

- vc1：首个可安装版本，构建与签名校验通过。
- vc2：启动自动引导（通知→电池优化→应用列表静默校验→无线调试合并配对引导）；开发者选项与配对按钮合并；配对成功自动返回应用并气泡提示。已真机运行验证：配对、采集、断连自动重连、退出事件记录均正常（12-15~12-16 日志）。
- vc3：依据首份真机日志（12-15~12-16，目标 com.bjbyhd.voiceback）修复与增强——battery.csv 增加包名与前后台 mAh/唤醒锁/相机/分进程 CPU/唤醒闹钟；修复估算 mAh 恒空（UID 大小写）、CPU 误取 *wakelock* 伪进程行、wakelock 恒空、退出原因嵌套括号截断；新增系统级全部应用耗电（含包名）与全部进程内存（含包名）+RAM 汇总；logcat -T 1 不回灌历史、_system 上下文仅崩溃证据并限 2MB/小时（真机曾一小时灌入 23MB 其他应用崩溃循环）。解析正则已用真机原始 dump 验证。
- vc4：未选定应用的崩溃也按包名归档（从 Process:/tombstone 行学习 pid→包名），新增全局崩溃索引 crashes-*.log（全部应用，去重）；_system 上下文上限 2MB→20MB/小时。