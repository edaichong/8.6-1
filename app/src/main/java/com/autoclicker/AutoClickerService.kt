package com.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.autoclicker.databinding.OverlayControlBinding

/**
 * 自动点击核心服务。
 *
 * 两类能力：
 *  1) 文字匹配：扫描当前窗口节点文字，命中场景的 matchText 后，
 *     - action="node" -> 点击该文字控件节点
 *     - action="coord" -> 用 dispatchGesture 点击记录的坐标
 *  2) 定时点击：未暂停且已开启时，每隔 interval 毫秒点击一次定时坐标（无视是否有弹窗）。
 *
 * 通过 TYPE_ACCESSIBILITY_OVERLAY 显示悬浮控制面板与一个可拖动的坐标标记。
 * 悬浮窗提供快捷操作（保存坐标、暂停/停止、定时开关）；
 * 详细配置（定时参数、文字匹配场景增删）请点「⚙ 设置」跳转到主界面。
 */
class AutoClickerService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayBinding: OverlayControlBinding
    private var markerView: android.view.View? = null
    private var markerParams: WindowManager.LayoutParams? = null

    private val handler = Handler(Looper.getMainLooper())
    private val lastClick = mutableMapOf<String, Long>()

    private var markerX = 0
    private var markerY = 0
    private var dragging = false
    private var dragOffsetX = 0
    private var dragOffsetY = 0

    private var overlayParams: WindowManager.LayoutParams? = null
    private var collapsed = false
    private var collapseSide = 0   // -1 靠左收起, 1 靠右收起
    private var panelDownX = 0f
    private var panelDownY = 0f
    private var panelMoved = false
    private var panelDragOffsetX = 0
    private var panelDragOffsetY = 0

    companion object {
        private const val COOLDOWN_MS = 1500L
        private const val EDGE_THRESHOLD_DP = 40
        private const val PEEK_DP = 40
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        setupOverlay()
        startTimedLoop()
        toast("自动点击器已启动")
    }

    // ───────────────────────────────────────────────
    //  悬浮窗搭建与事件绑定
    // ───────────────────────────────────────────────

    private fun setupOverlay() {
        val inflater = LayoutInflater.from(this)
        overlayBinding = OverlayControlBinding.inflate(inflater)

        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        overlayParams!!.gravity = Gravity.TOP or Gravity.START
        overlayParams!!.x = 0
        overlayParams!!.y = 120
        windowManager.addView(overlayBinding.root, overlayParams)

        // 可拖动坐标标记（独立窗口，可在全屏任意位置移动）
        markerView = inflater.inflate(R.layout.overlay_marker, null)
        markerParams = WindowManager.LayoutParams(
            48.dpToPx(), 48.dpToPx(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        markerParams!!.gravity = Gravity.TOP or Gravity.START
        markerParams!!.x = resources.displayMetrics.widthPixels / 2 - 24.dpToPx()
        markerParams!!.y = resources.displayMetrics.heightPixels / 2 - 24.dpToPx()
        markerX = markerParams!!.x + 24.dpToPx()
        markerY = markerParams!!.y + 24.dpToPx()
        windowManager.addView(markerView, markerParams)

        markerView!!.setOnTouchListener { v, event ->
            val p = v.layoutParams as WindowManager.LayoutParams
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    dragOffsetX = event.rawX.toInt() - p.x
                    dragOffsetY = event.rawY.toInt() - p.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging) {
                        p.x = event.rawX.toInt() - dragOffsetX
                        p.y = event.rawY.toInt() - dragOffsetY
                        markerX = p.x + v.width / 2
                        markerY = p.y + v.height / 2
                        windowManager.updateViewLayout(v, p)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> { dragging = false; true }
                else -> false
            }
        }

        // ── 按钮 ──

        /** 保存坐标：将圆点当前位置存为「已拾取坐标」 */
        overlayBinding.btnSaveCoord.setOnClickListener {
            ScenarioStore.savePicked(this@AutoClickerService, markerX, markerY)
            toast("已保存坐标: ($markerX, $markerY)")
        }

        // 点「定时」→ 快速切换开关（详细参数请点「⚙ 设置」）
        overlayBinding.btnToggleTimed.setOnClickListener {
            val enabled = !ScenarioStore.isTimedEnabled(this@AutoClickerService)
            ScenarioStore.setTimedEnabled(this@AutoClickerService, enabled)
            updateTimedButton()
            toast(if (enabled) "定时点击已开启" else "定时点击已关闭")
        }

        /** 暂停 / 继续 */
        overlayBinding.btnPause.setOnClickListener {
            val paused = !ScenarioStore.isPaused(this@AutoClickerService)
            ScenarioStore.setPaused(this@AutoClickerService, paused)
            overlayBinding.btnPause.text = if (paused) "继续" else "暂停"
            updateStatus()
        }

        /** 停止（软停止）：暂停所有执行，但不关闭无障碍，可重新「开始」 */
        overlayBinding.btnStop.setOnClickListener {
            val stopped = !ScenarioStore.isStopped(this@AutoClickerService)
            ScenarioStore.setStopped(this@AutoClickerService, stopped)
            overlayBinding.btnStop.text = if (stopped) "▶ 开始" else "停止"
            updateStatus()
        }

        /** 右上角 X：真正关闭整个程序（关闭无障碍服务）。仅此按钮会关闭无障碍 */
        overlayBinding.btnExit.setOnClickListener {
            try {
                runCatching { windowManager.removeView(overlayBinding.root) }
                runCatching { if (markerView != null) windowManager.removeView(markerView) }
                handler.removeCallbacksAndMessages(null)
            } catch (_: Exception) {}
            disableSelf()
            toast("已完全关闭，可在系统「无障碍」设置中重新开启")
        }

        /** ⚙ 设置：跳转到主界面（Activity）配置定时参数和文字匹配场景 */
        overlayBinding.btnSettings.setOnClickListener {
            val intent = android.content.Intent(this@AutoClickerService, MainActivity::class.java)
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }

        // 面板拖动把手（顶部栏）+ 靠边自动隐藏
        setupPanelDrag()

        updateTimedButton()
        updateStopButton()
        updateStatus()
    }

    // ───────────────────────────────────────────────
    //  UI 更新辅助
    // ───────────────────────────────────────────────

    private fun updateTimedButton() {
        val enabled = ScenarioStore.isTimedEnabled(this)
        val sec = ScenarioStore.getInterval(this) / 1000
        overlayBinding.btnToggleTimed.text =
            if (enabled) "定时:开 (${sec}s)" else "定时:关"
    }

    private fun updateStatus(extra: String = "") {
        val base = when {
            ScenarioStore.isStopped(this) -> "已停止"
            ScenarioStore.isPaused(this) -> "已暂停"
            else -> "运行中"
        }
        overlayBinding.tvStatus.text = "自动点击器：$base$extra"
    }

    private fun updateStopButton() {
        val stopped = ScenarioStore.isStopped(this)
        overlayBinding.btnStop.text = if (stopped) "▶ 开始" else "停止"
    }

    // 面板拖动 + 靠边自动隐藏
    private fun setupPanelDrag() {
        val handle = overlayBinding.dragHandle
        handle.setOnTouchListener { _, e ->
            val p = overlayParams ?: return@setOnTouchListener false
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (collapsed) { expandPanel(); true }
                    else {
                        panelDownX = e.rawX; panelDownY = e.rawY
                        panelMoved = false
                        panelDragOffsetX = e.rawX.toInt() - p.x
                        panelDragOffsetY = e.rawY.toInt() - p.y
                        true
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (collapsed) return@setOnTouchListener true
                    val dx = e.rawX - panelDownX
                    val dy = e.rawY - panelDownY
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) panelMoved = true
                    if (panelMoved) {
                        val screenW = resources.displayMetrics.widthPixels
                        val screenH = resources.displayMetrics.heightPixels
                        val panelW = overlayBinding.root.width
                        val panelH = overlayBinding.root.height
                        p.x = (e.rawX.toInt() - panelDragOffsetX)
                            .coerceIn(0, (screenW - panelW).coerceAtLeast(0))
                        p.y = (e.rawY.toInt() - panelDragOffsetY)
                            .coerceIn(0, (screenH - panelH).coerceAtLeast(0))
                        windowManager.updateViewLayout(overlayBinding.root, p)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!collapsed && panelMoved) snapToEdge()
                    panelMoved = false
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToEdge() {
        val p = overlayParams ?: return
        val screenW = resources.displayMetrics.widthPixels
        val panelW = overlayBinding.root.width
        val threshold = EDGE_THRESHOLD_DP.dpToPx()
        when {
            p.x <= threshold -> {
                collapsed = true; collapseSide = -1
                p.x = -(panelW - PEEK_DP.dpToPx())
            }
            p.x + panelW >= screenW - threshold -> {
                collapsed = true; collapseSide = 1
                p.x = screenW - PEEK_DP.dpToPx()
            }
        }
        windowManager.updateViewLayout(overlayBinding.root, p)
    }

    private fun expandPanel() {
        val p = overlayParams ?: return
        val screenW = resources.displayMetrics.widthPixels
        val panelW = overlayBinding.root.width
        p.x = if (collapseSide == -1) 0 else (screenW - panelW).coerceAtLeast(0)
        collapsed = false; collapseSide = 0
        windowManager.updateViewLayout(overlayBinding.root, p)
    }

    // ───────────────────────────────────────────────
    //  无障碍事件处理
    // ───────────────────────────────────────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (ScenarioStore.isStopped(this)) return
        if (ScenarioStore.isPaused(this)) return
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) return

        val root = rootInActiveWindow ?: return
        try {
            val scenarios = ScenarioStore.load(this).filter {
                it.enabled && it.matchText.isNotBlank()
            }

            for (s in scenarios) {
                val node = findNodeByText(root, s.matchText)
                if (node != null) {
                    val now = System.currentTimeMillis()
                    val last = lastClick[s.id] ?: 0
                    if (now - last >= COOLDOWN_MS) {
                        lastClick[s.id] = now
                        when (s.action) {
                            "node" -> {
                                if (!node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                    val parent = node.parent
                                    parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    parent?.recycle()
                                }
                            }
                            "coord" -> tap(s.clickX, s.clickY)
                        }
                        updateStatus(" · 命中「${s.name}」")
                    }
                    node.recycle()
                }
            }
        } finally {
            root.recycle()
        }
    }

    private fun findNodeByText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val needle = text.lowercase()
        if (node.text?.toString()?.lowercase()?.contains(needle) == true) return node
        if (node.contentDescription?.toString()?.lowercase()?.contains(needle) == true) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, text)
            if (found != null) {
                if (found !== child) child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }

    // ───────────────────────────────────────────────
    //  定时循环
    // ───────────────────────────────────────────────

    private fun startTimedLoop() {
        val runnable = object : Runnable {
            override fun run() {
                if (!ScenarioStore.isStopped(this@AutoClickerService) &&
                    !ScenarioStore.isPaused(this@AutoClickerService) &&
                    ScenarioStore.isTimedEnabled(this@AutoClickerService)
                ) {
                    val (x, y) = ScenarioStore.getTimedCoord(this@AutoClickerService)
                    if (x > 0 && y > 0) tap(x, y)
                }
                handler.postDelayed(this, ScenarioStore.getInterval(this@AutoClickerService).toLong())
            }
        }
        handler.postDelayed(runnable, ScenarioStore.getInterval(this).toLong())
    }

    private fun tap(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        if (x <= 0 || y <= 0) return
        val path = Path()
        path.moveTo(x.toFloat(), y.toFloat())
        val stroke = GestureDescription.StrokeDescription(path, 0, 60)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    // ───────────────────────────────────────────────
    //  工具方法
    // ───────────────────────────────────────────────

    private fun Int.dpToPx(): Int =
        (this * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onInterrupt() {
        toast("自动点击器被系统中断")
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            runCatching { windowManager.removeView(overlayBinding.root) }
            runCatching { if (markerView != null) windowManager.removeView(markerView) }
        } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
    }
}
