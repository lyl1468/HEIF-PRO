package com.heifviewer

import android.app.Application
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 进程级兜底：把最后一次崩溃的栈落盘。
 *
 * 这个 App 出问题的时候用户只会说"闪退了"，没有 logcat 就只能靠猜。所以装一个
 * 默认异常处理器，崩之前把栈写进 files/crash/last.txt，下次启动时相册页把它读出来，
 * 用弹窗交给用户，一复制就能发过来 —— 一次说清，不用来回猜。
 *
 * 注意：native 崩溃（libheif 里的 SIGSEGV）和显存耗尽被驱动杀进程，这里都抓不到，
 * 那种情况表现为"没有任何弹窗、直接没了"。所以真正的修法还是要先把这类自杀式路径
 * 从代码里清掉（见 1.4.12 的 Intent 传参、mipmap 显存两处）。
 */
class HeifApp : Application() {

    companion object {
        private const val DIR = "crash"
        private const val FILE = "last.txt"
        private const val KEEP = 3

        fun crashFile(app: Application): File = File(File(app.filesDir, DIR), FILE)
    }

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
        // 第一次安装后启动时做一次屏幕 HDR 能力检查并缓存结果
        DeviceScreen.hdrSupported(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 退后台/内存吃紧时释放查看器整图缓存，降低被系统直接杀进程的概率
        HeifLoader.trimMemory(level)
    }

    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrash(thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun writeCrash(thread: Thread, error: Throwable) {
        val dir = File(filesDir, DIR).apply { mkdirs() }
        val body = Log.getStackTraceString(error)
        val head = buildString {
            append("time   = ")
            append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            append('\n')
            append("version= ")
            append(runCatching {
                packageManager.getPackageInfo(packageName, 0).versionName
            }.getOrDefault("?"))
            append('\n')
            append("device = ")
            append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            append("  sdk=").append(Build.VERSION.SDK_INT)
            append("  abi=").append(Build.SUPPORTED_ABIS.firstOrNull() ?: "?")
            append('\n')
            append("thread = ").append(thread.name).append('\n')
            append("memory = max ").append(Runtime.getRuntime().maxMemory() / 1048576)
            append("MB / used ").append(
                (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576
            ).append("MB\n\n")
        }
        // 只留最近几次，别让崩溃文件把存储堆满
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        files.drop(KEEP - 1).forEach { runCatching { it.delete() } }
        File(dir, FILE).writeText(head + body)
    }
}
