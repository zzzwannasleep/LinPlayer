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
 * ☠ 安卓上 `logcat` 用户拿不到,而 release 构建里 `Log.d` 连 logcat 都不进 ——
 * 于是「起播黑屏」「字幕不出来」这类只在真机上现形的问题**一点线索都留不下**,
 * 只能靠猜。用户为此明说过一次:「我都不知道怎么让你更好的修问题了」。
 *
 * 目录取 [Context.getExternalFilesDir]:那就是 `Android/data/<包名>/files`,
 * 用户能用文件管理器 / USB 直接拿走。取不到(没有外置存储)才回落到私有目录 ——
 * 回落之后文件管理器进不去,所以导出那条路([dump] + SAF)是必须有的,不是备选。
 *
 * ★ 写入路径采用「有界阻塞队列 + 单守护线程批量落盘」（500ms 或攒够 4KB flush），
 *   彻底避免在主线程 / 播放期执行同步文件 I/O 引发掉帧；崩溃与导出走 [flushSync] 同步直写不丢日志。
 */
object Logs {

    /** 单个文件的上限。到了就轮转成 `.1`,总占用最多两倍。 */
    private const val MAX_BYTES = 512 * 1024

    /** 有界异步日志队列容量，防止极端日志风暴撑爆堆内存。 */
    private const val QUEUE_CAPACITY = 2048

    /** 批量落盘最大等待时间（毫秒）。 */
    private const val FLUSH_INTERVAL_MS = 500L

    /** 批量落盘字节/字符阈值（4KB）。 */
    private const val FLUSH_BATCH_BYTES = 4 * 1024

    private val stamp = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val fileLock = Any()
    private val pendingLock = Any()
    private val pendingBuf = StringBuilder(FLUSH_BATCH_BYTES)
    private val queue = ArrayBlockingQueue<String>(QUEUE_CAPACITY)
    private val writerStarted = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)

    @Volatile private var dir: File? = null

    /** 日志目录的绝对路径。还没初始化就是空串。 */
    val dirPath: String get() = dir?.absolutePath ?: ""

    private val cur: File? get() = dir?.let { File(it, "app.log") }
    private val prev: File? get() = dir?.let { File(it, "app.1.log") }

    /**
     * 建目录 + 启动异步落盘守护线程 + 接管未捕获异常。
     *
     * ★ `getExternalFilesDir` 这一次调用本身就是**目录被创建出来的时机** ——
     *   不调的话 `Android/data/<包名>` 根本不存在,用户翻遍文件管理器也找不到。
     */
    fun init(ctx: Context) {
        val root = runCatching { ctx.getExternalFilesDir(null) }.getOrNull() ?: ctx.filesDir
        val d = File(root, "logs")
        runCatching { d.mkdirs() }
        dir = d
        ensureWriterStarted()
        write("I", "app", "—— 启动 ${ctx.packageName} ——  日志目录 ${d.absolutePath}")

        if (crashHandlerInstalled.compareAndSet(false, true)) {
            val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                runCatching {
                    val crashLine = formatLine("E", "crash", "线程 ${t.name} 未捕获异常\n" + Log.getStackTraceString(e))
                    flushSyncInternal(crashLine)
                }
                prevHandler?.uncaughtException(t, e)
            }
        }
    }

    fun d(tag: String, msg: String) { Log.d(tag, msg); write("D", tag, msg) }
    fun w(tag: String, msg: String) { Log.w(tag, msg); write("W", tag, msg) }
    fun e(tag: String, msg: String) { Log.e(tag, msg); write("E", tag, msg) }

    /**
     * 将异步队列与后台待刷缓冲全部同步直写落盘。
     * 供 `UncaughtExceptionHandler`、日志导出等关键时机调用，确保不丢最后几条日志。
     */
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

                // 尽量无阻塞吸干队列里已就绪的条目，直至攒满 4KB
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

    /**
     * 一份可以直接发出去的完整日志。
     *
     * 三段拼在一起:轮转掉的上一份、当前这份、以及 `logcat -d`。
     * ★ 带 logcat 的理由是**原生那半边只往 logcat 写** ——
     *   libass(`lp-libass`)、mpv、MediaCodec、native 崩溃栈都在那里,
     *   只导我们自己写的这份等于把最关键的一半漏掉。
     *   进程读自己的 logcat 不需要任何权限。
     */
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
