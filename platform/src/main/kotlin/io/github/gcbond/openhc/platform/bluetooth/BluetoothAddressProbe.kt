package io.github.gcbond.openhc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * 车机自己的蓝牙地址：一条路一条路地试，第一个能用的就用。
 *
 * E01 在设置里显示蓝牙地址"不可用"（ECARX 蓝牙栈），常规应用拿不到地址
 * （安卓 6.0 起 `BluetoothAdapter.getAddress()` 返回占位地址 `02:00:00:00:00:00`）。
 * 这台车机上的几条路，从快到慢、从不需要权限到需要 root：
 *
 * 1. 系统 `getprop` 属性：`persist.sys.bt_addr`、`persist.service.bdroid.bdaddr`、
 *    `ro.boot.btmacaddr`、`ro.bluetooth.address`——有的厂商把地址写在属性里，
 *    普通应用通过反射 `SystemProperties.get` 就能读。
 * 2. `Settings.Secure "bluetooth_address"`：系统设置表里的蓝牙地址，
 *    普通应用可读（DiPlay-Geely-E01 在星瑞上验证过）。
 * 3. `BluetoothAdapter.getAddress()`：安卓 5.1 上**能读真实地址**，6.0 起返回占位地址——
 *    对 E01（5.1）正好适用；加上反射版本（部分厂商栈把它藏在反射接口里）。
 * 4. 文件系统：`/sys/class/bluetooth/<iface>/address`、`/proc/bluetooth/info`，
 *    普通应用读不进 `/sys`，但 root 能读。
 * 5. root 跑 `hcitool dev`、`getprop`、读 `/sys/class/bluetooth/hci0/address`——
 *    最后一条路：通过 [E01RootShell]（ExtraUtilsService binder 后门）以 root 执行。
 *
 * 拿到的地址要过滤掉占位值：`00:00:00:00:00:00`、`02:00:00:00:00:00`、全 F。
 *
 * 参考实现：
 * - DiPlay-Geely-E01（GPL-3.0，星瑞 E01）：试 `BluetoothAdapter.address` + `Settings.Secure "bluetooth_address"`，
 *   过滤 `02:00:00:00:00:*`。**实车验证过这两条路在星瑞 E01 上能拿到地址。**
 * - OpenHC 上游：只读 `persist.sys.bt_addr`，没覆盖到 ECARX 栈。
 */
@SuppressLint("MissingPermission", "PrivateApi")
object BluetoothAddressProbe {
    private const val TAG = "OpenHC-BT-Addr"

    /** 占位地址：蓝牙芯片没回应、系统没初始化、或厂商栈给的假值。 */
    private val PLACEHOLDERS = setOf(
        "00:00:00:00:00:00",
        "02:00:00:00:00:00",
        "FF:FF:FF:FF:FF:FF",
    )

    /** 调用方按这个顺序试；[resolve] 把它们都跑一遍。 */
    // 照搬 DiPlay-Geely-E01 的两条路（蓝牙已开时可用）+ root 兜底（E01 车机蓝牙组件 模式下标准 API 可能失败）
    private val STEPS = listOf(
        ::fromBtLocalAddress,
        ::fromAdapter,
        ::fromSecureSettings,
        ::fromSysClassViaRoot,
        ::fromBtConfigViaRoot,
        ::fromBtConfigConfViaRoot,
        ::fromDumpsysViaRoot,
        ::fromPersistPropertyViaRoot,
        ::fromHcitoolViaRoot,
    )

    /** 全自动找车机蓝牙地址；找不到返回 null。 */
    fun resolve(context: Context): String? {
        for (step in STEPS) {
            val result = runCatching { step(context) }.getOrNull()
            if (result != null) {
                Log.i(TAG, "蓝牙地址来自 ${result.first}: ${result.second}")
                return result.second
            }
        }
        Log.w(TAG, "所有路径都拿不到有效蓝牙地址")
        return null
    }

    // 0. 原车蓝牙应用（E01 的 com.nforetek.bt）报的车机地址：E01BtPhones 绑定它的服务时顺手问的，这里只读缓存，不阻塞。
    //    比下面按文件猜的可靠：配置文件里第一个地址多半是手机的不是车机的。
    private fun fromBtLocalAddress(context: Context): Pair<String, String>? {
        val address = E01BtPhones.localAddress?.let { BluetoothAddressValidation.normalize(it) } ?: return null
        return "bt-local-address" to address
    }

    // 1. 蓝牙服务内部接口（LinkeZhang 实测：某车机只有这条路读到真地址）
    //    反射 BluetoothAdapter.mService（IBluetooth）→ getAddress()
    //    字段名 mService 从安卓 4.2 到 13 都没改过。
    @SuppressLint("PrivateApi", "HardwareIds")
    private fun fromBluetoothServiceInternal(context: Context): Pair<String, String>? = try {
        val adapter = Class.forName("android.bluetooth.BluetoothAdapter")
            .getMethod("getDefaultAdapter").invoke(null) ?: return null
        val serviceField = adapter.javaClass.getDeclaredField("mService").apply { isAccessible = true }
        val service = serviceField.get(adapter) ?: return null
        val getAddress = Class.forName("android.bluetooth.IBluetooth").getMethod("getAddress")
        val raw = (getAddress.invoke(service) as? String)?.takeIf { it.isNotBlank() } ?: return null
        val normalized = BluetoothAddressValidation.normalize(raw) ?: return null
        "bluetooth-service-internal" to normalized
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    } catch (_: LinkageError) {
        null
    }

    // 2. 系统属性——LinkeZhang 验证过的完整列表（含德赛西威 persist.vehicle.bt.mac_addr）
    private val PROPERTY_KEYS = listOf(
        "persist.sys.bt_addr",
        "persist.vehicle.bt.mac_addr",
        "persist.vendor.bt.bdaddr",
        "persist.bluetooth.bdaddr",
        "ro.bt.bdaddr_path_addr",
        "persist.service.bdroid.bdaddr",
        "ro.boot.btmacaddr",
        "persist.sys.bt.mac",
        "ro.bt.bdaddr",
        "persist.bt.mac",
        "ro.bt.mac",
        "ro.bluetooth.address",
        "ro.vendor.bt.bdaddr",
        "persist.radio.btmacaddr",
        "persist.vendor.qcom.bluetooth.bdaddr",
        "ro.product.bt.address",
    )

    private fun fromSystemProperties(context: Context): Pair<String, String>? {
        for (key in PROPERTY_KEYS) {
            val value = readSystemProperty(key) ?: continue
            val normalized = BluetoothAddressValidation.normalize(value) ?: continue
            return "property:$key" to normalized
        }
        return null
    }

    private fun readSystemProperty(key: String): String? = try {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java)
        (get.invoke(null, key) as? String)?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    }

    // 3. Settings.Global + Settings.Secure——DiPlay 在星瑞 E01 上验证过 Settings.Secure 能拿到
    @SuppressLint("HardwareIds")
    private fun fromSecureSettings(context: Context): Pair<String, String>? {
        val keys = listOf("bluetooth_address", "bluetooth_address_upper")
        for (key in keys) {
            val global = try {
                android.provider.Settings.Global.getString(context.contentResolver, key)
            } catch (_: RuntimeException) {
                null
            }
            if (!global.isNullOrBlank()) {
                BluetoothAddressValidation.normalize(global)?.let { return "settings-global:$key" to it }
            }
            val secure = try {
                Settings.Secure.getString(context.contentResolver, key)
            } catch (_: RuntimeException) {
                null
            }
            if (!secure.isNullOrBlank()) {
                BluetoothAddressValidation.normalize(secure)?.let { return "settings-secure:$key" to it }
            }
        }
        return null
    }

    // 3. BluetoothAdapter.getAddress()——安卓 5.1 能读真实地址
    @SuppressLint("HardwareIds")
    private fun fromAdapter(context: Context): Pair<String, String>? {
        // （安卓 6.0 起 getAddress 返回占位，上游在这条路上直接返回 null；E01 是 5.1，照常读。）
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return null
        // 车机蓝牙组件 栈可能导致 address 抛各种异常，不只 SecurityException
        val raw = try { adapter.address } catch (_: Throwable) { return null }
        val normalized = BluetoothAddressValidation.normalize(raw) ?: return null
        return "adapter" to normalized
    }

    /** 只读系统蓝牙适配器自己的地址（换栈试验期间用：这时的系统蓝牙和原车蓝牙地址不同，见 E01BtBridge.systemStack）。 */
    fun adapterAddress(context: Context): String? {
        // 2026-12-08 实车：换栈期间经 BluetoothManager 拿不到地址（界面提示要手填）， getDefaultAdapter 那条路在同一个时候读得到。
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        val raw = try {
            adapter.address
        } catch (_: Throwable) {
            return null
        }
        return BluetoothAddressValidation.normalize(raw)
    }

    // 5. root 读 /sys/class/bluetooth/*/address
    private fun fromSysClassViaRoot(context: Context): Pair<String, String>? {
        if (!E01RootShell.isAvailable()) return null
        val (rc, out) = E01RootShell.execute("cat /sys/class/bluetooth/*/address 2>/dev/null")
        if (rc != 0) return null
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for (line in lines) {
            val normalized = BluetoothAddressValidation.normalize(line) ?: continue
            return "root:/sys/class/bluetooth" to normalized
        }
        return null
    }

    // 5b. root 读 /data/misc/bluedroid/bt_config.xml — E01 车机蓝牙组件 蓝牙栈的配置文件
    private fun fromBtConfigViaRoot(context: Context): Pair<String, String>? {
        if (!E01RootShell.isAvailable()) return null
        val (rc, out) = E01RootShell.execute("cat /data/misc/bluedroid/bt_config.xml 2>/dev/null")
        if (rc != 0) return null
        // 在整个输出里搜 MAC 地址格式的字符串
        val addrMatch = Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").find(out) ?: return null
        val normalized = BluetoothAddressValidation.normalize(addrMatch.value) ?: return null
        return "root:bt_config.xml" to normalized
    }

    // 5c. root 通过 车机蓝牙组件 串口查地址：config.ini 定义发 DF 查地址，回 DB[addr:12]
    private fun fromBtSerialViaRoot(context: Context): Pair<String, String>? {
        if (!E01RootShell.isAvailable()) return null
        val (rc, out) = E01RootShell.execute("echo -n DF > /dev/goc_serial 2>/dev/null; sleep 0.3; cat /dev/goc_serial 2>/dev/null")
        if (rc != 0) return null
        val addrMatch = Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").find(out) ?: return null
        val normalized = BluetoothAddressValidation.normalize(addrMatch.value) ?: return null
        return "root:bt_serial" to normalized
    }

    // 6. root 跑 hcitool dev —— 输出里第一行是 hci0 的地址
    private fun fromHcitoolViaRoot(context: Context): Pair<String, String>? {
        if (!E01RootShell.isAvailable()) return null
        val (rc, out) = E01RootShell.execute("hcitool dev 2>/dev/null")
        if (rc != 0) return null
        val line = out.lines()
            .map { it.trim() }
            .firstOrNull { BluetoothAddressValidation.looksLikeAddress(it) }
            ?: return null
        val raw = line.split(Regex("\\s+")).lastOrNull() ?: return null
        val normalized = BluetoothAddressValidation.normalize(raw) ?: return null
        return "root:hcitool" to normalized
    }

    // 7. root 读 /data/misc/bluedroid/bt_config.conf — 标准安卓 Bluedroid 的配置文件（E01 的 车机蓝牙组件 栈也可能写）
    private fun fromBtConfigConfViaRoot(context: Context): Pair<String, String>? {
        if (!E01RootShell.isAvailable()) return null
        val (rc, out) = E01RootShell.execute("cat /data/misc/bluedroid/bt_config.conf 2>/dev/null")
        if (rc != 0) return null
        val addrMatch = Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").find(out) ?: return null
        val normalized = BluetoothAddressValidation.normalize(addrMatch.value) ?: return null
        return "root:bt_config.conf" to normalized
    }

    // 8. root dumpsys bluetooth_manager —— SELinux 禁用的系统上必然可读
    private fun fromDumpsysViaRoot(context: Context): Pair<String, String>? {
        if (!E01RootShell.isAvailable()) return null
        // 用 grep 只取地址行，避免完整 dumpsys 输出超出 ExtraUtilsService 220 字节响应缓冲
        val (rc, out) = E01RootShell.execute(
            "dumpsys bluetooth_manager 2>/dev/null | grep -i -m 2 address",
            3_000L,
        )
        if (rc != 0) return null
        val addrMatch = Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").find(out) ?: return null
        val normalized = BluetoothAddressValidation.normalize(addrMatch.value) ?: return null
        return "root:dumpsys" to normalized
    }

    // 9. root 读 /data/property/persist.sys.bt_addr —— persist 属性的持久化文件
    private fun fromPersistPropertyViaRoot(context: Context): Pair<String, String>? {
        if (!E01RootShell.isAvailable()) return null
        val (rc, out) = E01RootShell.execute("cat /data/property/persist.sys.bt_addr 2>/dev/null")
        if (rc != 0) return null
        val normalized = BluetoothAddressValidation.normalize(out.trim()) ?: return null
        return "root:persist_file" to normalized
    }
}

/** 蓝牙地址格式校验和归一化（大写、冒号分隔、过滤占位值）。 */
private object BluetoothAddressValidation {
    private val SHAPE = Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
    private val PLACEHOLDERS = setOf(
        "00:00:00:00:00:00",
        "02:00:00:00:00:00",
        "FF:FF:FF:FF:FF:FF",
    )

    fun looksLikeAddress(text: String): Boolean = SHAPE.matches(text)

    /** 接受 `AA:BB:CC:DD:EE:FF`、`AABBCCDDEEFF`、`AA-BB-CC-DD-EE-FF`；占位地址返回 null。 */
    fun normalize(text: String?): String? {
        val raw = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withColons = when {
            raw.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")) -> raw
            raw.matches(Regex("(?i)([0-9a-f]{2}-){5}[0-9a-f]{2}")) ->
                raw.replace("-", ":")
            raw.length == 12 && raw.matches(Regex("(?i)[0-9a-f]{12}")) ->
                raw.chunked(2).joinToString(":")
            else -> return null
        }
        val upper = withColons.uppercase()
        return if (upper in PLACEHOLDERS) null else upper
    }
}
