package com.yolotouchhelp.aimbot.controller
import com.yolotouchhelp.aimbot.model.DetectionInfo

import android.graphics.RectF
import android.util.Log
import com.yolotouchhelp.aimbot.service.FloatService
import com.yolotouchhelp.aimbot.injector.TouchInjectorInterface
import com.yolotouchhelp.aimbot.model.AreaConfig
import com.yolotouchhelp.aimbot.model.AimingState
import com.yolotouchhelp.aimbot.model.BezierMover
import com.yolotouchhelp.aimbot.injector.GyroController

class AimController(
    private val service: FloatService,
    private val touchClient: () -> TouchInjectorInterface?,
    private val savedAreas: () -> List<AreaConfig>,
    private val gyro: () -> GyroController? = { null }
) {
    data class AimSolution(
        val detection: DetectionInfo?,
        val aimX: Float,
        val aimY: Float,
        val usingFallback: Boolean
    )

    companion object {
        private const val TAG = "AimController"
        private const val AREA_INDEX_AIM = 2

        /** 抬起重按的最小间隔：太密会像连点，太疏则准心停住。 */
        private const val REANCHOR_INTERVAL_MS = 110L
    }

    /** 上一次因顶到瞄准区边缘而抬起重按的时间。 */
    private var lastReanchorAtMs = 0L

    // PID parameters
    var kp = 0.30f
    var ki = 0.02f
    var kd = 0.08f
    var pidSamplePeriodMs = 8

    // Aim settings
    var aimMode = 0 // 0=PID, 1=Bezier, 2=Gyro

    // ===== 陀螺仪自瞄（aimMode == 2）=====
    /** 屏幕每 1px 误差对应多少度视角。整条链路唯一需要标定的系数。 */
    var gyroDegPerPx = 0.06f
    /** 全局增益，等价于 PID 的 Kp */
    var gyroGain = 1.0f
    /** 单帧最大转角（度），防甩狙跳帧 */
    var gyroMaxStepDeg = 3f
    var gyroInvertYaw = false
    var gyroInvertPitch = false
    /** 压枪在陀螺仪模式下的折算系数：每单位压枪强度 = 多少度/帧的下压 */
    var gyroRecoilDegPerUnit = 0.05f
    /** 陀螺仪脉冲的平滑（0 = 不平滑） */
    var gyroSmooth = 0.35f

    private var lastGyroStepYaw = 0f
    private var lastGyroStepPitch = 0f

    /** 自动调参专用：给目标点加一个水平偏移，用来制造阶跃激励 */
    @Volatile
    var tuneTargetOffsetX = 0f
    var bezierDuration = 30
    var bezierControlOffset = 0.3f
    var bezierRandomSpread = 0.1f
    var convergeThresh = 10f
    var aimOffsetYRatio = 0f
    var aimSwayAmplitude = 0
    var aimPredictionMultiplier = 0.7f
    var aimHoldEnabled = false
    var recoilEnabled = false
    var recoilStrength = 0f
    var targetLostTolerance = 2
    var showLockRay = false
    var lockBoxThreshold = 0.35f
    var lockCenterWeight = 0.3f
    var moveSmooth = 0.35f
    var deadzoneHoldFrames = 3
    var edgeReturnStrength = 0.25f

    // Class filtering
    var aimClasses: MutableSet<Int> = mutableSetOf()
    var priorityClass: Int = -1
    var classAimOffsets: Map<Int, Float> = emptyMap()
    var boxAimRatio = 0.5f
    var classBoxAimRatios: Map<Int, Float> = emptyMap()

    // State
    val aimingState = AimingState()
    private val bezierMover = BezierMover()
    private var predictionTrackId = -1
    private var predictionLabel = -1
    private var predictionTargetX = Float.NaN
    private var predictionTargetY = Float.NaN
    private var predictedVelocityX = 0f
    private var predictedVelocityY = 0f

    private fun isRecoilActive(): Boolean {
        val client = touchClient() ?: return false
        return if (aimHoldEnabled) client.isFingerInTriggerZone() else false
    }

    private fun currentRecoilOffset(): Float {
        if (!recoilEnabled) return 0f
        if (!isRecoilActive()) return 0f
        // Match the helper implementation: recoilStrength is already the final per-frame offset.
        return recoilStrength.coerceIn(0f, 80f)
    }

    fun selectTarget(dets: List<DetectionInfo>, cx: Float, cy: Float): AimSolution? {
        val candidates = if (priorityClass >= 0) {
            val prioritized = dets.filter { it.classId == priorityClass }
            if (prioritized.isNotEmpty()) prioritized else dets
        } else dets

        val target = selectRawTarget(candidates, cx, cy)
        if (target != null && target.missedFrames <= 0) {
            var (aimX, aimY) = computeAimPoint(target)
            updatePredictionState(target, aimX, aimY)
            applyPrediction(target, aimX, aimY).also {
                aimX = it.first
                aimY = it.second
            }
            aimingState.lastTargetX = aimX
            aimingState.lastTargetY = aimY
            aimingState.lockedMissedFrames = 0
            updateLockedTarget(target)
            val offset = tuneTargetOffsetX
            return AimSolution(target, aimX + offset, aimY, false)
        }

        val lostTolerance = targetLostTolerance.coerceIn(0, 10)
        val hasLock = aimingState.lockedTrackId >= 0 || aimingState.lockedTarget != null
        if (hasLock && !aimingState.lastTargetX.isNaN() && !aimingState.lastTargetY.isNaN() &&
            aimingState.lockedMissedFrames < lostTolerance) {
            aimingState.lockedMissedFrames++
            return AimSolution(
                detection = target,
                aimX = aimingState.lastTargetX,
                aimY = aimingState.lastTargetY,
                usingFallback = true
            )
        }

        clearLockedTarget()
        return null
    }

    fun currentLockRayPoint(): Pair<Float, Float>? {
        if (!showLockRay) return null
        if (aimingState.lastTargetX.isNaN() || aimingState.lastTargetY.isNaN()) return null
        return aimingState.lastTargetX to aimingState.lastTargetY
    }

    private fun selectRawTarget(candidates: List<DetectionInfo>, cx: Float, cy: Float): DetectionInfo? {
        val lockedTrackId = aimingState.lockedTrackId
        if (lockedTrackId >= 0) {
            candidates.firstOrNull { it.trackId == lockedTrackId }?.let { tracked ->
                return tracked
            }
            aimingState.lockedTrackId = -1
        }

        val lock = aimingState.lockedTarget
        if (lock != null) {
            val matched = matchLockedBox(candidates, lock)
            if (matched != null) {
                return matched
            }
            clearLockedTarget()
        }

        var bestDistSq = Float.MAX_VALUE
        var bestDet: DetectionInfo? = null
        for (det in candidates) {
            val r = det.rect
            val bcx = (r.left + r.right) * 0.5f
            val bcy = (r.top + r.bottom) * 0.5f
            val d = (bcx - cx) * (bcx - cx) + (bcy - cy) * (bcy - cy)
            if (d < bestDistSq) {
                bestDistSq = d
                bestDet = det
            }
        }
        return bestDet
    }

    private fun matchLockedBox(candidates: List<DetectionInfo>, lockedRect: RectF): DetectionInfo? {
        var bestDet: DetectionInfo? = null
        var bestScore = 0f
        for (det in candidates) {
            val score = lockedBoxScore(lockedRect, det.rect)
            if (score > bestScore) {
                bestScore = score
                bestDet = det
            }
        }
        return if (bestScore >= lockBoxThreshold.coerceIn(0f, 1f)) bestDet else null
    }

    private fun lockedBoxScore(lockedRect: RectF, rect: RectF): Float {
        val interLeft = maxOf(lockedRect.left, rect.left)
        val interTop = maxOf(lockedRect.top, rect.top)
        val interRight = minOf(lockedRect.right, rect.right)
        val interBottom = minOf(lockedRect.bottom, rect.bottom)
        val interW = maxOf(0f, interRight - interLeft)
        val interH = maxOf(0f, interBottom - interTop)
        val interArea = interW * interH
        val lockedArea = maxOf(1f, lockedRect.width() * lockedRect.height())
        val currentArea = maxOf(1f, rect.width() * rect.height())
        val iou = interArea / maxOf(1f, lockedArea + currentArea - interArea)

        val lockedCenterX = lockedRect.centerX()
        val lockedCenterY = lockedRect.centerY()
        val currentCenterX = rect.centerX()
        val currentCenterY = rect.centerY()
        val lockedDiag = kotlin.math.sqrt(lockedArea)
        val dx = currentCenterX - lockedCenterX
        val dy = currentCenterY - lockedCenterY
        val centerScore = 1f - minOf(1f, kotlin.math.sqrt(dx * dx + dy * dy) / maxOf(1f, lockedDiag))

        val centerWeight = lockCenterWeight.coerceIn(0f, 1f)
        return iou * (1f - centerWeight) + centerScore * centerWeight
    }

    private fun updateLockedTarget(target: DetectionInfo) {
        aimingState.lockedTarget = RectF(target.rect)
        aimingState.lockedTrackId = target.trackId
    }

    private fun updatePredictionState(target: DetectionInfo, aimX: Float, aimY: Float) {
        val identityChanged = when {
            target.trackId >= 0 -> target.trackId != predictionTrackId
            predictionTrackId >= 0 -> true
            else -> target.classId != predictionLabel || predictionTargetX.isNaN() || predictionTargetY.isNaN()
        }
        if (identityChanged) {
            predictionTrackId = target.trackId
            predictionLabel = target.classId
            predictionTargetX = aimX
            predictionTargetY = aimY
            predictedVelocityX = 0f
            predictedVelocityY = 0f
            return
        }

        val kalmanVelocityValid = target.trackId >= 0 &&
            (kotlin.math.abs(target.velocityX) > 0.001f || kotlin.math.abs(target.velocityY) > 0.001f)
        if (kalmanVelocityValid) {
            predictedVelocityX = target.velocityX
            predictedVelocityY = target.velocityY
            predictionTargetX = aimX
            predictionTargetY = aimY
            return
        }

        predictedVelocityX = predictedVelocityX * 0.65f + (aimX - predictionTargetX) * 0.35f
        predictedVelocityY = predictedVelocityY * 0.65f + (aimY - predictionTargetY) * 0.35f
        predictionTargetX = aimX
        predictionTargetY = aimY
    }

    private fun applyPrediction(target: DetectionInfo, aimX: Float, aimY: Float): Pair<Float, Float> {
        val factor = aimPredictionMultiplier.coerceIn(0f, 2f)
        if (factor <= 0f) return aimX to aimY
        val predictedX = aimX + predictedVelocityX * factor
        val predictedY = aimY + predictedVelocityY * factor
        val rect = target.rect
        val padX = rect.width()
        val padY = rect.height()
        return predictedX.coerceIn(rect.left - padX, rect.right + padX) to
            predictedY.coerceIn(rect.top - padY, rect.bottom + padY)
    }

    private fun clearPredictionState() {
        predictionTrackId = -1
        predictionLabel = -1
        predictionTargetX = Float.NaN
        predictionTargetY = Float.NaN
        predictedVelocityX = 0f
        predictedVelocityY = 0f
    }

    private fun clearLockedTarget() {
        aimingState.lockedTarget = null
        aimingState.lockedTrackId = -1
        aimingState.lockedMissedFrames = 0
        aimingState.lastTargetX = Float.NaN
        aimingState.lastTargetY = Float.NaN
        clearPredictionState()
    }

    private fun computeAimPoint(target: DetectionInfo): Pair<Float, Float> {
        val boxH = target.rect.height()
        val tcx = target.rect.centerX()
        val tcy = target.rect.centerY()
        val classOffset = classAimOffsets[target.classId] ?: aimOffsetYRatio
        val classBoxRatio = classBoxAimRatios[target.classId] ?: boxAimRatio
        val aimX = tcx
        val aimY = (tcy - boxH * 0.5f) + boxH * (1f - classBoxRatio) - boxH * classOffset
        return aimX to aimY
    }

    fun executeAiming(targetX: Float, targetY: Float, cx: Float, cy: Float) {
        when (aimMode) {
            1 -> executeAimingBezier(targetX, targetY, cx, cy)
            2 -> executeAimingGyro(targetX, targetY, cx, cy)
            else -> executeAimingPid(targetX, targetY, cx, cy)
        }
    }

    /**
     * 陀螺仪自瞄：不发触摸，只把误差折算成「本帧希望视角转过的角度」写进共享区。
     *
     * 优点是不占手指、不依赖瞄准区、不走触摸链路，因此没有 dragging 行程限制，
     * 也不会有 uinput 多点触控被游戏识别成异常输入的问题。
     *
     * 方向约定（默认，可在面板里翻转）：
     *   屏幕 X 向右为正 → yaw 增大
     *   屏幕 Y 向下为正 → pitch 增大（低头方向）
     */
    private fun executeAimingGyro(targetX: Float, targetY: Float, cx: Float, cy: Float) {
        // 陀螺仪链路没起来就退回触摸自瞄，别让「选了陀螺仪但没注入」变成完全不跟手
        val g = gyro()
        if (g == null || !g.injected) {
            executeAimingPid(targetX, targetY, cx, cy)
            return
        }

        val errorX = targetX - cx
        val errorY = targetY - cy
        val converged = Math.abs(errorX) < convergeThresh && Math.abs(errorY) < convergeThresh

        if (converged) {
            lastGyroStepYaw = 0f
            lastGyroStepPitch = 0f
            g.clearPulse()
            return
        }

        var stepYaw = errorX * gyroDegPerPx * gyroGain
        var stepPitch = errorY * gyroDegPerPx * gyroGain

        // 压枪：只在按住触发区时生效，和触摸链路保持同一套激活条件
        if (recoilEnabled && isRecoilActive()) {
            stepPitch += recoilStrength * gyroRecoilDegPerUnit
        }
        if (aimSwayAmplitude > 0) {
            stepPitch += computeSway() * gyroDegPerPx
        }

        if (gyroInvertYaw) stepYaw = -stepYaw
        if (gyroInvertPitch) stepPitch = -stepPitch

        val smooth = gyroSmooth.coerceIn(0f, 0.9f)
        stepYaw = lastGyroStepYaw * smooth + stepYaw * (1f - smooth)
        stepPitch = lastGyroStepPitch * smooth + stepPitch * (1f - smooth)
        lastGyroStepYaw = stepYaw
        lastGyroStepPitch = stepPitch

        val maxStep = gyroMaxStepDeg.coerceIn(0.2f, 30f)
        stepYaw = stepYaw.coerceIn(-maxStep, maxStep)
        stepPitch = stepPitch.coerceIn(-maxStep, maxStep)

        g.pulse(stepYaw, stepPitch)
    }

    private fun executeAimingBezier(targetX: Float, targetY: Float, cx: Float, cy: Float) {
        val errorX = targetX - cx
        val errorY = targetY - cy

        if (!aimingState.pointerDown) {
            if (Math.abs(errorX) < convergeThresh && Math.abs(errorY) < convergeThresh) return

            val aimArea = savedAreas().getOrNull(AREA_INDEX_AIM)
            if (aimArea != null) {
                aimingState.centerX = aimArea.x + (Math.random() * aimArea.width).toFloat()
                aimingState.centerY = aimArea.y + (Math.random() * aimArea.height).toFloat()
            } else {
                aimingState.centerX = cx
                aimingState.centerY = cy
            }
            aimingState.startX = aimingState.centerX
            aimingState.startY = aimingState.centerY

            touchClient()?.swipe(aimingState.centerX.toInt(), aimingState.centerY.toInt(), aimingState.centerX.toInt(), aimingState.centerY.toInt(), 0)
            aimingState.pointerDown = true
            val now = System.currentTimeMillis()
            val dist = Math.sqrt((errorX * errorX + errorY * errorY).toDouble()).toFloat()
            val duration = (bezierDuration * 5 + dist * 0.3f).toInt().coerceIn(200, 800)
            bezierMover.start(now, now + duration)
        } else {
            if (Math.abs(errorX) < convergeThresh && Math.abs(errorY) < convergeThresh) {
                aimingState.lastMoveX = 0f
                aimingState.lastMoveY = 0f
                if (aimingState.pointerDown && aimingState.deadzoneFrames++ >= deadzoneHoldFrames.coerceIn(0, 30)) {
                    releaseAimPointer()
                }
                return
            }
            aimingState.deadzoneFrames = 0

            if (!bezierMover.isActive()) {
                val now = System.currentTimeMillis()
                val dist = Math.sqrt((errorX * errorX + errorY * errorY).toDouble()).toFloat()
                val duration = (bezierDuration * 5 + dist * 0.3f).toInt().coerceIn(200, 800)
                bezierMover.start(now, now + duration)
            }
            val t = bezierMover.tickRatio(System.currentTimeMillis())
            var moveX = errorX * t
            var moveY = errorY * t
            moveY += currentRecoilOffset()
            if (aimSwayAmplitude > 0) moveY += computeSway()
            val smooth = moveSmooth.coerceIn(0f, 0.95f)
            moveX = aimingState.lastMoveX * smooth + moveX * (1f - smooth)
            moveY = aimingState.lastMoveY * smooth + moveY * (1f - smooth)
            aimingState.lastMoveX = moveX
            aimingState.lastMoveY = moveY
            aimingState.centerX += moveX
            aimingState.centerY += moveY
            val clamped = clampToAimArea()
            if (clamped) {
                // 顶到瞄准区边缘：本帧不再发送移动（否则准心停住还高频微抖），改由重按续上行程。
                reanchorAimPointer(targetX, targetY)
                return
            }
            if (applyDragSafety()) return
            touchClient()?.moveTo(aimingState.centerX.toInt(), aimingState.centerY.toInt())
        }
    }

    private fun executeAimingPid(targetX: Float, targetY: Float, cx: Float, cy: Float) {
        val errorX = targetX - cx
        val errorY = targetY - cy
        if (!aimingState.pointerDown) {
            if (Math.abs(errorX) < convergeThresh && Math.abs(errorY) < convergeThresh) return
            val aimArea = savedAreas().getOrNull(AREA_INDEX_AIM)
            if (aimArea != null) {
                aimingState.centerX = aimArea.x + (Math.random() * aimArea.width).toFloat()
                aimingState.centerY = aimArea.y + (Math.random() * aimArea.height).toFloat()
            } else {
                aimingState.centerX = cx
                aimingState.centerY = cy
            }
            aimingState.startX = aimingState.centerX
            aimingState.startY = aimingState.centerY
            aimingState.prevErrorX = 0f
            aimingState.prevErrorY = 0f
            aimingState.integralX = 0f
            aimingState.integralY = 0f
            touchClient()?.swipe(aimingState.centerX.toInt(), aimingState.centerY.toInt(), aimingState.centerX.toInt(), aimingState.centerY.toInt(), 0)
            aimingState.pointerDown = true
            Log.d(TAG, "aim DOWN at (${aimingState.centerX}, ${aimingState.centerY}) target=($targetX, $targetY)")
        } else {
            if (Math.abs(errorX) < convergeThresh && Math.abs(errorY) < convergeThresh) {
                aimingState.lastMoveX = 0f
                aimingState.lastMoveY = 0f
                if (aimingState.pointerDown && aimingState.deadzoneFrames++ >= deadzoneHoldFrames.coerceIn(0, 30)) {
                    releaseAimPointer()
                    Log.d(TAG, "aim converged error=($errorX, $errorY)")
                }
                return
            }
            aimingState.deadzoneFrames = 0
            if (errorX * aimingState.prevErrorX <= 0) aimingState.integralX = 0f
            if (errorY * aimingState.prevErrorY <= 0) aimingState.integralY = 0f
            val samplePeriod = (pidSamplePeriodMs.coerceIn(1, 1000) / 1000.0f).coerceAtLeast(0.001f)
            aimingState.integralX += errorX * samplePeriod
            aimingState.integralY += errorY * samplePeriod
            val integralLimit = 100f
            aimingState.integralX = aimingState.integralX.coerceIn(-integralLimit, integralLimit)
            aimingState.integralY = aimingState.integralY.coerceIn(-integralLimit, integralLimit)
            val derivX = (errorX - aimingState.prevErrorX) / samplePeriod
            val derivY = (errorY - aimingState.prevErrorY) / samplePeriod
            var moveX = errorX * kp + aimingState.integralX * ki + derivX * kd
            var moveY = errorY * kp + aimingState.integralY * ki + derivY * kd
            moveY += currentRecoilOffset()
            if (aimSwayAmplitude > 0) moveY += computeSway()
            val smooth = moveSmooth.coerceIn(0f, 0.95f)
            moveX = aimingState.lastMoveX * smooth + moveX * (1f - smooth)
            moveY = aimingState.lastMoveY * smooth + moveY * (1f - smooth)
            aimingState.lastMoveX = moveX
            aimingState.lastMoveY = moveY
            aimingState.prevErrorX = errorX
            aimingState.prevErrorY = errorY
            val maxPerFrame = 1200f
            val moveDist = Math.sqrt((moveX * moveX + moveY * moveY).toDouble()).toFloat()
            if (moveDist > maxPerFrame) {
                moveX = moveX / moveDist * maxPerFrame
                moveY = moveY / moveDist * maxPerFrame
            }
            aimingState.centerX += moveX
            aimingState.centerY += moveY
            val clamped = clampToAimArea()
            if (clamped) {
                // 同贝塞尔分支：顶到边缘就不发移动，抬起后重新按下。
                reanchorAimPointer(targetX, targetY)
                return
            }
            if (applyDragSafety()) return
            touchClient()?.moveTo(aimingState.centerX.toInt(), aimingState.centerY.toInt())
        }
    }

    private fun computeSway(): Float {
        if (aimSwayAmplitude <= 0) return 0f
        if (aimingState.swayPulse > 0) {
            aimingState.swayPulse--
            val half = aimingState.swayDuration / 2
            val t = if (aimingState.swayPulse > half) (aimingState.swayDuration - aimingState.swayPulse) / half.toFloat() else aimingState.swayPulse / half.toFloat()
            val sway = aimingState.swayDir * aimSwayAmplitude * t
            if (aimingState.swayPulse == 0) aimingState.swayTimer = (30..90).random()
            return sway
        } else {
            aimingState.swayTimer--
            if (aimingState.swayTimer <= 0) {
                aimingState.swayDuration = (6..16).random()
                aimingState.swayPulse = aimingState.swayDuration
                aimingState.swayDir = if (Math.random() > 0.5f) 1f else -1f
            }
            return 0f
        }
    }

    private fun applyDragSafety(): Boolean {
        val dx = aimingState.centerX - aimingState.startX
        val dy = aimingState.centerY - aimingState.startY
        val dragDist = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        if (dragDist > aimingState.maxDragDist) {
            touchClient()?.lift()
            aimingState.pointerDown = false
            aimingState.lockedTarget = null
            aimingState.lockedTrackId = -1
            bezierMover.cancel()
            Log.d(TAG, "aim edge lift at (${aimingState.centerX}, ${aimingState.centerY}) drag=$dragDist")
            return true
        }
        return false
    }

    private fun clampToAimArea(): Boolean {
        val aimArea = savedAreas().getOrNull(AREA_INDEX_AIM) ?: return false
        val minX = aimArea.x.toFloat()
        val maxX = (aimArea.x + aimArea.width).toFloat()
        val minY = aimArea.y.toFloat()
        val maxY = (aimArea.y + aimArea.height).toFloat()
        val oldX = aimingState.centerX
        val oldY = aimingState.centerY
        aimingState.centerX = aimingState.centerX.coerceIn(minX, maxX)
        aimingState.centerY = aimingState.centerY.coerceIn(minY, maxY)
        val clamped = aimingState.centerX != oldX || aimingState.centerY != oldY
        if (clamped && edgeReturnStrength > 0f) {
            val areaCx = minX + (maxX - minX) * 0.5f
            val areaCy = minY + (maxY - minY) * 0.5f
            aimingState.centerX += (areaCx - aimingState.centerX) * edgeReturnStrength.coerceIn(0f, 1f)
            aimingState.centerY += (areaCy - aimingState.centerY) * edgeReturnStrength.coerceIn(0f, 1f)
            aimingState.centerX = aimingState.centerX.coerceIn(minX, maxX)
            aimingState.centerY = aimingState.centerY.coerceIn(minY, maxY)
        }
        return clamped
    }

    private fun releaseAimPointer() {
        touchClient()?.lift()
        aimingState.pointerDown = false
        aimingState.deadzoneFrames = 0
        aimingState.lastMoveX = 0f
        aimingState.lastMoveY = 0f
    }

    /**
     * 触点顶到瞄准区边缘时，抬起手指并从瞄准区内侧重新按下，让这一段拖动重新有行程。
     *
     * 之前在边缘处每帧都把同一个坐标发给触摸链路：准心不再移动（看起来卡死），而边界回中与
     * PID 又互相拉扯，就成了「极小幅度、频率很高」的抖动。重新按下时选在目标前进方向的反侧，
     * 这样一次拖动能用满整个瞄准区的行程，而不是一按就又贴到同一条边上。
     */
    private fun reanchorAimPointer(targetX: Float, targetY: Float): Boolean {
        val aimArea = savedAreas().getOrNull(AREA_INDEX_AIM) ?: return false
        val now = System.currentTimeMillis()
        if (now - lastReanchorAtMs < REANCHOR_INTERVAL_MS) return false
        lastReanchorAtMs = now

        val marginX = (aimArea.width * 0.16f).coerceAtLeast(6f)
        val marginY = (aimArea.height * 0.16f).coerceAtLeast(6f)
        val left = aimArea.x.toFloat()
        val top = aimArea.y.toFloat()
        val right = (aimArea.x + aimArea.width).toFloat()
        val bottom = (aimArea.y + aimArea.height).toFloat()

        val startX = when {
            targetX > aimingState.centerX -> left + marginX
            targetX < aimingState.centerX -> right - marginX
            else -> left + (right - left) * 0.5f
        }
        val startY = when {
            targetY > aimingState.centerY -> top + marginY
            targetY < aimingState.centerY -> bottom - marginY
            else -> top + (bottom - top) * 0.5f
        }

        touchClient()?.lift()
        aimingState.centerX = startX
        aimingState.centerY = startY
        aimingState.startX = startX
        aimingState.startY = startY
        aimingState.prevErrorX = 0f
        aimingState.prevErrorY = 0f
        aimingState.integralX = 0f
        aimingState.integralY = 0f
        aimingState.lastMoveX = 0f
        aimingState.lastMoveY = 0f
        aimingState.deadzoneFrames = 0
        bezierMover.cancel()
        touchClient()?.swipe(startX.toInt(), startY.toInt(), startX.toInt(), startY.toInt(), 0)
        aimingState.pointerDown = true
        Log.d(TAG, "aim re-anchor at ($startX, $startY) target=($targetX, $targetY)")
        return true
    }

    fun lift() {
        releaseAimPointer()
        clearLockedTarget()
        lastGyroStepYaw = 0f
        lastGyroStepPitch = 0f
        gyro()?.clearPulse()
    }

    fun reset() {
        aimingState.reset()
        bezierMover.cancel()
        clearPredictionState()
        lastGyroStepYaw = 0f
        lastGyroStepPitch = 0f
        gyro()?.clearPulse()
    }
}

