package io.github.gcbond.openhc.diagnostics

import android.content.Context
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.platform.log.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 「传到服务器」：车主自己有一台服务器，诊断报告 / 实时日志直接从 APK 发过去，不用和车机同一个网。
 *
 * 协议简单到任何一个 HTTP 服务都能接（电脑上的 `tools/diagrecv/recv.py` 带上 `--token` / `--cert` 就能当这台服务器）：
 *
 * ```
 * POST <填的地址>          例如 https://diag.example.com:8787/upload
 * X-E01Link-Token: <填的口令>
 * X-E01Link-Kind: report | live | note
 * X-E01Link-Name: openhc-diagnostics-20261201-120000.txt   （kind=report 时）
 * X-E01Link-Session: <实时日志会话号>                        （kind=live 时）
 * Content-Type: text/plain; charset=utf-8
 * <正文：报告全文 / 几行日志 / 一句备注>
 * ```
 * 服务端回 200 就算成功（正文随便）。`GET <地址>/ping` 回一行文字，用来「测试」。
 *
 * HTTPS：车机是安卓 5.1，系统信任库里没有 Let's Encrypt 的根（ISRG Root X1），所以公网证书多半验不过。
 * 处理办法是**只信任这一台服务器**：点「信任服务器证书」时把它的证书指纹（SHA-256）记下来，之后连接时
 * 系统信任不过、但叶子证书指纹和记下的一致才放行；别的证书一律照旧拒绝。没记指纹就按系统默认验证。
 *
 * 所有联网都在调用方线程（界面一律放到后台线程）；口令和指纹记在 `server_upload` 偏好里，只在车机上。
 */
internal object ServerUpload {
    private const val TAG = "OpenHC-RemoteUpload"
    private const val PREFS = "server_upload"
    private const val KEY_URL = "url"
    private const val KEY_TOKEN = "token"
    private const val KEY_PIN = "pin"

    data class Endpoint(val url: String, val token: String, val pin: String) {
        val valid: Boolean get() = url.startsWith("http://") || url.startsWith("https://")
        val secure: Boolean get() = url.startsWith("https://")
        val display: String get() = url + if (token.isNotEmpty()) "（带口令）" else ""
        /** `GET <scheme>://<host>:<port>/ping`：测试用，recv.py 的 /ping 和它对得上。 */
        val pingUrl: String
            get() = try {
                val u = URI(url)
                val port = if (u.port > 0) ":${u.port}" else ""
                "${u.scheme}://${u.host}$port/ping"
            } catch (_: Exception) {
                url.trimEnd('/') + "/ping"
            }

        /** 主机 / 端口（取证书用）；解析不了返回 null。 */
        fun hostPort(): Pair<String, Int>? = try {
            val u = URI(url)
            val host = u.host ?: return null
            val port = if (u.port > 0) u.port else if (secure) 443 else 80
            host to port
        } catch (_: Exception) {
            null
        }
    }

    fun load(context: Context): Endpoint {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Endpoint(p.getString(KEY_URL, "") ?: "", p.getString(KEY_TOKEN, "") ?: "", p.getString(KEY_PIN, "") ?: "")
    }

    fun save(context: Context, endpoint: Endpoint) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_URL, endpoint.url.trim())
            .putString(KEY_TOKEN, endpoint.token.trim())
            .putString(KEY_PIN, endpoint.pin)
            .apply()
    }

    /** 连一次（`GET /ping`）；成功返回服务端的应答，失败抛异常。阻塞。 */
    fun ping(endpoint: Endpoint): String {
        val (code, text) = request(endpoint, "GET", endpoint.pingUrl, null, null, null, null)
        if (code != 200) throw IOException("HTTP $code ${text.take(80)}")
        return text
    }

    /** 把诊断报告发给服务器；返回服务端应答。阻塞。 */
    fun uploadReport(context: Context, endpoint: Endpoint): String {
        val bytes = DiagnosticsExport.reportBytes(context)
        val name = DiagnosticsExport.reportName()
        val (code, text) = request(endpoint, "POST", null, "report", name, null, bytes)
        if (code != 200) throw IOException("HTTP $code ${text.take(80)}")
        Log.i(TAG, "诊断报告 $name（${bytes.size} 字节）已发到服务器 ${endpoint.url}：$text")
        return text
    }

    /** 几行实时日志（[session] 是会话号）。 */
    fun sendLines(endpoint: Endpoint, session: String, lines: List<String>) {
        val body = lines.joinToString("\n")
        val (code, text) = request(endpoint, "POST", null, "live", null, session, body.toByteArray(Charsets.UTF_8))
        if (code != 200) throw IOException("HTTP $code ${text.take(80)}")
    }

    fun note(endpoint: Endpoint, text: String) {
        try {
            request(endpoint, "POST", null, "note", null, null, text.toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            Log.w(TAG, "发备注到服务器失败：${e.message}")
        }
    }

    /**
     * 取服务器现在的证书指纹（SHA-256，十六进制），给用户看一眼、记下来。这一步**故意不验证**证书（只连这一次，
     * 只读证书、不发任何数据），所以必须由用户点了按钮才做。连不上抛异常。阻塞。
     */
    fun fetchCertificateFingerprint(endpoint: Endpoint): String {
        val (host, port) = endpoint.hostPort() ?: throw IOException("地址解析不了")
        val factory = trustAllContext().socketFactory
        val socket = factory.createSocket() as SSLSocket
        try {
            socket.connect(java.net.InetSocketAddress(host, port), 10_000)
            socket.soTimeout = 10_000
            socket.startHandshake()
            val cert = socket.session.peerCertificates.firstOrNull() as? X509Certificate ?: throw IOException("服务器没给证书")
            return sha256(cert) + "  " + cert.subjectX500Principal.name
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    /** 把「指纹  名字」里的指纹记下来（只认前 64 个十六进制字符）。 */
    fun pinOf(text: String): String = text.take(64).lowercase()

    private fun sha256(cert: X509Certificate): String {
        val out = StringBuilder()
        for (b in MessageDigest.getInstance("SHA-256").digest(cert.encoded)) out.append(String.format("%02x", b.toInt() and 0xff))
        return out.toString()
    }

    private fun trustAllContext(): SSLContext {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        return SSLContext.getInstance("TLS").apply { init(null, tm, null) }
    }

    /**
     * 系统信任库 + （有指纹时）这一台服务器的证书。系统验不过才看指纹；指纹没记或对不上，照旧拒绝。
     */
    private fun pinnedContext(pin: String): SSLContext {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val system = factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try {
                    system.checkServerTrusted(chain, authType)
                } catch (e: CertificateException) {
                    if (pin.isNotEmpty() && chain.isNotEmpty() && sha256(chain[0]) == pin) return
                    throw e
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
        })
        return SSLContext.getInstance("TLS").apply { init(null, tm, null) }
    }

    private fun request(
        endpoint: Endpoint,
        method: String,
        overrideUrl: String?,
        kind: String?,
        name: String?,
        session: String?,
        body: ByteArray?,
    ): Pair<Int, String> {
        val url = overrideUrl ?: endpoint.url
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            if (connection is HttpsURLConnection) {
                connection.sslSocketFactory = pinnedContext(endpoint.pin).socketFactory
            }
            connection.setRequestProperty("X-E01Link-Version", BuildConfig.VERSION_NAME)
            if (endpoint.token.isNotEmpty()) connection.setRequestProperty("X-E01Link-Token", endpoint.token)
            kind?.let { connection.setRequestProperty("X-E01Link-Kind", it) }
            name?.let { connection.setRequestProperty("X-E01Link-Name", it) }
            session?.let { connection.setRequestProperty("X-E01Link-Session", it) }
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                connection.outputStream.use { it.write(body) }
            }
            val code = try {
                connection.responseCode
            } catch (e: SSLPeerUnverifiedException) {
                throw IOException("证书没通过验证（${e.message}）：点「信任服务器证书」记下它的指纹再试")
            }
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            code to text.trim()
        } finally {
            connection.disconnect()
        }
    }
}
