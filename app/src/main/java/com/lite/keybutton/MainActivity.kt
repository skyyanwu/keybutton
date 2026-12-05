/*
 * 作者：sky言午
 */

package com.lite.keybutton

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku
import com.lite.keybutton.bt.BtHidManager
import com.lite.keybutton.mouse.MousePadService as MS

/**
 * 主界面：分步权限引导。
 * 步骤① 开启悬浮窗权限 → 步骤② 激活并授权 Shizuku → 步骤③ 启动悬浮按钮。
 * 每次回到前台自动刷新各状态。
 */
class MainActivity : Activity() {

    private companion object {
        const val REQ_PICK_ICON = 1001
        const val REQ_PICK_BG = 1002
        const val REQ_PICK_MOUSE_ICON = 1003
        const val REQ_BT_PERM = 1004
        /** 悬浮球图片目标尺寸（dp），与悬浮球 48dp 留出余量保证清晰 */
        const val BUTTON_ICON_PX = 48
        /** 鼠标模块独立 prefs（与 MousePadService 共用同一个文件） */
        const val MOUSE_PREFS = "mousepad_prefs"
    }

    private lateinit var overlayStatus: TextView
    private lateinit var overlayBtn: Button
    private lateinit var shizukuStatus: TextView
    private lateinit var shizukuGrantBtn: Button
    private lateinit var shizukuHowBtn: Button
    private lateinit var shizukuSteps: View
    private lateinit var shizukuRecheckBtn: Button
    private lateinit var serviceStatus: TextView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button

    private val permListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuHelper.REQ_PERMISSION) {
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        getString(R.string.shizuku_granted)
                    } else {
                        getString(R.string.shizuku_denied)
                    },
                    Toast.LENGTH_SHORT
                ).show()
                refresh()
            }
        }
    }

    /** Binder 异步到达后自动刷新（避免应用启动瞬间误判未运行） */
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refresh() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KeyInjector.AppCtx.app = applicationContext
        setContentView(R.layout.activity_main)

        overlayStatus = findViewById(R.id.overlay_status)
        overlayBtn = findViewById(R.id.overlay_btn)
        shizukuStatus = findViewById(R.id.shizuku_status)
        shizukuGrantBtn = findViewById(R.id.shizuku_grant_btn)
        shizukuHowBtn = findViewById(R.id.shizuku_how_btn)
        shizukuSteps = findViewById(R.id.shizuku_steps)
        shizukuRecheckBtn = findViewById(R.id.shizuku_recheck_btn)
        serviceStatus = findViewById(R.id.service_status)
        startBtn = findViewById(R.id.start_btn)
        stopBtn = findViewById(R.id.stop_btn)
        setupIconPicker(findViewById(R.id.icon_row))

        findViewById<Button>(R.id.upload_icon_btn).setOnClickListener {
            val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            try {
                startActivityForResult(Intent.createChooser(i, "选择悬浮球图片"), REQ_PICK_ICON)
            } catch (t: Throwable) {
                toast("没有可用的图片选择器")
            }
        }

        findViewById<Button>(R.id.upload_bg_btn).setOnClickListener {
            val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            try {
                startActivityForResult(Intent.createChooser(i, "选择键盘背景图"), REQ_PICK_BG)
            } catch (t: Throwable) {
                toast("没有可用的图片选择器")
            }
        }

        findViewById<Button>(R.id.clear_bg_btn).setOnClickListener {
            getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
                .edit().remove("panel_bg_path").apply()
            java.io.File(filesDir, "panel_bg.png").delete()
            toast("已恢复默认背景")
            restartServiceIfRunning()
        }
        setupBgScrim()

        overlayBtn.setOnClickListener { grantOverlay() }
        shizukuGrantBtn.setOnClickListener {
            val ok = ShizukuHelper.requestPermission()
            if (!ok) {
                toast(getString(R.string.shizuku_grant_failed))
            }
        }
        shizukuHowBtn.setOnClickListener {
            shizukuSteps.visibility =
                if (shizukuSteps.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        shizukuRecheckBtn.setOnClickListener { refresh() }
        startBtn.setOnClickListener { startFloatService() }
        stopBtn.setOnClickListener {
            FloatService.stop(this)
            // 无论服务是否存活，都把运行标记复位，避免崩溃后状态卡死
            getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
                .edit().putBoolean("service_running", false).apply()
            toast(getString(R.string.service_stopped))
            // 立即乐观切换按钮状态，稍后按真实状态校准
            startBtn.isEnabled = true
            stopBtn.isEnabled = false
            serviceStatus.text = getString(R.string.service_stopped)
            handler.postDelayed({ refresh() }, 400)
        }
        findViewById<Button>(R.id.open_keymap_btn).setOnClickListener {
            startActivity(android.content.Intent(this, KeyMapActivity::class.java))
        }
        findViewById<Button>(R.id.reset_keymap_btn).setOnClickListener {
            val prefs = getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
            val ed = prefs.edit()
            prefs.all.keys.filter { it.startsWith("keymap_") }.forEach { ed.remove(it) }
            ed.apply()
            toast("已恢复默认键位")
        }
        setupPanelScale()
        setupMouseCard()
        setupBtCard()
    }

    // ------------------------------------------------------------ 蓝牙模式

    /** 蓝牙模式：本机作为 BLE HID 键鼠外设，供另一台设备使用 */
    private fun setupBtCard() {
        val startBtn = findViewById<Button>(R.id.bt_start_btn)
        val stopBtn = findViewById<Button>(R.id.bt_stop_btn)

        startBtn.setOnClickListener {
            when {
                !hasBtPermissions() -> {
                    requestBtPermissions()
                }
                !isBtEnabled() -> {
                    toast(getString(R.string.bt_need_bluetooth))
                    openBtSettings()
                }
                else -> {
                    // 交给常驻前台服务承载，切后台也不会断
                    com.lite.keybutton.bt.BtHidService.start(this)
                    handler.postDelayed({
                        if (BtHidManager.enabled) {
                            toast(getString(R.string.bt_started, BtHidManager.deviceName))
                        } else {
                            toast(BtHidManager.status)
                        }
                        refreshBtState()
                    }, 300L)
                }
            }
        }

        stopBtn.setOnClickListener {
            com.lite.keybutton.bt.BtHidService.stop(this)
            BtHidManager.stop()
            toast("蓝牙模式已关闭")
            refreshBtState()
        }
    }

    private fun refreshBtState() {
        val running = BtHidManager.enabled
        findViewById<TextView>(R.id.bt_status).text = when {
            !running -> getString(R.string.bt_status_off)
            !isBtEnabled() -> "手机蓝牙已关闭，蓝牙键鼠已中断（请重新打开蓝牙后再点开启）"
            else -> BtHidManager.status
        }
        findViewById<Button>(R.id.bt_start_btn).isEnabled = !running
        findViewById<Button>(R.id.bt_stop_btn).isEnabled = running
        handler.removeCallbacks(btPollRunnable)
        if (running) handler.postDelayed(btPollRunnable, 1500L)
    }

    private fun hasBtPermissions(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun requestBtPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.BLUETOOTH_CONNECT,
                    android.Manifest.permission.BLUETOOTH_ADVERTISE
                ),
                REQ_BT_PERM
            )
        }
    }

    private fun isBtEnabled(): Boolean = try {
        val mgr = getSystemService(android.content.Context.BLUETOOTH_SERVICE)
            as? android.bluetooth.BluetoothManager
        mgr?.adapter?.isEnabled == true
    } catch (_: Throwable) {
        false
    }

    private fun openBtSettings() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (_: Throwable) {
            toast("请手动打开系统蓝牙")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT_PERM) {
            if (grantResults.isNotEmpty() &&
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            ) {
                refreshBtState()
            } else {
                toast(getString(R.string.bt_perm_denied))
            }
        }
    }

    /** 键盘尺寸：宽度 240–480dp + 高度缩放 70%–140%，保存并热重启悬浮服务 */
    private fun setupPanelScale() {
        val widthBar = findViewById<android.widget.SeekBar>(R.id.panel_width_bar)
        val widthLabel = findViewById<TextView>(R.id.panel_width_label)
        val heightBar = findViewById<android.widget.SeekBar>(R.id.panel_height_bar)
        val heightLabel = findViewById<TextView>(R.id.panel_height_label)
        val prefs = getSharedPreferences("keybutton_prefs", MODE_PRIVATE)

        val savedW = prefs.getInt("panel_width_dp", 360)
        widthBar.progress = ((savedW - 240) / 10).coerceIn(0, 24)
        widthLabel.text = "${savedW}dp"

        val savedH = prefs.getFloat("panel_scale_h", 1.0f)
        heightBar.progress = ((savedH - 0.7f) / 0.7f * 40).toInt().coerceIn(0, 40)
        heightLabel.text = "${(savedH * 100).toInt()}%"

        fun restartIfRunning() {
            if (prefs.getBoolean("service_running", false)) {
                FloatService.stop(this@MainActivity)
                handler.postDelayed({
                    if (Settings.canDrawOverlays(this@MainActivity)) {
                        FloatService.start(this@MainActivity)
                    }
                }, 200)
            }
        }

        widthBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                val w = 240 + progress * 10
                widthLabel.text = "${w}dp"
                if (fromUser) prefs.edit().putInt("panel_width_dp", w).apply()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) { restartIfRunning() }
        })

        heightBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                val h = 0.7f + progress / 40f * 0.7f
                heightLabel.text = "${(h * 100).toInt()}%"
                if (fromUser) prefs.edit().putFloat("panel_scale_h", h).apply()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) { restartIfRunning() }
        })

        findViewById<Button>(R.id.reset_panel_size_btn).setOnClickListener {
            prefs.edit()
                .putInt("panel_width_dp", 360)
                .putFloat("panel_scale_h", 1.0f)
                .apply()
            widthBar.progress = 12
            heightBar.progress = 20
            widthLabel.text = "360dp"
            heightLabel.text = "100%"
            toast("已恢复默认尺寸")
            restartIfRunning()
        }
    }

    override fun onStart() {
        super.onStart()
        ShizukuHelper.addPermissionResultListener(permListener)
        try {
            // sticky：注册时若 Binder 已到达会立即回调
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        } catch (_: Throwable) {
        }
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(btPollRunnable)
        ShizukuHelper.removePermissionResultListener(permListener)
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
        } catch (_: Throwable) {
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        // ① 悬浮窗权限
        val hasOverlay = Settings.canDrawOverlays(this)
        overlayStatus.text = getString(
            if (hasOverlay) R.string.overlay_granted else R.string.overlay_missing
        )
        overlayBtn.isEnabled = !hasOverlay

        // ② Shizuku 状态：未安装 / 已安装但未连接 / 已连接未授权 / 就绪
        val installed = ShizukuHelper.isShizukuInstalled(this)
        val alive = ShizukuHelper.isAlive()
        val perm = ShizukuHelper.hasPermission()
        shizukuStatus.text = when {
            !installed -> getString(R.string.shizuku_not_installed)
            !alive -> getString(R.string.shizuku_not_connected)
            !perm -> getString(R.string.shizuku_not_granted)
            else -> getString(R.string.shizuku_ready)
        }
        // requestPermission 走 Shizuku 授权页，不依赖已建立的 Binder，
        // 因此只要 Shizuku 已安装且未就绪就允许发起授权
        shizukuGrantBtn.isEnabled = installed && !(alive && perm)
        shizukuHowBtn.visibility = if (!installed) View.VISIBLE else View.GONE

        // ③ 悬浮按钮服务（用服务内实时标志，避免异步启动期状态误判）
        val running = FloatService.isRunning()
        serviceStatus.text = getString(
            if (running) R.string.service_running else R.string.service_stopped
        )
        startBtn.isEnabled = !running
        stopBtn.isEnabled = running

        // ③-B 鼠标悬浮窗（独立服务、独立开关）
        refreshMouseState()

        // ③-C 蓝牙模式
        refreshBtState()
    }

    /** 鼠标悬浮窗开关：独立前台服务，与键盘互不影响 */
    private fun setupMouseCard() {
        val startBtn = findViewById<Button>(R.id.mouse_start_btn)
        val stopBtn = findViewById<Button>(R.id.mouse_stop_btn)

        startBtn.setOnClickListener {
            when {
                !Settings.canDrawOverlays(this) -> toast(getString(R.string.hint_overlay_first))
                !BtHidManager.enabled && !ShizukuHelper.isAlive() ->
                    toast(getString(R.string.hint_shizuku_first))
                !BtHidManager.enabled && !ShizukuHelper.hasPermission() ->
                    toast(getString(R.string.hint_shizuku_grant))
                else -> {
                    com.lite.keybutton.mouse.MousePadService.start(this)
                    toast(getString(R.string.mouse_started))
                    startBtn.isEnabled = false
                    stopBtn.isEnabled = true
                    findViewById<TextView>(R.id.mouse_status)
                        .setText(R.string.mouse_service_running)
                    handler.postDelayed({ refreshMouseState() }, 400)
                }
            }
        }

        setupMouseIconPicker(findViewById(R.id.mouse_icon_row))
        findViewById<Button>(R.id.mouse_upload_icon_btn).setOnClickListener { pickMouseIcon() }
        setupMousePadSize()

        stopBtn.setOnClickListener {
            com.lite.keybutton.mouse.MousePadService.stop(this)
            toast(getString(R.string.mouse_stopped))
            startBtn.isEnabled = true
            stopBtn.isEnabled = false
            findViewById<TextView>(R.id.mouse_status)
                .setText(R.string.mouse_service_stopped)
            handler.postDelayed({ refreshMouseState() }, 400)
        }
    }

    /** 鼠标悬浮球图标：预设 emoji，选中即保存并热更新悬浮球 */
    private fun setupMouseIconPicker(row: android.widget.LinearLayout) {
        row.removeAllViews()
        val icons = listOf("🖱", "◉", "✛", "☰", "⌖", "↖")
        val prefs = getSharedPreferences(MOUSE_PREFS, MODE_PRIVATE)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        for (icon in icons) {
            val tv = TextView(this).apply {
                text = icon
                textSize = 18f
                gravity = android.view.Gravity.CENTER
                setTextColor(android.graphics.Color.WHITE)
                val size = dp(44)
                layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = dp(10)
                }
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(
                        if (prefs.getString(MS.KEY_BALL_EMOJI, "🖱") == icon &&
                            prefs.getString(MS.KEY_BALL_ICON, null) == null
                        ) 0xFF2962FF.toInt() else 0xFF8A93A6.toInt()
                    )
                }
                setOnClickListener {
                    prefs.edit()
                        .putString(MS.KEY_BALL_EMOJI, icon)
                        .remove(MS.KEY_BALL_ICON)
                        .apply()
                    toast("鼠标悬浮球图标已切换为 $icon")
                    setupMouseIconPicker(row)
                    refreshMouseBall()
                }
            }
            row.addView(tv)
        }
    }

    private fun pickMouseIcon() {
        val i = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        try {
            startActivityForResult(Intent.createChooser(i, "选择鼠标悬浮球图片"), REQ_PICK_MOUSE_ICON)
        } catch (t: Throwable) {
            toast("没有可用的图片选择器")
        }
    }

    /** 触摸板尺寸：宽度 180–480dp、高度 110–360dp，松手即时生效（服务在跑也无需重启） */
    private fun setupMousePadSize() {
        val prefs = getSharedPreferences(MOUSE_PREFS, MODE_PRIVATE)
        val widthBar = findViewById<SeekBar>(R.id.mouse_pad_width_bar)
        val heightBar = findViewById<SeekBar>(R.id.mouse_pad_height_bar)
        val wLabel = findViewById<TextView>(R.id.mouse_pad_width_label)
        val hLabel = findViewById<TextView>(R.id.mouse_pad_height_label)

        val savedW = prefs.getInt(MS.KEY_PAD_W_DP, MS.DEFAULT_PAD_W)
            .coerceIn(MS.MIN_PAD_W, MS.MAX_PAD_W)
        widthBar.max = (MS.MAX_PAD_W - MS.MIN_PAD_W) / 10
        widthBar.progress = (savedW - MS.MIN_PAD_W) / 10
        wLabel.text = "${savedW}dp"

        val savedH = prefs.getInt(MS.KEY_PAD_H_DP, MS.DEFAULT_PAD_H)
            .coerceIn(MS.MIN_PAD_H, MS.MAX_PAD_H)
        heightBar.max = (MS.MAX_PAD_H - MS.MIN_PAD_H) / 10
        heightBar.progress = (savedH - MS.MIN_PAD_H) / 10
        hLabel.text = "${savedH}dp"

        widthBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val w = MS.MIN_PAD_W + progress * 10
                wLabel.text = "${w}dp"
                if (fromUser) prefs.edit().putInt(MS.KEY_PAD_W_DP, w).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                applyMouseSettings()
            }
        })

        heightBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val h = MS.MIN_PAD_H + progress * 10
                hLabel.text = "${h}dp"
                if (fromUser) prefs.edit().putInt(MS.KEY_PAD_H_DP, h).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                applyMouseSettings()
            }
        })

        findViewById<Button>(R.id.mouse_pad_reset_btn).setOnClickListener {
            prefs.edit()
                .putInt(MS.KEY_PAD_W_DP, MS.DEFAULT_PAD_W)
                .putInt(MS.KEY_PAD_H_DP, MS.DEFAULT_PAD_H)
                .remove(MS.KEY_PAD_X)
                .remove(MS.KEY_PAD_Y)
                .apply()
            widthBar.progress = (MS.DEFAULT_PAD_W - MS.MIN_PAD_W) / 10
            heightBar.progress = (MS.DEFAULT_PAD_H - MS.MIN_PAD_H) / 10
            wLabel.text = "${MS.DEFAULT_PAD_W}dp"
            hLabel.text = "${MS.DEFAULT_PAD_H}dp"
            applyMouseSettings()
            toast("触摸板尺寸已恢复默认（${MS.DEFAULT_PAD_W}×${MS.DEFAULT_PAD_H}dp）")
        }
    }

    /** 尺寸变更广播：服务在线时立刻改窗口大小，没在线就只落 prefs */
    private fun applyMouseSettings() {
        if (!com.lite.keybutton.mouse.MousePadService.isRunning()) {
            toast("尺寸已保存，启动鼠标悬浮球后生效")
            return
        }
        sendBroadcast(Intent(MS.ACTION_APPLY_SETTINGS).setPackage(packageName))
        toast("触摸板尺寸已更新")
    }

    /** 图标变更：让服务重建悬浮球（不用重启服务） */
    private fun refreshMouseBall() {
        if (com.lite.keybutton.mouse.MousePadService.isRunning()) {
            sendBroadcast(Intent(MS.ACTION_REFRESH_BALL).setPackage(packageName))
        }
    }

    /** 上传的图片 → 圆形裁剪 → 存私有目录 → 通知服务重建悬浮球 */
    private fun saveMouseBallIcon(uri: Uri) {
        try {
            val dm = resources.displayMetrics.density
            val target = (BUTTON_ICON_PX * dm).toInt().coerceAtLeast(96)
            val src = decodeSampled(uri, target)
            if (src == null) {
                toast("图片读取失败")
                return
            }
            val cropped = circleCrop(src, target)
            val f = java.io.File(filesDir, "mouse_ball_icon.png")
            java.io.FileOutputStream(f).use {
                cropped.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            getSharedPreferences(MOUSE_PREFS, MODE_PRIVATE).edit()
                .putString(MS.KEY_BALL_ICON, f.absolutePath)
                .apply()
            toast("鼠标悬浮球图片已更新")
            setupMouseIconPicker(findViewById(R.id.mouse_icon_row))
            refreshMouseBall()
        } catch (t: Throwable) {
            toast("图片设置失败：${t.javaClass.simpleName}")
        }
    }

    private fun refreshMouseState() {
        val running = com.lite.keybutton.mouse.MousePadService.isRunning()
        findViewById<TextView>(R.id.mouse_status).setText(
            if (running) R.string.mouse_service_running else R.string.mouse_service_stopped
        )
        findViewById<Button>(R.id.mouse_start_btn).isEnabled = !running
        findViewById<Button>(R.id.mouse_stop_btn).isEnabled = running
    }

    private fun grantOverlay() {
        try {
            val i = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                R.string.overlay_manual_hint,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startFloatService() {
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.hint_overlay_first))
            return
        }
        // 蓝牙模式下输入走 BLE HID，不再需要 Shizuku
        if (!BtHidManager.enabled) {
            if (!ShizukuHelper.isAlive()) {
                toast(getString(R.string.hint_shizuku_first))
                return
            }
            if (!ShizukuHelper.hasPermission()) {
                toast(getString(R.string.hint_shizuku_grant))
                return
            }
        }
        FloatService.start(this)
        // 服务是异步创建的：立即乐观切到「运行中」，让停止按钮马上可点
        getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
            .edit().putBoolean("service_running", true).apply()
        startBtn.isEnabled = false
        stopBtn.isEnabled = true
        serviceStatus.text = getString(R.string.service_running)
        toast(getString(R.string.service_started))
        // 稍后再按真实服务状态校准一次
        handler.postDelayed({ refresh() }, 400)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 悬浮球图标选择：一组预设 emoji，选中即保存并热更新 */
    private fun setupIconPicker(row: android.widget.LinearLayout) {
        val icons = listOf("⚡", "⌨", "📱", "🔊", "🔒", "☰")
        val prefs = getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        for (icon in icons) {
            val tv = TextView(this).apply {
                text = icon
                textSize = 18f
                gravity = android.view.Gravity.CENTER
                setTextColor(android.graphics.Color.WHITE)
                val size = dp(44)
                layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = dp(10)
                }
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(if (prefs.getString("ball_emoji", "⚡") == icon)
                        0xFF2962FF.toInt() else 0xFF8A93A6.toInt())
                }
                setOnClickListener {
                    prefs.edit().putString("ball_emoji", icon)
                        .remove("ball_icon_path") // 选 emoji 即放弃自定义图片
                        .apply()
                    toast("悬浮图标已切换为 $icon")
                    setupIconPicker(row) // 刷新高亮
                    restartServiceIfRunning()
                }
            }
            row.addView(tv)
        }
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 蓝牙模式开启时轮询连接状态，让「等待连接 / 已连接」实时更新 */
    private val btPollRunnable = object : Runnable {
        override fun run() {
            val v = findViewById<TextView>(R.id.bt_status) ?: return
            v.text = if (BtHidManager.enabled) BtHidManager.status
            else getString(R.string.bt_status_off)
            if (BtHidManager.enabled) handler.postDelayed(this, 1500L)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_ICON && resultCode == RESULT_OK) {
            data?.data?.let { saveBallIcon(it) }
        }
        if (requestCode == REQ_PICK_BG && resultCode == RESULT_OK) {
            data?.data?.let { savePanelBackground(it) }
        }
        if (requestCode == REQ_PICK_MOUSE_ICON && resultCode == RESULT_OK) {
            data?.data?.let { saveMouseBallIcon(it) }
        }
    }

    /** 键盘背景：按当前键盘面板比例中心裁剪，压缩后保存到私有目录 */
    private fun savePanelBackground(uri: Uri) {
        try {
            val prefs = getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
            val widthDp = prefs.getInt("panel_width_dp", 360).toFloat()
            val scaleH = prefs.getFloat("panel_scale_h", 1.0f)
            // 面板高度估算：标题 26dp + (功能26+数字38+字母三行114+底34+边距14)*scale + 内边距 12
            val heightDp = 26f + (226f * scaleH) + 12f
            val ratio = widthDp / heightDp.coerceAtLeast(120f)

            val src = decodeSampled(uri, 1280) ?: run {
                toast("图片读取失败")
                return
            }
            val cropped = cropCenter(src, ratio, 1280)
            val f = java.io.File(filesDir, "panel_bg.png")
            java.io.FileOutputStream(f).use {
                cropped.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it)
            }
            prefs.edit().putString("panel_bg_path", f.absolutePath).apply()
            toast("键盘背景已更新")
            restartServiceIfRunning()
        } catch (t: Throwable) {
            toast("背景设置失败：${t.javaClass.simpleName}")
        }
    }

    /** 按宽高比中心裁剪，并把长边限制在 maxSide 内 */
    private fun cropCenter(src: android.graphics.Bitmap, ratio: Float, maxSide: Int): android.graphics.Bitmap {
        val w = src.width
        val h = src.height
        val targetH: Int
        val targetW: Int
        if (w.toFloat() / h > ratio) {
            // 图更宽：以高度为准
            targetH = h
            targetW = (h * ratio).toInt().coerceAtMost(w)
        } else {
            targetW = w
            targetH = (w / ratio).toInt().coerceAtMost(h)
        }
        val x = ((w - targetW) / 2).coerceAtLeast(0)
        val y = ((h - targetH) / 2).coerceAtLeast(0)
        val piece = android.graphics.Bitmap.createBitmap(src, x, y, targetW, targetH)
        val longest = maxOf(targetW, targetH)
        return if (longest > maxSide) {
            val s = maxSide.toFloat() / longest
            android.graphics.Bitmap.createScaledBitmap(
                piece, (targetW * s).toInt(), (targetH * s).toInt(), true
            )
        } else {
            piece
        }
    }

    /** 读取所选图片 → 缩放 → 圆形裁剪 → 存到应用私有目录，重启服务生效 */
    private fun saveBallIcon(uri: Uri) {
        try {
            val dm = resources.displayMetrics.density
            val target = (BUTTON_ICON_PX * dm).toInt().coerceAtLeast(96)
            val src = decodeSampled(uri, target)
            if (src == null) {
                toast("图片读取失败")
                return
            }
            val cropped = circleCrop(src, target)
            val f = java.io.File(filesDir, "ball_icon.png")
            java.io.FileOutputStream(f).use {
                cropped.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
                .edit().putString("ball_icon_path", f.absolutePath).apply()
            toast("悬浮球图片已更新")
            restartServiceIfRunning()
        } catch (t: Throwable) {
            toast("图片设置失败：${t.javaClass.simpleName}")
        }
    }

    private fun decodeSampled(uri: Uri, target: Int): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, bounds)
        }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) {
            sample *= 2
        }
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, opts)
        }
    }

    private fun circleCrop(src: android.graphics.Bitmap, size: Int): android.graphics.Bitmap {
        val out = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val rect = android.graphics.RectF(0f, 0f, size.toFloat(), size.toFloat())
        canvas.drawARGB(0, 0, 0, 0)
        paint.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(rect, size / 2f, size / 2f, paint)
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        val side = minOf(src.width, src.height)
        val left = (src.width - side) / 2
        val top = (src.height - side) / 2
        canvas.drawBitmap(
            src,
            android.graphics.Rect(left, top, left + side, top + side),
            rect,
            paint
        )
        return out
    }

    /** 键盘背景遮罩深浅：0–100%，默认 70%，松手后重启服务即时生效 */
    private fun setupBgScrim() {
        val bar = findViewById<android.widget.SeekBar>(R.id.bg_alpha_bar)
        val label = findViewById<TextView>(R.id.bg_alpha_label)
        val prefs = getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
        val saved = prefs.getInt("bg_scrim_alpha", 70).coerceIn(0, 100)
        bar.progress = saved
        label.text = "$saved%"

        bar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                label.text = "$progress%"
                if (fromUser) prefs.edit().putInt("bg_scrim_alpha", progress).apply()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) {
                restartServiceIfRunning()
            }
        })
    }

    private fun restartServiceIfRunning() {
        val prefs = getSharedPreferences("keybutton_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("service_running", false)) {
            FloatService.stop(this)
            handler.postDelayed({
                if (Settings.canDrawOverlays(this)) FloatService.start(this)
            }, 200)
        }
    }
}
