package io.github.gcbond.openhc.platform.instrument

import io.github.gcbond.openhc.platform.log.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/**
 * 车机的日 / 夜状态（2026-11-30 从嘉际 VF11 固件 boot.oat 里挖出来的；本车 SX12QJ 是否一样，靠诊断页实车确认）。
 *
 * 信号源头是**位置灯（示宽灯）**：灯灭 = 白天，灯亮 = 夜间。框架里 ECARX 的适配层
 * （`com.ecarx.xui.adaptapi.device.specific.DayNightModeReceiver` / `DeviceBean.getDayNight`）是这样拿的，原厂的桌面、
 * 主题管理器、导航（日志里 `isHeadLampsOn`）都走它：
 *
 * - **推送**：`com.neusoft.alfus.RpcManager.getInstance().registerListener(0x71c, 0xe, listener)`，
 *   `listener.onCallback(code, bytes)` 里 `bytes[1]`：0 = 白天，1 = 夜间。
 * - **查询**：`RpcManager.getMessage(0x759, 25 字节且首字节 = 2)`，返回 `byte[9]`：0 = 白天，1 = 夜间，别的值 = 不知道。
 *
 * 注意系统的 `uiMode`（`UI_MODE_NIGHT_YES`）在这台车上**不跟大灯**：固件里没有任何组件去调 UiModeManager.setNightMode，
 * 原厂应用要么走上面这条 RPC，要么自己存开关。所以别按「跟系统 uiMode」做日夜（DiPlay 那样做在这台车上不会生效）。
 *
 * `RpcManager` 在车机框架里、不在本应用的编译路径上，这里用反射调；换到别的车机（没有这个类）全部安静地返回 null / 未知。
 */
object DayNightSignal {
    enum class State { DAY, NIGHT, UNKNOWN }

    /** 推送：RPC 码 1820、子码 14。 */
    const val OPCODE_CALLBACK = 0x71c
    const val SUB_CALLBACK: Byte = 0xe

    /** 查询：RPC 码 1881（RpcManager 自己的常量叫 GET_CAN_DATA）。 */
    const val OPCODE_QUERY = 0x759
    const val QUERY_FIRST: Byte = 2
    const val QUERY_INDEX = 9
    private const val RPC_DATA_LEN = 25

    private const val TAG = "OpenHC-DayNight"
    private const val RPC_MANAGER = "com.neusoft.alfus.RpcManager"
    private const val RPC_LISTENER = "com.neusoft.alfus.RpcManager\$OnRpcListener"

    /** 位置灯状态 0 → 白天，1 → 夜间，别的 → 不知道。 */
    fun parse(positionLight: Int): State = when (positionLight) {
        0 -> State.DAY
        1 -> State.NIGHT
        else -> State.UNKNOWN
    }

    /** 车机框架里有没有 `RpcManager`（没有就不是这台车的平台，日夜功能整块不出现）。 */
    fun available(): Boolean = runCatching { Class.forName(RPC_MANAGER) }.isSuccess

    /** 现在是白天还是夜间；查不到（别的车机、RpcService 没起来）返回 null。同步调，别放界面线程。 */
    fun query(): State? {
        val manager = instance() ?: return null
        val data = ByteArray(RPC_DATA_LEN)
        data[0] = QUERY_FIRST
        val reply = runCatching {
            manager.javaClass
                .getMethod("getMessage", Int::class.javaPrimitiveType, ByteArray::class.java)
                .invoke(manager, OPCODE_QUERY, data) as? ByteArray
        }.getOrNull() ?: return null
        if (reply.size <= QUERY_INDEX) return null
        return parse(reply[QUERY_INDEX].toInt())
    }

    /**
     * 订阅变化。[onChange] 在车机的 RPC 回调线程上调，只在校验值是 0 / 1 时才调。
     * 返回取消订阅的函数；车机没有 `RpcManager` 或注册不上返回 null。注册内部会重试 5 次、每次隔 40 毫秒，别放界面线程。
     */
    fun register(onChange: (State) -> Unit): (() -> Unit)? {
        val manager = instance() ?: return null
        val listenerClass = runCatching { Class.forName(RPC_LISTENER) }.getOrNull() ?: return null
        val listener = Proxy.newProxyInstance(
            listenerClass.classLoader,
            arrayOf(listenerClass),
            InvocationHandler { _, method, args ->
                if (method.name == "onCallback" && args != null && args.size >= 2) {
                    val bytes = args[1] as? ByteArray
                    if (bytes != null && bytes.size > 1) {
                        val state = parse(bytes[1].toInt())
                        if (state != State.UNKNOWN) runCatching { onChange(state) }
                    }
                }
                null
            },
        )
        val registerMethod = manager.javaClass.getMethod(
            "registerListener",
            Int::class.javaPrimitiveType,
            Byte::class.javaPrimitiveType,
            listenerClass,
        )
        val ok = runCatching { registerMethod.invoke(manager, OPCODE_CALLBACK, SUB_CALLBACK, listener); true }
            .onFailure { Log.i(TAG, "日夜：注册推送没成 ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (!ok) return null
        return {
            runCatching {
                manager.javaClass
                    .getMethod("unregisterListener", Int::class.javaPrimitiveType, Byte::class.javaPrimitiveType, listenerClass)
                    .invoke(manager, OPCODE_CALLBACK, SUB_CALLBACK, listener)
            }
        }
    }

    private fun instance(): Any? = runCatching {
        Class.forName(RPC_MANAGER).getMethod("getInstance").invoke(null)
    }.getOrNull()
}
