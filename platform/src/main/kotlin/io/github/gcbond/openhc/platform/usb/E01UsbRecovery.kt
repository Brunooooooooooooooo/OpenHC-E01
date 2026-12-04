package io.github.gcbond.openhc.platform.usb

import android.content.Context
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * E01：USB 口「只充电、不认设备」的整套恢复，由轻到重，每一步做完看一眼车主口上认出了什么，认出就停。
 * 只动车机的数据口 usb2（[E01UsbHub.DATA_PORT]；12-01 实车两次全通都是它，usb1 一整天没见过设备）。
 *
 * 2026-12-01 下午实车分清了两类「不认」，集线器（GetStatus）自己说的：
 * - 类型 A（没过流）：口供电正常、没连接。手机插着只充电，是在等 VBUS 上升沿 → 断电 1.5 秒再上电，1 秒认出（14:13、11-30 17:50）。
 * - 类型 B（过流后）：集线器把口的供电位清 0（status=0x0000）并挂着过流变化位（change=0x0008）；MCU 开关回到 on 之后供电位会回来，
 *   但数据线没接到集线器（0x0100 没连接）——MCU 把切换开关切回了内部设备，要等一次新的插拔（14:21 内部设备回来 → 14:22 重插立刻认出）。
 *
 * 步骤：
 * 1. 记下集线器上数据口的状态（[E01UsbHub.status]）；
 * 2. 断电再上电（[E01UsbProtect.powerCycle]）——类型 A 就好；
 * 3. [E01UsbHub.revive]：清掉过流 / 连接变化位、给集线器 SET_FEATURE(PORT_POWER)、有连接没启用就复位——类型 B 要的；
 * 4. 还没认出：让内核重新探测整个集线器（[E01UsbHub.reprobe]，usbres 做并核对 TBox 的 devnum；TBox 和车机网络会断几秒）；
 * 5. 结论按集线器说的给：类型 B 的「没连接」直接告诉车主「拔掉手机等 3 秒再插」。
 *
 * 自动恢复（[E01UsbWatch]）和诊断页「恢复 USB 口」都走这里；[allowReprobe] 为 false 时自动恢复不做第 4 步。
 * 全程 root 命令和等待，放后台线程。返回给人看的几行。
 */
object E01UsbRecovery {
    private const val TAG = "OpenHC-E01UsbRecovery"

    /** 上电后给内核多久认设备。 */
    const val SETTLE_MILLIS = 3_000L

    /** 上电后等认设备时多久看一次（认出就停，不等满）。 */
    private const val SETTLE_POLL_MILLIS = 300L

    class Outcome(val text: String, val plugged: List<String>, val steps: Int) {
        val recovered: Boolean get() = plugged.isNotEmpty()
    }

    /**
     * 连接调度自动「救口」（[autoKick]）这次进程里做了几次；上限 [MAX_AUTO_KICKS] 和原车「USB过电保护」弹窗次数一样是 3，
     * 投屏成功一次就清零（[noteProjectionStarted]）。连着 3 次都没救回来就不再自动动口，留给车主按「恢复 USB 口」或拔插。
     */
    const val MAX_AUTO_KICKS = 3

    @Volatile
    var autoKicks: Int = 0
        private set

    /** 最近一次自动救口的结论（一句话）：界面「等手机」的提示和诊断报告带它；投屏成功后清掉。 */
    @Volatile
    var lastAutoText: String? = null
        private set

    /** 正在恢复（手动或自动，谁先来谁做，另一个不插队）。 */
    private val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    val busy: Boolean get() = inFlight.get()

    /**
     * 连接调度现在能不能自动救口：是 E01（有 root 通道）、没在恢复中、这次进程里没用完、车主 30 秒内没按过「恢复 USB 口」
     * （手动那套自己会断电再上电，别叠在一起）。
     */
    fun canAutoKick(): Boolean =
        !inFlight.get() && autoKicks < MAX_AUTO_KICKS &&
            System.currentTimeMillis() - E01UsbWatch.manualRecoverAt > E01UsbWatch.MANUAL_LOCKOUT_MILLIS &&
            E01RootShell.isAvailable()

    /**
     * 连接调度用的自动救口（2026-12-02 实车定的）：手机在「等它切成 USB 网卡」时从总线上消失，或者等手机时口的供电被车机的
     * 过电保护断着，不用车主去诊断页按「恢复 USB 口」——只动数据口，断电再上电 → 救口。
     * [guard] 回 true 表示手机已经出现（不管什么状态）：之后不再动口，免得复位端口切在手机切换中间。
     *
     * [escalate]：断电再上电已经试过一回还没认出时，加做「让内核重新探测集线器」，探完再断电上电一次。2026-12-04 实车：
     * 过流后断电再上电三回（两回自动、一回手动）集线器都报「没连接」，车主手动做到「重新探测集线器」之后的那次断电上电
     * 才认出手机。自动救口原先永远不做这一步，所以要车主动手。
     * [cutMillis]：断电多久再上电；要当「拔插」用（拔线闸门要手机消失 5 秒以上）时传 6 秒以上。
     */
    fun autoKick(
        context: Context,
        why: String,
        guard: (() -> Boolean)? = null,
        escalate: Boolean = false,
        cutMillis: Long = E01UsbProtect.CUT_MILLIS,
    ): Outcome {
        autoKicks++
        Log.w(TAG, "自动救口（第 $autoKicks 次，上限 $MAX_AUTO_KICKS）：" + (if (escalate) "断电再上电不够，这次加「重新探测集线器」、探完再断电上电一次——" else "") + why)
        val outcome = recover(context, allowReprobe = escalate, guard = guard, cutMillis = cutMillis, recycleAfterReprobe = escalate)
        val verdict = when {
            outcome.plugged.any { it.startsWith("手机") } -> "已自动断电再上电（$why）：手机重新出现了"
            outcome.recovered -> "已自动断电再上电（$why）：认出 ${outcome.plugged.joinToString(" | ")}"
            else -> "已自动断电再上电（$why）：没认出——${verdictOf(outcome.text)}"
        }
        lastAutoText = verdict
        Log.w(TAG, "自动救口结果：$verdict")
        return outcome
    }

    /** 投屏成功一次：自动救口的次数和结论清零。 */
    fun noteProjectionStarted() {
        autoKicks = 0
        lastAutoText = null
    }

    /**
     * [guard]：手机已经出现就回 true。第 1 步认出设备（或 guard 说手机在了）就停；没认出时每做下一步之前先问一次，
     * 真（手机刚枚举出来、正在切换）就不做了，按认出收工——自动救口和连接调度一起用时有这一手。
     */
    fun recover(
        context: Context?,
        allowReprobe: Boolean = true,
        cutMillis: Long = E01UsbProtect.CUT_MILLIS,
        ports: List<Int> = listOf(E01UsbHub.DATA_PORT),
        guard: (() -> Boolean)? = null,
        recycleAfterReprobe: Boolean = false,
    ): Outcome {
        if (!inFlight.compareAndSet(false, true)) {
            return Outcome("已有一次恢复 USB 口在进行，这次不插队。", E01UsbWatch.plugged(), 0)
        }
        try {
            return recoverLocked(context, allowReprobe, cutMillis, ports, guard, recycleAfterReprobe)
        } finally {
            inFlight.set(false)
        }
    }

    private fun recoverLocked(
        context: Context?,
        allowReprobe: Boolean,
        cutMillis: Long,
        ports: List<Int>,
        guard: (() -> Boolean)?,
        recycleAfterReprobe: Boolean,
    ): Outcome {
        val sb = StringBuilder()
        var step = 0
        // 只动车机的数据口 usb2（和供电开关断着的口）；usb1 一整天没见过设备，不再去碰它。
        val targets = (ports + E01UsbHub.DATA_PORT).distinct()
        sb.appendLine("恢复的口：${targets.joinToString("、") { if (it == E01UsbHub.DATA_PORT) "usb2（数据口，集线器 $it 号口）" else "集线器 $it 号口" }}")
        val before = E01UsbWatch.plugged()
        sb.appendLine("恢复前车主口上认出的设备：${if (before.isEmpty()) "没有" else before.joinToString(" | ")}")
        val statusBefore = context?.let { E01UsbHub.status(it, targets) }.orEmpty()
        statusBefore.forEach { sb.appendLine(it.describe()) }

        // 1. 断电再上电。类型 A（没过流、手机在等 VBUS 上升沿）这一步就好，1 秒认出。
        step = 1
        for (port in targets) {
            val p = E01UsbProtect.forHubPort(port) ?: continue
            val r = E01UsbProtect.powerCycle(p, cutMillis)
            sb.appendLine("  ${r.port.name}（${r.port.hubPort}）断电再上电：${r.detail}")
        }
        val plugged1 = settle(guard)
        val seen1 = if (plugged1.isNotEmpty()) plugged1 else refresh()
        sb.appendLine("  上电 ${SETTLE_MILLIS / 1000} 秒后车主口上认出的设备：${show(seen1)}")
        if (seen1.isNotEmpty()) return finish(sb, seen1, step, "断电再上电后认出来了")

        // 2. 集线器那边：清变化位、重新给口供电、有连接没启用就复位。类型 B（过流后集线器把口的供电位清 0、挂着过流变化位）是这一步。
        //    手机刚刚枚举出来（正在切成 USB 网卡）就不做：复位端口会切在它切换中间。
        if (guard?.invoke() == true) return finish(sb, listOf("手机（刚出现，不再动口）"), 1, "断电再上电后认出来了")
        step = 2
        val status1 = context?.let { E01UsbHub.status(it, targets) }.orEmpty()
        sb.appendLine("  集线器现在的说法：")
        status1.forEach { sb.appendLine(it.describe()) }
        if (context != null && status1.isNotEmpty()) {
            for (p in status1.filter { it.needsRevive }) {
                Log.i(TAG, "救 ${p.port} 号口：${p.raw}")
                sb.appendLine(E01UsbHub.revive(context, p.port))
            }
            val plugged2 = settle()
            sb.appendLine("  救过之后车主口上认出的设备：${show(plugged2)}")
            if (plugged2.isNotEmpty()) return finish(sb, plugged2, step, "清过流位、重新供电后认出来了")
        } else {
            sb.appendLine("  没有集线器小工具，跳过这一步。")
        }

        // 3. 让内核重新探测集线器（usbres 做，会核对 TBox 的 devnum）。手机在了就不做（会把手头这次切换切掉）。
        if (guard?.invoke() == true) return finish(sb, listOf("手机（刚出现，不再动口）"), 2, "手机已经出现，不再动口")
        if (allowReprobe && context != null) {
            sb.appendLine("  还没认出：让内核重新探测整个集线器（TBox、车机网络会断几秒）…")
            sb.appendLine(E01UsbHub.reprobe(context))
            step = 3
            try {
                Thread.sleep(5_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val plugged3 = refresh()
            sb.appendLine("  重新探测 5 秒后车主口上认出的设备：${show(plugged3)}")
            if (plugged3.isNotEmpty()) return finish(sb, plugged3, step, "重新探测集线器后认出来了")
            if (recycleAfterReprobe) {
                // 3b. 探完再断电上电一次：2026-12-04 实车手动恢复就是这样认出来的（探测那一下集线器自己不出设备）。
                if (guard?.invoke() == true) return finish(sb, listOf("手机（刚出现，不再动口）"), 3, "手机已经出现，不再动口")
                step = 4
                for (port in targets) {
                    val p = E01UsbProtect.forHubPort(port) ?: continue
                    val r = E01UsbProtect.powerCycle(p, cutMillis)
                    sb.appendLine("  ${r.port.name}（${r.port.hubPort}）重新探测之后再断电再上电：${r.detail}")
                }
                val plugged4 = settle(guard)
                val seen4 = if (plugged4.isNotEmpty()) plugged4 else refresh()
                sb.appendLine("  上电 ${SETTLE_MILLIS / 1000} 秒后车主口上认出的设备：${show(seen4)}")
                if (seen4.isNotEmpty()) return finish(sb, seen4, step, "重新探测集线器、再断电再上电后认出来了")
            }
        } else {
            sb.appendLine("  还没认出（自动恢复不做「重新探测集线器」，诊断页的「恢复 USB 口」会做）。")
        }

        // 4. 结论。
        val statusEnd = context?.let { E01UsbHub.status(it, targets) }.orEmpty()
        if (statusEnd.isNotEmpty()) {
            sb.appendLine("  最后集线器的说法：")
            statusEnd.forEach { sb.appendLine(it.describe()) }
            val verdicts = statusEnd.filter { it.port == E01UsbHub.DATA_PORT }.mapNotNull { it.verdict() }
            if (verdicts.isNotEmpty()) {
                sb.appendLine("结论：")
                verdicts.forEach { sb.appendLine("      $it") }
            } else {
                sb.appendLine("结论：集线器说数据口是好的（供电、有连接、启用了），设备在树上却没出现：刷新一下看。")
            }
        } else {
            sb.appendLine("结论：还是没认出，集线器的口状态也读不到（没有 root 通道或小工具没跑起来）。换线、换口；还不行只能重启车机。把这段发给开发者。")
        }
        val pluggedEnd = refresh()
        Log.w(TAG, "恢复 USB 口到第 $step 步仍没认出；集线器：${statusEnd.joinToString { it.raw }}")
        return Outcome(sb.toString().trimEnd(), pluggedEnd, step)
    }

    private fun finish(sb: StringBuilder, plugged: List<String>, step: Int, how: String): Outcome {
        sb.appendLine("结论：$how：${plugged.joinToString(" | ")}")
        Log.i(TAG, "恢复 USB 口：$how（第 $step 步）")
        return Outcome(sb.toString().trimEnd(), plugged, step)
    }

    private fun show(plugged: List<String>) = if (plugged.isEmpty()) "没有" else plugged.joinToString(" | ")

    /** 不带守卫：等满再认（巡检自动恢复、手动恢复用）。 */
    private fun settle(): List<String> = settle(null)

    /**
     * 上电后最多等 [SETTLE_MILLIS]，每 [SETTLE_POLL_MILLIS] 认一次；认出设备、或 [guard] 说手机在了就提前返回
     * （认出的设备列表可能还是空的——手机刚枚举、还没进设备树——调用方按 guard 再判一次）。
     */
    private fun settle(guard: (() -> Boolean)?): List<String> {
        val until = System.currentTimeMillis() + SETTLE_MILLIS
        while (true) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) break
            try {
                Thread.sleep(minOf(SETTLE_POLL_MILLIS, left))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (guard?.invoke() == true) break
            val plugged = refresh()
            if (plugged.isNotEmpty()) return plugged
        }
        return refresh()
    }

    /** 结论：有「结论：」段就取那一段（去掉缩进），没有就取最后一行。 */
    private fun verdictOf(text: String): String {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val at = lines.indexOfLast { it.startsWith("结论") }
        val picked = if (at >= 0) lines.drop(at) else lines.takeLast(1)
        return picked.joinToString(" ") { it.removePrefix("结论：").removePrefix("结论:").trim() }.ifEmpty { "没认出" }
    }

    /** 巡检每 2 秒才看一次设备树；这里立刻看一次并记进巡检的快照。 */
    fun refresh(): List<String> {
        val (rc, out) = E01RootShell.execute(E01UsbWatch.TREE_COMMAND)
        if (rc == null) return E01UsbWatch.plugged()
        val tree = out.lines().map { it.trim() }.filter { it.isNotEmpty() }.sorted()
        E01UsbWatch.recordTree(tree)
        return tree.filter { E01UsbWatch.isPlugged(it) }
    }
}
