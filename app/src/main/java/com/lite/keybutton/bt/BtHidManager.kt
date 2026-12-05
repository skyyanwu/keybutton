/*
 * 作者：sky言午
 */

package com.lite.keybutton.bt

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 蓝牙键盘鼠标后端（BLE HID）。
 *
 * 开启后，键盘/鼠标的输入不再注入本机，而是以标准 HID 报告发给已配对的另一台设备
 * （电脑 / 平板 / 电视）。对端系统把它认成一块普通蓝牙键盘+鼠标，无需装任何软件。
 *
 * 报告格式（与 BtHidServer 的 HID 描述符一一对应）：
 *   键盘 8 字节：[修饰键位, 0, key1..key6]
 *   鼠标 4 字节：[按键位(左1/右2/中4), dx, dy, wheel]
 */
object BtHidManager {

    @Volatile
    var enabled: Boolean = false
        private set

    private var server: BtHidServer? = null

    /** 键盘已按下的 usage 集合（最多 6 键同按，与 HID 报告一致） */
    private val pressedKeys = ArrayList<Int>(6)
    private var modifiers = 0

    /** 鼠标状态 */
    private var buttons = 0
    private var accDx = 0
    private var accDy = 0
    private var accWheel = 0

    private val handler = Handler(Looper.getMainLooper())
    private val flushRunnable = Runnable { flushMouse() }
    private var flushScheduled = false
    private var lastFlushAt = 0L
    private var clickUpRunnable: Runnable? = null

    /** 鼠标报告最小间隔：BLE connection interval 通常 7.5–15ms，太快会堵管道 */
    private const val MOUSE_INTERVAL_MS = 10L

    val status: String
        get() = server?.currentStatus ?: "蓝牙模式未启动"

    val isConnected: Boolean
        get() = server?.isConnected == true

    /** 是否已连接主机（可以真正发报告） */
    val isReady: Boolean
        get() = enabled && server?.isConnected == true

    val deviceName: String
        get() = BtHidServer.DEVICE_NAME

    // ------------------------------------------------------------ 启停

    fun start(context: Context): Boolean {
        if (enabled && server?.isConnected == true) return true
        val s = server ?: BtHidServer(context.applicationContext).also { server = it }
        val ok = try {
            s.start()
        } catch (t: Throwable) {
            false
        }
        enabled = ok
        if (!ok) {
            try {
                s.stop()
            } catch (_: Throwable) {
            }
        }
        return ok
    }

    fun stop() {
        // 断开前先把键、鼠标按键都松开，避免主机端出现"按键卡住"
        if (enabled) {
            try {
                keyUpAll()
                release()
            } catch (_: Throwable) {
            }
        }
        enabled = false
        clearAll()
        handler.removeCallbacks(flushRunnable)
        clickUpRunnable?.let { handler.removeCallbacks(it) }
        clickUpRunnable = null
        flushScheduled = false
        server?.stop()
    }

    @Synchronized
    private fun clearAll() {
        pressedKeys.clear()
        modifiers = 0
        buttons = 0
        accDx = 0
        accDy = 0
        accWheel = 0
    }

    // ------------------------------------------------------------ 键盘

    /** 按下并保持（mod = 当前修饰键掩码，hid = HID usage） */
    @Synchronized
    fun keyDown(mod: Int, hid: Int) {
        if (!enabled) return
        modifiers = mod
        // usage 0 表示"无按键"，只更新修饰位（用于单独发 Win / Cmd 这类修饰键）
        if (hid != 0 && !pressedKeys.contains(hid)) {
            if (pressedKeys.size >= 6) pressedKeys.removeAt(0)
            pressedKeys.add(hid)
        }
        sendKeyboard()
    }

    /** 松开指定键（其他已按键保持） */
    @Synchronized
    fun keyUp(hid: Int) {
        if (!enabled) return
        if (hid != 0) pressedKeys.remove(hid)
        sendKeyboard()
    }

    /** 松开全部键 */
    @Synchronized
    fun keyUpAll() {
        if (!enabled) return
        pressedKeys.clear()
        modifiers = 0
        sendKeyboard()
    }

    /** 修饰键状态变化（Shift / Ctrl / Alt 切换）时立即同步给主机 */
    @Synchronized
    fun setModifiers(mod: Int) {
        if (!enabled) return
        modifiers = mod
        sendKeyboard()
    }

    @Synchronized
    private fun sendKeyboard() {
        val r = ByteArray(8)
        r[0] = modifiers.toByte()
        // r[1] 保留字节，固定 0
        for (i in 0 until minOf(pressedKeys.size, 6)) {
            r[2 + i] = pressedKeys[i].toByte()
        }
        server?.sendKeyboard(r)
    }

    // ------------------------------------------------------------ 鼠标

    fun move(dx: Int, dy: Int) {
        if (!enabled) return
        synchronized(this) {
            accDx += dx
            accDy += dy
        }
        scheduleFlush()
    }

    /** 直接设置按键状态（1 左 / 2 右 / 4 中） */
    fun setButton(mask: Int) {
        if (!enabled) return
        synchronized(this) { buttons = mask and 0x07 }
        flushMouse(force = true)
    }

    /** 瞬时点击：按下后 60ms 抬起 */
    fun click(mask: Int) {
        if (!enabled) return
        synchronized(this) { buttons = buttons or (mask and 0x07) }
        flushMouse(force = true)
        clickUpRunnable?.let { handler.removeCallbacks(it) }
        val up = Runnable {
            synchronized(this) { buttons = buttons and (mask and 0x07).inv() }
            flushMouse(force = true)
        }
        clickUpRunnable = up
        handler.postDelayed(up, 60L)
    }

    fun press(mask: Int) {
        if (!enabled) return
        synchronized(this) { buttons = buttons or (mask and 0x07) }
        flushMouse(force = true)
    }

    fun release() {
        if (!enabled) return
        synchronized(this) { buttons = 0 }
        flushMouse(force = true)
    }

    fun wheel(delta: Int) {
        if (!enabled) return
        synchronized(this) { accWheel += delta }
        scheduleFlush()
    }

    private fun scheduleFlush() {
        val now = SystemClock.uptimeMillis()
        val wait = MOUSE_INTERVAL_MS - (now - lastFlushAt)
        if (wait <= 0) {
            flushMouse()
        } else if (!flushScheduled) {
            flushScheduled = true
            handler.postDelayed(flushRunnable, wait)
        }
    }

    private fun flushMouse(force: Boolean = false) {
        flushScheduled = false
        if (!enabled) return
        if (server?.connectedDevice == null) {
            // 没连主机时丢掉累积位移，避免一连接就"甩"一下
            synchronized(this) {
                accDx = 0
                accDy = 0
                accWheel = 0
            }
            return
        }
        val report = synchronized(this) { buildMouseReport(force) } ?: return
        server?.sendMouse(report)
    }

    private fun buildMouseReport(force: Boolean): ByteArray? {
        if (!force && accDx == 0 && accDy == 0 && accWheel == 0) return null
        val r = ByteArray(4)
        r[0] = buttons.toByte()
        r[1] = accDx.coerceIn(-127, 127).toByte()
        r[2] = accDy.coerceIn(-127, 127).toByte()
        r[3] = accWheel.coerceIn(-127, 127).toByte()
        accDx = 0
        accDy = 0
        accWheel = 0
        lastFlushAt = SystemClock.uptimeMillis()
        return r
    }
}
