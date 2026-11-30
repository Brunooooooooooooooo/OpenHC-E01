package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException

/**
 * 找插在车机上的 U 盘（安卓 9 及以前直接按路径写；安卓 10 起系统不让应用按路径写可移动存储，不找）。
 *
 * 候选照 DiPlay 在 E01 上的经验来：
 * 1. 系统登记的可移动存储卷（`StorageManager.getVolumeList()`，老固件是 `getVolumePaths()`），要已挂载、不是主存储；
 *    路径是 `/mnt/media_rw/<名字>` 时，`/storage/<名字>` 能列出东西就换过去；
 * 2. `/proc/mounts` 里挂在 `/storage/`、`/mnt/media_rw/` 下的 U 盘文件系统（vfat / exfat / ntfs）；
 * 3. 这台车机常见的目录名（`usbotg-sda1`、`udisk1`、`sdcard1`、`usb0` …），目录得能列出东西。
 * 候选再逐个真的写一下，写得进去才算数；[find] 返回第一个写得进去的，找不到时 [find] 为 null、[candidates] 留着全部候选供提示。
 */
internal object UsbDisk {
    private val DISK_FILESYSTEMS = setOf("vfat", "exfat", "texfat", "ntfs", "fuseblk", "vfat")

    @Volatile
    var candidates: List<File> = emptyList()
        private set

    fun find(context: Context): File? {
        val app = context.applicationContext ?: context
        val found = linkedMapOf<String, File>()
        fun add(dir: File?) {
            if (dir != null) found[dir.absolutePath] = dir
        }
        for (raw in systemVolumes(app)) add(effectivePath(raw))
        for (raw in mountPoints(app)) add(effectivePath(raw))
        for (parent in listOf(File("/storage"), File("/mnt/media_rw"), File("/mnt"))) {
            for (name in listOf("usbotg-sda1", "usbotg-sda2", "udisk1", "udisk2", "sdcard1", "sdcard2", "usb0", "usb1", "usbotg", "udisk")) {
                val dir = File(parent, name)
                if (dir.isDirectory) add(dir)
            }
        }
        val primary = Environment.getExternalStorageDirectory()?.absolutePath
        val listable = found.values.filter { dir ->
            val path = dir.absolutePath
            path != primary && !path.startsWith("/storage/emulated") && path != "/storage" && path != "/mnt/media_rw" &&
                !path.startsWith("/system") && !path.startsWith("/data") &&
                (runCatching { dir.list() }.getOrNull() != null)
        }
        candidates = listable
        for (dir in listable) {
            if (writable(dir)) return dir
        }
        return null
    }

    /** 真的建一个文件再删掉。 */
    private fun writable(dir: File): Boolean {
        val probe = File(dir, ".openhc-probe")
        return try {
            probe.writeText("probe")
            probe.delete()
            true
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    /** `/mnt/media_rw/<名字>` → 同名 `/storage/<名字>`（能列出东西才换）。别的路径原样。 */
    private fun effectivePath(dir: File): File {
        val path = dir.absolutePath
        if (path.startsWith("/mnt/media_rw/") && !path.substringAfter("/mnt/media_rw/").contains('/')) {
            val twin = File("/storage/${path.substringAfter("/mnt/media_rw/")}")
            val listed = runCatching { twin.list() }.getOrNull()
            if (!listed.isNullOrEmpty()) return twin
        }
        return dir
    }

    private fun systemVolumes(app: Context): List<File> {
        val sm = app.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return emptyList()
        val out = mutableListOf<File>()
        runCatching {
            val volumes = sm.javaClass.getMethod("getVolumeList").invoke(sm) as? Array<*> ?: return@runCatching
            for (vol in volumes) {
                if (vol == null) continue
                val removable = runCatching { vol.javaClass.getMethod("isRemovable").invoke(vol) as? Boolean }.getOrNull() ?: false
                val primary = runCatching { vol.javaClass.getMethod("isPrimary").invoke(vol) as? Boolean }.getOrNull()
                if (!removable || primary == true) continue
                val path = vol.javaClass.getMethod("getPath").invoke(vol) as? String ?: continue
                val state = runCatching { vol.javaClass.getMethod("getState").invoke(vol) as? String }.getOrNull()
                if (state != null && state != "mounted") continue
                path.takeIf { it.isNotBlank() }?.let { out += File(it) }
            }
        }
        if (out.isNotEmpty()) return out
        runCatching {
            val paths = sm.javaClass.getMethod("getVolumePaths").invoke(sm) as? Array<*> ?: return@runCatching
            for (item in paths) {
                val path = item as? String ?: continue
                val state = runCatching { sm.javaClass.getMethod("getVolumeState", String::class.java).invoke(sm, path) as? String }.getOrNull()
                if (state != null && state != "mounted") continue
                path.takeIf { it.isNotBlank() }?.let { out += File(it) }
            }
        }
        return out
    }

    private fun mountPoints(app: Context): List<File> {
        val text = runCatching { File("/proc/mounts").readText() }.getOrNull()
            ?: runCatching { File("/etc/mounts").readText() }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<File>()
        for (line in text.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 3) continue
            val fs = parts[2].lowercase()
            if (fs !in DISK_FILESYSTEMS) continue
            val point = parts[1]
            if (!(point.startsWith("/storage/") || point.startsWith("/mnt/media_rw/") || point.startsWith("/mnt/usb") || point.startsWith("/mnt/udisk"))) continue
            if (point.startsWith("/storage/emulated")) continue
            out += File(point)
        }
        return out
    }
}
