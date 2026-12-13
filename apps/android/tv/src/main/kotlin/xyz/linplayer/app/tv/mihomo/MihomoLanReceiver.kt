package xyz.linplayer.app.tv.mihomo

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 轻量级局域网订阅接收器：
 * 仅在 TV 端打开「手机扫码添加订阅」面板时启动，关闭面板即立刻释放端口。
 * 手机扫码打开网页后粘贴订阅名称与订阅地址，点击发送即可直接写入电视。
 */
class MihomoLanReceiver(
    private val onReceive: (name: String, url: String) -> Unit,
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    val url: String?
        get() {
            val port = serverSocket?.localPort ?: return null
            val ip = localLanIp() ?: return null
            return "http://$ip:$port"
        }

    fun start(): String? {
        if (running.get()) return url
        val ss = runCatching { ServerSocket(0) }.getOrNull() ?: return null
        serverSocket = ss
        running.set(true)
        thread(name = "mihomo-lan-rx", isDaemon = true) {
            while (running.get()) {
                val sock = runCatching { ss.accept() }.getOrNull() ?: break
                thread(name = "mihomo-lan-conn", isDaemon = true) { handle(sock) }
            }
        }
        return url
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(' ')
            val method = parts.getOrNull(0) ?: "GET"

            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }

            if (method.equals("POST", ignoreCase = true)) {
                val buf = CharArray(contentLength.coerceIn(0, 65536))
                var read = 0
                while (read < buf.size) {
                    val n = reader.read(buf, read, buf.size - read)
                    if (n <= 0) break
                    read += n
                }
                val body = String(buf, 0, read)
                val form = parseForm(body)
                val subName = form["name"].orEmpty().trim()
                val subUrl = form["url"].orEmpty().trim()
                if (subUrl.startsWith("http://") || subUrl.startsWith("https://")) {
                    onReceive(subName, subUrl)
                    writeHtml(s, 200, RESULT_OK_HTML)
                } else {
                    writeHtml(s, 400, RESULT_ERR_HTML)
                }
                return
            }

            writeHtml(s, 200, FORM_HTML)
        }
    }

    private fun parseForm(body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        body.split('&').forEach { kv ->
            val idx = kv.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(kv.substring(0, idx), "UTF-8") }.getOrDefault("")
                val v = runCatching { URLDecoder.decode(kv.substring(idx + 1), "UTF-8") }.getOrDefault("")
                if (k.isNotEmpty()) out[k] = v
            }
        }
        return out
    }

    private fun writeHtml(sock: Socket, status: Int, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val os = sock.getOutputStream()
        os.write(header.toByteArray(Charsets.UTF_8))
        os.write(bytes)
        os.flush()
    }

    companion object {
        fun localLanIp(): String? = runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            val candidates = ArrayList<String>()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                        candidates.add(ip)
                    }
                }
            }
            candidates.firstOrNull()
        }.getOrNull()

        private const val FORM_HTML = """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>LinPlayer TV · 发送 Mihomo 订阅</title>
<style>
body{margin:0;padding:24px;font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#121316;color:#f3f3f4;}
.card{max-width:480px;margin:0 auto;background:#1d1f24;border-radius:16px;padding:24px;border:1px solid #2e313a;}
h1{font-size:20px;margin:0 0 8px;}p{font-size:13px;color:#9aa0ab;margin:0 0 20px;}
label{display:block;font-size:13px;color:#c7cbd4;margin:12px 0 6px;}
input,textarea{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #353945;background:#121316;color:#fff;font-size:14px;}
button{margin-top:18px;width:100%;padding:13px;border:0;border-radius:10px;background:#d6b26f;color:#141416;font-size:15px;font-weight:600;}
</style></head><body><div class="card">
<h1>添加 Mihomo 订阅到电视</h1>
<p>粘贴 Clash / Mihomo 订阅链接并提交，电视端将自动下载配置。</p>
<form method="post" action="/">
<label>订阅名称（可选）</label><input name="name" placeholder="例如：主力机场">
<label>订阅链接（必填）</label><textarea name="url" rows="4" required placeholder="https://..."></textarea>
<button type="submit">发送到电视</button>
</form></div></body></html>"""

        private const val RESULT_OK_HTML = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>已发送</title>
<style>body{margin:0;padding:40px 24px;font-family:sans-serif;background:#121316;color:#f3f3f4;text-align:center;}h1{color:#7ee0a0;}</style></head>
<body><h1>已发送到电视</h1><p>电视正在下载并应用该订阅，你可以关闭此页面。</p></body></html>"""

        private const val RESULT_ERR_HTML = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>链接无效</title>
<style>body{margin:0;padding:40px 24px;font-family:sans-serif;background:#121316;color:#f3f3f4;text-align:center;}h1{color:#f58b8b;}</style></head>
<body><h1>订阅链接格式不正确</h1><p>请输入 http:// 或 https:// 开头的订阅地址，返回重试。</p></body></html>"""
    }
}
