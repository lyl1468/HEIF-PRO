package com.heifviewer.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * 跨机型「在文件管理器中打开所在目录」。
 *
 * 顺序：厂商自带的指定目录入口 → 厂商文件管理包名探测 → Android DocumentsUI → 系统 SAF 兜底。
 * 厂商入口只尝试真正能落到目标目录的写法，启动失败（含签名权限拦截）继续往下走，
 * 不拿「只能打开首页」冒充「打开所在位置」。
 */
object FilesLauncher {

    private const val COLOROS_PKG = "com.coloros.filemanager"
    private const val COLOROS_BROWSER_ACTION = "oplus.intent.action.filemanager.BROWSER_FILE"

    /** 已知自带文件管家包名（已真机核实） */
    private val OEM_MANAGER_PKGS = listOf(
        COLOROS_PKG,                    // realme / OPPO ColorOS
        "com.android.filemanager",      // vivo
        "com.android.fileexplorer",     // 小米
        "com.sec.android.app.myfiles"   // 三星
    )

    /** Android 原生文档界面；null 表示不限定包名，交给系统默认解析 */
    private val ANDROID_MANAGER_PKGS = listOf(
        "com.android.documentsui",
        "com.google.android.documentsui",
        null
    )

    private val TYPES = listOf("vnd.android.document/directory", "resource/folder")

    /** 尝试在文件管理器里打开 dir；true = 已成功拉起 */
    fun reveal(activity: Activity, dir: File): Boolean {
        // 1. 厂商私有入口：ColorOS 17+ 的 BROWSER_FILE 可直接定位到 CurrentDir
        if (tryColorOsBrowser(activity, dir)) return true

        // 2. 厂商文件管理：标准目录 VIEW（能接住的机型直接命中）
        if (tryDirectoryViews(activity, dir, OEM_MANAGER_PKGS)) return true

        // 3. Android 原生 DocumentsUI
        if (tryDirectoryViews(activity, dir, ANDROID_MANAGER_PKGS)) return true

        // 4. 兜底：系统 SAF 文件树，不依赖第三方管家
        val saf = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        if (resolveTarget(activity, saf) != null) {
            return runCatching { activity.startActivity(saf); true }.getOrDefault(false)
        }
        return false
    }

    /**
     * ColorOS 文件管理的指定目录入口。
     * ColorOS 17+（OPPO Pad Mini）已放开给第三方；旧版被 OPPO_COMPONENT_SAFE 签名权限拦截时
     * startActivity 会抛 SecurityException，被 runCatching 吞掉后继续走后续兜底。
     */
    private fun tryColorOsBrowser(activity: Activity, dir: File): Boolean {
        val path = runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath
        if (!path.startsWith("/storage/")) return false
        val intent = Intent(COLOROS_BROWSER_ACTION)
            .setPackage(COLOROS_PKG)
            .putExtra("CurrentDir", path)
            .putExtra("fromDetail", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (resolveTarget(activity, intent) == null) return false
        return runCatching { activity.startActivity(intent); true }.getOrDefault(false)
    }

    private fun tryDirectoryViews(
        activity: Activity,
        dir: File,
        packages: List<String?>
    ): Boolean {
        val docId = documentIdOf(dir)
        val contentUri = docId?.let {
            runCatching {
                DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", it)
            }.getOrNull()
        }
        val fileUri = runCatching { Uri.fromFile(dir) }.getOrNull()
        if (contentUri == null && fileUri == null) return false

        val uris = listOfNotNull(contentUri, fileUri)
        for (uri in uris) {
            for (type in TYPES) {
                for (pkg in packages) {
                    val i = Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, type)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (pkg != null) i.setPackage(pkg)
                    if (resolveTarget(activity, i) == null) continue
                    if (runCatching { activity.startActivity(i) }.isSuccess) return true
                }
            }
        }
        return false
    }

    /** resolveActivity，但跳过系统选择器（避免弹出「用哪个应用打开」冒充命中） */
    private fun resolveTarget(activity: Activity, intent: Intent): ResolveInfo? {
        val info = activity.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?: return null
        val target = info.activityInfo ?: return null
        if (target.packageName == "android") return null
        if (target.name.endsWith("ResolverActivity")) return null
        return info
    }

    /** 绝对路径 → DocumentsUI documentId（primary:DCIM / 1B2C-3D4E:DCIM） */
    private fun documentIdOf(dir: File): String? {
        val canon = runCatching { dir.canonicalPath }.getOrNull()?.trimEnd('/') ?: return null
        val primary = runCatching {
            Environment.getExternalStorageDirectory().canonicalPath
        }.getOrNull()?.trimEnd('/')
        return when {
            primary != null && canon.startsWith("$primary/") ->
                "primary:" + canon.removePrefix("$primary/")
            canon.startsWith("/storage/") -> {
                val rest = canon.removePrefix("/storage/")
                if (rest.contains('/')) "${rest.substringBefore('/')}:" + rest.substringAfter('/') else null
            }
            else -> null
        }
    }
}
