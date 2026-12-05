/*
 * 作者：sky言午
 */

package com.lite.keybutton

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 按键注入核心。
 *
 * 键盘字符键（字母/数字/符号/F键/方向键等）：
 *   通过 Shizuku 以 shell 身份常驻运行 native 守护进程 libvkbd.so，
 *   它经 /dev/uhid 创建一个真实的 USB HID 键盘设备。按键时向其 stdin 写入
 *   "mod hid"（修饰键掩码 + HID usage id），由内核注入真实物理键事件，
 *   任何 App 都把它当作真实外接键盘。
 *
 * 安卓系统键（电源/音量/主页/返回/多任务）：
 *   这些不是 HID 键，仍走 `input keyevent <KeyCode>`。
 */
object KeyInjector {

    private const val TAG = "KeyInjector"

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()

    // 安卓系统 KeyCode
    const val KEY_POWER = 26
    const val KEY_VOLUME_UP = 24
    const val KEY_VOLUME_DOWN = 25
    const val KEY_BACK = 4
    const val KEY_HOME = 3
    const val KEY_APP_SWITCH = 187

    // HID 修饰键位掩码
    const val MOD_LCTRL = 0x01
    const val MOD_LSHIFT = 0x02
    const val MOD_LALT = 0x04
    const val MOD_LGUI = 0x08

    @Volatile private var vkbd: VkbdSession? = null
    @Volatile private var shell: ShellSession? = null

    fun isShizukuReady(): Boolean =
        ShizukuHelper.isAlive() && ShizukuHelper.hasPermission()

    /**
     * 是否有可用的输入后端。
     * 蓝牙模式开启后不再需要 Shizuku —— 输入经 BLE HID 发给对端设备。
     */
    fun isReadyForInput(): Boolean =
        com.lite.keybutton.bt.BtHidManager.enabled || isShizukuReady()

    /** 蓝牙模式下同步修饰键状态（Shift / Ctrl / Alt 切换后立即通知主机） */
    fun notifyModifiers(mod: Int) {
        com.lite.keybutton.bt.BtHidManager.setModifiers(mod)
    }

    /** 安卓系统键：input keyevent */
    fun injectAndroid(keyCode: Int) {
        val cmd = "input keyevent $keyCode"
        val s = shell
        if (s != null && s.writeLine(cmd)) return
        ensureShell { it?.writeLine(cmd) }
    }

    /** HID 按下并保持（可多键同按） */
    fun injectHidDown(mod: Int, hid: Int) {
        // 蓝牙模式：改走 BLE HID 报告，对端设备收到按键
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.keyDown(mod, hid)
            return
        }
        val s = vkbd
        if (s != null && s.writeLine("dn $mod $hid")) return
        ensureVkbd { it?.writeLine("dn $mod $hid") }
    }

    /** HID 松开指定键（其他已按键保持） */
    fun injectHidUpKey(hid: Int) {
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.keyUp(hid)
            return
        }
        val s = vkbd
        if (s != null && s.writeLine("up $hid")) return
        ensureVkbd { it?.writeLine("up $hid") }
    }

    /** HID 松开所有键 */
    fun injectHidUp() {
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.keyUpAll()
            return
        }
        val s = vkbd
        if (s != null && s.writeLine("up")) return
        ensureVkbd { it?.writeLine("up") }
    }

    fun closeSession() {
        vkbd?.close(); vkbd = null
        shell?.close(); shell = null
    }

    // ---------------- HID 守护进程 ----------------

    private fun ensureVkbd(after: (VkbdSession?) -> Unit) {
        worker.execute {
            val cur = vkbd
            if (cur != null && cur.alive()) { after(cur); return@execute }
            try {
                val binder = Shizuku.getBinder()
                if (binder == null) { after(null); return@execute }
                val svc = IShizukuService.Stub.asInterface(binder)
                val path = "${AppCtx.nativeDir}/libvkbd.so"
                val rp = svc.newProcess(arrayOf(path), null, null)
                    ?: run { after(null); return@execute }
                val inPfd = rp.getOutputStream()
                    ?: run { rp.destroy(); after(null); return@execute }
                val s = VkbdSession(rp,
                    ParcelFileDescriptor.AutoCloseOutputStream(inPfd))
                vkbd = s
                drainAsync(rp)
                Log.i(TAG, "vkbd HID 键盘守护进程已启动: $path")
                after(s)
            } catch (t: Throwable) {
                Log.e(TAG, "启动 vkbd 失败", t)
                vkbd = null
                after(null)
            }
        }
    }

    // ---------------- shell（系统键） ----------------

    private fun ensureShell(after: (ShellSession?) -> Unit) {
        worker.execute {
            val cur = shell
            if (cur != null && cur.isAlive()) { after(cur); return@execute }
            try {
                val binder = Shizuku.getBinder() ?: run { after(null); return@execute }
                val svc = IShizukuService.Stub.asInterface(binder)
                val rp = svc.newProcess(arrayOf("/system/bin/sh"), null, null)
                    ?: run { after(null); return@execute }
                val pfd = rp.getOutputStream() ?: run { rp.destroy(); after(null); return@execute }
                val s = ShellSession(rp, ParcelFileDescriptor.AutoCloseOutputStream(pfd))
                shell = s
                drainAsync(rp)
                after(s)
            } catch (t: Throwable) {
                shell = null
                after(null)
            }
        }
    }

    private fun drainAsync(rp: IRemoteProcess) {
        val t = Thread {
            try {
                drain(rp.getInputStream())
                drain(rp.getErrorStream())
            } catch (_: Throwable) {}
        }
        t.isDaemon = true
        t.name = "injector-drain"
        t.start()
    }

    private fun drain(pfd: ParcelFileDescriptor?) {
        pfd ?: return
        try {
            val input: InputStream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
            val buf = 256
            while (input.read(ByteArray(buf)) != -1) { }
        } catch (_: Throwable) {}
    }

    /** vkbd 会话 */
    private class VkbdSession(
        private val process: IRemoteProcess,
        private val stdin: OutputStream
    ) {
        @Synchronized fun writeLine(line: String): Boolean = try {
            stdin.write((line + "\n").toByteArray()); stdin.flush(); true
        } catch (_: Throwable) { close(); false }
        fun alive(): Boolean = try { process.alive() } catch (_: Throwable) { false }
        @Synchronized fun close() {
            try { stdin.close() } catch (_: Throwable) {}
            try { process.destroy() } catch (_: Throwable) {}
        }
    }

    /** shell 会话 */
    private class ShellSession(
        private val process: IRemoteProcess,
        private val stdin: OutputStream
    ) {
        @Synchronized fun writeLine(line: String): Boolean = try {
            stdin.write((line + "\n").toByteArray()); stdin.flush(); true
        } catch (_: Throwable) { close(); false }
        fun isAlive(): Boolean = try { process.alive() } catch (_: Throwable) { false }
        @Synchronized fun close() {
            try { stdin.close() } catch (_: Throwable) {}
            try { process.destroy() } catch (_: Throwable) {}
        }
    }

    /** 持有全局 Context，拿 nativeLibraryDir */
    object AppCtx {
        @Volatile lateinit var app: Context
        val nativeDir: String get() = app.applicationInfo.nativeLibraryDir
    }
}
