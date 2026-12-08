package com.qyj.pokebridge.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.qyj.pokebridge.R
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class ChronoTriggerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class State {
        IDLE,
        CHARGING,
        SENDING,
        SUCCESS,
        WARNING,
        ERROR
    }

    var onTapDispatch: (() -> Unit)? = null
    var onForceDispatch: (() -> Unit)? = null
    var onSafetyBlockedHint: (() -> Unit)? = null
    var hapticEngine: HapticEngine? = null

    private var state: State = State.IDLE
    private var customSubLabel: String? = null
    private var taskCompletedHint: Boolean = false

    private var pressScale: Float = 1f
    private var chargeProgress: Float = 0f
    private var spinAngle: Float = 0f
    private var pulsePhase: Float = 0f
    private var shockwaveProgress: Float = 0f

    // 同轴棘轮卡口保险状态
    private var isArmed: Boolean = false
    private var armProgress: Float = 0f          // 0f=SAFE闭锁, 1f=ARMED完全旋开
    private var armedRemainRatio: Float = 0f     // 1f..0f 5秒自动回锁倒计时
    private var blockedFlash: Float = 0f         // 误触拦截琥珀闪光强度

    private var isPressedInside: Boolean = false
    private var isDraggingRing: Boolean = false
    private var lastTouchAngleDeg: Float = 0f
    private var accumulatedTwistDeg: Float = 0f
    private var lastRatchetStep: Int = 0
    private var armedDuringThisGesture: Boolean = false
    private var forceTriggered: Boolean = false
    private var lastChargeQuarter: Int = 0

    private var pressAnimator: ValueAnimator? = null
    private var chargeAnimator: ValueAnimator? = null
    private var spinAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null
    private var shockwaveAnimator: ValueAnimator? = null
    private var armSnapAnimator: ValueAnimator? = null
    private var armedCountdownAnimator: ValueAnimator? = null
    private var blockedFlashAnimator: ValueAnimator? = null

    private val colorSurfacePlate = ContextCompat.getColor(context, R.color.surface_plate)
    private val colorSurfaceRecessed = ContextCompat.getColor(context, R.color.surface_recessed)
    private val colorBorderEtched = ContextCompat.getColor(context, R.color.border_etched)
    private val colorBorderHighlight = ContextCompat.getColor(context, R.color.border_highlight)
    private val colorVermilion = ContextCompat.getColor(context, R.color.accent_vermilion)
    private val colorVermilionDeep = ContextCompat.getColor(context, R.color.accent_vermilion_deep)
    private val colorEmerald = ContextCompat.getColor(context, R.color.phosphor_emerald)
    private val colorAmber = ContextCompat.getColor(context, R.color.phosphor_amber)
    private val colorCrimson = ContextCompat.getColor(context, R.color.phosphor_crimson)
    private val colorTextPrimary = ContextCompat.getColor(context, R.color.text_primary)
    private val colorTextSecondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val colorTextMuted = ContextCompat.getColor(context, R.color.text_muted)

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val mainTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorTextPrimary
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorTextSecondary
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }

    private val arcRect = RectF()
    private val shroudRect = RectF()
    private val startChargeRunnable = Runnable { beginChargeAnimation() }

    init {
        isClickable = true
        isFocusable = true
        startIdlePulse()
    }

    fun setState(newState: State, subLabel: String? = null) {
        if (state == newState && customSubLabel == subLabel) return
        state = newState
        customSubLabel = subLabel

        if (newState != State.CHARGING) {
            cancelChargeAnimation()
            chargeProgress = 0f
        }

        if (newState == State.SENDING) {
            disarmImmediate()
            startSpinAnimation()
        } else {
            stopSpinAnimation()
        }

        if (newState == State.IDLE) {
            startIdlePulse()
        } else {
            stopIdlePulse()
        }

        if (newState == State.SUCCESS) {
            startShockwaveAnimation()
        } else {
            stopShockwaveAnimation()
        }

        invalidate()
    }

    fun getState(): State = state

    fun setTaskCompletedHint(completed: Boolean) {
        if (taskCompletedHint == completed) return
        taskCompletedHint = completed
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || state == State.SENDING) return true

        val cx = width * 0.5f
        val cy = height * 0.5f
        val halfSize = min(width, height) * 0.5f
        val maxRadius = halfSize * 0.96f
        val dist = hypot((event.x - cx).toDouble(), (event.y - cy).toDouble()).toFloat()
        val inside = dist <= maxRadius
        val angleDeg = Math.toDegrees(atan2((event.y - cy).toDouble(), (event.x - cx).toDouble())).toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!inside) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                forceTriggered = false
                lastChargeQuarter = 0
                armedDuringThisGesture = false

                if (!isArmed) {
                    // 未上膛：允许沿圆周顺时针旋拧上膛；若直接点中心则判定为误触拦截
                    armSnapAnimator?.cancel()
                    isDraggingRing = dist >= halfSize * 0.24f
                    isPressedInside = !isDraggingRing
                    lastTouchAngleDeg = angleDeg
                    accumulatedTwistDeg = armProgress * ARM_TWIST_DEGREES
                    lastRatchetStep = (armProgress * RATCHET_STEPS).toInt()
                    if (isPressedInside) {
                        animatePressScale(0.975f)
                    } else {
                        hapticEngine?.onChargeTick()
                    }
                    return true
                }

                // 已上膛：按下键帽可轻点发射或长按 FORCE
                isPressedInside = true
                isDraggingRing = false
                hapticEngine?.onKeyDown()
                animatePressScale(0.93f)
                removeCallbacks(startChargeRunnable)
                postDelayed(startChargeRunnable, CHARGE_DELAY_MS)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isArmed) {
                    // 若起手按在中心但随后开始绕圈滑动，无缝切换为旋拧上膛
                    if (!isDraggingRing && dist >= halfSize * 0.24f) {
                        isDraggingRing = true
                        isPressedInside = false
                        animatePressScale(1f)
                        lastTouchAngleDeg = angleDeg
                    }
                    if (isDraggingRing && inside) {
                        var delta = angleDeg - lastTouchAngleDeg
                        while (delta > 180f) delta -= 360f
                        while (delta < -180f) delta += 360f
                        lastTouchAngleDeg = angleDeg

                        if (kotlin.math.abs(delta) <= 45f) {
                            accumulatedTwistDeg = (accumulatedTwistDeg + delta)
                                .coerceIn(0f, ARM_TWIST_DEGREES)
                            armProgress = (accumulatedTwistDeg / ARM_TWIST_DEGREES).coerceIn(0f, 1f)
                            val step = (armProgress * RATCHET_STEPS).toInt()
                            if (step > lastRatchetStep && step < RATCHET_STEPS) {
                                lastRatchetStep = step
                                hapticEngine?.onChargeTick()
                            }
                            if (armProgress >= 1f && !isArmed) {
                                latchArmed()
                                armedDuringThisGesture = true
                                isDraggingRing = false
                            }
                            invalidate()
                        }
                    }
                    return true
                }

                if (armedDuringThisGesture) {
                    return true
                }

                if (isPressedInside && !inside) {
                    isPressedInside = false
                    cancelPressAndCharge()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!isArmed) {
                    animatePressScale(1f)
                    if (armProgress > 0.02f) {
                        snapBackToSafe()
                    } else {
                        // 直接误触点击闭锁键帽 -> 机械顶死反馈 + 琥珀警示闪光
                        triggerBlockedFeedback()
                    }
                    isPressedInside = false
                    isDraggingRing = false
                    return true
                }

                if (armedDuringThisGesture) {
                    // 本次手势刚完成旋拧上膛，松手进入 5 秒待击发态
                    armedDuringThisGesture = false
                    isPressedInside = false
                    isDraggingRing = false
                    return true
                }

                val shouldTap = isPressedInside && inside && !forceTriggered
                isPressedInside = false
                cancelPressAndCharge()
                if (shouldTap) {
                    performClick()
                    disarmImmediate()
                    onTapDispatch?.invoke()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isPressedInside = false
                isDraggingRing = false
                armedDuringThisGesture = false
                parent?.requestDisallowInterceptTouchEvent(false)
                cancelPressAndCharge()
                if (!isArmed && armProgress > 0f) {
                    snapBackToSafe()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    private fun cancelPressAndCharge() {
        removeCallbacks(startChargeRunnable)
        cancelChargeAnimation()
        animatePressScale(1f)
        if (state == State.CHARGING && !forceTriggered) {
            setState(State.IDLE)
        } else {
            chargeProgress = 0f
            invalidate()
        }
    }

    private fun animatePressScale(target: Float) {
        pressAnimator?.cancel()
        pressAnimator = ValueAnimator.ofFloat(pressScale, target).apply {
            duration = 110L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                pressScale = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun beginChargeAnimation() {
        if (!isPressedInside || state == State.SENDING) return
        state = State.CHARGING
        customSubLabel = null
        stopIdlePulse()
        lastChargeQuarter = 0

        chargeAnimator?.cancel()
        chargeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CHARGE_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                chargeProgress = anim.animatedValue as Float
                val quarter = (chargeProgress * 4f).toInt()
                if (quarter in 1..3 && quarter > lastChargeQuarter) {
                    lastChargeQuarter = quarter
                    hapticEngine?.onChargeTick()
                }
                if (chargeProgress >= 1f && !forceTriggered && isPressedInside) {
                    forceTriggered = true
                    hapticEngine?.onForceTriggered()
                    animatePressScale(1f)
                    disarmImmediate()
                    onForceDispatch?.invoke()
                }
                invalidate()
            }
            start()
        }
    }

    private fun cancelChargeAnimation() {
        chargeAnimator?.cancel()
        chargeAnimator = null
    }

    private fun startSpinAnimation() {
        if (spinAnimator?.isRunning == true) return
        spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                spinAngle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSpinAnimation() {
        spinAnimator?.cancel()
        spinAnimator = null
    }

    private fun startIdlePulse() {
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener {
                pulsePhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopIdlePulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    private fun startShockwaveAnimation() {
        shockwaveAnimator?.cancel()
        shockwaveProgress = 0f
        shockwaveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 620L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                shockwaveProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopShockwaveAnimation() {
        shockwaveAnimator?.cancel()
        shockwaveAnimator = null
        shockwaveProgress = 0f
    }

    private fun latchArmed() {
        isArmed = true
        armProgress = 1f
        armedRemainRatio = 1f
        hapticEngine?.onArmedLatch()
        armedCountdownAnimator?.cancel()
        armedCountdownAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = ARMED_WINDOW_MS
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                armedRemainRatio = anim.animatedValue as Float
                if (armedRemainRatio <= 0f && isArmed && state == State.IDLE) {
                    isArmed = false
                    hapticEngine?.onChargeTick()
                    snapBackToSafe()
                }
                invalidate()
            }
            start()
        }
    }

    private fun disarmImmediate() {
        armedCountdownAnimator?.cancel()
        armedCountdownAnimator = null
        armSnapAnimator?.cancel()
        isArmed = false
        armProgress = 0f
        armedRemainRatio = 0f
    }

    private fun snapBackToSafe() {
        armSnapAnimator?.cancel()
        armSnapAnimator = ValueAnimator.ofFloat(armProgress, 0f).apply {
            duration = 210L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                armProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun triggerBlockedFeedback() {
        hapticEngine?.onSafetyBlocked()
        onSafetyBlockedHint?.invoke()
        blockedFlashAnimator?.cancel()
        blockedFlashAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 380L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                blockedFlash = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return

        val cx = width * 0.5f
        val cy = height * 0.5f
        val accent = activeAccentColor()

        // 1. 底部微弱光晕
        val glowRadius = size * 0.48f
        val glowAlpha = when (state) {
            State.IDLE -> (26 + (pulsePhase * 22).toInt())
            State.CHARGING -> (42 + (chargeProgress * 65).toInt())
            State.SENDING -> 64
            State.SUCCESS, State.WARNING, State.ERROR -> 58
        }
        glowPaint.shader = RadialGradient(
            cx,
            cy,
            glowRadius,
            withAlpha(accent, glowAlpha),
            0x00000000,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, glowRadius, glowPaint)

        // 2. 外圈 60 刻度机械表盘
        val outerTickR = size * 0.465f
        val minorInnerR = size * 0.435f
        val majorInnerR = size * 0.415f
        for (i in 0 until 60) {
            val angleDeg = i * 6f - 90f
            val rad = Math.toRadians(angleDeg.toDouble())
            val isMajor = i % 5 == 0
            val litByCharge = state == State.CHARGING && (i / 60f) <= chargeProgress
            val litByArm = state == State.IDLE && !isArmed && armProgress > 0.02f && (i / 60f) <= armProgress
            tickPaint.strokeWidth = if (isMajor) size * 0.011f else size * 0.006f
            tickPaint.color = when {
                litByCharge -> colorAmber
                litByArm -> colorVermilion
                isMajor -> colorTextMuted
                else -> colorBorderEtched
            }
            val innerR = if (isMajor) majorInnerR else minorInnerR
            val x1 = cx + innerR * cos(rad).toFloat()
            val y1 = cy + innerR * sin(rad).toFloat()
            val x2 = cx + outerTickR * cos(rad).toFloat()
            val y2 = cy + outerTickR * sin(rad).toFloat()
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }

        // 3. 凹槽轨道环
        val trackR = size * 0.375f
        arcRect.set(cx - trackR, cy - trackR, cx + trackR, cy + trackR)
        ringPaint.strokeWidth = size * 0.022f
        ringPaint.color = colorBorderEtched
        canvas.drawCircle(cx, cy, trackR, ringPaint)

        // 4. 动态状态弧（蓄力 / 发射旋转 / 结果锁止）
        ringPaint.color = accent
        when (state) {
            State.CHARGING -> {
                canvas.drawArc(arcRect, -90f, 360f * chargeProgress, false, ringPaint)
            }
            State.SENDING -> {
                canvas.drawArc(arcRect, spinAngle - 90f, 110f, false, ringPaint)
            }
            State.SUCCESS, State.WARNING, State.ERROR -> {
                canvas.drawArc(arcRect, -90f, 360f, false, ringPaint)
                if (state == State.SUCCESS && shockwaveProgress in 0.01f..0.99f) {
                    val waveR = trackR + (size * 0.115f) * shockwaveProgress
                    val waveAlpha = ((1f - shockwaveProgress) * 190f).toInt()
                    ringPaint.strokeWidth = size * (0.018f * (1f - shockwaveProgress * 0.6f))
                    ringPaint.color = withAlpha(colorEmerald, waveAlpha)
                    canvas.drawCircle(cx, cy, waveR, ringPaint)
                }
            }
            State.IDLE -> {
                if (isArmed) {
                    // 上膛态：5秒自动回锁倒计时朱红满环
                    ringPaint.color = colorVermilion
                    canvas.drawArc(arcRect, -90f, 360f * armedRemainRatio, false, ringPaint)
                } else {
                    // 闭锁态：同轴双翼机械卡口护罩（随顺时针旋拧向两侧收拢打开）
                    val shroudSweep = (128f * (1f - armProgress)).coerceAtLeast(8f)
                    val rotOffset = armProgress * 68f
                    val shroudColor = if (blockedFlash > 0.02f) {
                        colorAmber
                    } else if (armProgress > 0.02f) {
                        colorVermilion
                    } else {
                        colorTextMuted
                    }
                    shroudRect.set(cx - trackR, cy - trackR, cx + trackR, cy + trackR)
                    ringPaint.strokeWidth = size * 0.026f
                    ringPaint.color = withAlpha(shroudColor, if (blockedFlash > 0.02f) (130 + (blockedFlash * 125).toInt()) else 175)
                    canvas.drawArc(shroudRect, -26f + rotOffset, shroudSweep, false, ringPaint)
                    canvas.drawArc(shroudRect, 154f + rotOffset, shroudSweep, false, ringPaint)

                    // 12 点位机械卡口准星弧
                    ringPaint.strokeWidth = size * 0.016f
                    ringPaint.color = withAlpha(colorVermilion, (70 + pulsePhase * 85).toInt())
                    canvas.drawArc(arcRect, -104f + rotOffset, 28f, false, ringPaint)
                }
            }
        }

        // 5. 物理机械按键帽（带按压下沉缩放）
        canvas.save()
        canvas.scale(pressScale, pressScale, cx, cy)

        val bezelR = size * 0.33f
        fillPaint.shader = null
        fillPaint.color = colorSurfaceRecessed
        canvas.drawCircle(cx, cy, bezelR, fillPaint)

        val capR = size * 0.295f
        fillPaint.shader = RadialGradient(
            cx - capR * 0.22f,
            cy - capR * 0.26f,
            capR * 1.35f,
            if (isPressedInside) colorVermilionDeep else colorSurfacePlate,
            colorSurfaceRecessed,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, capR, fillPaint)
        fillPaint.shader = null

        // 按键帽倒角高光环
        ringPaint.strokeWidth = size * 0.009f
        ringPaint.color = if (isPressedInside) accent else colorBorderHighlight
        canvas.drawCircle(cx, cy, capR, ringPaint)

        // 顶部状态指示灯点
        val ledR = size * 0.022f
        fillPaint.color = accent
        canvas.drawCircle(cx, cy - capR * 0.52f, ledR, fillPaint)

        // 中心主标签与副标签
        mainTextPaint.textSize = size * 0.115f
        mainTextPaint.letterSpacing = 0.12f
        mainTextPaint.color = colorTextPrimary

        subTextPaint.textSize = size * 0.056f
        subTextPaint.letterSpacing = 0.10f
        subTextPaint.color = when (state) {
            State.IDLE -> colorTextSecondary
            else -> accent
        }

        val (title, subtitle) = resolveLabels()
        val mainY = cy + mainTextPaint.textSize * 0.22f
        val subY = mainY + subTextPaint.textSize * 1.55f
        canvas.drawText(title, cx, mainY, mainTextPaint)
        canvas.drawText(subtitle, cx, subY, subTextPaint)

        canvas.restore()
    }

    private fun resolveLabels(): Pair<String, String> {
        if (state == State.IDLE) {
            return when {
                isArmed -> {
                    val sec = String.format(java.util.Locale.US, "%.1fs", armedRemainRatio * (ARMED_WINDOW_MS / 1000f))
                    "ARMED" to (customSubLabel ?: "TAP · $sec")
                }
                armProgress > 0.04f -> "ARM" to "${(armProgress * 100).toInt()}% ↻"
                blockedFlash > 0.05f -> "LOCKED" to "TWIST ↻"
                taskCompletedHint -> "SAFE" to "DONE · LOCK"
                else -> "SAFE" to (customSubLabel ?: "TWIST ↻")
            }
        }
        val defaultPair = when (state) {
            State.IDLE -> "POKE" to "READY"
            State.CHARGING -> "FORCE" to "${(chargeProgress * 100).toInt()}%"
            State.SENDING -> "SYNC" to "LINK..."
            State.SUCCESS -> "SENT" to "ACK OK"
            State.WARNING -> "SKIP" to "CHECK"
            State.ERROR -> "FAIL" to "RETRY"
        }
        return defaultPair.first to (customSubLabel ?: defaultPair.second)
    }

    private fun activeAccentColor(): Int = when (state) {
        State.IDLE -> when {
            isArmed -> colorVermilion
            blockedFlash > 0.05f -> colorAmber
            armProgress > 0.04f -> colorVermilion
            taskCompletedHint -> colorEmerald
            else -> colorTextMuted
        }
        State.CHARGING -> colorAmber
        State.SENDING -> colorVermilion
        State.SUCCESS -> colorEmerald
        State.WARNING -> colorAmber
        State.ERROR -> colorCrimson
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        val a = alpha.coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(startChargeRunnable)
        pressAnimator?.cancel()
        chargeAnimator?.cancel()
        spinAnimator?.cancel()
        pulseAnimator?.cancel()
        shockwaveAnimator?.cancel()
        armSnapAnimator?.cancel()
        armedCountdownAnimator?.cancel()
        blockedFlashAnimator?.cancel()
    }

    companion object {
        private const val CHARGE_DELAY_MS = 180L
        private const val CHARGE_DURATION_MS = 650L
        private const val ARM_TWIST_DEGREES = 72f
        private const val RATCHET_STEPS = 5
        private const val ARMED_WINDOW_MS = 5000L
    }
}
