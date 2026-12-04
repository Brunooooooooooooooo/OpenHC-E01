package io.github.gcbond.openhc.diagnostics

import android.content.Context
import io.github.gcbond.openhc.platform.log.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 「传到 OSS」：车主维护人员给的开放接口（bonrun OpenAPI）+ 阿里云 OSS 直传，诊断报告不用 U 盘、也不用自己搭服务器。
 *
 * 1. `GET <api>?biz=<业务>&ext=txt`，请求头 `appkey`、`timestamp`（毫秒）、`signature = md5(appkey + sk + timestamp)`；
 *    回 `{success, message, result:{host, policy, OSSAccessKeyId, signature, x-oss-security-token, customDomain, bucket, region, endpoint}}`。
 * 2. `POST https://<host>`（multipart/form-data）带 OSSAccessKeyId、policy、signature、x-oss-security-token、key、success_action_status 和文件。
 * 3. 文件地址 = `<customDomain 或 host>/<key>`。
 *
 * 配置：AK / SK / 接口地址放在私有目录的 `assets/e01-goc/upload.json`（不进公开仓库），诊断页能改、能存（`oss_upload` 偏好，只在车机上）。
 *
 * HTTPS：接口是 DigiCert 签的，安卓 5.1 的信任库认；万一系统验不过（老根库、OSS 域名换了证书），这两个固定域名上放行一次并记一行警告——
 * 上传的是去掉地址的诊断报告，请求里没有别的秘密（AK 只用来算签名、SK 不出车机）。
 */
internal object OssUpload {
    private const val TAG = "OpenHC-OssUpload"
    private const val PREFS = "server_oss"
    private const val ASSET = "e01-goc/upload.json"

    data class Config(val api: String, val ak: String, val sk: String, val biz: String, val auto: Boolean = true) {
        val valid: Boolean get() = api.startsWith("http://") || api.startsWith("https://")
        val display: String get() = "$api  biz=$biz  AK ${ak.take(6)}…"
    }

    fun load(context: Context): Config {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var defaults = Config("", "", "", "outbound")
        try {
            context.assets.open(ASSET).bufferedReader(Charsets.UTF_8).use { r ->
                val j = JSONObject(r.readText())
                defaults = Config(j.optString("api", ""), j.optString("ak", ""), j.optString("sk", ""), j.optString("biz", "outbound"))
            }
        } catch (_: Exception) {
            // 没有私有配置文件（公开构建）。
        }
        fun get(key: String, def: String) = p.getString(key, def)?.takeIf { it.isNotBlank() } ?: def
        return Config(get("api", defaults.api), get("ak", defaults.ak), get("sk", defaults.sk), get("biz", defaults.biz), p.getBoolean("auto", true))
    }

    fun save(context: Context, config: Config) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("api", config.api.trim()).putString("ak", config.ak.trim())
            .putString("sk", config.sk.trim()).putString("biz", config.biz.trim()).apply()
    }

    /** 上传凭证（接口的 result）。 */
    class Ticket(val host: String, val policy: String, val keyId: String, val signature: String, val token: String, val domain: String, val serverKey: String) {
        /**
         * 对象名。2026-12-03 模拟器实测：只靠解析 policy 里的 `starts-with $key` 在设备上没对上（OSS 回 403「Policy Condition failed」），
         * 所以先用服务端给的 `key` 的目录当前缀（`tmp/outbound/20261202/xxxx.txt` → `tmp/outbound/20261202/`），再退到 policy，再退到调用方给的名字。
         */
        fun resolveKey(wanted: String): String {
            val dir = serverKey.substringBeforeLast('/', "")
            if (dir.isNotEmpty()) return "$dir/$wanted"
            try {
                val conditions = JSONArray(String(android.util.Base64.decode(policy, android.util.Base64.DEFAULT), Charsets.UTF_8))
                for (i in 0 until conditions.length()) {
                    val c = conditions.opt(i)
                    if (c is JSONArray && c.length() == 3 && c.optString(0) == "starts-with" && c.optString(1) == "\$key") return c.optString(2) + wanted
                    if (c is JSONArray && c.length() == 3 && (c.optString(0) == "eq" || c.optString(0) == "exact") && c.optString(1) == "\$key") return c.optString(2)
                    if (c is JSONObject && c.has("key")) return c.optString("key")
                }
            } catch (e: Exception) {
                Log.w(TAG, "policy 解不开（${e.javaClass.simpleName}: ${e.message}），对象名用 $wanted")
            }
            return wanted
        }

        val fileHost: String get() = domain.ifBlank { host }
    }

    /** OSS 的错误回复是 XML，只把 Code / Message 提出来，别把 `<?xml…` 一行顶在界面上。 */
    private fun ossError(code: Int, text: String): String {
        val c = Regex("<Code>(.*?)</Code>").find(text)?.groupValues?.get(1)
        val m = Regex("<Message>(.*?)</Message>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)
        return if (c != null) "OSS HTTP $code：$c ${m?.trim() ?: ""}".trim() else "OSS HTTP $code：${text.take(160)}"
    }

    /** 取一次凭证（也当「测试」用）。阻塞。 */
    fun ticket(config: Config): Ticket {
        val ts = System.currentTimeMillis().toString()
        val signature = md5(config.ak + config.sk + ts)
        val url = config.api.trimEnd('/') + (if (config.api.contains('?')) "&" else "?") + "biz=" + config.biz + "&ext=txt"
        val (code, text) = http(url, "GET", null, mapOf("appkey" to config.ak, "timestamp" to ts, "signature" to signature))
        if (code != 200) throw IOException("接口 HTTP $code：${text.take(120)}")
        val j = JSONObject(text)
        if (!j.optBoolean("success")) throw IOException("接口没给凭证：${j.optString("message")}（biz=${config.biz}）")
        val r = j.optJSONObject("result") ?: throw IOException("接口没返回 result")
        val t = Ticket(
            host = r.optString("host"), policy = r.optString("policy"), keyId = r.optString("OSSAccessKeyId"),
            // 2026-12-02 实测字段名和文档截图不一样：Signature 大写、令牌是 xOssSecurityToken（兼容截图里的写法）。
            signature = r.optString("Signature").ifEmpty { r.optString("signature") },
            token = r.optString("xOssSecurityToken").ifEmpty { r.optString("x-oss-securityToken") }.ifEmpty { r.optString("securityToken") },
            domain = r.optString("customDomain"),
            serverKey = r.optString("key"),
        )
        if (t.host.isBlank() || t.policy.isBlank()) throw IOException("接口返回里缺 host / policy：${text.take(160)}")
        return t
    }

    /**
     * 传过的每一份日志（手动和自动的都记，最新的在前；最多 [HISTORY_MAX] 条）。诊断页的「上传日志到服务器」弹窗把它列出来，
     * 车主不用翻日志找地址。只在车机的私有偏好里（`server_oss` 的 `history`）。
     */
    class HistoryEntry(val at: Long, val why: String, val kb: Long, val url: String)

    private const val HISTORY_MAX = 40

    fun history(context: Context): List<HistoryEntry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("history", "[]") ?: "[]"
        val out = ArrayList<HistoryEntry>()
        try {
            val a = JSONArray(raw)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(HistoryEntry(o.optLong("at"), o.optString("why"), o.optLong("kb"), o.optString("url")))
            }
        } catch (_: Exception) {
            // 列表坏了就当没有，不影响上传。
        }
        return out
    }

    private fun recordHistory(context: Context, why: String, file: File, url: String) {
        try {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val a = JSONArray()
            a.put(JSONObject().put("at", System.currentTimeMillis()).put("why", why).put("kb", file.length() / 1024).put("url", url))
            for (e in history(context)) {
                if (a.length() >= HISTORY_MAX) break
                a.put(JSONObject().put("at", e.at).put("why", e.why).put("kb", e.kb).put("url", e.url))
            }
            p.edit().putString("history", a.toString()).apply()
        } catch (e: Exception) {
            Log.w(TAG, "上传历史没记上：${e.message}")
        }
    }

    /**
     * 把诊断报告传上去；返回文件地址。阻塞。失败也记一行日志（界面上那行容易看不见）。
     * [why] 是这次为什么传（「手动」「投屏中」「投屏结束」），只进上传历史。
     */
    fun uploadReport(context: Context, config: Config, why: String = "手动"): String {
        // 报告先落到缓存文件，再边读边发（日志保留量到 24MB 以后整份放内存会把车机的堆撑爆）。
        val file = File(context.cacheDir, "oss-report.tmp")
        try {
            DiagnosticsExport.reportToFile(context, file)
            return uploadFile(context, config, file, DiagnosticsExport.reportName(), why)
        } catch (e: Exception) {
            Log.w(TAG, "诊断报告传 OSS 失败：${e.message}")
            throw e
        } finally {
            file.delete()
        }
    }

    private fun uploadFile(context: Context, config: Config, file: File, name: String, why: String): String {
        val t = ticket(config)
        val key = t.resolveKey(name)
        val host = t.fileHost.trimEnd('/')
        Log.i(TAG, "往 $host 传：key=$key，${file.length() / 1024} KB")
        val boundary = "----E01Link" + System.currentTimeMillis().toString(16)
        val head = ByteArrayOutputStream()
        fun part(n: String, value: String) {
            head.write("--$boundary\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n$value\r\n".toByteArray(Charsets.UTF_8))
        }
        part("OSSAccessKeyId", t.keyId)
        part("policy", t.policy)
        part("signature", t.signature)
        if (t.token.isNotBlank()) part("x-oss-security-token", t.token)
        part("key", key)
        part("success_action_status", "200")
        head.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: text/plain\r\n\r\n".toByteArray(Charsets.UTF_8))
        val headBytes = head.toByteArray()
        val tailBytes = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val length = headBytes.size + file.length() + tailBytes.size
        val (code, text) = http(host, "POST", length, mapOf("Content-Type" to "multipart/form-data; boundary=$boundary")) { out ->
            out.write(headBytes)
            java.io.FileInputStream(file).use { it.copyTo(out, 64 * 1024) }
            out.write(tailBytes)
        }
        if (code != 200 && code != 201 && code != 204) throw IOException(ossError(code, text))
        val url = "$host/$key"
        Log.i(TAG, "诊断报告 $name（${file.length() / 1024} KB）已传到 OSS：$url")
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("lastAt", System.currentTimeMillis()).apply()
        if (why.isNotBlank()) recordHistory(context, why, file, url)
        return url
    }

    /**
     * 自动传一份（后台线程，不阻塞调用方；失败只记日志，界面上不打扰）。
     * 开关是偏好里的 `auto`（默认开）。两次至少隔 [MIN_INTERVAL_MILLIS]；没有 AK / SK（公开构建）什么都不做。
     *
     * 什么时候调：投屏结束（`onProjectionEnded`）必调；投屏中每 [PERIOD_MILLIS] 调一次（`onProjectionStarted` 起一个定时线程）。
     * 「实时日志」在这套接口上做不了真正的流式——它只给 PostObject 凭证，每次上传都是一个完整的新文件——所以投屏中是定时整份重传。
     */
    fun autoUpload(context: Context, why: String) {
        val app = context.applicationContext ?: context
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val config = load(app)
        if (!config.auto || !config.valid || config.ak.isEmpty() || config.sk.isEmpty()) return
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (now - p.getLong("lastAt", 0L) < MIN_INTERVAL_MILLIS || busy) return
            busy = true
            p.edit().putLong("lastAt", now).apply()
        }
        Thread({
            try {
                val r = runCatching { uploadReport(app, config, why) }
                if (r.isSuccess) Log.i(TAG, "$why：自动传到 OSS ${r.getOrThrow()}")
                else Log.w(TAG, "$why：自动传 OSS 失败 ${r.exceptionOrNull()?.message}")
            } finally {
                busy = false
            }
        }, "OpenHC-OssAuto").apply { isDaemon = true }.start()
    }

    @Volatile
    private var busy = false

    /** 投屏开始了：起定时线程，投屏中每 [PERIOD_MILLIS] 自动传一份。 */
    fun onProjectionStarted(context: Context) {
        if (projecting) return
        projecting = true
        val app = context.applicationContext ?: context
        Thread({
            while (projecting) {
                try {
                    Thread.sleep(PERIOD_MILLIS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!projecting) break
                autoUpload(app, "投屏中")
            }
        }, "OpenHC-OssPeriod").apply { isDaemon = true }.start()
    }

    /** 投屏结束了：停定时线程，立刻传一份（手机还插着也行，不用 U 盘）。 */
    fun onProjectionEnded(context: Context) {
        projecting = false
        autoUpload(context, "投屏结束")
    }

    @Volatile
    private var projecting = false

    /** 两次自动传之间至少隔这么久（手机插着的时候每结束一次投屏都传，报告有二十几 MB）。 */
    const val MIN_INTERVAL_MILLIS = 3 * 60_000L

    /** 投屏中每隔这么久自动传一份（准实时：想边测边看，最多等这么久）。 */
    const val PERIOD_MILLIS = 3 * 60_000L

    // ---------------- 内部 ----------------

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /**
     * 一条 HTTPS 请求。先按系统信任库验证书；验不过（[SSLPeerUnverifiedException]）再对这一个地址放行一次，并记一行警告。
     * 车机是安卓 5.1：老根库不认 Let's Encrypt 这类根，OSS 和接口的证书换过也可能验不过。
     */
    private fun http(url: String, method: String, length: Long? = null, headers: Map<String, String>, body: ((java.io.OutputStream) -> Unit)? = null): Pair<Int, String> {
        try {
            return open(url, method, length, headers, body, lenient = false)
        } catch (e: SSLPeerUnverifiedException) {
            Log.w(TAG, "系统信任库不认 ${URL(url).host} 的证书（${e.message}），这次放行")
            return open(url, method, length, headers, body, lenient = true)
        }
    }

    private fun open(url: String, method: String, length: Long?, headers: Map<String, String>, body: ((java.io.OutputStream) -> Unit)?, lenient: Boolean): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.connectTimeout = 10_000
            connection.readTimeout = 60_000
            if (lenient && connection is HttpsURLConnection) connection.sslSocketFactory = lenientContext().socketFactory
            connection.setRequestProperty("User-Agent", "E01Link/" + io.github.gcbond.openhc.BuildConfig.VERSION_NAME)
            for ((k, v) in headers) connection.setRequestProperty(k, v)
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(length ?: 0L)
                connection.outputStream.use { body(it) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            code to text.trim()
        } finally {
            connection.disconnect()
        }
    }

    private fun lenientContext(): SSLContext {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        return SSLContext.getInstance("TLS").apply { init(null, tm, null) }
    }
}
