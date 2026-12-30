package xyz.linplayer.app.core

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 落盘日志。
 *
 * 目录取 [Context.getExternalFilesDir]（`Android/data/<包名>/files/logs`），
 * 取不到时回落到应用私有目录 `filesDir/logs`。
 * 写入路径采用「有界阻塞队列 + 单守护线程批量落盘」（500ms 或攒够 4KB flush），
 * 避免在主线程 / 播放期执行同步文件 I/O 引发掉帧；崩溃与导出走 [flushSync] 同步直写。
 */
object Logs {

    private const val MAX_BYTES = 512 * 1024
    private const val QUEUE_CAPACITY = 2048
    private const val FLUSH_INTERVAL_MS = 500L
    private const val FLUSH_BATCH_BYTES = 4 * 1024

    private val stamp = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val fileLock = Any()
    private val pendingLock = Any()
    private val pendingBuf = StringBuilder(FLUSH_BATCH_BYTES)
    private val queue = ArrayBlockingQueue<String>(QUEUE_CAPACITY)
    private val writerStarted = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)

    @Volatile private var dir: File? = null

    /** 日志目录的绝对路径。尚未初始化时为空字符串。 */
    val dirPath: String get() = dir?.absolutePath ?: ""

    private val cur: File? get() = dir?.let { File(it, "app.log") }
    private val prev: File? get() = dir?.let { File(it, "app.1.log") }

    /** 建目录 + 启动异步落盘守护线程 + 接管未捕获异常。 */
    fun init(ctx: Context) {
        val root = runCatching { ctx.getExternalFilesDir(null) }.getOrNull() ?: ctx.filesDir
        val d = File(root, "logs")
        runCatching { d.mkdirs() }
        dir = d
        ensureWriterStarted()
        write("I", "app", "—— 启动 ${ctx.packageName} —— 日志目录 ${d.absolutePath}")

        if (crashHandlerInstalled.compareAndSet(false, true)) {
            val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                runCatching {
                    val crashLine = formatLine(
                        "E",
                        "crash",
                        "线程 ${t.name} 未捕获异常\n" + Log.getStackTraceString(e),
                    )
                    flushSyncInternal(crashLine)
                }
                prevHandler?.uncaughtException(t, e)
            }
        }
    }

    fun d(tag: String, msg: String) { Log.d(tag, msg); write("D", tag, msg) }
    fun i(tag: String, msg: String) { Log.i(tag, msg); write("I", tag, msg) }
    fun w(tag: String, msg: String) { Log.w(tag, msg); write("W", tag, msg) }
    fun e(tag: String, msg: String) { Log.e(tag, msg); write("E", tag, msg) }

    /** 将异步队列与后台待刷缓冲全部同步直写落盘。 */
    fun flushSync() {
        flushSyncInternal(null)
    }

    private fun write(level: String, tag: String, msg: String) {
        if (dir == null) return
        ensureWriterStarted()
        queue.offer(formatLine(level, tag, msg))
    }

    private fun formatLine(level: String, tag: String, msg: String): String {
        val ts = stamp.get()?.format(Date()) ?: ""
        return "$ts $level/$tag: $msg\n"
    }

    private fun ensureWriterStarted() {
        if (!writerStarted.compareAndSet(false, true)) return
        val worker = Thread(::writerLoop, "lp-log-writer").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
        worker.start()
    }

    private fun writerLoop() {
        var batchStartMs = 0L
        while (true) {
            try {
                val curLen = synchronized(pendingLock) { pendingBuf.length }
                if (curLen == 0) {
                    val first = queue.take()
                    synchronized(pendingLock) {
                        pendingBuf.append(first)
                    }
                    batchStartMs = System.currentTimeMillis()
                }

                while (true) {
                    val needMore = synchronized(pendingLock) { pendingBuf.length < FLUSH_BATCH_BYTES }
                    if (!needMore) break
                    val next = queue.poll() ?: break
                    synchronized(pendingLock) {
                        pendingBuf.append(next)
                    }
                }

                val elapsed = System.currentTimeMillis() - batchStartMs
                val readyToFlush = synchronized(pendingLock) { pendingBuf.length >= FLUSH_BATCH_BYTES } ||
                    elapsed >= FLUSH_INTERVAL_MS
                if (readyToFlush) {
                    flushPendingLocked()
                } else {
                    val remain = (FLUSH_INTERVAL_MS - elapsed).coerceAtLeast(1L)
                    val awaited = queue.poll(remain, TimeUnit.MILLISECONDS)
                    if (awaited != null) {
                        synchronized(pendingLock) {
                            pendingBuf.append(awaited)
                        }
                    }
                    val nowReady = awaited == null ||
                        synchronized(pendingLock) { pendingBuf.length >= FLUSH_BATCH_BYTES } ||
                        System.currentTimeMillis() - batchStartMs >= FLUSH_INTERVAL_MS
                    if (nowReady) {
                        flushPendingLocked()
                    }
                }
            } catch (_: InterruptedException) {
                flushSync()
            } catch (_: Throwable) {
                // 守护线程永不因单次异常退出
            }
        }
    }

    private fun flushPendingLocked() {
        synchronized(fileLock) {
            val text = synchronized(pendingLock) {
                if (pendingBuf.isEmpty()) "" else pendingBuf.toString().also { pendingBuf.setLength(0) }
            }
            if (text.isNotEmpty()) appendToDiskLocked(text)
        }
    }

    private fun flushSyncInternal(extraLine: String?) {
        synchronized(fileLock) {
            val drained = ArrayList<String>()
            queue.drainTo(drained)
            val text = synchronized(pendingLock) {
                for (line in drained) pendingBuf.append(line)
                if (!extraLine.isNullOrEmpty()) pendingBuf.append(extraLine)
                if (pendingBuf.isEmpty()) "" else pendingBuf.toString().also { pendingBuf.setLength(0) }
            }
            if (text.isNotEmpty()) appendToDiskLocked(text)
        }
    }

    private fun appendToDiskLocked(text: String) {
        val f = cur ?: return
        runCatching {
            if (f.length() > MAX_BYTES) {
                prev?.let { p -> p.delete(); f.renameTo(p) }
            }
            f.appendText(text)
        }
    }

    /** 导出完整诊断日志（上一轮日志 + 当前日志 + 进程 logcat）。 */
    fun dump(): String {
        flushSync()
        return buildString {
            append("== 日志目录 ==\n").append(dirPath).append("\n\n")
            synchronized(fileLock) {
                prev?.takeIf { it.exists() }?.let { append("== app.1.log ==\n").append(it.readText()).append('\n') }
                cur?.takeIf { it.exists() }?.let { append("== app.log ==\n").append(it.readText()).append('\n') }
            }
            append("\n== logcat ==\n").append(logcat())
        }
    }

    private fun logcat(): String = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "3000"))
        val out = p.inputStream.bufferedReader().readText()
        p.destroy()
        out
    }.getOrElse { "取不到 logcat: $it" }
}
