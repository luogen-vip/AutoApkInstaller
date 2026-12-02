package com.auto.installer

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var adapter: ApkAdapter
    private lateinit var tvStatus: TextView
    private lateinit var tvSelected: TextView
    private lateinit var cardPermission: android.view.View
    private lateinit var tvPermTitle: TextView
    private lateinit var tvPermDesc: TextView
    private lateinit var btnGrant: MaterialButton
    private lateinit var cbAll: MaterialCheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvSelected = findViewById(R.id.tvSelected)
        cardPermission = findViewById(R.id.cardPermission)
        tvPermTitle = findViewById(R.id.tvPermTitle)
        tvPermDesc = findViewById(R.id.tvPermDesc)
        btnGrant = findViewById(R.id.btnGrant)
        cbAll = findViewById(R.id.cbAll)
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        val btnInstall = findViewById<MaterialButton>(R.id.btnInstall)

        adapter = ApkAdapter(mutableListOf()) { updateSelected() }
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        cbAll.setOnCheckedChangeListener { _, isChecked -> adapter.selectAll(isChecked) }

        btnInstall.setOnClickListener {
            val files = adapter.selectedFiles()
            if (files.isEmpty()) {
                Toast.makeText(this, "请先勾选要安装的APK", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showConfirm(files)
        }

        btnGrant.setOnClickListener { goGrant() }

        // 兼容旧系统的运行时权限
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 100)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        reloadList()
    }

    private fun updateSelected() {
        tvSelected.text = String.format(Locale.CHINA, "已选 %d 个", adapter.selectedCount())
    }

    private fun reloadList() {
        Thread {
            val files = ApkScanner.scan(this)
            runOnUiThread {
                adapter.items.clear()
                adapter.items.addAll(files)
                adapter.notifyDataSetChanged()
                tvStatus.text = String.format(
                    Locale.CHINA, "共扫描到 %d 个APK（扫描 Download、apks 等目录）", files.size
                )
            }
        }.start()
    }

    private fun refreshPermissions() {
        val a11y = PermissionHelper.isAccessibilityEnabled(this)
        val install = PermissionHelper.canInstallUnknownApps(this)
        val storage = PermissionHelper.hasStoragePermission(this)
        val overlay = PermissionHelper.canDrawOverlays(this)

        if (a11y && install && storage && overlay) {
            cardPermission.visibility = android.view.View.GONE
            tvStatus.text = "权限已就绪，自动安装引擎运行中"
        } else {
            cardPermission.visibility = android.view.View.VISIBLE
            val missing = ArrayList<String>()
            if (!storage) missing.add("文件访问")
            if (!install) missing.add("安装未知应用")
            if (!overlay) missing.add("悬浮窗(自动唤起下一个)")
            if (!a11y) missing.add("无障碍服务")
            tvPermTitle.text = "尚需授权：" + missing.joinToString("、")
            tvPermDesc.text = "开启无障碍服务后，安装界面上的“安装/继续/仍要安装/完成”等按钮会被自动点击；开启悬浮窗权限后，才能装完一个自动唤起下一个（连续安装必需）。"
            btnGrant.text = "去授权（" + missing.size + "项）"
        }
    }

    private fun nextMissing(): String? {
        return when {
            !PermissionHelper.hasStoragePermission(this) -> "storage"
            !PermissionHelper.canInstallUnknownApps(this) -> "install"
            !PermissionHelper.canDrawOverlays(this) -> "overlay"
            !PermissionHelper.isAccessibilityEnabled(this) -> "a11y"
            else -> null
        }
    }

    private fun goGrant() {
        when (nextMissing()) {
            "storage" -> PermissionHelper.openStorageSettings(this)
            "install" -> PermissionHelper.openInstallPermissionSettings(this)
            "overlay" -> PermissionHelper.openOverlaySettings(this)
            else -> PermissionHelper.openAccessibilitySettings(this)
        }
        Toast.makeText(this, "授权完成后返回本应用，立即生效", Toast.LENGTH_SHORT).show()
    }

    private fun showConfirm(files: List<File>) {
        val sb = StringBuilder()
        files.forEachIndexed { i, f ->
            sb.append(String.format(Locale.CHINA, "%d. %s\n", i + 1, f.name))
        }
        AlertDialog.Builder(this)
            .setTitle("确认安装清单")
            .setMessage("共 ${files.size} 个APK，安装完成后将自动进行下一个：\n\n" +
                if (sb.length > 2000) sb.substring(0, 2000) + "\n..." else sb.toString())
            .setPositiveButton("确认开始") { _, _ ->
                InstallerService.startQueue(files.map { it.absolutePath })
                Toast.makeText(this, "开始自动安装 ${files.size} 个应用", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("再看看", null)
            .show()
    }
}
