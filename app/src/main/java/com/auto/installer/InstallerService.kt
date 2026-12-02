package com.auto.installer

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 自动安装引擎 v1.3.3：
 * - 修复：荣耀风险确认页“存在风险”同时命中拦截弹窗关键词，导致先按返回键关页、勾选逻辑永远不执行。
 *   现在勾选判断优先于拦截弹窗，且页面要求勾选时绝不按返回键。
 * - 多步骤状态机：弹窗关闭 → 勾选协议 → 风险确认 → 输入名称 → 安装 → 完成 → 下一个
 * - 严禁点击“安装此应用的人也安装了”等推荐位（推荐区排除 + 精确匹配）
 * - 荣耀 ICP 备案弹窗：“知道了”不可点时自动按返回键关闭，再勾选同意并继续
 * - 病毒/捆绑包检测：“仍要安装/无视风险”等；捆绑包名称输入任意文本即可继续
 * - 弹窗重复弹出可多次关闭；卡死由看门狗兜底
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
        @Volatile private var backCount = 0
        @Volatile private var lastLaunchTime = 0L
        @Volatile private var launchRetries = 0
        var okCount = 0; private set
        var failCount = 0; private set

        private val handler = Handler(Looper.getMainLooper())

        fun startQueue(paths: List<String>) {
            queue.clear()
            queue.addAll(paths)
            index = 0
            okCount = 0
            failCount = 0
            backCount = 0
            lastLaunchTime = 0L
            launchRetries = 0
            state = STATE_INSTALLING
            lastActivity = System.currentTimeMillis()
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
                        // 唤起兜底：发出安装 intent 后 25 秒内没有任何事件
                        // （后台启动可能被系统静默拦截）→ 重新唤起，最多重试 2 次
                        if (lastLaunchTime > 0 && idle > 25_000 && launchRetries < 2) {
                            launchRetries++
                            ServiceHolder.get()?.let {
                                Toast.makeText(it, "自动唤起失败，正在重试($launchRetries/2)", Toast.LENGTH_SHORT).show()
                                it.launchCurrent()
                            }
                        }
                        if (idle > 25_000) ServiceHolder.get()?.tryProcess(true)
                        if (idle > 180_000) {
                            ServiceHolder.get()?.let {
                                Toast.makeText(it, "当前安装超时，已跳过", Toast.LENGTH_SHORT).show()
                                it.finishCurrent(false)
                            }
                        }
                        scheduleWatchdog()
                    }
                }
            }, 5000)
        }

        fun progressText(): String = "进度 ${index}/${queue.size} 成功 $okCount 失败 $failCount"
    }

    object ServiceHolder {
        @Volatile var get: (() -> InstallerService?) = { null }
    }

    private val pending = Runnable { tryProcess(false) }
    private var lastGestureKey = ""
    private var lastGestureTime = 0L
    private val retry = Runnable { tryProcess(false) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ServiceHolder.get = { this }
        Toast.makeText(this, "自动安装引擎 v2 已就绪", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() { ServiceHolder.get = { null }; super.onDestroy() }
    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (state != STATE_INSTALLING) return
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event?.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        lastActivity = System.currentTimeMillis()
        // 安装界面已经出现 → 唤起成功，重置重试计数
        if (INSTALLER_PKGS.any { (event.packageName?.toString() ?: "").startsWith(it) }) {
            lastLaunchTime = 0L
            launchRetries = 0
        }
        handler.removeCallbacks(pending)
        handler.postDelayed(pending, 300)
    }

    fun tryProcess(force: Boolean) {
        try { process(force) } catch (_: Exception) { }
    }

    // ---------------- 节点数据 ----------------

    private class N {
        var node: AccessibilityNodeInfo? = null
        var label: String = ""
        var className: String = ""
        var clickable = false
        var checkable = false
        var checked = false
        var editable = false
        var enabled = true
        var isLeafButton = false
        var bounds = android.graphics.Rect()
        var windowLayer = 0
    }

    /**
     * 扫描【所有窗口】：弹窗/对话框/安全中心可能是独立窗口，
     * rootInActiveWindow 只能看到活动窗口，这是之前勾选框和弹窗识别不到的关键原因。
     */
    private fun collectAllWindows(out: ArrayList<N>): String {
        var activePkg = ""
        try {
            val wins = windows
            if (wins != null && wins.isNotEmpty()) {
                for (w in wins) {
                    try {
                        val r = w.root ?: continue
                        val pkg = r.packageName?.toString() ?: continue
                        if (pkg == packageName) continue
                        if (w.isActive) activePkg = pkg
                        collect(r, out, 0, w.layer)
                    } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) { }
        if (out.isEmpty()) {
            rootInActiveWindow?.let {
                activePkg = it.packageName?.toString() ?: ""
                if (activePkg != packageName) collect(it, out, 0, 0)
            }
        }
        // 去重（同一节点可能在多窗口扫描中出现）
        val seen = HashSet<String>()
        out.removeAll { n ->
            val k = n.label + "|" + n.bounds.toString()
            !seen.add(k)
        }
        return activePkg
    }

    private fun process(force: Boolean) {
        val nodes = ArrayList<N>()
        val pkg = collectAllWindows(nodes)
        if (pkg == packageName || nodes.isEmpty()) return

        val texts = nodes.map { it.label }.filter { it.isNotBlank() }
        val allText = texts.joinToString("\n")
        val hasCheckContext = containsAny(allText, CHECK_CONTEXT_KEYS)
        val inInstaller = INSTALLER_PKGS.any { pkg.startsWith(it) } || installUiScore(allText) >= 2 || hasCheckContext
        if (!inInstaller) return

        // ---------- 0) 进行中状态：绝不点击（防止误点推荐位“安装”） ----------
        if (containsAny(allText, WAIT_KEYS)) return

        // ---------- 1) 安装完成 / 失败 → 下一个 ----------
        val hasDone = containsAny(allText, DONE_KEYS)
        val hasFail = containsAny(allText, FAIL_KEYS)
        // 补充判定：完成页有时只显示“完成/打开”按钮而无“安装成功”文案。
        // 安全限制：失败页、风险/拦截页不做此判定，避免误判。
        var doneBtn: AccessibilityNodeInfo? = null
        if (!hasFail && !containsAny(allText, BLOCKED_POPUP_KEYS) &&
            !containsAny(allText, RISKY_KEYS_GROUPS.flatten()) &&
            !containsAny(allText, WAIT_KEYS)) {
            doneBtn = findButton(nodes, listOf(listOf("完成", "打开", "done", "open")), exact = true)
        }
        if (hasDone || hasFail || doneBtn != null) {
            if (doneBtn == null) {
                doneBtn = findButton(nodes, listOf(listOf("完成", "打开", "done", "open")), allowFuzzy = true)
            }
            finishCurrent(!hasFail, doneBtn)
            return
        }

        // ---------- 1.5) 勾选协议/风险确认（必须在拦截弹窗之前！）----------
        // 荣耀风险确认页文字同时命中 BLOCKED_POPUP_KEYS("存在风险")和 CHECK_CONTEXT_KEYS("已了解")，
        // 若先走拦截逻辑会因按钮置灰找不到而按返回键，把风险页关掉 → 表现为“完全没反应”。
        // 所以：只要页面上存在未勾选的勾选框类控件，永远先勾选。
        if (hasCheckContext) {
            val cands0 = nodes.filter { it.bounds.width() > 0 && it.bounds.height() > 0 &&
                containsAny(it.label, CHECK_CONTEXT_KEYS) }
            val textN0 = cands0.firstOrNull { it.label.contains("已了解") }
                ?: cands0.firstOrNull { it.label.contains("已知悉") }
                ?: cands0.firstOrNull { it.label.contains("我已知晓") }
                ?: cands0.firstOrNull { it.label.contains("存在风险") }
                ?: cands0.maxByOrNull { it.bounds.height() }
            val textCy0 = textN0?.bounds?.centerY() ?: -1

            // 策略1：标准 checkable 控件未勾选 → 优先选与协议文字同一行的，直接手势点它中心
            val checkables = nodes.filter { n ->
                n.checkable && !n.checked && n.enabled && n.bounds.width() > 0 && n.bounds.height() > 0
            }
            if (checkables.isNotEmpty()) {
                val target = if (textCy0 > 0) {
                    checkables.minByOrNull { Math.abs(it.bounds.centerY() - textCy0) }
                        ?: checkables.first()
                } else checkables.first()
                diag("勾选策略1 checkable=${checkables.size} 点(${target.bounds.centerX()},${target.bounds.centerY()})")
                gestureTap(target.bounds.centerX(), target.bounds.centerY())
                return
            }
            // 策略2：className 是 CheckBox/RadioButton/Switch 等但系统未标记 checkable → 手势点中心
            for (n in nodes) {
                if (!n.checked && n.enabled && n.bounds.width() > 0 && n.bounds.height() > 0 &&
                    (n.className.contains("CheckBox") || n.className.contains("RadioButton") ||
                     n.className.contains("Switch") || n.className.contains("ToggleButton") ||
                     n.className.contains("CheckedTextView"))) {
                    diag("勾选策略2 ${n.className.substringAfterLast('.')} 点(${n.bounds.centerX()},${n.bounds.centerY()})")
                    gestureTap(n.bounds.centerX(), n.bounds.centerY())
                    return
                }
            }
            // 策略2.5：厂商自绘勾选框（无 checkable 标记、className 也看不出）
            // 特征：位于协议文字左侧、近正方形的小控件（24~140px）→ 手势点它
            if (textN0 != null) {
                val cyT = textN0.bounds.centerY()
                val sq = nodes.filter { n ->
                    n.enabled && !n.bounds.isEmpty &&
                    n.bounds.width() in 24..140 && n.bounds.height() in 24..140 &&
                    Math.abs(n.bounds.width() - n.bounds.height()) <= 40 &&
                    Math.abs(n.bounds.centerY() - cyT) < Math.max(90, textN0.bounds.height()) &&
                    n.bounds.right <= textN0.bounds.left + 20 &&
                    !containsAny(n.label, DANGER_KEYS) && !containsAny(n.label, RECO_KEYS)
                }.minByOrNull { Math.abs(it.bounds.width() - it.bounds.height()) }
                if (sq != null) {
                    diag("勾选策略2.5 方形控件(${sq.bounds.centerX()},${sq.bounds.centerY()} ${sq.bounds.width()}x${sq.bounds.height()})")
                    gestureTap(sq.bounds.centerX(), sq.bounds.centerY())
                    return
                }
            }
            // 策略1~2.5 都没找到勾选框 → 不 return，继续往下走文字定位兜底（策略3/4），
            // 且后面拦截弹窗分支会因 hasCheckContext 而跳过返回键。
        }

        // ---------- 2) 拦截类弹窗：优先点风险继续按钮，点不了再按返回关闭 ----------
        if (containsAny(allText, BLOCKED_POPUP_KEYS)) {
            val risky = findButton(nodes, RISKY_KEYS_GROUPS)
            if (risky != null && risky.isEnabled) { click(risky); return }
            val kb = findButton(nodes, listOf(listOf("知道了", "我知道", "继续安装")), exact = true)
            if (kb != null && kb.isEnabled) { click(kb); return }
            // 关键：页面同时要求勾选协议时（如荣耀风险确认页），绝不能按返回键关页面，
            // 继续往下走勾选兜底逻辑。
            if (!hasCheckContext) { doBack(allText); return }
        }

        // ---------- 3) 普通可关闭弹窗（知道了/关闭/×） ----------
        val closeBtn = findButton(nodes, CLOSE_KEYS_GROUPS, exact = true)
        if (closeBtn != null && closeBtn.isEnabled && containsAny(allText, POPUP_HINT_KEYS)) {
            click(closeBtn); return
        }

        // ---------- 4) 勾选兜底（策略1/2 已提前到 1.5；这里处理文字被拆分等场景） ----------
        if (hasCheckContext) {
            // 关键：优先选“已了解…”协议正文，而不是含相同关键词的标题
            // （如“未经荣耀安全审核”标题和协议正文都含“未经荣耀”）
            val cands = nodes.filter { it.bounds.width() > 0 && it.bounds.height() > 0 &&
                containsAny(it.label, CHECK_CONTEXT_KEYS) }
            var textN = cands.firstOrNull { it.label.contains("已了解") }
                ?: cands.firstOrNull { it.label.contains("已知悉") }
                ?: cands.firstOrNull { it.label.contains("我已知晓") }
                ?: cands.firstOrNull { it.label.contains("存在风险") }
                // 标题一般只有一行（高度小），协议正文多行（高度大）→ 取最高的
                ?: cands.maxByOrNull { it.bounds.height() }

            // 策略3：协议文字同一行的可点击控件（勾选框就在文字左侧），手势点最小的一个
            if (textN == null) {
                // 文字可能被系统拆成多个节点 → 用短关键词再找一次，或用系统级文本搜索
                textN = nodes.firstOrNull { containsAny(it.label, SHORT_CONTEXT_KEYS) && it.bounds.width() > 0 }
                if (textN == null) {
                    try {
                        for (w in windows ?: emptyList()) {
                            val r = w.root ?: continue
                            for (key in listOf("已了解", "已知悉", "存在风险")) {
                                val hit = r.findAccessibilityNodeInfosByText(key)?.firstOrNull()
                                if (hit != null) {
                                    val bn = N()
                                    bn.node = hit
                                    hit.getBoundsInScreen(bn.bounds)
                                    bn.label = hit.text?.toString() ?: ""
                                    bn.clickable = try { hit.isClickable } catch (_: Exception) { false }
                                    if (bn.bounds.width() > 0) { textN = bn; break }
                                }
                            }
                            if (textN != null) break
                        }
                    } catch (_: Exception) { }
                }
            }
            if (textN != null) {
                val cy = textN.bounds.centerY()
                val row = nodes.filter {
                    it.clickable && it.enabled && it.bounds.width() > 0 && it.bounds.height() > 0 &&
                        Math.abs(it.bounds.centerY() - cy) < Math.max(60, textN.bounds.height() / 2) &&
                        it.bounds.left < textN.bounds.right &&
                        !containsAny(it.label, DANGER_KEYS) && !containsAny(it.label, RECO_KEYS)
                }.minByOrNull { it.bounds.width() }
                if (row != null) {
                    diag("勾选策略3 行内控件(${row.bounds.centerX()},${row.bounds.centerY()}${row.bounds.width()}x${row.bounds.height()})")
                    gestureTap(row.bounds.centerX(), row.bounds.centerY()); return
                }
                // 策略4：协议整行自身可点击（点行即可切换勾选）→ 点文字中心
                if (textN.clickable && !textN.bounds.isEmpty) {
                    diag("勾选策略4 点协议行本身(${textN.bounds.centerX()},${textN.bounds.centerY()})")
                    gestureTap(textN.bounds.centerX(), textN.bounds.centerY())
                    return
                }
                // 策略5：手势点击协议文字左侧偏移位置（勾选圆圈区域）
                val tx = Math.max(textN.bounds.left - 60, 30)
                diag("勾选策略5 文字区(${textN.bounds.left},${textN.bounds.top} ${textN.bounds.width()}x${textN.bounds.height()}) 点($tx,$cy)")
                gestureTap(tx, cy)
                return
            }
        } else {
            // 勾选框自身带关键词文字的场景
            for (n in nodes) {
                if ((n.checkable || n.className.contains("CheckBox")) && !n.checked && n.enabled &&
                    containsAny(n.label, CHECK_KEYS) && n.bounds.width() > 0) {
                    gestureTap(n.bounds.centerX(), n.bounds.centerY())
                    return
                }
            }
        }

        // ---------- 5) 捆绑包名称输入：填入并继续 ----------
        if (containsAny(allText, BUNDLE_KEYS)) {
            val edit = nodes.firstOrNull { it.editable }
            if (edit != null) {
                val args = Bundle()
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "应用")
                edit.node?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                handler.postDelayed(retry, 600)
                return
            }
        }

        // ---------- 5.5) 页面有勾选上下文但一直没点成（如策略全落空）→ 等待重试，绝不点安装/返回 ----------
        if (hasCheckContext && containsAny(allText, BLOCKED_POPUP_KEYS)) {
            // 有勾选要求且属于风险页：不点安装（按钮多半置灰），交给事件重试+看门狗
            diag("勾选兜底：等待勾选框出现")
            return
        }

        // ---------- 6) 风险检测：仍要安装 ----------
        val risky = findButton(nodes, RISKY_KEYS_GROUPS)
        if (risky != null) { click(risky); return }

        // ---------- 7) 主安装按钮（排除推荐位） ----------
        val btn = findButton(nodes, POSITIVE_KEYS_GROUPS)
        if (btn != null) { click(btn); return }

        if (force) {
            rootInActiveWindow?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            handler.postDelayed(retry, 800)
        }
    }

    /** 诊断提示（限频） */
    private var lastDiag = 0L
    private fun diag(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastDiag < 3000) return
        lastDiag = now
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun doBack(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastClickTime < 1200) return
        lastClickKey = "BACK:$reason"
        lastClickTime = now
        backCount++
        lastActivity = now
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun collect(node: AccessibilityNodeInfo?, out: ArrayList<N>, depth: Int, layer: Int = 0) {
        if (node == null || depth > 45) return
        val n = N()
        n.node = node
        val t = node.text?.toString()?.trim() ?: ""
        val d = node.contentDescription?.toString()?.trim() ?: ""
        n.label = if (t.length >= d.length) t else d
        n.className = node.className?.toString() ?: ""
        n.clickable = node.isClickable
        n.checkable = node.isCheckable
        n.checked = node.isChecked
        n.editable = n.className.contains("EditText")
        n.enabled = node.isEnabled
        n.windowLayer = layer
        try { node.getBoundsInScreen(n.bounds) } catch (_: Exception) { }
        n.isLeafButton = n.clickable && n.label.isNotEmpty() && n.label.length <= 12 &&
            (n.className.contains("Button") || n.className.contains("TextView") ||
                n.className.contains("CheckBox") || n.className.contains("Text"))
        out.add(n)
        for (i in 0 until node.childCount) {
            try { collect(node.getChild(i), out, depth + 1, layer) } catch (_: Exception) { }
        }
    }

    private fun installUiScore(text: String): Int {
        var s = 0
        for (k in listOf("安装", "install", "Install", "应用来源", "未知来源", "权限", "继续安装")) {
            if (text.contains(k, true)) s++
        }
        return s
    }

    /** 推荐区关键词：绝不点击 */
    private fun findButton(nodes: List<N>, groups: List<List<String>>,
                           exact: Boolean = false, allowFuzzy: Boolean = false): AccessibilityNodeInfo? {
        for (group in groups) {
            var fallback: N? = null
            for (n in nodes) {
                if (!n.clickable && !n.checkable) continue
                if (!n.enabled) continue // 跳过置灰按钮，如未勾选时的“继续安装”
                val label = n.label.trim()
                if (label.isEmpty() || label.length > (if (exact) 8 else 16)) continue
                if (containsAny(label, DANGER_KEYS)) continue
                if (containsAny(label, RECO_KEYS)) continue
                val l = label.lowercase()
                val hit = group.any { g -> l == g.lowercase() || (!exact && l.contains(g.lowercase())) }
                if (!hit) continue
                if (n.isLeafButton || n.checkable) return n.node
                if (fallback == null) fallback = n
            }
            if (fallback != null) return fallback.node
        }
        if (!allowFuzzy && !exact) {
            // 兜底：关键文案出现在长文本里 → 点其可点击祖先（仍排除推荐/危险）
            for (n in nodes) {
                if (!n.clickable) continue
                val label = n.label.trim()
                if (containsAny(label, DANGER_KEYS) || containsAny(label, RECO_KEYS)) continue
                if (label.length <= 16) continue
                if (groups.flatten().any { label.contains(it, true) }) return n.node
            }
        }
        return null
    }

    private fun click(node: AccessibilityNodeInfo) {
        val key = (node.text?.toString() ?: "") + "|" + (node.viewIdResourceName ?: "")
        val now = System.currentTimeMillis()
        if (key == lastClickKey && now - lastClickTime < 1000) return
        lastClickKey = key
        lastClickTime = now
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!ok) node.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!ok) {
            // performAction 失败 → 手势坐标点击兜底
            val r = android.graphics.Rect()
            try { node.getBoundsInScreen(r); if (!r.isEmpty) gestureTap(r.centerX(), r.centerY()) } catch (_: Exception) { }
        }
        lastActivity = now
    }

    /** 智能点击 N 节点：先无障碍动作，失败则手势坐标点击 */
    private fun clickSmart(n: N, label: String? = null) {
        val node = n.node ?: return
        val key = (label ?: n.label) + "|smart|" + n.bounds.toString()
        val now = System.currentTimeMillis()
        if (key == lastClickKey && now - lastClickTime < 1000) return
        lastClickKey = key
        lastClickTime = now
        lastActivity = now
        var ok = try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
        if (!ok) {
            try { node.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { }
        }
        // 无论动作是否成功，若控件较小且带坐标，用手势再确认点击一次（厂商自绘控件经常无响应）
        if (!ok && !n.bounds.isEmpty) {
            gestureTap(n.bounds.centerX(), n.bounds.centerY())
        }
    }

    /** 手势点击屏幕坐标（对自绘控件/非标准控件最可靠）；同一位置 1.5 秒内只点一次 */
    private fun gestureTap(x: Int, y: Int) {
        if (x <= 0 || y <= 0) return
        val now = System.currentTimeMillis()
        val gx = x / 40; val gy = y / 40 // 40px 网格归并，视为同一位置
        if ("$gx,$gy" == lastGestureKey && now - lastGestureTime < 1500) return
        lastGestureKey = "$gx,$gy"
        lastGestureTime = now
        try {
            val path = android.graphics.Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 60)
            dispatchGesture(android.accessibilityservice.GestureDescription.Builder()
                .addStroke(stroke).build(), null, null)
        } catch (_: Exception) { }
        lastActivity = now
    }

    fun finishCurrent(success: Boolean, dismissBtn: AccessibilityNodeInfo? = null) {
        if (state != STATE_INSTALLING) return
        if (success) okCount++ else failCount++
        dismissBtn?.let {
            try {
                val lb = (it.text?.toString() ?: "") + (it.contentDescription?.toString() ?: "")
                if (!containsAny(lb, DANGER_KEYS)) it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Exception) { }
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
        if (success) performGlobalAction(GLOBAL_ACTION_BACK) // 退出推荐页也要返回
        index++
        backCount = 0
        lastActivity = System.currentTimeMillis()
        lastClickKey = ""
        if (index < queue.size) {
            handler.postDelayed({ launchCurrent() }, 1800)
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
        if (!f.exists()) { failCount++; index++; launchCurrent(); return }
        currentApk = path
        lastActivity = System.currentTimeMillis()
        lastLaunchTime = System.currentTimeMillis()
        Toast.makeText(this, "正在安装(${index + 1}/${queue.size})：${f.name}", Toast.LENGTH_SHORT).show()
        // 悬浮窗权限是后台唤起安装界面的必要条件（Android 10+ 后台启动限制）
        if (!PermissionHelper.canDrawOverlays(this)) {
            Toast.makeText(this, "警告：未开启悬浮窗权限，可能无法自动唤起下一个安装！", Toast.LENGTH_LONG).show()
        }
        InstallLauncher.launch(this, f)
    }

    private fun containsAny(text: String, keys: List<String>): Boolean =
        keys.any { text.contains(it, true) }

    // ---------------- 关键词库 ----------------

    private val INSTALLER_PKGS = listOf(
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.android.permissioncontroller", "com.miui.packageinstaller",
        "com.miui.securitycenter", "com.huawei.packageinstaller",
        "com.hihonor.packageinstaller", "com.hihonor.securitycenter",
        "com.hihonor.appmarket", "com.oplus.safecenter", "com.coloros.safecenter",
        "com.iqoo.secure", "com.vivo.permissionmanager",
        "com.sec.android.app.samsungapps", "com.samsung.android.packageinstaller",
        "com.android.systemui", "com.huawei.systemmanager"
    )

    /** 完成判定 */
    private val DONE_KEYS = listOf("安装完成", "安装成功", "应用已安装", "已安装完成", "app installed", "successfully installed")

    /** 进行中状态：等待，绝不能点 */
    private val WAIT_KEYS = listOf(
        "正在安装", "正在检测", "安全检测中", "正在校验", "正在验证", "正在扫描", "installing"
    )

    /** 勾选上下文：页面出现这些文案时需要勾选 */
    private val CHECK_CONTEXT_KEYS = listOf(
        "已了解", "已知悉", "我已知晓", "存在风险", "请谨慎安装", "未经荣耀",
        "未经审核", "未通过开发者", "风险自负", "了解此应用", "可能无法追溯"
    )

    /** 拆分文字场景的短关键词 */
    private val SHORT_CONTEXT_KEYS = listOf("已了解", "已知悉", "知晓", "风险", "谨慎")

    /** 失败判定 */
    private val FAIL_KEYS = listOf("安装失败", "无法安装", "应用未安装", "已取消", "安装未完成", "未安装应用")

    /** ICP 备案/拦截类弹窗 → 返回键关闭；有“仍要安装/仍然安装”则直接点它 */
    private val BLOCKED_POPUP_KEYS = listOf(
        "icp备案", "未进行icp", "备案", "工信部", "未上架", "未经审核", "安全检测未通过",
        "应用来源不明", "风险应用提醒", "存在风险", "检测到风险", "禁止安装",
        "该应用未经过", "icp", "domain filed",
        "未验证应用", "身份未经核实", "无法追溯", "未通过开发者身份验证"
    )

    /** 普通弹窗提示词（配合关闭按钮） */
    private val POPUP_HINT_KEYS = listOf("提示", "提醒", "确认", "风险", "弹窗", "注意", "声明", "免责", "备案")

    /** 关闭弹窗按钮（精确匹配） */
    private val CLOSE_KEYS_GROUPS = listOf(
        listOf("知道了", "我知道了", "我知道", "我知道啦", "确定", "关闭", "好"),
        listOf("×", "x", "✕", "✖", "关闭弹窗", "close")
    )

    /** 勾选框关键词 */
    private val CHECK_KEYS = listOf(
        "我已阅读", "已阅读并同意", "同意", "已知悉", "我已知晓", "知晓", "了解",
        "风险确认", "我确认", "勾选", "我自愿", "责任自负", "已明白", "阅读并同意"
    )

    /** 捆绑包检测 */
    private val BUNDLE_KEYS = listOf("捆绑", "应用名称", "疑似捆绑", "输入应用名称", "请输入")

    /** 风险继续按钮 */
    private val RISKY_KEYS_GROUPS = listOf(
        listOf("仍要安装", "我仍要安装", "仍然安装", "无视风险", "坚持安装", "继续安装", "风险自负", "install anyway", "install regardless", "仍然安装")
    )

    /** 主安装按钮，按优先级 */
    private val POSITIVE_KEYS_GROUPS = listOf(
        listOf("安装", "install"),
        listOf("继续", "下一步", "continue", "next"),
        listOf("确定", "允许", "同意", "ok")
    )

    /** 推荐区关键词：绝不点击 */
    private val RECO_KEYS = listOf(
        "也安装了", "还安装了", "也在安装", "推荐", "猜你", "猜您", "喜欢", "大家都在",
        "更多应用", "热门", "精品", "广告", " Advertisement", "Sponsored",
        "正在安装", "已安装的应用", "安装过的应用", "查找相似"
    )

    /** 危险词：绝不点击 */
    private val DANGER_KEYS = listOf(
        "取消", "拒绝", "返回", "以后再说", "暂不", "禁止", "稍后", "退出", "卸载",
        "cancel", "deny", "later", "dismiss", "close", "no"
    )
}
