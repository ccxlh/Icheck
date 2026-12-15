package caileinet.check

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.provider.Settings
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbPrivateKeyStore
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 内置无线调试 ADB 客户端封装（基于纯 Kotlin 库 Kadb，免装 Shizuku，与 PhoneAudioLink 同源）。
 * - 密钥持久化在 files/adb_key/private_key.pem，配对终身一次；
 * - 经 mDNS 发现本机 _adb-tls-pairing / _adb-tls-connect 端口；
 * - 配对成功后用同一密钥 TLS 连接本机 adbd，以 shell 身份执行 dumpsys 采集命令。
 * minSdk 34，仅保留 API 34+ 的 NsdManager 回调路径。
 */
object WirelessAdb {

    private const val PREFS = "icheck"
    private const val KEY_PAIRED = "adb_paired"

    /** 配置 Kadb 密钥存储（应用私有目录）。每次配对/连接前调用，幂等。 */
    fun init(ctx: Context) {
        val dir = File(ctx.filesDir, "adb_key").apply { mkdirs() }
        val keyFile = File(dir, "private_key.pem")
        KadbCert.configure(object : KadbPrivateKeyStore {
            override fun readPrivateKeyPem(): ByteArray? =
                if (keyFile.exists()) keyFile.readBytes() else null

            override fun writePrivateKeyPemAtomic(privateKeyPem: ByteArray) {
                val tmp = File(dir, "private_key.tmp")
                tmp.writeBytes(privateKeyPem)
                if (!tmp.renameTo(keyFile)) {
                    keyFile.writeBytes(privateKeyPem)
                    tmp.delete()
                }
            }

            override fun clear() {
                keyFile.delete()
            }
        })
    }

    fun isPaired(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false)

    fun setPaired(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PAIRED, value).apply()
    }

    /** 无线调试总开关是否打开（重启手机/部分 ROM 省电会关掉，需用户手动重开）。 */
    fun isWirelessDebuggingOn(ctx: Context): Boolean = try {
        Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) != 0
    } catch (_: Exception) {
        false
    }

    /**
     * 发现本机无线调试端口。pairing=true 找配对端口，false 找连接端口。
     * 返回端口号（连接一律走 127.0.0.1），超时未发现返回 null。调用方须在后台线程。
     */
    fun discoverPort(ctx: Context, pairing: Boolean, timeoutMs: Long): Int? {
        val serviceType = if (pairing) "_adb-tls-pairing._tcp." else "_adb-tls-connect._tcp."
        val nsd = ctx.applicationContext.getSystemService(NsdManager::class.java)
        val found = AtomicInteger(-1)
        val startFailed = AtomicInteger(0)
        val callbacks = CopyOnWriteArrayList<NsdManager.ServiceInfoCallback>()
        // 组播锁：避免 Wi-Fi 芯片过滤 mDNS 组播包导致发现不到本机服务。
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        val multicast = try {
            wm.createMulticastLock("adb_mdns").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) { null }
        // 局域网里其他开了无线调试的设备也会广播同类服务；只认本机地址。
        val localAddrs = HashSet<String>()
        try {
            val nifs = NetworkInterface.getNetworkInterfaces()
            if (nifs != null) {
                while (nifs.hasMoreElements()) {
                    val addrs = nifs.nextElement().inetAddresses
                    while (addrs.hasMoreElements()) {
                        val h = addrs.nextElement().hostAddress ?: continue
                        localAddrs.add(h.substringBefore('%'))
                    }
                }
            }
        } catch (_: Exception) {}
        fun isSelf(host: String?): Boolean {
            if (localAddrs.isEmpty()) return true
            if (host == null) return false
            val h = host.substringBefore('%')
            return h == "127.0.0.1" || h == "::1" || h in localAddrs
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceUpdated(resolved: NsdServiceInfo) {
                        // 多网卡/VPN/仅 IPv6 环境：校验全部地址而非仅首个，避免漏判本机
                        val self = if (resolved.hostAddresses.isEmpty()) isSelf(null)
                        else resolved.hostAddresses.any { isSelf(it.hostAddress) }
                        if (resolved.port > 0 && self) {
                            found.compareAndSet(-1, resolved.port)
                        }
                    }
                    override fun onServiceLost() {}
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        Logger.w("Adb", "mDNS 服务信息回调注册失败 code=$errorCode")
                    }
                    override fun onServiceInfoCallbackUnregistered() {}
                }
                callbacks.add(cb)
                try { nsd.registerServiceInfoCallback(info, ctx.mainExecutor, cb) } catch (_: Exception) {}
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Logger.w("Adb", "mDNS 发现启动失败 code=$errorCode")
                startFailed.set(1)
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        return try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline && found.get() < 0 && startFailed.get() == 0) Thread.sleep(100)
            found.get().takeIf { it > 0 }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (e: Exception) {
            Logger.e("Adb", "mDNS 发现失败", e)
            null
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
            for (cb in callbacks) try { nsd.unregisterServiceInfoCallback(cb) } catch (_: Exception) {}
            try { multicast?.release() } catch (_: Exception) {}
        }
    }

    /** 与本机 adbd 配对（SPAKE2 + TLS）。成功持久化 paired 标志。调用方须在后台线程。 */
    fun pair(ctx: Context, port: Int, code: String): Boolean {
        init(ctx)
        return try {
            val result: Any? = runBlocking { Kadb.pair("127.0.0.1", port, code) }
            if (result is Boolean && !result) {
                Logger.w("Adb", "配对失败（配对码错误或端口已刷新）")
                false
            } else {
                setPaired(ctx, true)
                Logger.i("Adb", "无线调试配对成功")
                true
            }
        } catch (e: Exception) {
            Logger.e("Adb", "配对异常", e)
            false
        }
    }

    /** 经无线调试连接本机 adbd。调用方须在后台线程。 */
    fun connect(connectPort: Int): Kadb {
        return try {
            Kadb.create("127.0.0.1", connectPort, 5000, 0)
        } catch (e: Exception) {
            throw IllegalStateException("无线调试连接失败，授权可能已失效，请重新配对（${e.message}）", e)
        }
    }

    /** 以 shell 身份执行命令并返回全部输出。调用方须在后台线程。 */
    fun exec(kadb: Kadb, cmd: String): String = kadb.shell(cmd).allOutput
}