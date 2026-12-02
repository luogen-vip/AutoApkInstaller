package com.auto.installer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

object ApkScanner {

    /** 扫描常见目录下的所有 APK 文件 */
    fun scan(context: Context): List<File> {
        val roots = mutableListOf<File>()
        val ext = android.os.Environment.getExternalStorageDirectory()
        // 常见下载目录，覆盖绝大多数机型
        roots += File(ext, "Download")
        roots += File(ext, "download")
        roots += File(ext, "Downloads")
        roots += File(ext, "apks")
        roots += File(ext, "APK")
        roots += File(ext, "Download/apk")
        roots += File(ext, "Android/data") // 不深入，仅顶层跳过
        roots += ext

        val seen = HashSet<String>()
        val result = ArrayList<File>()
        for (root in roots) {
            collectApks(root, depth = 0, maxDepth = if (root == ext) 1 else 3, seen, result)
        }
        return result.sortedByDescending { it.lastModified() }
    }

    private fun collectApks(dir: File, depth: Int, maxDepth: Int, seen: HashSet<String>, out: MutableList<File>) {
        if (depth > maxDepth || !dir.exists() || !dir.canRead()) return
        // 跳过应用私有目录和 Android 系统目录，避免误扫
        val name = dir.absolutePath
        if (name.contains("/Android/data") || name.contains("/Android/obb") || name.startsWith("/data/")) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isDirectory) {
                collectApks(f, depth + 1, maxDepth, seen, out)
            } else if (f.isFile && f.length() > 0 &&
                (f.name.endsWith(".apk", true) || f.name.endsWith(".apkm", true)) && seen.add(f.absolutePath)
            ) {
                out.add(f)
            }
        }
    }
}

object InstallLauncher {

    /** 发起安装请求：弹出系统安装界面，后续由无障碍服务自动点击 */
    fun launch(context: Context, apkFile: File) {
        try {
            val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apkFile)
            } else {
                Uri.fromFile(apkFile)
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallerService.notifyInstallRequested(apkFile.absolutePath)
        } catch (e: Exception) {
            // 兜底：尝试标准安装 Intent
            try {
                val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apkFile)
                val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                    setData(uri)
                    putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                    putExtra(Intent.EXTRA_RETURN_RESULT, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                InstallerService.notifyInstallRequested(apkFile.absolutePath)
            } catch (_: Exception) {
            }
        }
    }
}

object PermissionHelper {

    fun isAccessibilityEnabled(context: Context): Boolean {
        val svc = context.packageName + "/" + InstallerService::class.java.name
        val enabled = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(":").any { it.equals(svc, true) || it.endsWith(InstallerService::class.java.name) }
    }

    fun canInstallUnknownApps(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else true

    fun hasStoragePermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.os.Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    /** 悬浮窗（显示在其他应用上层）权限：有它才能从后台自动唤起下一个安装界面 */
    fun canDrawOverlays(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context) else true

    fun openOverlaySettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) { }
        }
    }

    fun openAccessibilitySettings(context: Context) {
        try {
            // 部分厂商页面不同：先尝试直达本服务页
            val svc = context.packageName + "/" + InstallerService::class.java.name
            val i = Intent("android.settings.ACCESSIBILITY_DETAILS_INTENT").apply {
                putExtra(Intent.EXTRA_COMPONENT_NAME, android.content.ComponentName(context, InstallerService::class.java))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
        } catch (_: Exception) {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun openStorageSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + context.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_SETTINGS))
        }
    }
}
