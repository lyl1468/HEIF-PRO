package com.heifviewer.ui

import java.io.File

/**
 * 文件级的"移动 / 复制"。
 *
 * 只做两件事：算一个不撞名的目标名、把字节搬过去。
 * 回收站那一套（索引、原路径）不参与 —— 这里的搬移用户是看得见的，
 * 目标文件夹就是结果本身。
 */
object FileMoves {

    /**
     * 目标目录里不撞名的那个位置：`DSC0001.HIF` → `DSC0001 (1).HIF`（iOS 重名那一套）。
     *
     * 移动也走这条路：目标里已经有一张同名的，直接 rename 过去会**覆盖**，
     * 那等于把用户没选中的那张悄悄删掉 —— 宁可多出一个 (1)。
     */
    fun unique(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1..9999) {
            val c = File(dir, "$base ($i)$ext")
            if (!c.exists()) return c
        }
        return File(dir, "$base ${System.currentTimeMillis()}$ext")
    }

    /** 复制：字节数对不上就算失败（半截文件比没动过更糟） */
    fun copy(src: File, dst: File): Boolean = runCatching {
        src.copyTo(dst, overwrite = false)
        dst.isFile && dst.length() == src.length()
    }.getOrDefault(false)

    /**
     * 移动：同卷是 rename（瞬间），跨卷退回"复制 + 删原件"。
     *
     * 复制成功但原件删不掉（被别的 App 占着）就把新那份撤回来：
     * 否则同一个文件夹里凭空多一张，用户会以为移动变成了复制。
     */
    fun move(src: File, dst: File): Boolean = runCatching {
        if (src.renameTo(dst)) return@runCatching true
        if (!copy(src, dst)) return@runCatching false
        if (src.delete()) {
            true
        } else {
            runCatching { dst.delete() }
            false
        }
    }.getOrDefault(false)
}