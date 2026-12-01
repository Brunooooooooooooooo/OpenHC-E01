package io.github.gcbond.openhc.platform.usb

import android.content.Context
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.E01RootShell

/**
 * E01：USB 口「只充电、不认设备」的整套恢复，由轻到重，每一步做完看一眼车主口上认出了什么，认出就停：
 *
 * 1. 记下集线器上两个车主口的状态（[E01UsbHub.status]：有没有连接、有没有启用、还报不报过流）；
 * 2. 两个口供电「断 1.5 秒再上电」（[E01UsbProtect.powerCycle]）——插着的设备掉一次电，内核当它重新插入去认。
 *    2026-11-30 实车这样就成了（开关断→上电后 1 秒手机认出）；
 * 3. 还是没认出、而集线器说「有连接但没启用」或「还报过流」：复位那个口（[E01UsbHub.reset]）；
 * 4. 还是没认出：让内核重新探测整个集线器（[E01UsbHub.reprobe]，TBox 和车机网络会断几秒）。
 *    2026-12-01 实车：过流后 20 分钟反复插拔都没认出，内核在 1-1.2 上连内部设备都没认回来，像是内核把这个口停了，
 *    这一步就是为它准备的；
 * 5. 最后再记一次口状态，按集线器说的给出结论（数据线没接上 / 保护没放开 / 内核放弃了 / 已认出）。
 *
 * 自动恢复（[E01UsbWatch]）和诊断页「恢复 USB 口」都走这里；[allowReprobe] 为 false 时自动恢复不做第 4 步。
 * 全程 root 命令和等待，放后台线程。返回给人看的几行。
 */
object E01UsbRecovery {
    private const val TAG = "OpenHC-E01UsbRecovery"

    /** 上电后给内核多久认设备。 */
    const val SETTLE_MILLIS = 3_000L

    class Outcome(val text: String, val plugged: List<String>, val steps: Int) {
        val recovered: Boolean get() = plugged.isNotEmpty()
    }

    fun recover(context: Context?, allowReprobe: Boolean = true, cutMillis: Long = E01UsbProtect.CUT_MILLIS): Outcome {
        val sb = StringBuilder()
        var step = 0
        val before = E01UsbWatch.plugged()
        sb.appendLine("恢复前车主口上认出的设备：${if (before.isEmpty()) "没有" else before.joinToString(" | ")}")
        val statusBefore = context?.let { E01UsbHub.status(it) }.orEmpty()
        statusBefore.forEach { sb.appendLine(it.describe()) }

        // 1. 断电再上电。
        val results = E01UsbProtect.cycleAllBestEffort(cutMillis)
        step = 1
        for (r in results) sb.appendLine("  ${r.port.name}（${r.port.hubPort}）断电再上电：${r.detail}")
        val plugged1 = settle()
        sb.appendLine("  上电 ${SETTLE_MILLIS / 1000} 秒后车主口上认出的设备：${show(plugged1)}")
        if (plugged1.isNotEmpty()) return finish(sb, plugged1, step, "断电再上电后认出来了")

        // 2. 看集线器怎么说；有连接没启用 / 还报过流的口复位一下。
        val status1 = context?.let { E01UsbHub.status(it) }.orEmpty()
        sb.appendLine("  集线器现在的说法：")
        status1.forEach { sb.appendLine(it.describe()) }
        val suspects = status1.filter { it.ok && it.connect && (!it.enable || it.overCurrent) }
        if (suspects.isNotEmpty()) {
            for (p in suspects) {
                sb.appendLine(E01UsbHub.reset(context!!, p.port))
                Log.i(TAG, "${p.port} 号口复位：${p.raw}")
            }
            step = 2
            val plugged2 = settle()
            sb.appendLine("  复位后车主口上认出的设备：${show(plugged2)}")
            if (plugged2.isNotEmpty()) return finish(sb, plugged2, step, "端口复位后认出来了")
        } else if (status1.isNotEmpty()) {
            sb.appendLine("  集线器没报「有连接没启用」的口，跳过端口复位。")
        }

        // 3. 让内核重新探测集线器。
        if (allowReprobe) {
            sb.appendLine("  还没认出：让内核重新探测整个集线器（TBox、车机网络会断几秒）…")
            sb.appendLine(E01UsbHub.reprobe())
            step = 3
            try {
                Thread.sleep(5_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val plugged3 = refresh()
            sb.appendLine("  重新探测 5 秒后车主口上认出的设备：${show(plugged3)}")
            if (plugged3.isNotEmpty()) return finish(sb, plugged3, step, "重新探测集线器后认出来了")
        } else {
            sb.appendLine("  还没认出（自动恢复不做「重新探测集线器」，诊断页的「恢复 USB 口」会做）。")
        }

        // 4. 结论。
        val statusEnd = context?.let { E01UsbHub.status(it) }.orEmpty()
        if (statusEnd.isNotEmpty()) {
            sb.appendLine("  最后集线器的说法：")
            statusEnd.forEach { sb.appendLine(it.describe()) }
            val verdicts = statusEnd.mapNotNull { it.verdict() }
            if (verdicts.isNotEmpty()) {
                sb.appendLine("结论（按集线器 2 号口 = usb2、4 号口 = usb1 的顺序）：")
                verdicts.forEach { sb.appendLine("      $it") }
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

    private fun settle(): List<String> {
        try {
            Thread.sleep(SETTLE_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return refresh()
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
