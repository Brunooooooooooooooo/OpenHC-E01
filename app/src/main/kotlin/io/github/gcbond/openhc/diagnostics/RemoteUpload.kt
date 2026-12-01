package io.github.gcbond.openhc.diagnostics

import android.content.Context
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.platform.log.Log
import java.io.File
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「传到电脑」：车机有网（TBox 的 RNDIS 网卡，或车机自己开的热点），诊断报告和应用日志不用再靠 U 盘倒手，
 * 直接发给电脑上跑的小服务 `tools/diagrecv/recv.py`（Python 标准库，HTTP 收文件 + UDP 应答「我在哪」）。
 *
 * 电脑和车机要在同一个网：电脑连上车机热点，或者两边都在车机 TBox 网 / 手机热点里。
 *
 * - 找电脑：往每个网卡的广播地址（和 255.255.255.255）的 UDP [DISCOVER_PORT] 发一句 [MAGIC]，电脑回 `E01LINK_RECV <名字> <端口>`；
 *   找不到就手填一次电脑 IP（记下来，下次直接用）。
 * - 上传报告：和「导出到 U 盘」同一份内容（[DiagnosticsExport.reportBytes]），`POST /upload`，电脑存成文件。
 * - 实时日志：盯着应用自己的日志文件，新写出的行每一秒发一次（`POST /live`），电脑上滚动显示、浏览器里也能看；
 *   车机侧蓝牙守护进程的日志在连接期间会抄进这个文件，所以一起带上。
 *
 * 所有联网都在后台线程（[LiveSession] 自带一条）；界面线程只拿字符串。没有任何东西发往电脑以外的地方。
 */
internal object RemoteUpload {
    private const val TAG = "OpenHC-RemoteUpload"
    private const val PREFS = "remote_upload"
    private const val KEY_TARGET = "target"
    private const val KEY_NAME = "name"
    const val DISCOVER_PORT = 8788
    private const val MAGIC = "E01LINK_DISCOVER"
    private const val REPLY_PREFIX = "E01LINK_RECV"
    private const val DEFAULT_PORT = 8787

    class Target(val host: String, val port: Int, val name: String) {
        val base: String get() = "http://$host:$port"
        val key: String get() = "$host:$port"
        val display: String get() = "$host:$port${if (name.isNotEmpty()) "（$name）" else ""}"

        override fun equals(other: Any?): Boolean = other is Target && other.host == host && other.port == port

        override fun hashCode(): Int = key.hashCode()
    }

    /** 解析 `host:port` 或 `host`；不对返回 null。 */
    fun parse(value: String, name: String = ""): Target? {
        val v = value.trim()
        if (v.isEmpty()) return null
        val colon = v.lastIndexOf(':')
        val host = if (colon > 0) v.substring(0, colon) else v
        val port = if (colon > 0) v.substring(colon + 1).toIntOrNull() ?: DEFAULT_PORT else DEFAULT_PORT
        if (port !in 1..65535) return null
        if (!Regex("[0-9A-Za-z.\\-]+").matches(host)) return null
        return Target(host, port, name)
    }

    fun saved(context: Context): Target? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_TARGET, null)?.let { parse(it, prefs.getString(KEY_NAME, "") ?: "") }
    }

    fun save(context: Context, target: Target) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TARGET, target.key)
            .putString(KEY_NAME, target.name)
            .apply()
    }

    /**
     * 找电脑：往每个能广播的网卡的广播地址（外加 255.255.255.255）发一句 [MAGIC]，收 [timeoutMillis] 内的应答。
     * 每个地址各发两遍（第一次常被 ARP / DHCP 之后的路由状态吞掉）。阻塞，放后台线程。
     */
    fun discover(timeoutMillis: Long = 1_500L): List<Target> {
        val found = LinkedHashMap<String, Target>()
        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 400
                socket.broadcast = true
                val payload = MAGIC.toByteArray(Charsets.US_ASCII)
                val targets = ArrayList<InetAddress>()
                try {
                    for (nic in NetworkInterface.getNetworkInterfaces()) {
                        if (nic.isLoopback || !nic.isUp) continue
                        for (addr in nic.interfaceAddresses) {
                            addr.broadcast?.let { if (it !in targets) targets += it }
                        }
                    }
                } catch (_: java.net.SocketException) {
                }
                val any = InetAddress.getByName("255.255.255.255")
                if (any !in targets) targets += any
                val deadline = System.currentTimeMillis() + timeoutMillis
                var round = 0
                val buf = ByteArray(256)
                while (System.currentTimeMillis() < deadline && round < 3) {
                    for (addr in targets) {
                        try {
                            socket.send(DatagramPacket(payload, payload.size, addr, DISCOVER_PORT))
                        } catch (_: java.io.IOException) {
                        }
                    }
                    // 收到超时为止；每个地址发一轮，最多三轮。
                    val listenUntil = System.currentTimeMillis() + 450
                    while (System.currentTimeMillis() < listenUntil) {
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            socket.receive(packet)
                        } catch (_: java.net.SocketTimeoutException) {
                            break
                        }
                        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                        if (text.startsWith(REPLY_PREFIX)) {
                            val parts = text.split(Regex("\\s+"))
                            val port = parts.getOrNull(2)?.toIntOrNull() ?: DEFAULT_PORT
                            val host = packet.address.hostAddress ?: continue
                            found.getOrPut("$host:$port") { Target(host, port, parts.getOrNull(1) ?: "") }
                        }
                    }
                    round++
                    if (found.isNotEmpty()) break
                }
            }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "找电脑出错：${e.javaClass.simpleName}：${e.message}")
        }
        return found.values.toList()
    }

    private fun http(target: Target, path: String, method: String, body: ByteArray? = null, contentType: String = "text/plain; charset=utf-8"): Pair<Int, String> {
        val connection = URL(target.base + path).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.connectTimeout = 5_000
            connection.readTimeout = 20_000
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", contentType)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            code to text.trim()
        } finally {
            connection.disconnect()
        }
    }

    /** 问一句电脑在不在（`GET /ping`），返回它的应答；连不上抛异常。阻塞。 */
    fun ping(target: Target): String {
        val (code, text) = http(target, "/ping", "GET")
        if (code != 200) throw java.io.IOException("HTTP $code")
        return text
    }

    /** 把诊断报告发给电脑；返回电脑的应答（`OK 文件名 字节数`）。阻塞，放后台线程。 */
    fun uploadReport(context: Context, target: Target): String {
        val bytes = DiagnosticsExport.reportBytes(context)
        val name = DiagnosticsExport.reportName()
        val (code, text) = http(target, "/upload?name=$name&kind=report", "POST", bytes)
        if (code != 200) throw java.io.IOException("HTTP $code ${text.take(80)}")
        Log.i(TAG, "诊断报告 $name（${bytes.size} 字节）已发给 ${target.display}：$text")
        return text
    }

    /** 给电脑的控制台打一行（车机这边的操作记录，方便对时间）。 */
    fun note(target: Target, text: String) {
        try {
            http(target, "/note", "POST", text.toByteArray(Charsets.UTF_8))
        } catch (e: java.io.IOException) {
            Log.w(TAG, "发备注失败：${e.message}")
        }
    }

    /**
     * 实时日志的一次会话：一条线程盯日志文件，每秒把新行发出去；[stop] 关掉。
     * 发给电脑（[target]，UDP 找到 / 手填的那个）和 / 或车主的服务器（[server]，见 [ServerUpload]），两边至少有一个。
     */
    class LiveSession(val target: Target?, val server: ServerUpload.Endpoint?, private val onStatus: (String) -> Unit) {
        private val stopped = AtomicBoolean(false)
        private val session = Integer.toHexString((System.nanoTime() % 0xFFFFFFFFL).toInt())
        private val thread: Thread
        val label: String = listOfNotNull(target?.display, server?.url).joinToString(" + ").ifEmpty { "（没有目的地）" }

        @Volatile
        var sent: Int = 0
            private set

        @Volatile
        var lastError: String? = null
            private set

        val running: Boolean get() = !stopped.get()

        init {
            thread = Thread({ loop() }, "OpenHC-RemoteUpload").apply { isDaemon = true; start() }
        }

        fun stop() {
            stopped.set(true)
        }

        private fun loop() {
            var file: File? = null
            var offset = 0L
            var partial = StringBuilder()
            var announced = false
            onStatus("实时日志 → $label（会话 $session）")
            noteAll("E01Link ${BuildConfig.VERSION_NAME} 开始实时日志（会话 $session）")
            while (!stopped.get()) {
                try {
                    val current = LogRecorder.currentFile()
                    if (current != file) {
                        file = current
                        offset = if (announced) 0L else maxOf(0L, (current?.length() ?: 0L) - 4096L)
                        partial = StringBuilder()
                    }
                    if (file != null) {
                        val length = file.length()
                        if (length < offset) offset = 0L // 换文件了（轮转）从头读
                        if (length > offset) {
                            RandomAccessFile(file, "r").use { raf ->
                                raf.seek(offset)
                                val bytes = ByteArray((length - offset).toInt().coerceAtMost(256 * 1024))
                                val read = raf.read(bytes)
                                if (read > 0) {
                                    offset += read
                                    val text = partial.toString() + String(bytes, 0, read, Charsets.UTF_8)
                                    partial = StringBuilder()
                                    val lines = text.split('\n')
                                    if (!text.endsWith("\n")) partial = StringBuilder(lines.last())
                                    val complete = if (text.endsWith("\n")) lines else lines.dropLast(1)
                                    // 刚接上时只带最后 30 行做上下文，之后全是新行。
                                    send(if (announced) complete else complete.takeLast(30))
                                    announced = true
                                }
                            }
                        }
                    }
                } catch (e: java.io.IOException) {
                    lastError = "${e.javaClass.simpleName}：${e.message}"
                    onStatus("发送失败：$lastError（2 秒后重试）")
                    try {
                        Thread.sleep(2_000L)
                    } catch (_: InterruptedException) {
                        return
                    }
                } catch (e: RuntimeException) {
                    lastError = "${e.javaClass.simpleName}：${e.message}"
                }
                try {
                    Thread.sleep(1_000L)
                } catch (_: InterruptedException) {
                    return
                }
            }
            noteAll("E01Link 实时日志结束（会话 $session，共 $sent 行）")
            onStatus("实时日志已停：共发了 $sent 行")
        }

        private fun noteAll(text: String) {
            target?.let { note(it, text) }
            server?.let { ServerUpload.note(it, text) }
        }

        private fun send(lines: List<String>) {
            val body = lines.filter { it.isNotBlank() }.joinToString("\n")
            if (body.isEmpty()) return
            var failure: java.io.IOException? = null
            // 两边各发各的：一边挂了不影响另一边，但要把错报出来（界面显示 lastError，2 秒后重试）。
            target?.let {
                try {
                    val (code, text) = http(it, "/live?s=$session", "POST", body.toByteArray(Charsets.UTF_8))
                    if (code != 200) throw java.io.IOException("电脑 HTTP $code ${text.take(60)}")
                } catch (e: java.io.IOException) {
                    failure = e
                }
            }
            server?.let {
                try {
                    ServerUpload.sendLines(it, session, lines)
                } catch (e: java.io.IOException) {
                    if (failure == null) failure = e
                }
            }
            if (failure != null) {
                // 发成功的那一边已经拿到了这几行；失败这边下一轮不会重发（offset 已前进），只记错。
                lastError = failure.message
                throw failure
            }
            sent += lines.size
            lastError = null
        }
    }

    /** 现在跑着的实时会话（界面上「开始 / 停止」用）。 */
    @Volatile
    var live: LiveSession? = null
        private set

    fun startLive(target: Target?, server: ServerUpload.Endpoint?, onStatus: (String) -> Unit): LiveSession {
        live?.stop()
        return LiveSession(target, server, onStatus).also { live = it }
    }

    fun stopLive() {
        live?.stop()
        live = null
    }
}
