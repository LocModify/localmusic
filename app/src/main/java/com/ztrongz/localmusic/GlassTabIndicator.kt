package com.ztrongz.localmusic

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import androidx.core.view.doOnLayout
import kotlin.math.PI
import kotlin.math.sin

/**
 * Viên kính trượt giữa các chip tab như giọt nước:
 * - Mép "dẫn đầu" chạy nhanh và vọt nhẹ qua đích (overshoot)
 * - Mép "theo sau" chạy chậm hơn một nhịp -> viên kính bị kéo giãn rồi co lại
 * - Giữa chuyến đi viên kính hơi bẹp xuống (squash)
 *
 * Giả định: các chip rộng bằng nhau (layout_weight = 1) và indicator nằm cùng
 * FrameLayout với hàng chip, cùng gốc tọa độ với hàng chip.
 */
class GlassTabIndicator(
    private val indicator: View,
    private val chips: List<View>
) {
    private var animator: ValueAnimator? = null
    private var baseWidth = 0f
    private var curL = 0f
    private var curR = 0f
    private var currentIndex = 0
    private var placed = false

    private val lead = OvershootInterpolator(1.25f)
    private val trail = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)

    init {
        // Đặt viên kính vào đúng chip đầu tiên khi layout xong, và đặt lại khi xoay màn hình / đổi kích thước
        chips.last().doOnLayout { place(currentIndex) }
        (chips[0].parent as View).addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (placed && (r - l) != (or - ol) && animator?.isRunning != true) place(currentIndex)
        }
    }

    private fun place(index: Int) {
        val chip = chips[index]
        if (chip.width == 0 || chip.height == 0) return
        baseWidth = chip.width.toFloat()
        val lp = indicator.layoutParams
        if (lp.width != chip.width || lp.height != chip.height) {
            lp.width = chip.width
            lp.height = chip.height
            indicator.layoutParams = lp
        }
        indicator.pivotX = 0f
        indicator.pivotY = chip.height / 2f
        indicator.translationY = chip.top.toFloat()
        apply(chip.left.toFloat(), chip.right.toFloat(), 1f)
        placed = true
    }

    private fun apply(l: Float, r: Float, scaleY: Float) {
        curL = l
        curR = r
        indicator.translationX = l
        indicator.scaleX = ((r - l) / baseWidth).coerceAtLeast(0.2f)
        indicator.scaleY = scaleY
    }

    fun select(index: Int, animate: Boolean = true) {
        if (index < 0 || index >= chips.size) return
        val chip = chips[index]
        if (!placed || chip.width == 0) {
            currentIndex = index
            return
        }
        currentIndex = index

        val toL = chip.left.toFloat()
        val toR = chip.right.toFloat()
        if (!animate) {
            animator?.cancel()
            apply(toL, toR, 1f)
            return
        }
        if (curL == toL && curR == toR) return

        val fromL = curL
        val fromR = curR
        val goingRight = toL > fromL

        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 520
            interpolator = LinearInterpolator()
            addUpdateListener {
                val t = it.animatedFraction
                // Mép dẫn đầu: nhanh + vọt; mép theo sau: trễ ~12% thời gian rồi mới chạy
                val leadT = lead.getInterpolation(t)
                val trailT = trail.getInterpolation(((t - 0.12f) / 0.88f).coerceIn(0f, 1f))
                val l = fromL + (toL - fromL) * (if (goingRight) trailT else leadT)
                val r = fromR + (toR - fromR) * (if (goingRight) leadT else trailT)
                val squash = 1f - 0.08f * sin(PI.toFloat() * t)
                apply(l, r, squash)
            }
            start()
        }
    }
}
