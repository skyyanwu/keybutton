/*
 * 作者：sky言午
 */

package com.lite.keybutton

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * 悬浮窗服务（前台服务常驻）。
 *
 * 承载两个独立悬浮 View：
 *  - 悬浮窗按钮：点击唤出/收起悬浮按键键盘；长按（或拖动越过阈值）拖动按钮位置，松手自动贴边。
 *  - 悬浮按键键盘：全局悬浮，覆盖全部系统物理按键，支持整体拖动调整位置；
 *    键盘按键点击后经 Shizuku 注入真实物理按键事件。
 *
 * 权限最小化：仅悬浮窗权限 + Shizuku 授权，无任何多余权限。
 */
class FloatService : Service() {

    companion object {
        private const val PREFS = "keybutton_prefs"
        private const val KEY_BTN_X = "btn_x"
        private const val KEY_BTN_Y = "btn_y"
        private const val KEY_BTN_RX = "btn_rx"
        private const val KEY_BTN_RY = "btn_ry"
        private const val KEY_PANEL_X = "panel_x"
        private const val KEY_PANEL_Y = "panel_y"
        private const val KEY_BALL_EMOJI = "ball_emoji"
        private const val KEY_BALL_ICON = "ball_icon_path"
        private const val KEY_SERVICE_RUNNING = "service_running"
        private const val NOTIFY_ID = 1
        private const val CHANNEL_ID = "float_service_channel"

        private const val TOUCH_SLOP = 25f
        private const val LONG_PRESS_MS = 400L
        private const val BUTTON_SIZE_DP = 48
        private const val PANEL_ABOVE_OFFSET_DP = 250

        /** 服务实时运行状态（同进程静态标志，供主界面按钮状态判断） */
        @Volatile
        private var alive = false

        fun isRunning(): Boolean = alive

        fun start(ctx: Context) {
            val i = Intent(ctx, FloatService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, FloatService::class.java))
        }
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences

    private var buttonView: View? = null
    private var btnParams: WindowManager.LayoutParams? = null

    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private val handler = Handler(Looper.getMainLooper())

    // 按钮手势状态
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private var longPressFired = false

    // 面板拖动状态
    private var panelDragging = false

    // 修饰键状态（单次有效，注入后自动复位）
    private var shiftActive = false
    private var ctrlActive = false
    private var altActive = false

    // 提示节流（避免 Toast 刷屏）
    private var lastHintTime = 0L

    private val longPressRunnable = Runnable {
        longPressFired = true
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startAsForeground()
        prefs.edit().putBoolean(KEY_SERVICE_RUNNING, true).apply()
        alive = true
        createButton()
        registerRotationWatcher()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            val dmgr = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            dmgr.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
        handler.removeCallbacksAndMessages(null)
        removeView(buttonView)
        removeView(panelView)
        buttonView = null
        panelView = null
        KeyInjector.closeSession()
        prefs.edit().putBoolean(KEY_SERVICE_RUNNING, false).apply()
        alive = false
    }

    // ------------------------------------------------------------ 横竖屏切换适配

    /** 屏幕旋转 / 分辨率变化后，把悬浮球（和已打开的键盘）拉回屏幕内 */
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            handler.postDelayed({ clampAllToScreen() }, 350)
        }
    }

    private fun registerRotationWatcher() {
        try {
            val dmgr = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            dmgr.registerDisplayListener(displayListener, handler)
        } catch (_: Throwable) {
        }
    }

    /** 系统配置变化（部分机型不触发 displayListener，这里双保险） */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.postDelayed({ clampAllToScreen() }, 350)
    }

    /** 当前可用屏幕尺寸（横竖屏切换后取最新值） */
    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
        }
    }

    private fun clampAllToScreen() {
        clampButtonToScreen()
        clampPanelIfVisible()
    }

    /** 悬浮球：始终锁定在屏幕内；横竖屏切换时按相对位置比例还原 */
    private fun clampButtonToScreen() {
        val v = buttonView ?: return
        val p = btnParams ?: return
        val (sw, sh) = screenSize()
        val size = v.width.takeIf { it > 0 } ?: (BUTTON_SIZE_DP * resources.displayMetrics.density).toInt()
        val spanX = (sw - size).coerceAtLeast(0)
        val spanY = (sh - size).coerceAtLeast(0)

        // 优先用保存的相对位置，保证竖屏底部 → 横屏底部 → 切回竖屏仍在底部
        val rx = prefs.getFloat(KEY_BTN_RX, -1f)
        val ry = prefs.getFloat(KEY_BTN_RY, -1f)
        val nx: Int
        val ny: Int
        if (rx >= 0f && ry >= 0f) {
            nx = (rx * spanX).toInt().coerceIn(0, spanX)
            ny = (ry * spanY).toInt().coerceIn(0, spanY)
        } else {
            nx = p.x.coerceIn(0, spanX)
            ny = p.y.coerceIn(0, spanY)
        }
        if (nx != p.x || ny != p.y) {
            p.x = nx
            p.y = ny
            try {
                wm.updateViewLayout(v, p)
                prefs.edit().putInt(KEY_BTN_X, p.x).putInt(KEY_BTN_Y, p.y).apply()
            } catch (_: Throwable) {
            }
        }
    }

    /** 键盘若已打开：保证整块可见（切屏后不至于跑到屏幕外不可操作） */
    private fun clampPanelIfVisible() {
        val v = panelView ?: return
        val p = panelParams ?: return
        val (sw, sh) = screenSize()
        val w = v.width.takeIf { it > 0 } ?: (360 * resources.displayMetrics.density).toInt()
        val h = v.height.takeIf { it > 0 } ?: 0
        val nx = p.x.coerceIn(0, (sw - w).coerceAtLeast(0))
        val ny = p.y.coerceIn(0, (sh - h).coerceAtLeast(0))
        if (nx != p.x || ny != p.y) {
            p.x = nx
            p.y = ny
            try {
                wm.updateViewLayout(v, p)
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------ 前台服务

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "悬浮按键服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_key)
            .setContentTitle(getString(R.string.notify_title))
            .setContentText(getString(R.string.notify_text))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        startForeground(NOTIFY_ID, notification)
    }

    // ------------------------------------------------------------ 悬浮窗按钮

    private fun createButton() {
        if (buttonView != null) return
        val iconPath = prefs.getString(KEY_BALL_ICON, null)
        val bmp = iconPath?.let { path ->
            try {
                if (java.io.File(path).exists()) BitmapFactory.decodeFile(path) else null
            } catch (t: Throwable) {
                null
            }
        }
        val tv = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            if (bmp != null) {
                // 自定义图片：图片已预先裁成圆形（含透明角）
                text = ""
                background = BitmapDrawable(resources, bmp)
            } else {
                text = prefs.getString(KEY_BALL_EMOJI, "⚡") ?: "⚡"
                textSize = 20f
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF2962FF.toInt())
                }
            }
        }
        val sizePx = (BUTTON_SIZE_DP * resources.displayMetrics.density).toInt()
        val params = windowParams(sizePx, sizePx)
        params.x = prefs.getInt(KEY_BTN_X, 24)
        params.y = prefs.getInt(KEY_BTN_Y, 300)
        tv.setOnTouchListener { v, ev -> handleButtonTouch(v, ev) }
        wm.addView(tv, params)
        buttonView = tv
        btnParams = params
        // 启动时若处于横屏，历史坐标可能越界，立即拉回屏幕内
        handler.postDelayed({ clampButtonToScreen() }, 100)
    }

    /** 隐藏悬浮球（唤起键盘时） */
    private fun hideButton() {
        removeView(buttonView)
        buttonView = null
    }

    /** 恢复悬浮球（关闭键盘后） */
    private fun showButton() {
        if (buttonView == null) {
            try {
                createButton()
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleButtonTouch(v: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                startX = btnParams?.x ?: 0
                startY = btnParams?.y ?: 0
                dragging = false
                longPressFired = false
                v.isPressed = true
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (!dragging && Math.hypot(dx.toDouble(), dy.toDouble()) > TOUCH_SLOP) {
                    dragging = true
                    handler.removeCallbacksAndMessages(null)
                }
                if (dragging) {
                    val p = btnParams ?: return true
                    val (sw, sh) = screenSize()
                    val size = (BUTTON_SIZE_DP * resources.displayMetrics.density).toInt()
                    // 悬浮球锁定在屏幕内，不允许拖出边界（横竖屏都用当前屏幕尺寸）
                    p.x = (startX + dx.toInt()).coerceIn(0, (sw - size).coerceAtLeast(0))
                    p.y = (startY + dy.toInt()).coerceIn(0, (sh - size).coerceAtLeast(0))
                    try {
                        wm.updateViewLayout(v, p)
                    } catch (_: Throwable) {
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                v.isPressed = false
                handler.removeCallbacksAndMessages(null)
                if (dragging) {
                    dragging = false
                    saveButtonPosition()
                    return true
                }
                if (longPressFired) {
                    longPressFired = false
                    return true
                }
                // 单击：切换悬浮键盘显示状态
                togglePanel()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                v.isPressed = false
                handler.removeCallbacksAndMessages(null)
                dragging = false
                longPressFired = false
                return true
            }
        }
        return true
    }

    /** 松手后停在当前位置：持久化绝对坐标 + 相对比例（供横竖屏切换还原） */
    private fun saveButtonPosition() {
        val p = btnParams ?: return
        val (sw, sh) = screenSize()
        val size = (BUTTON_SIZE_DP * resources.displayMetrics.density).toInt()
        val spanX = (sw - size).coerceAtLeast(1)
        val spanY = (sh - size).coerceAtLeast(1)
        prefs.edit()
            .putInt(KEY_BTN_X, p.x)
            .putInt(KEY_BTN_Y, p.y)
            .putFloat(KEY_BTN_RX, (p.x.toFloat() / spanX).coerceIn(0f, 1f))
            .putFloat(KEY_BTN_RY, (p.y.toFloat() / spanY).coerceIn(0f, 1f))
            .apply()
    }

    // ------------------------------------------------------------ 悬浮按键键盘

    private fun togglePanel() {
        try {
            if (panelView != null) {
                hidePanel()
            } else {
                // 唤起键盘时隐藏悬浮球，界面更干净
                hideButton()
                showPanel()
            }
        } catch (t: Throwable) {
            // 任何异常都不能让服务崩溃：重置面板状态，恢复悬浮球继续可用
            try {
                removeView(panelView)
            } catch (_: Throwable) {
            }
            panelView = null
            panelParams = null
            showButton()
            val cause = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            showHintOnce("键盘弹出失败：$cause")
        }
    }

    private fun showPanel() {
        if (panelView != null) return
        // 用带 AppTheme 的主题包装上下文 inflate，避免 Service 上下文主题缺失导致 InflateException
        val themed = android.view.ContextThemeWrapper(this, R.style.AppTheme)
        val panel = LayoutInflater.from(themed).inflate(R.layout.key_panel, null)

        // 键盘尺寸：宽度 dp（240–480）+ 高度缩放（70%–140%）
        val panelWdp = prefs.getInt("panel_width_dp", 360).coerceIn(240, 480)
        val scaleH = prefs.getFloat("panel_scale_h", 1.0f).coerceIn(0.7f, 1.4f)
        scalePanel(panel, scaleH)

        bindAllKeys(panel)
        applyPanelBackground(panel)

        panel.findViewById<View>(R.id.key_panel_close).setOnClickListener { hidePanel() }
        // 整个键盘根布局可拖动：按键是 clickable 子 View，会自行消费触摸事件，不影响拖动
        panel.setOnTouchListener { v, ev -> handlePanelTouch(v, ev) }

        val dm = resources.displayMetrics
        // 面板宽度：用户设定 dp（横竖屏一致），高度自适应
        val panelW = (panelWdp * dm.density).toInt()
        val params = windowParams(
            panelW,
            WindowManager.LayoutParams.WRAP_CONTENT
        )
        val savedX = prefs.getInt(KEY_PANEL_X, -1)
        if (savedX >= 0) {
            params.x = savedX
            params.y = prefs.getInt(KEY_PANEL_Y, 100)
        } else {
            // 首次弹出：置于悬浮球上方
            params.x = (btnParams?.x ?: 24)
            params.y = (btnParams?.y ?: 300) - (PANEL_ABOVE_OFFSET_DP * resources.displayMetrics.density).toInt()
        }
        wm.addView(panel, params)
        panelView = panel
        panelParams = params
        clampPanelToScreen()
    }

    /** 自定义键盘背景图：铺在键盘底层，叠半透明白色遮罩保证按键文字清晰，并按圆角裁切 */
    private fun applyPanelBackground(panel: View) {
        val path = prefs.getString("panel_bg_path", null) ?: return
        val bmp = try {
            if (java.io.File(path).exists()) BitmapFactory.decodeFile(path) else null
        } catch (t: Throwable) {
            null
        } ?: return

        val bd = BitmapDrawable(resources, bmp).apply {
            // 图片上传时已按键盘比例裁剪，这里填充铺满即可不变形
            gravity = Gravity.FILL
            setAntiAlias(true)
            setFilterBitmap(true)
        }
        // 黑色遮罩：键盘本身是深色底 + 白字，黑遮罩既能压暗图片又能保住文字对比度
        val alphaPercent = prefs.getInt("bg_scrim_alpha", 70).coerceIn(0, 100)
        val scrimColor = ((alphaPercent * 255 / 100) shl 24)
        val scrim = android.graphics.drawable.ColorDrawable(scrimColor)
        val layered = android.graphics.drawable.LayerDrawable(arrayOf(bd, scrim))
        panel.background = layered

        // 圆角裁切，避免图片直角破坏面板观感
        val radius = 12f * resources.displayMetrics.density
        panel.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        panel.clipToOutline = true
    }

    /** 递归缩放每行按键高度（宽度由 weight 自动等比），标题行 wrap_content 自动跟随 */
    private fun scalePanel(root: View, scale: Float) {
        fun walk(v: View) {
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            } else {
                val lp = v.layoutParams
                if (lp != null && lp.height > 0) {
                    lp.height = (lp.height * scale).toInt()
                    v.layoutParams = lp
                }
            }
        }
        walk(root)
    }

    /** 递归遍历整棵键盘视图树，绑定每个物理按键 */
    private fun bindAllKeys(root: View) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) bindAllKeys(root.getChildAt(i))
        }
        val tag = root.tag
        if (tag is String) {
            // 应用自定义键位覆盖
            val effective = KeyMapActivity.resolveOverride(prefs, tag.trim()) ?: tag.trim()
            val parts = effective.split(":")
            if (parts.size == 2) {
                val id = parts[1].toIntOrNull()
                if (id != null) {
                    if (parts[0] == "s") {
                        // 安卓系统键：单次触发
                        bindTapKey(root) { injectAndroid(id) }
                    } else {
                        // HID 字符键：按下保持，松手抬起该键（不影响其他已按的键）
                        bindHoldKey(root, id) {
                            var mod = 0
                            if (shiftActive) mod = mod or KeyInjector.MOD_LSHIFT
                            if (ctrlActive) mod = mod or KeyInjector.MOD_LCTRL
                            if (altActive) mod = mod or KeyInjector.MOD_LALT
                            injectHidDown(mod, id)
                        }
                    }
                }
            }
        }
        // 修饰键切换（左右两侧都可点）
        when (root.id) {
            R.id.key_shift, R.id.key_shift_r ->
                root.setOnClickListener { setModifiers(shift = !shiftActive) }
            R.id.key_ctrl, R.id.key_ctrl_r ->
                root.setOnClickListener { setModifiers(ctrl = !ctrlActive) }
            R.id.key_alt -> root.setOnClickListener { setModifiers(alt = !altActive) }
        }
    }

    /** 单次触发键（系统键） */
    private fun bindTapKey(view: View, fire: () -> Unit) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; fire(); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false; true
                }
                else -> false
            }
        }
    }

    /** 真实长按：按下保持，松手只抬起该键，其他按住的键不受影响 */
    private fun bindHoldKey(view: View, hidId: Int, down: () -> Unit) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    down()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    injectHidUpKey(hidId)
                    setModifiers(shift = false, ctrl = false, alt = false)
                    true
                }
                else -> false
            }
        }
    }

    /** 更新修饰键状态与高亮 */
    private fun setModifiers(
        shift: Boolean = shiftActive,
        ctrl: Boolean = ctrlActive,
        alt: Boolean = altActive
    ) {
        shiftActive = shift
        ctrlActive = ctrl
        altActive = alt
        panelView?.findViewById<View>(R.id.key_shift)?.isActivated = shift
        panelView?.findViewById<View>(R.id.key_shift_r)?.isActivated = shift
        panelView?.findViewById<View>(R.id.key_ctrl)?.isActivated = ctrl
        panelView?.findViewById<View>(R.id.key_ctrl_r)?.isActivated = ctrl
        panelView?.findViewById<View>(R.id.key_alt)?.isActivated = alt
        // 蓝牙模式下把修饰键状态立即同步给主机
        var mod = 0
        if (shift) mod = mod or KeyInjector.MOD_LSHIFT
        if (ctrl) mod = mod or KeyInjector.MOD_LCTRL
        if (alt) mod = mod or KeyInjector.MOD_LALT
        KeyInjector.notifyModifiers(mod)
    }

    private fun hidePanel() {
        val v = panelView
        val p = panelParams
        if (v != null) {
            removeView(v)
            if (p != null) {
                prefs.edit().putInt(KEY_PANEL_X, p.x).putInt(KEY_PANEL_Y, p.y).apply()
            }
        }
        panelView = null
        panelParams = null
        panelDragging = false
        // 关闭键盘后恢复悬浮球
        showButton()
    }

    private fun handlePanelTouch(v: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                startX = panelParams?.x ?: 0
                startY = panelParams?.y ?: 0
                panelDragging = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (panelDragging) {
                    val p = panelParams ?: return true
                    p.x = startX + (ev.rawX - downX).toInt()
                    p.y = startY + (ev.rawY - downY).toInt()
                    try {
                        wm.updateViewLayout(v, p)
                    } catch (_: Throwable) {
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                panelDragging = false
                return true
            }
        }
        return true
    }

    /** 面板位置越界修正（等待测量完成后执行） */
    private fun clampPanelToScreen() {
        val v = panelView ?: return
        val p = panelParams ?: return
        v.post {
            val dm = resources.displayMetrics
            val maxX = (dm.widthPixels - v.width).coerceAtLeast(0)
            val maxY = (dm.heightPixels - v.height).coerceAtLeast(0)
            p.x = p.x.coerceIn(0, maxX)
            p.y = p.y.coerceIn(0, maxY)
            try {
                wm.updateViewLayout(v, p)
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------ 按键注入

    private fun injectAndroid(keyCode: Int) {
        // 蓝牙模式：本机安卓系统键对另一端无意义，映射成等价的 HID 键
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            when (keyCode) {
                KeyInjector.KEY_BACK -> tapHid(0x29)                        // Esc
                KeyInjector.KEY_HOME -> tapModifier(KeyInjector.MOD_LGUI)   // Win / Cmd
                else -> showHintOnce("蓝牙模式下该键只对本机有效，已忽略")
            }
            return
        }
        if (!KeyInjector.isShizukuReady()) {
            showHintOnce(getString(R.string.hint_shizuku_not_ready)); return
        }
        KeyInjector.injectAndroid(keyCode)
    }

    /** 蓝牙模式下的「点一下」HID 键（按下 80ms 后抬起） */
    private fun tapHid(hid: Int, mod: Int = 0) {
        KeyInjector.injectHidDown(mod, hid)
        handler.postDelayed({ KeyInjector.injectHidUpKey(hid) }, 80L)
    }

    /** 蓝牙模式下的「点一下」修饰键（如 Win / Cmd：只置修饰位，不占按键槽） */
    private fun tapModifier(mod: Int) {
        KeyInjector.injectHidDown(mod, 0)
        handler.postDelayed({
            // 抬起后恢复用户当前切换的 Shift / Ctrl / Alt 状态
            var keep = 0
            if (shiftActive) keep = keep or KeyInjector.MOD_LSHIFT
            if (ctrlActive) keep = keep or KeyInjector.MOD_LCTRL
            if (altActive) keep = keep or KeyInjector.MOD_LALT
            KeyInjector.injectHidDown(keep, 0)
        }, 80L)
    }

    private fun injectHidDown(mod: Int, hid: Int) {
        if (!KeyInjector.isReadyForInput()) {
            showHintOnce(getString(R.string.hint_shizuku_not_ready)); return
        }
        KeyInjector.injectHidDown(mod, hid)
    }

    private fun injectHidUpKey(hid: Int) {
        if (!KeyInjector.isReadyForInput()) return
        KeyInjector.injectHidUpKey(hid)
    }

    private fun injectHidUp() {
        if (!KeyInjector.isReadyForInput()) return
        KeyInjector.injectHidUp()
    }

    private fun showHintOnce(msg: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastHintTime > 3000) {
            lastHintTime = now
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // ------------------------------------------------------------ 工具

    private fun windowParams(w: Int, h: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            w, h, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    private fun removeView(v: View?) {
        if (v == null) return
        try {
            wm.removeView(v)
        } catch (_: Throwable) {
        }
    }
}
