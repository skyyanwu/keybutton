/*
 * 作者：sky言午
 */

package com.lite.keybutton.mouse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import kotlin.math.hypot
import com.lite.keybutton.R
import com.lite.keybutton.ShizukuHelper
import com.lite.keybutton.MainActivity

/**
 * 悬浮服务（前台服务常驻）。
 *
 * 两个独立悬浮 View：
 *  - 悬浮球：点击唤出 / 收起鼠标触摸板；拖动可换位置；松手贴边记忆。
 *  - 鼠标触摸板：一块可拖动、可缩放区域的触控面，
 *    区域内拖动 = 移动系统光标，单击 = 左键，双击 = 右键，长按拖动 = 按住左键拖拽。
 *
 * 权限最小化：仅悬浮窗权限 + Shizuku 授权。
 */
class MousePadService : Service() {

    companion object {
        const val PREFS = "mousepad_prefs"
        const val ACTION_APPLY_SETTINGS = "com.lite.mousepad.APPLY_SETTINGS"
        const val ACTION_REFRESH_BALL = "com.lite.mousepad.REFRESH_BALL"

        const val KEY_BALL_X = "ball_x"
        const val KEY_BALL_Y = "ball_y"
        const val KEY_BALL_RX = "ball_rx"
        const val KEY_BALL_RY = "ball_ry"
        const val KEY_PAD_X = "pad_x"
        const val KEY_PAD_Y = "pad_y"
        const val KEY_PAD_W_DP = "pad_w_dp"
        const val KEY_PAD_H_DP = "pad_h_dp"
        const val KEY_MOVE_GAIN = "move_gain"
        const val KEY_BALL_EMOJI = "ball_emoji"
        const val KEY_BALL_ICON = "ball_icon_path"
        const val KEY_PAD_PENETRATE = "pad_penetrate"

        private const val NOTIFY_ID = 11
        private const val CHANNEL_ID = "mousepad_float_channel"

        private const val TOUCH_SLOP = 24f
        private const val BUTTON_SIZE_DP = 48

        const val DEFAULT_PAD_W = 280
        const val DEFAULT_PAD_H = 170
        const val MIN_PAD_W = 180
        const val MAX_PAD_W = 480
        const val MIN_PAD_H = 110
        const val MAX_PAD_H = 360

        @Volatile
        private var alive = false

        fun isRunning(): Boolean = alive

        fun start(ctx: Context) {
            val i = Intent(ctx, MousePadService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MousePadService::class.java))
        }
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    private var ballView: View? = null
    private var ballParams: WindowManager.LayoutParams? = null

    private var padView: View? = null
    private var padParams: WindowManager.LayoutParams? = null
    private var surface: TouchpadView? = null

    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private var longPressFired = false
    private var lastHintTime = 0L

    private val longPressRunnable = Runnable { longPressFired = true }

    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_REFRESH_BALL -> {
                    // 触摸板正显示时先不动球（关板时 showBall 会用新图标重建）
                    if (padView == null) {
                        hideBall()
                        showBall()
                    }
                }
                else -> applySettingsToVisiblePad()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startAsForeground()
        alive = true
        MouseInjector.AppCtx.app = applicationContext
        // 蓝牙模式下鼠标走 BLE HID，不需要预热本机 uhid 守护进程
        if (!com.lite.keybutton.bt.BtHidManager.enabled) MouseInjector.prewarm()
        createBall()
        registerRotationWatcher()
        try {
            val filter = IntentFilter(ACTION_APPLY_SETTINGS).apply { addAction(ACTION_REFRESH_BALL) }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(settingsReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(settingsReceiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(settingsReceiver)
        } catch (_: Throwable) {
        }
        try {
            val dmgr = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            dmgr.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
        handler.removeCallbacksAndMessages(null)
        surface?.cancelPending()
        removeView(ballView)
        removeView(padView)
        ballView = null
        padView = null
        surface = null
        MouseInjector.closeSession()
        alive = false
    }

    // ------------------------------------------------------------ 横竖屏适配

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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.postDelayed({ clampAllToScreen() }, 350)
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun clampAllToScreen() {
        clampBallToScreen()
        clampPadIfVisible()
    }

    private fun clampBallToScreen() {
        val v = ballView ?: return
        val p = ballParams ?: return
        val (sw, sh) = screenSize()
        val size = v.width.takeIf { it > 0 } ?: dp(BUTTON_SIZE_DP)
        val spanX = (sw - size).coerceAtLeast(0)
        val spanY = (sh - size).coerceAtLeast(0)

        val rx = prefs.getFloat(KEY_BALL_RX, -1f)
        val ry = prefs.getFloat(KEY_BALL_RY, -1f)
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
                prefs.edit().putInt(KEY_BALL_X, p.x).putInt(KEY_BALL_Y, p.y).apply()
            } catch (_: Throwable) {
            }
        }
    }

    private fun clampPadIfVisible() {
        val v = padView ?: return
        val p = padParams ?: return
        val (sw, sh) = screenSize()
        val w = v.width.takeIf { it > 0 } ?: dp(prefs.getInt(KEY_PAD_W_DP, DEFAULT_PAD_W))
        val h = v.height.takeIf { it > 0 } ?: dp(prefs.getInt(KEY_PAD_H_DP, DEFAULT_PAD_H))
        val nx = p.x.coerceIn(0, (sw - w).coerceAtLeast(0))
        val ny = p.y.coerceIn(0, (sh - h).coerceAtLeast(0))
        if (nx != p.x || ny != p.y) {
            p.x = nx
            p.y = ny
            try {
                wm.updateViewLayout(v, p)
                savePadPosition()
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
                "鼠标悬浮服务",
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
            .setSmallIcon(R.drawable.ic_stat_mouse)
            .setContentTitle(getString(R.string.mouse_notify_title))
            .setContentText(getString(R.string.mouse_notify_text))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        startForeground(NOTIFY_ID, notification)
    }

    // ------------------------------------------------------------ 悬浮球

    private fun createBall() {
        if (ballView != null) return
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
                text = ""
                background = BitmapDrawable(resources, bmp)
            } else {
                text = prefs.getString(KEY_BALL_EMOJI, "🖱") ?: "🖱"
                textSize = 20f
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF2962FF.toInt())
                }
            }
            alpha = 0.92f
        }
        val sizePx = dp(BUTTON_SIZE_DP)
        val params = windowParams(sizePx, sizePx)
        params.x = prefs.getInt(KEY_BALL_X, dp(16))
        params.y = prefs.getInt(KEY_BALL_Y, dp(380))
        tv.setOnTouchListener { v, ev -> handleBallTouch(v, ev) }
        try {
            wm.addView(tv, params)
        } catch (t: Throwable) {
            showHint("悬浮球创建失败：${t.javaClass.simpleName}")
            return
        }
        ballView = tv
        ballParams = params
        handler.postDelayed({ clampBallToScreen() }, 100)
    }

    private fun hideBall() {
        removeView(ballView)
        ballView = null
    }

    private fun showBall() {
        if (ballView == null) {
            try {
                createBall()
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleBallTouch(v: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                startX = ballParams?.x ?: 0
                startY = ballParams?.y ?: 0
                dragging = false
                longPressFired = false
                v.isPressed = true
                handler.removeCallbacks(longPressRunnable)
                handler.postDelayed(longPressRunnable, 400L)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > TOUCH_SLOP) {
                    dragging = true
                    handler.removeCallbacks(longPressRunnable)
                }
                if (dragging) {
                    val p = ballParams ?: return true
                    val (sw, sh) = screenSize()
                    val size = dp(BUTTON_SIZE_DP)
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
                handler.removeCallbacks(longPressRunnable)
                if (dragging) {
                    dragging = false
                    saveBallPosition()
                    return true
                }
                if (longPressFired) {
                    longPressFired = false
                    return true
                }
                togglePad()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                v.isPressed = false
                handler.removeCallbacks(longPressRunnable)
                dragging = false
                longPressFired = false
                return true
            }
        }
        return true
    }

    private fun saveBallPosition() {
        val p = ballParams ?: return
        val (sw, sh) = screenSize()
        val size = dp(BUTTON_SIZE_DP)
        val spanX = (sw - size).coerceAtLeast(1)
        val spanY = (sh - size).coerceAtLeast(1)
        prefs.edit()
            .putInt(KEY_BALL_X, p.x)
            .putInt(KEY_BALL_Y, p.y)
            .putFloat(KEY_BALL_RX, (p.x.toFloat() / spanX).coerceIn(0f, 1f))
            .putFloat(KEY_BALL_RY, (p.y.toFloat() / spanY).coerceIn(0f, 1f))
            .apply()
    }

    // ------------------------------------------------------------ 触摸板

    private fun togglePad() {
        try {
            if (padView != null) hidePad() else {
                hideBall()
                showPad()
            }
        } catch (t: Throwable) {
            try {
                removeView(padView)
            } catch (_: Throwable) {
            }
            padView = null
            padParams = null
            surface = null
            showBall()
            showHint("触摸板弹出失败：${t.javaClass.simpleName}")
        }
    }

    private fun showPad() {
        if (padView != null) return
        val themed = android.view.ContextThemeWrapper(this, R.style.AppTheme)
        val pad = LayoutInflater.from(themed).inflate(R.layout.mouse_pad, null)

        val surfaceView = pad.findViewById<TouchpadView>(R.id.pad_surface)
        // 指针落在面板上时仍显示系统箭头，避免被解析成空图标而“看不见”
        surfaceView.pointerIcon =
            android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_ARROW)
        surface = surfaceView
        bindPadGestures(surfaceView)

        pad.findViewById<View>(R.id.pad_close).setOnClickListener { hidePad() }
        // 顶部把手：按住拖动可移动整块触摸板的位置
        val handle = pad.findViewById<View>(R.id.pad_handle)
        handle.setOnTouchListener { v, ev -> handlePadDrag(v, ev) }

        val w = dp(prefs.getInt(KEY_PAD_W_DP, DEFAULT_PAD_W).coerceIn(MIN_PAD_W, MAX_PAD_W))
        val h = dp(prefs.getInt(KEY_PAD_H_DP, DEFAULT_PAD_H).coerceIn(MIN_PAD_H, MAX_PAD_H))
        val params = windowParams(w, h)
        if (prefs.getBoolean(KEY_PAD_PENETRATE, false)) {
            // 诊断/穿透模式：窗口不接收任何输入，鼠标点击与滚轮可直达下层应用
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        val savedY = prefs.getInt(KEY_PAD_Y, -1)
        if (savedY >= 0) {
            params.x = prefs.getInt(KEY_PAD_X, 0)
            params.y = savedY
        } else {
            val (sw, sh) = screenSize()
            params.x = ((sw - w) / 2).coerceAtLeast(0)
            params.y = (sh - h - dp(180)).coerceAtLeast(dp(40))
        }

        try {
            wm.addView(pad, params)
        } catch (t: Throwable) {
            surface = null
            throw t
        }
        padView = pad
        padParams = params
        handler.post { clampPadToScreen() }
    }

    private fun bindPadGestures(view: TouchpadView) {
        view.moveGain = prefs.getFloat(KEY_MOVE_GAIN, 2.0f)
        view.onMove = { dx, dy ->
            if (ready()) MouseInjector.move(dx, dy)
        }
        view.onClickLeft = {
            if (ready()) MouseInjector.click(MouseInjector.BTN_LEFT)
        }
        view.onClickRight = {
            if (ready()) MouseInjector.click(MouseInjector.BTN_RIGHT)
        }
        view.onLeftDown = {
            if (ready()) MouseInjector.press(MouseInjector.BTN_LEFT)
        }
        view.onLeftUp = {
            if (ready()) MouseInjector.release()
        }
        view.onWheel = { delta ->
            if (ready()) MouseInjector.wheel(delta)
        }
    }

    private fun ready(): Boolean {
        // 蓝牙模式下鼠标报告走 BLE HID，不需要 Shizuku
        if (com.lite.keybutton.bt.BtHidManager.enabled) return true
        if (!ShizukuHelper.isAlive() || !ShizukuHelper.hasPermission()) {
            showHint(getString(R.string.hint_shizuku_not_ready))
            return false
        }
        // 惰性预热：首次手势不会丢，指令由注入器内部排队建连
        if (!MouseInjector.isReady()) MouseInjector.prewarm()
        return true
    }

    /** 顶部把手拖动：整块触摸板移动，松手记忆位置 */
    private fun handlePadDrag(v: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                startX = padParams?.x ?: 0
                startY = padParams?.y ?: 0
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val p = padParams ?: return true
                val (sw, sh) = screenSize()
                val w = padView?.width?.takeIf { it > 0 } ?: p.width
                val h = padView?.height?.takeIf { it > 0 } ?: p.height
                p.x = (startX + (ev.rawX - downX).toInt())
                    .coerceIn(0, (sw - w).coerceAtLeast(0))
                p.y = (startY + (ev.rawY - downY).toInt())
                    .coerceIn(0, (sh - h).coerceAtLeast(0))
                try {
                    val root = padView
                    if (root != null) wm.updateViewLayout(root, p)
                } catch (_: Throwable) {
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                savePadPosition()
                return true
            }
        }
        return false
    }

    private fun savePadPosition() {
        val p = padParams ?: return
        prefs.edit().putInt(KEY_PAD_X, p.x).putInt(KEY_PAD_Y, p.y).apply()
    }

    /** 设置页改动尺寸/速度后，无需重启服务即可生效 */
    private fun applySettingsToVisiblePad() {
        val pad = padView ?: return
        val p = padParams ?: return
        surface?.moveGain = prefs.getFloat(KEY_MOVE_GAIN, 2.0f)
        p.width = dp(prefs.getInt(KEY_PAD_W_DP, DEFAULT_PAD_W).coerceIn(MIN_PAD_W, MAX_PAD_W))
        p.height = dp(prefs.getInt(KEY_PAD_H_DP, DEFAULT_PAD_H).coerceIn(MIN_PAD_H, MAX_PAD_H))
        // 穿透开关即时生效
        p.flags = if (prefs.getBoolean(KEY_PAD_PENETRATE, false)) {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        try {
            wm.updateViewLayout(pad, p)
            handler.post { clampPadToScreen() }
            showHint("触摸板尺寸已更新")
        } catch (_: Throwable) {
        }
    }

    private fun hidePad() {
        surface?.cancelPending()
        val v = padView
        if (v != null) {
            savePadPosition()
            removeView(v)
        }
        padView = null
        padParams = null
        surface = null
        showBall()
    }

    private fun clampPadToScreen() {
        val v = padView ?: return
        val p = padParams ?: return
        val (sw, sh) = screenSize()
        val maxX = (sw - v.width).coerceAtLeast(0)
        val maxY = (sh - v.height).coerceAtLeast(0)
        p.x = p.x.coerceIn(0, maxX)
        p.y = p.y.coerceIn(0, maxY)
        try {
            wm.updateViewLayout(v, p)
            savePadPosition()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ 工具

    private fun windowParams(w: Int, h: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        // NOT_TOUCH_MODAL：窗口外的触摸照常下发给下面的应用，不独占整屏
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        return WindowManager.LayoutParams(
            w, h, type, flags, PixelFormat.TRANSLUCENT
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

    private fun showHint(msg: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastHintTime > 3000) {
            lastHintTime = now
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
