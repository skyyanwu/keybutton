/*
 * 作者：sky言午
 */

package com.lite.keybutton.mouse

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import com.lite.keybutton.R

/**
 * 鼠标触摸板手势面。
 *
 * 手势约定：
 *   在区域内按住拖动   → 移动系统鼠标光标（相对位移，按 [moveGain] 加速）
 *   单击（未移动）      → 左键单击（延迟到双击判定窗口结束才下发，避免与双击冲突）
 *   双击                → 右键单击
 *   长按后拖动          → 按住左键拖拽（拖选、拖文件）
 *   双指上下滑          → 滚轮
 *
 * 注意：本 View 只接收手指来源的事件；系统鼠标（我们自己注入的 HID 鼠标）
 * 落在本控件上的点击会被直接忽略，避免"点一下又触发一次点击"的死循环。
 */
class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 相对位移回调（已乘以加速系数） */
    var onMove: ((dx: Int, dy: Int) -> Unit)? = null
    var onClickLeft: (() -> Unit)? = null
    var onClickRight: (() -> Unit)? = null
    var onLeftDown: (() -> Unit)? = null
    var onLeftUp: (() -> Unit)? = null
    var onWheel: ((delta: Int) -> Unit)? = null

    /** 光标加速系数：手指移动 1px → 光标移动 [moveGain]px */
    var moveGain: Float = 2.0f

    /** 双击判定窗口（ms） */
    var doubleTapMs: Long = 260

    private val density = resources.displayMetrics.density
    private val slopPx = 10f * density
    private val scrollStartPx = 6f * density
    private val doubleTapSlopPx = 36f * density
    private val wheelStepPx = 16f * density
    private val longPressMs = 450L
    private val twoTapMaxMs = 500L

    private val handler = Handler(Looper.getMainLooper())

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var longPressed = false
    private var scrollMode = false
    private var scrollAccum = 0f
    private var lastScrollY = 0f

    private var downTime = 0L
    private var twoFingerPending = false
    private var twoFingerMoved = false
    private var twoFingerStart = 0L
    private var twoStartX = 0f
    private var twoStartY = 0f
    private var suppressTap = false
    /** 双指手势结束后，剩下的那根手指不再参与移动/点击，直到它抬起 */
    private var gestureEnded = false
    /** 本次手势是否用过第二根手指（用过就不允许再补发左键） */
    private var multiTouchUsed = false

    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private var pendingSingleClick: Runnable? = null

    private var flashX = 0f
    private var flashY = 0f
    private var flashStart = 0L
    private var flashIsRight = false
    private var flashActive = false

    // ---------------- 画笔 ----------------


    // 诊断计数（每次按下清零）：收=MOVE 事件数，发=实际发出的 mv 条数，消=被系统取消次数
    private var cMove = 0
    private var cEmit = 0
    private var cCancel = 0
    private var cHover = 0

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x14FFFFFF
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1AFFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7AA2FF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x8AFFFFFF.toInt()
        textSize = 11f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val statePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7AA2FF.toInt()
        textSize = 11f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }

    private val rect = RectF()
    private val clipPath = Path()

    private val longPressRunnable = Runnable {
        if (!moved && !scrollMode && !twoFingerPending) {
            longPressed = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLeftDown?.invoke()
            invalidate()
        }
    }

    // ---------------- 手势 ----------------

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        // 过滤我们自己注入的 HID 鼠标事件，避免自触发
        if (isMouseEvent(ev)) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                downTime = SystemClock.uptimeMillis()
                moved = false
                longPressed = false
                scrollMode = false
                scrollAccum = 0f
                twoFingerPending = false
                twoFingerMoved = false
                suppressTap = false
                gestureEnded = false
                multiTouchUsed = false
                cMove = 0
                cEmit = 0
                cCancel = 0
                cHover = 0
                handler.removeCallbacks(longPressRunnable)
                handler.postDelayed(longPressRunnable, longPressMs)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                handler.removeCallbacks(longPressRunnable)
                if (longPressed) {
                    longPressed = false
                    onLeftUp?.invoke()
                }
                // 第二根手指按下：先作为「双指轻点 = 右键」候选，
                // 只有两指整体移动超过阈值才转为滚轮，这样轻点与滑动互不干扰
                multiTouchUsed = true
                twoFingerPending = ev.pointerCount >= 2
                twoFingerMoved = false
                twoFingerStart = SystemClock.uptimeMillis()
                twoStartX = averageX(ev)
                twoStartY = averageY(ev)
                moved = false
                scrollMode = false
                scrollAccum = 0f
                lastScrollY = averageY(ev)
                // 双指动作优先，取消单指阶段可能挂起的待发左键
                cancelPendingClick()
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                cMove++
                // 双指手势已结束：残余手指的任何移动都丢弃，避免光标被“甩”走
                if (gestureEnded) return true
                if (twoFingerPending) {
                    if (!twoFingerMoved) {
                        val ax = averageX(ev)
                        val ay = averageY(ev)
                        if (hypot(ax - twoStartX, ay - twoStartY) > scrollStartPx) {
                            twoFingerMoved = true
                            scrollMode = true
                            lastScrollY = ay
                            scrollAccum = 0f
                        } else {
                            return true
                        }
                    }
                    if (scrollMode) {
                        val y = averageY(ev)
                        scrollAccum += (y - lastScrollY)
                        lastScrollY = y
                        var ticks = 0
                        while (abs(scrollAccum) >= wheelStepPx) {
                            // 手指下滑 = 内容下滚 = 滚轮向下，与传统触控板一致
                            ticks += if (scrollAccum > 0) -1 else 1
                            scrollAccum += if (scrollAccum > 0) -wheelStepPx else wheelStepPx
                        }
                        if (ticks != 0) onWheel?.invoke(ticks)
                    }
                    return true
                }

                if (scrollMode) {
                    return true
                }

                val dx = ev.x - lastX
                val dy = ev.y - lastY
                lastX = ev.x
                lastY = ev.y

                if (!moved) {
                    val dist = hypot(ev.x - downX, ev.y - downY)
                    if (dist > slopPx) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                        // 起手时若还有一个待判定的单击，立刻补发，随后进入移动
                        flushPendingClick()
                        // 首次越过阈值：把这之前的位移一次性补上，避免起手丢距离
                        emitMove((ev.x - downX) * moveGain, (ev.y - downY) * moveGain)
                        return true
                    }
                    return true
                }
                emitMove(dx * moveGain, dy * moveGain)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (twoFingerPending) {
                    val now = SystemClock.uptimeMillis()
                    // 两指都几乎没动、且整体时长很短 → 双指轻点 = 右键
                    if (!twoFingerMoved &&
                        now - downTime <= twoTapMaxMs &&
                        now - twoFingerStart <= twoTapMaxMs
                    ) {
                        suppressTap = true
                        showFlash(averageX(ev), averageY(ev), right = true)
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onClickRight?.invoke()
                    }
                    twoFingerPending = false
                    scrollMode = false
                    scrollAccum = 0f
                    gestureEnded = true
                    invalidate()
                    return true
                }
                if (scrollMode && ev.pointerCount <= 2) {
                    // 抬起一根手指后结束滚动，避免误触移动
                    scrollMode = false
                    scrollAccum = 0f
                    lastX = ev.x
                    lastY = ev.y
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                if (multiTouchUsed) {
                    // 双指手势（滚动/轻点）抬手：清空状态，不产生任何点击或位移
                    twoFingerPending = false
                    scrollMode = false
                    moved = false
                    suppressTap = false
                    gestureEnded = false
                    multiTouchUsed = false
                    invalidate()
                    return true
                }
                if (scrollMode) {
                    scrollMode = false
                    return true
                }
                if (suppressTap) {
                    suppressTap = false
                    return true
                }
                if (longPressed) {
                    longPressed = false
                    onLeftUp?.invoke()
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                    return true
                }
                if (moved) {
                    return true
                }
                handleTap(ev.x, ev.y)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cCancel++
                handler.removeCallbacks(longPressRunnable)
                if (longPressed) {
                    longPressed = false
                    onLeftUp?.invoke()
                }
                scrollMode = false
                moved = false
                twoFingerPending = false
                twoFingerMoved = false
                suppressTap = false
                gestureEnded = false
                multiTouchUsed = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    /** 鼠标来源（我们自己注入的 HID 指针）——直接丢弃，既不点击也不悬停 */
    private fun isMouseEvent(ev: MotionEvent): Boolean =
        (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isMouseEvent(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (isMouseEvent(ev)) return true
        return super.dispatchGenericMotionEvent(ev)
    }

    /**
     * 悬停：指针经过面板时只做计数，并明确返回 true 表示"已消费"。
     * 返回 false 会被系统视为该窗口不处理悬停，有几率导致正在进行的手势被 CANCEL。
     */
    override fun onHoverEvent(ev: MotionEvent): Boolean {
        cHover++
        return true
    }

    private fun averageX(ev: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until ev.pointerCount) sum += ev.getX(i)
        return if (ev.pointerCount > 0) sum / ev.pointerCount else ev.x
    }

    private fun averageY(ev: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until ev.pointerCount) sum += ev.getY(i)
        return if (ev.pointerCount > 0) sum / ev.pointerCount else ev.y
    }

    private fun emitMove(dx: Float, dy: Float) {
        val ix = dx.roundToInt()
        val iy = dy.roundToInt()
        if (ix == 0 && iy == 0) return
        cEmit++
        onMove?.invoke(ix, iy)
    }

    /** 单击 / 双击判定 */
    private fun handleTap(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val isDouble = now - lastTapTime <= doubleTapMs &&
            hypot(x - lastTapX, y - lastTapY) <= doubleTapSlopPx

        if (isDouble) {
            cancelPendingClick()
            lastTapTime = 0L
            showFlash(x, y, right = true)
            onClickRight?.invoke()
            return
        }

        lastTapTime = now
        lastTapX = x
        lastTapY = y

        // 左键延迟到双击窗口结束再下发：这样双击才能被识别成右键
        val runnable = Runnable {
            pendingSingleClick = null
            showFlash(x, y, right = false)
            onClickLeft?.invoke()
        }
        pendingSingleClick = runnable
        handler.postDelayed(runnable, doubleTapMs + 10)
    }

    private fun flushPendingClick() {
        val r = pendingSingleClick ?: return
        handler.removeCallbacks(r)
        pendingSingleClick = null
        showFlash(lastTapX, lastTapY, right = false)
        onClickLeft?.invoke()
    }

    /** 面板关闭时清掉未下发的单击，避免关掉触摸板后凭空点一下 */
    fun cancelPending() {
        cancelPendingClick()
        handler.removeCallbacks(longPressRunnable)
    }

    private fun cancelPendingClick() {
        pendingSingleClick?.let { handler.removeCallbacks(it) }
        pendingSingleClick = null
    }

    // ---------------- 绘制 ----------------

    private fun showFlash(x: Float, y: Float, right: Boolean) {
        flashX = x
        flashY = y
        flashIsRight = right
        flashStart = SystemClock.uptimeMillis()
        flashActive = true
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = 12f * density
        rect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f)
        clipPath.reset()
        clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)

        canvas.drawRoundRect(rect, radius, radius, surfacePaint)

        // 网格
        val cell = 48f * density
        var gx = cell
        while (gx < w) {
            canvas.drawLine(gx, 0f, gx, h, gridPaint)
            gx += cell
        }
        var gy = cell
        while (gy < h) {
            canvas.drawLine(0f, gy, w, gy, gridPaint)
            gy += cell
        }

        // 中心十字
        val cx = w / 2f
        val cy = h / 2f
        val arm = 14f * density
        canvas.drawLine(cx - arm, cy, cx + arm, cy, gridPaint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, gridPaint)

        // 点击/右键视觉反馈
        if (flashActive) {
            val elapsed = SystemClock.uptimeMillis() - flashStart
            if (elapsed > 260) {
                flashActive = false
            } else {
                val p = elapsed / 260f
                val color = if (flashIsRight) 0xFFFF8A65.toInt() else 0xFF7AA2FF.toInt()
                flashPaint.color = Color.argb((120 * (1f - p)).toInt(), Color.red(color), Color.green(color), Color.blue(color))
                canvas.drawCircle(flashX, flashY, (10f + 26f * p) * density, flashPaint)
                postInvalidateOnAnimation()
            }
        }

        // 底部提示
        canvas.drawText(
            "拖动移动光标 · 单击左键 · 双击/双指轻点右键",
            cx,
            h - 12f * density,
            hintPaint
        )

        canvas.restore()

        // 边框 / 按住左键高亮
        canvas.drawRoundRect(rect, radius, radius, borderPaint)
        if (longPressed) {
            canvas.drawRoundRect(rect, radius, radius, accentPaint)
            canvas.drawText("左键按住中", cx, 22f * density, statePaint)
        }
    }

    override fun onDetachedFromWindow() {
        cancelPending()
        super.onDetachedFromWindow()
    }
}
