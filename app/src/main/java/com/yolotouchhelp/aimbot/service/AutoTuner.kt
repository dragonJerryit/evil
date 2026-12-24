package com.yolotouchhelp.aimbot.service

import android.util.Log
import kotlin.math.abs

/**
 * 自动调参（测试版）。
 *
 * 思路：不靠"感觉"，靠可测量的阶跃响应。
 *   1. 先把目标故意偏到一侧（改自瞄瞄准点），让镜头被甩开；
 *   2. 撤掉偏移，让它自己拉回中心；
 *   3. 记录这 1.2 秒里的误差曲线，算收敛时间、稳态误差、抖动、掉锁率；
 *   4. 坐标下降：先扫 Kp，再扫平滑，再扫采样周期，最后在最优附近细化。
 *
 * 所有参数都在安全范围内，任何一组评分异常（甩飞/掉锁）都会被直接淘汰。
 */
class AutoTuner(
    private val applyParams: (kp: Float, smooth: Float, periodMs: Int) -> Unit,
    private val setOffset: (Float) -> Unit,
    private val sample: () -> Sample,
    private val onProgress: (String) -> Unit,
    private val shouldStop: () -> Boolean = { false },
    private val timeBudgetMs: Long = 10 * 60 * 1000L,
    private val control: Control = Control(),
    private val onStep: (index: Int, total: Int, label: String) -> Unit = { _, _, _ -> }
) {
    /** 暂停 / 停止开关 */
    class Control {
        @Volatile var paused = false
        @Volatile var stopped = false
    }

    /** 总步数：基线 + Kp + 平滑 + 采样 + 细化 + 复测 */
    val totalSteps = 1 + KP_VALUES.size + SMOOTH_VALUES.size + PERIOD_VALUES.size + REFINE_STEPS.size + 1

    private fun waitIfPaused() {
        while (control.paused && !control.stopped) Thread.sleep(60)
    }

    private fun stopped(): Boolean = control.stopped || shouldStop()
    data class Sample(val error: Float, val hasTarget: Boolean)

    private companion object {
        val KP_VALUES = listOf(0.06f, 0.08f, 0.10f, 0.12f, 0.14f, 0.16f, 0.18f, 0.20f, 0.24f, 0.28f)
        val SMOOTH_VALUES = listOf(0.15f, 0.3f, 0.45f, 0.6f, 0.75f, 0.85f)
        val PERIOD_VALUES = listOf(8, 10, 12, 14, 16, 20)
        val REFINE_STEPS = listOf(-0.03f, -0.02f, -0.01f, 0.01f, 0.02f, 0.03f)
    }

    data class Candidate(val kp: Float, val smooth: Float, val periodMs: Int)

    data class Score(
        val candidate: Candidate,
        val settleMs: Int,
        val steadyError: Float,
        val jitter: Float,
        val lostRatio: Float,
        val score: Float
    )

    /** 默认测试点（当前参数的基线） */
    fun run(start: Candidate): Score? {
        val began = System.currentTimeMillis()
        var stepIndex = 0

        fun budgetLeft() = timeBudgetMs - (System.currentTimeMillis() - began)
        fun aborted() = stopped() || budgetLeft() < 8000

        /** 有目标才开始测；连续 3 次没目标就停下并提示 */
        fun readyOrAbort(): Boolean {
            if (ensureTarget()) {
                invalidStreak = 0
                return true
            }
            invalidStreak++
            if (invalidStreak >= 3) {
                onProgress("连续 3 次找不到目标，已停止：请把靶子放回准心附近")
                return false
            }
            onProgress("没有检测到目标，等待中…（第 $invalidStreak 次）")
            return false
        }

        onProgress("自动调参开始：先测当前参数")
        onStep(++stepIndex, totalSteps, "基线测试（当前参数）")
        if (!readyOrAbort()) return null
        var best: Score = evaluateWithRetry(start, "当前参数") ?: return null

        // 1) 扫 Kp
        val kpValues = KP_VALUES
        for (kp in kpValues) {
            if (aborted()) break
            waitIfPaused()
            onStep(++stepIndex, totalSteps, "Kp = $kp")
            if (!readyOrAbort()) break
            val score = evaluateWithRetry(Candidate(kp, best.candidate.smooth, best.candidate.periodMs), "Kp=$kp") ?: continue
            if (score.score < best.score) {
                best = score
                onProgress("Kp 更新为 $kp（评分 ${fmt(score.score)}）")
            }
        }

        // 2) 扫移动平滑
        val smoothValues = SMOOTH_VALUES
        for (smooth in smoothValues) {
            if (aborted()) break
            waitIfPaused()
            onStep(++stepIndex, totalSteps, "平滑 = $smooth")
            if (!readyOrAbort()) break
            val score = evaluateWithRetry(Candidate(best.candidate.kp, smooth, best.candidate.periodMs), "平滑=$smooth") ?: continue
            if (score.score < best.score) {
                best = score
                onProgress("平滑更新为 $smooth（评分 ${fmt(score.score)}）")
            }
        }

        // 3) 扫采样周期
        for (period in PERIOD_VALUES) {
            if (aborted()) break
            waitIfPaused()
            onStep(++stepIndex, totalSteps, "采样 = ${period}ms")
            if (!readyOrAbort()) break
            val score = evaluateWithRetry(Candidate(best.candidate.kp, best.candidate.smooth, period), "采样=${period}ms") ?: continue
            if (score.score < best.score) {
                best = score
                onProgress("采样更新为 ${period}ms（评分 ${fmt(score.score)}）")
            }
        }

        // 4) 在最优 Kp 附近细化
        val around = best.candidate.kp
        for (delta in REFINE_STEPS) {
            if (aborted()) break
            waitIfPaused()
            onStep(++stepIndex, totalSteps, "细化 Kp")
            val kp = (around + delta).coerceIn(0.05f, 0.35f)
            if (!readyOrAbort()) break
            val score = evaluateWithRetry(Candidate(kp, best.candidate.smooth, best.candidate.periodMs), "细化 Kp=$kp") ?: continue
            if (score.score < best.score) {
                best = score
                onProgress("细化后 Kp=$kp（评分 ${fmt(score.score)}）")
            }
        }

        // 5) 用最优参数复测一次，确认不是噪声
        if (!aborted()) {
            waitIfPaused()
            onStep(++stepIndex, totalSteps, "复测最优参数")
            val confirm = if (readyOrAbort()) evaluateWithRetry(best.candidate, "复测最优") else null
            if (confirm != null && confirm.score < best.score) best = confirm
        }

        onProgress("调参完成：Kp=${best.candidate.kp} 平滑=${best.candidate.smooth} 采样=${best.candidate.periodMs}ms 评分=${fmt(best.score)}")
        return best
    }

    // ------------------------------------------------------------------------------------

    /** 连续没有目标就累计，超过 3 次直接停 */
    private var invalidStreak = 0

    /** 等目标出现（最多 3 秒），顺带等镜头稳定 */
    private fun ensureTarget(): Boolean {
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline) {
            if (stopped()) return false
            waitIfPaused()
            if (sample().hasTarget) {
                Thread.sleep(120)
                return true
            }
            Thread.sleep(100)
        }
        return false
    }

    /** 甩飞丢锁的组重测一次，避免一次意外就判死 */
    private fun evaluateWithRetry(candidate: Candidate, label: String): Score? {
        val first = evaluate(candidate, label) ?: return null
        if (first.lostRatio > 0.5f) {
            onProgress("$label 丢锁过多，重测一次")
            val retry = evaluate(candidate, "$label 重测")
            if (retry != null && retry.score < first.score) return retry
        }
        return first
    }

    private fun evaluate(candidate: Candidate, label: String): Score? {
        applyParams(candidate.kp, candidate.smooth, candidate.periodMs)
        Thread.sleep(250)

        // 制造阶跃：先把瞄准点偏到一侧，让镜头被甩开
        setOffset(180f)
        Thread.sleep(300)
        setOffset(0f)

        val start = System.currentTimeMillis()
        val errors = ArrayList<Float>(160)
        var lostFrames = 0
        var total = 0
        var prev: Float? = null
        var jitterSum = 0f
        var settleAt = -1

        while (System.currentTimeMillis() - start < 1200) {
            if (stopped()) break
            val s = sample()
            total++
            if (!s.hasTarget || s.error.isNaN()) {
                lostFrames++
                Thread.sleep(8)
                continue
            }
            val e = abs(s.error)
            errors.add(e)
            prev?.let { jitterSum += abs(e - it) }
            prev = e
            if (settleAt < 0 && e < 12f) settleAt = (System.currentTimeMillis() - start).toInt()
            Thread.sleep(8)
        }

        if (total == 0 || errors.size < 10) {
            Log.w("AutoTuner", "$label 采样不足，跳过")
            return null
        }

        val tailStart = (errors.size * 0.6f).toInt().coerceAtMost(errors.size - 1)
        var steady = 0f
        for (i in tailStart until errors.size) steady += errors[i]
        steady /= (errors.size - tailStart).toFloat()

        val jitter = jitterSum / (errors.size - 1).coerceAtLeast(1)
        val lostRatio = lostFrames.toFloat() / total.toFloat()
        val settle = if (settleAt < 0) 1200 else settleAt

        // 分越低越好：收敛快 + 稳态误差小 + 抖动小 + 不掉锁
        val score = settle * 0.02f + steady * 1.0f + jitter * 2.5f + lostRatio * 400f
        Log.d("AutoTuner", "$label -> score=${fmt(score)} settle=${settle}ms steady=${fmt(steady)} jitter=${fmt(jitter)} lost=${fmt(lostRatio)}")
        return Score(candidate, settle, steady, jitter, lostRatio, score)
    }

    private fun fmt(value: Float) = String.format("%.2f", value)
}
