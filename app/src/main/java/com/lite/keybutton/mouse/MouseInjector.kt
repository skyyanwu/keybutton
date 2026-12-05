/*
 * 作者：sky言午
 */

package com.lite.keybutton.mouse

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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import com.lite.keybutton.R
import com.lite.keybutton.ShizukuHelper

/**
 * 鼠标注入核心。
 *
 * 通过 Shizuku 以 shell 身份常驻运行 native 守护进程 libvmouse.so，
 * 它经 /dev/uhid 向内核注册一块真实的 USB HID 鼠标：系统指针可被真正移动，
 * 按键会按指针当前位置分发给上层应用（与插上实体鼠标完全一致）。
 *
 * 指令协议（写入守护进程 stdin，逐行）：
 *   mv <dx> <dy>   相对移动
 *   btn <mask>     设置按键状态（1 左 / 2 右 / 4 中）
 *   click <mask>   按下 + 60ms + 抬起
 *   down <mask>    按下（长按拖拽）
 *   up             抬起全部
 *   whl <delta>    滚轮
 *
 * 运动合批：触摸事件来自 UI 线程（可达 120Hz），这里只累加增量，
 * 由专用泵线程每 8ms 合并成一条 mv 指令下发，既不掉位移也不堵管道。
 */
object MouseInjector {

    private const val TAG = "MouseInjector"
    /** 运动下发节流间隔：约 250 次/秒，兼顾流畅与 Binder 开销 */
    private const val MOVE_PACE_MS = 4L
    /** 无位移时的休眠时长，空闲时不再高频轮询 */
    private const val IDLE_PARK_MS = 100L

    const val BTN_LEFT = 0x01
    const val BTN_RIGHT = 0x02
    const val BTN_MIDDLE = 0x04

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile private var session: Session? = null

    private val pendingDx = AtomicInteger(0)
    private val pendingDy = AtomicInteger(0)

    /** 诊断计数：累计发出的位移与每秒条数（用于判断"是没发指令还是光标不动"） */
    @Volatile private var totalDx = 0L
    @Volatile private var totalDy = 0L
    @Volatile private var ratePerSec = 0
    @Volatile private var writesTotal = 0L
    private var winStart = 0L
    private var winCount = 0

    /** 面板上显示的实时状态文本 */
    fun hudText(): String {
        val ok = session?.alive() == true
        return "${if (ok) "H✓" else "H✗"} 发$writesTotal Σ$totalDx,$totalDy $ratePerSec/s"
    }

    private val sessionLock = Any()
    private val pumpLock = Any()
    @Volatile private var pumpStarted = false
    @Volatile private var pumpThread: Thread? = null

    fun isReady(): Boolean = session?.alive() == true

    /** 常驻后台预热：服务启动时就把 HID 设备建好，首个手势零等待 */
    fun prewarm() {
        worker.execute { currentSession() }
    }

    // ---------------- 对外动作 ----------------

    /** 相对移动（UI 线程安全，只累加不阻塞） */
    fun move(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        // 蓝牙模式：光标移动到对端设备
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.move(dx, dy)
            return
        }
        pendingDx.addAndGet(dx)
        pendingDy.addAndGet(dy)
        startPump()
        // 立即唤醒泵线程：避免固定 sleep 带来的额外延迟与抖动
        pumpThread?.let { LockSupport.unpark(it) }
    }

    /** 设置按键状态（0 抬起 / BTN_LEFT 等） */
    fun setButton(mask: Int) {
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.setButton(mask)
            return
        }
        worker.execute {
            flushPending()
            currentSession()?.writeLine("btn ${mask and 0x07}")
        }
    }

    /** 单击 / 右键（按住 60ms 再抬起，保证应用能识别为一次点击） */
    fun click(mask: Int) {
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.click(mask)
            return
        }
        worker.execute {
            flushPending()
            currentSession()?.writeLine("click ${mask and 0x07}")
        }
    }

    /** 按住不放（拖拽用） */
    fun press(mask: Int) {
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.press(mask)
            return
        }
        worker.execute {
            flushPending()
            currentSession()?.writeLine("down ${mask and 0x07}")
        }
    }

    /** 抬起全部按键 */
    fun release() {
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.release()
            return
        }
        worker.execute { currentSession()?.writeLine("up") }
    }

    /** 滚轮（正数向上） */
    fun wheel(delta: Int) {
        if (delta == 0) return
        if (com.lite.keybutton.bt.BtHidManager.enabled) {
            com.lite.keybutton.bt.BtHidManager.wheel(delta)
            return
        }
        worker.execute {
            flushPending()
            currentSession()?.writeLine("whl $delta")
        }
    }

    /** 服务停止时销毁虚拟设备 */
    fun closeSession() {
        val s = session
        session = null
        if (s != null) {
            try {
                s.writeLine("quit")
            } catch (_: Throwable) {
            }
            s.close()
        }
    }

    // ---------------- 运动泵 ----------------

    private fun startPump() {
        synchronized(pumpLock) {
            val t = pumpThread
            // 线程若已意外退出，这里会自动重建，不会出现"只动一下之后永远不动"
            if (t != null && t.isAlive) return
            val nt = Thread {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
                pumpLoop()
            }
            nt.isDaemon = true
            nt.name = "mouse-motion-pump"
            pumpThread = nt
            nt.start()
        }
        pumpStarted = true
    }

    /** 运动泵主循环：任何异常都不允许让线程退出 */
    private fun pumpLoop() {
        while (true) {
            try {
                val dx = pendingDx.getAndSet(0)
                val dy = pendingDy.getAndSet(0)
                if (dx == 0 && dy == 0) {
                    // 空闲：长睡，等 move() 主动 unpark（10 次/秒兜底轮询）
                    LockSupport.parkNanos(IDLE_PARK_MS * 1_000_000L)
                    continue
                }
                // 只有真正写进管道才计数；写失败说明管道/守护进程已断，强制下次重建
                val sent = currentSession()?.writeLine("mv $dx $dy") ?: false
                if (!sent) {
                    session = null
                    LockSupport.parkNanos(50_000_000L)
                    continue
                }
                writesTotal++
                totalDx += dx.toLong()
                totalDy += dy.toLong()
                winCount++
                val now = android.os.SystemClock.uptimeMillis()
                if (now - winStart >= 1000L) {
                    ratePerSec = winCount
                    winCount = 0
                    winStart = now
                }
                // 发送后短暂让出，避免瞬间刷屏把 Binder 打满
                LockSupport.parkNanos(MOVE_PACE_MS * 1_000_000L)
            } catch (t2: Throwable) {
                Log.w(TAG, "运动泵异常（线程继续存活）", t2)
                LockSupport.parkNanos(20_000_000L)
            }
        }
    }

    /** 把尚未下发的位移立即写入（点击前调用，保证落点准确） */
    private fun flushPending() {
        val dx = pendingDx.getAndSet(0)
        val dy = pendingDy.getAndSet(0)
        if (dx != 0 || dy != 0) {
            currentSession()?.writeLine("mv $dx $dy")
        }
    }

    // ---------------- 守护进程会话 ----------------

    private fun currentSession(): Session? {
        val cur = session
        if (cur != null && cur.alive()) return cur
        synchronized(sessionLock) {
            val again = session
            if (again != null && again.alive()) return again
            val created = try {
                createSession()
            } catch (t: Throwable) {
                Log.e(TAG, "启动 vmouse 失败", t)
                null
            }
            session = created
            return created
        }
    }

    private fun createSession(): Session? {
        if (!ShizukuHelper.isAlive() || !ShizukuHelper.hasPermission()) return null
        val binder = Shizuku.getBinder() ?: return null
        val svc = IShizukuService.Stub.asInterface(binder)
        val path = "${AppCtx.nativeDir}/libvmouse.so"

        // 首选直接执行；部分机型把 native 库解压成 0644（无执行位），
        // 此时退化为 "chmod 755 后 exec" 的兜底方式启动。
        val commands = arrayOf(
            arrayOf(path),
            arrayOf("/system/bin/sh", "-c", "chmod 755 '$path' 2>/dev/null; exec '$path'")
        )

        for (cmd in commands) {
            val rp = try {
                svc.newProcess(cmd, null, null)
            } catch (t: Throwable) {
                Log.w(TAG, "newProcess 失败: ${cmd.joinToString(" ")}", t)
                null
            }
            if (rp == null) continue

            val pfd = rp.getOutputStream()
            if (pfd == null) {
                rp.destroy()
                continue
            }
            val s = Session(rp, ParcelFileDescriptor.AutoCloseOutputStream(pfd))
            drainAsync(rp)
            Log.i(TAG, "vmouse HID 鼠标守护进程已启动: ${cmd.joinToString(" ")}")
            return s
        }
        return null
    }

    private fun drainAsync(rp: IRemoteProcess) {
        val t = Thread {
            try {
                drain(rp.getInputStream())
                drain(rp.getErrorStream())
            } catch (_: Throwable) {
            }
        }
        t.isDaemon = true
        t.name = "mouse-drain"
        t.start()
    }

    private fun drain(pfd: ParcelFileDescriptor?) {
        pfd ?: return
        try {
            val input: InputStream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
            val buf = ByteArray(256)
            while (input.read(buf) != -1) {
            }
        } catch (_: Throwable) {
        }
    }

    private class Session(
        private val process: IRemoteProcess,
        private val stdin: OutputStream
    ) {
        @Synchronized
        fun writeLine(line: String): Boolean = try {
            stdin.write((line + "\n").toByteArray())
            stdin.flush()
            true
        } catch (_: Throwable) {
            close()
            false
        }

        fun alive(): Boolean = try {
            process.alive()
        } catch (_: Throwable) {
            false
        }

        @Synchronized
        fun close() {
            try {
                stdin.close()
            } catch (_: Throwable) {
            }
            try {
                process.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    /** 持有全局 Context，用于取 nativeLibraryDir */
    object AppCtx {
        @Volatile
        lateinit var app: Context
        val nativeDir: String get() = app.applicationInfo.nativeLibraryDir
    }
}
