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
7. 监控跑在独立前台服务（specialUse）+ 电池优化白名单引导，目标应用崩溃/被杀不影响监控。
8. 断连自动重连（mDNS 重发现端口）；无线调试开关被关（重启手机/ROM 省电）时通知提示重开，重开后自动恢复，配对凭据不丢。

## 首次使用

启动后自动按顺序检测并弹框引导（每步本次启动只自动弹一次，手动按钮可随时重查）：

1. 通知权限（配对码经通知栏输入，最先保证）。
2. 忽略电池优化（防监控被杀）。
3. 读取应用列表：QUERY_ALL_PACKAGES 为安装时自动授予的普通权限，静默校验，无需弹窗。
4. 无线调试配对（开发者选项与配对合并为一步）：弹框给出步骤 → 点「去开发者选项」同时通知栏挂出「输入配对码」按钮 → 开启开发者选项 → 打开无线调试 → 点「使用配对码配对设备」→ 不关配对对话框直接下拉通知栏输入 6 位码发送 → 配对成功后自动返回应用并气泡提示「已配对成功」（个别系统拦截后台拉起界面时，点成功通知即回）。

配对一次长期有效。界面保留手动按钮：「开启无线调试并配对」（合并入口，与自动引导同流程）、选择监控应用、开始/停止、导出日志、检查后台设置、复制运行日志。

配对与连接实现与 PhoneAudioLink 同源：纯 Kotlin ADB 客户端 Kadb（SPAKE2 配对 + TLS）+ NsdManager mDNS + 通知栏 RemoteInput 配对码。

## 数据位置

`/storage/emulated/0/Android/data/caileinet.check/files/monitor/<目标包名>/`

- `metrics-YYYYMMDD-HH.csv`：time,pid,process,oom_adj,state,cpu_percent,uptime_s,pss_total_kb,java_heap_kb,native_heap_kb,code_kb,stack_kb,graphics_kb,private_other_kb,system_kb
- `services-YYYYMMDD-HH.csv`：服务快照；`events-*.log`：服务启停差分
- `battery-YYYYMMDD-HH.csv`：time,uid,estimated_mah,cpu_user_ms,cpu_sys_ms,wakelock_ms；`raw/battery-*.txt`：原始 dump
- `exits-*.log`：退出事件原始块；`context-*.log`：目标进程 logcat 崩溃上下文

CPU 百分比相对单核（USER_HZ=100 差分）；mAh 为系统功耗模型估算值，适合时段/版本间相对比较。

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
- versionCode 随修复自动递增（当前 2）。

## 状态

- vc1：首个可安装版本，构建与签名校验通过。
- vc2：启动自动引导（通知→电池优化→应用列表静默校验→无线调试合并配对引导）；开发者选项与配对按钮合并；配对成功自动返回应用并气泡提示。构建与签名校验通过；真机验证待设备连接（引导顺序、配对、自动返回、采集一致性、目标被杀后监控存活、断连恢复）。