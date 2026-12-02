package com.auto.installer

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 自动安装引擎：
 * 1. 主界面勾选并确认后，把队列交给本服务；
 * 2. 服务逐个发起系统安装界面，并用无障碍识别并自动点击按钮；
 * 3. 各厂商界面不同没关系：按「按钮文字/描述 + 可点击属性」智能匹配，
 *    且绝不点击 取消/拒绝/返回 类按钮；
 * 4. 检测到「完成/安装完成」才进入下一个（安装完成才会继续，不会抢跑）；
 * 5. 卡死/弹窗超时由看门狗兜底，跳过或重试，保证队列继续。
 */
class InstallerService : AccessibilityService() {

    companion object {
        const val STATE_IDLE = 0
        const val STATE_INSTALLING = 1
        const val STATE_DONE = 2

        @Volatile var state = STATE_IDLE
        @Volatile private var queue: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        @Volatile private var index = 0
        @Volatile private var lastActivity = 0L
        @Volatile private var lastClickKey = ""
        @Volatile private var lastClickTime = 0L
        @Volatile private var currentApk: String? = null
        var okCount = 0; private set
        var failCount = 0; private set

        private val handler = Handler(Looper.getMainLooper())

        fun startQueue(paths: List<String>) {
            queue.clear()
            queue.addAll(paths)
            index = 0
            okCount = 0
            failCount = 0
            state = STATE_INSTALLING
            lastActivity = System.currentTimeMillis()
            // 服务可能还没连上，等一拍再发起第一个
            handler.postDelayed({ ServiceHolder.get()?.launchCurrent() }, 600)
            scheduleWatchdog()
        }

        fun notifyInstallRequested(path: String) {
            currentApk = path
            lastActivity = System.currentTimeMillis()
        }

        private fun scheduleWatchdog() {
            handler.postDelayed(object : Runnable {
                override fun run() {
                    if (state == STATE_INSTALLING) {
                        val idle = System.currentTimeMillis() - lastActivity
                        if (idle > 25_000) {
                            // 界面可能卡住：再试一次点击逻辑
                            ServiceHolder.get()?.tryProcess(true)
                        }
                        if (idle > 150_000) {
                            // 真正卡死：跳过当前，继续队列
                            ServiceHolder.get()?.let {
                                Toast.makeText(it, "当前安装超时，已跳过", Toast.LENGTH_SHORT).show()
                                it.finishCurrent(false)
                            }
                        }
                        scheduleWatchdog()
                    } else if (state == STATE_INSTALLING || state == STATE_IDLE) {
                        handler.postDelayed(this, 5000)
                    }
                }
            }, 5000)
        }

        fun progressText(): String = "进度 ${index}/${queue.size} 成功 $okCount 失败 $failCount"
    }

    /** 弱引用持有，便于 companion 回调实例 */
    object ServiceHolder {
        @Volatile var get: (() -> InstallerService?) = { null }
    }

    private val pending = Runnable { tryProcess(false) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ServiceHolder.get = { this }
        Toast.makeText(this, "自动安装引擎已就绪", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        ServiceHolder.get = { null }
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (state != STATE_INSTALLING) return
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event?.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        lastActivity = System.currentTimeMillis()
        // 防抖：界面变化很频繁，延迟一点再做一次全局判断
        handler.removeCallbacks(pending)
        handler.postDelayed(pending, 300)
    }

    fun tryProcess(force: Boolean) {
        try {
            process(force)
        } catch (_: Exception) {
        }
    }

    private fun process(force: Boolean) {
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return

        // 不处理我们自己的界面
        if (pkg == packageName) return

        val texts = ArrayList<String>()
        val clickables = ArrayList<AccessibilityNodeInfo>()
        collect(root, texts, clickables, 0)

        val allText = texts.joinToString("\n")
        val hasInstallUi = INSTALLER_PKGS.any { pkg.startsWith(it) } ||
            installUiScore(allText) >= 2
        if (!hasInstallUi) return

        // 1) 安装完成 → 进入下一个
        if (containsAny(allText, DONE_KEYS)) {
            val doneBtn = findBest(clickables, texts, listOf(listOf("完成", "打开", "done", "open")))
            if (containsAny(allText, FAIL_KEYS)) {
                finishCurrent(false, doneBtn)
            } else {
                finishCurrent(true, doneBtn)
            }
            return
        }

        // 2) 失败/中止 → 结束当前，跳下一个
        if (containsAny(allText, FAIL_KEYS)) {
            val okBtn = findBest(clickables, texts, listOf(listOf("确定", "好", "ok")))
            finishCurrent(false, okBtn)
            return
        }

        // 3) 常规正向按钮（按优先级）
        val btn = findBest(clickables, texts, POSITIVE_KEYS_PRIORITY)
        if (btn != null) {
            click(btn)
            return
        }

        if (force) {
            // 强制兜底：找不到正向按钮时尝试下滑找按钮再点
            root.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed(pending, 800)
        }
    }

    /** 收集节点文本与可点击节点 */
    private fun collect(node: AccessibilityNodeInfo?, texts: MutableList<String>,
                        clickables: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (node == null || depth > 40) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
        if (node.isClickable) clickables.add(node)
        for (i in 0 until node.childCount) {
            try { collect(node.getChild(i), texts, clickables, depth + 1) } catch (_: Exception) { }
        }
    }

    private fun installUiScore(text: String): Int {
        var s = 0
        for (k in listOf("安装", "install", "Install", "应用来源", "未知来源", "权限")) {
            if (text.contains(k, true)) s++
        }
        return s
    }

    /**
     * 在可点击节点中按关键词优先级找最佳目标。
     * 规则：
     * - 命中「危险词」的直接排除（取消/拒绝/返回/以后/关闭等）；
     * - 关键词按优先级从高到低匹配（仍要安装 > 继续安装 > 安装 > 下一步 > 继续 > 确定 > OK）；
     * - 只选真正可点击的节点（自身可点击，或父节点可点击）。
     */
    private fun findBest(clickables: List<AccessibilityNodeInfo>, texts: List<String>,
                         priority: List<List<String>>): AccessibilityNodeInfo? {
        val textSet = HashSet(texts)
        for (group in priority) {
            var fallback: AccessibilityNodeInfo? = null
            for (node in clickables) {
                val label = (node.text?.toString() ?: "") + " " + (node.contentDescription?.toString() ?: "")
                val l = label.trim().lowercase()
                if (l.isEmpty()) continue
                if (containsAny(label, DANGER_KEYS)) continue
                if (group.any { l.contains(it.lowercase()) }) {
                    // 优先命中按钮类的短文本（避免点到正文段落）
                    if (l.length <= 20) return node
                    if (fallback == null) fallback = node
                }
            }
            if (fallback != null) return fallback
        }
        // 兜底：界面出现关键文案但按钮文字不匹配时，点击包含关键文案节点的可点击祖先
        for (t in texts) {
            val low = t.lowercase()
            if (priority.flatten().any { low.contains(it.lowercase()) } && !containsAny(t, DANGER_KEYS)) {
                val anc = findClickableAncestor(rootInActiveWindow?.findAccessibilityNodeInfosByText(t)?.firstOrNull())
                if (anc != null) return anc
            }
        }
        return null
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var n = node
        var depth = 0
        while (n != null && depth < 10) {
            if (n.isClickable) return n
            n = n.parent
            depth++
        }
        return null
    }

    private fun click(node: AccessibilityNodeInfo) {
        val key = (node.text?.toString() ?: "") + "|" + (node.viewIdResourceName ?: "")
        val now = System.currentTimeMillis()
        if (key == lastClickKey && now - lastClickTime < 1000) return // 防重复点击
        lastClickKey = key
        lastClickTime = now
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!ok) node.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        lastActivity = now
    }

    /** 当前安装结束，进入下一个 */
    fun finishCurrent(success: Boolean, dismissBtn: AccessibilityNodeInfo? = null) {
        if (state != STATE_INSTALLING) return
        if (success) okCount++ else failCount++
        dismissBtn?.let {
            try {
                if (!containsAny((it.text?.toString() ?: "") + (it.contentDescription?.toString() ?: ""), DANGER_KEYS)) {
                    it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            } catch (_: Exception) { }
        }
        // 关闭当前安装界面
        performGlobalAction(GLOBAL_ACTION_BACK)
        index++
        lastActivity = System.currentTimeMillis()
        lastClickKey = ""
        if (index < queue.size) {
            handler.postDelayed({ launchCurrent() }, 1500)
        } else {
            state = STATE_DONE
            Toast.makeText(this, "全部完成：成功 $okCount 个，失败 $failCount 个", Toast.LENGTH_LONG).show()
            state = STATE_IDLE
        }
    }

    private fun launchCurrent() {
        if (state != STATE_INSTALLING) return
        if (index >= queue.size) return
        val path = queue[index]
        val f = File(path)
        if (!f.exists()) {
            failCount++
            index++
            launchCurrent()
            return
        }
        currentApk = path
        lastActivity = System.currentTimeMillis()
        Toast.makeText(this, "正在安装(${index + 1}/${queue.size})：${f.name}", Toast.LENGTH_SHORT).show()
        InstallLauncher.launch(this, f)
    }

    private fun containsAny(text: String, keys: List<String>): Boolean =
        keys.any { text.contains(it, true) }

    /** 系统安装器相关包名（覆盖原生与主流厂商） */
    private val INSTALLER_PKGS = listOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.miui.packageinstaller",        // 小米
        "com.miui.securitycenter",
        "com.huawei.packageinstaller",      // 华为/荣耀
        "com.hihonor.packageinstaller",
        "com.oplus.safecenter",             // OPPO
        "com.coloros.safecenter",
        "com.iqoo.secure",                  // vivo
        "com.vivo.permissionmanager",
        "com.sec.android.app.samsungapps",  // 三星
        "com.samsung.android.packageinstaller",
        "com.android.systemui"              // 部分弹窗
    )

    /** 正向按钮关键词，按优先级分组 */
    private val POSITIVE_KEYS_PRIORITY = listOf(
        listOf("仍要安装", "继续安装", "install anyway", "install regardless"),
        listOf("安装", "install"),
        listOf("继续", "下一步", "continue", "next"),
        listOf("确定", "好", "允许", "同意", "确定安装"),
        listOf("ok")
    )

    /** 完成判定关键词 */
    private val DONE_KEYS = listOf("安装完成", "应用已安装", "已安装完成", "app installed", "successfully installed")

    /** 失败判定关键词 */
    private val FAIL_KEYS = listOf("安装失败", "无法安装", "应用未安装", "已取消", "安装未完成", "未安装应用")

    /** 危险词：绝不能点 */
    private val DANGER_KEYS = listOf(
        "取消", "拒绝", "返回", "以后再说", "暂不", "禁止", "稍后", "退出",
        "cancel", "deny", "later", "dismiss", "close", "no"
    )
}
