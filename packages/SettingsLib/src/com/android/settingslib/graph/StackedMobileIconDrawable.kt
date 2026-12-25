/*
 * Copyright (C) 2025 The Android Open Source Project
 * Copyright (C) 2026 OneirAeon
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settingslib.graph

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android 16 stacked dual-SIM mobile signal icon drawable.
 *
 * Ported from AOSP Android 16 SystemUI Compose StackedMobileIconCanvas geometry to a standalone
 * Canvas Drawable for Android 14 ModernStatusBarMobileView / MobileIconBinder.
 */
class StackedMobileIconDrawable(context: Context) : Drawable() {

    private val resources = context.resources
    private val rect = RectF()

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
        blendMode = BlendMode.CLEAR
    }

    private var tintList: ColorStateList? = null
    private var tintColor: Int = Color.WHITE
    private var drawableAlpha: Int = 255

    private var primaryLevel: Int = 0
    private var primaryNumberOfLevels: Int = DEFAULT_NUM_LEVELS
    private var primaryShowExclamation: Boolean = false
    private var secondaryLevel: Int = 0
    private var secondaryNumberOfLevels: Int = DEFAULT_NUM_LEVELS

    /**
     * Updates the primary (active) and secondary SIM signal states.
     *
     * @return true if the intrinsic width changed (4-bar <-> 5-bar transition).
     */
    fun setState(
        primaryLevel: Int,
        primaryNumberOfLevels: Int,
        primaryShowExclamation: Boolean,
        secondaryLevel: Int,
        secondaryNumberOfLevels: Int,
    ): Boolean {
        val oldBars = currentNumberOfBars()
        val changed =
            this.primaryLevel != primaryLevel ||
                this.primaryNumberOfLevels != primaryNumberOfLevels ||
                this.primaryShowExclamation != primaryShowExclamation ||
                this.secondaryLevel != secondaryLevel ||
                this.secondaryNumberOfLevels != secondaryNumberOfLevels

        this.primaryLevel = primaryLevel
        this.primaryNumberOfLevels = primaryNumberOfLevels
        this.primaryShowExclamation = primaryShowExclamation
        this.secondaryLevel = secondaryLevel
        this.secondaryNumberOfLevels = secondaryNumberOfLevels

        val newBars = currentNumberOfBars()
        if (changed) {
            invalidateSelf()
        }
        return oldBars != newBars
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        val numberOfBars = currentNumberOfBars()
        val fiveBars = numberOfBars == 5
        val logicalWidth = if (fiveBars) ICON_WIDTH_FIVE_BARS else ICON_WIDTH_FOUR_BARS
        val totalLogicalWidth = logicalWidth + START_PADDING
        val horizontalPadding =
            if (fiveBars) HORIZONTAL_PADDING_FIVE_BARS else HORIZONTAL_PADDING_FOUR_BARS
        val baseBarHeight =
            if (fiveBars) BAR_BASE_HEIGHT_FIVE_BARS else BAR_BASE_HEIGHT_FOUR_BARS

        val scale = min(b.width() / totalLogicalWidth, b.height() / VIEWPORT_HEIGHT)
        if (scale <= 0f) return

        val dx = b.left + (b.width() - totalLogicalWidth * scale) / 2f
        val dy = b.top + (b.height() - ICON_HEIGHT * scale) / 2f

        val baseAlpha = (Color.alpha(tintColor) * drawableAlpha) / 255
        val activeColor = withAlpha(tintColor, baseAlpha)
        val inactiveColor = withAlpha(tintColor, (baseAlpha * INACTIVE_ALPHA_FRACTION).roundToInt())

        val saveCount =
            if (primaryShowExclamation) {
                canvas.saveLayer(
                    b.left.toFloat(),
                    b.top.toFloat(),
                    b.right.toFloat(),
                    b.bottom.toFloat(),
                    null,
                )
            } else {
                canvas.save()
            }

        canvas.translate(dx, dy)
        canvas.scale(scale, scale)

        if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            canvas.scale(-1f, 1f, totalLogicalWidth / 2f, ICON_HEIGHT / 2f)
        }

        val totalPaddingWidth = horizontalPadding * (numberOfBars - 1)
        val barWidth = (logicalWidth - totalPaddingWidth) / numberOfBars
        val cornerRadius = barWidth / 2f
        val dotY = ICON_HEIGHT - SECONDARY_BAR_HEIGHT

        var xOffset = START_PADDING
        for (bar in 1..numberOfBars) {
            // Bottom dots representing secondary SIM
            if (bar <= secondaryNumberOfLevels) {
                barPaint.color = if (secondaryLevel >= bar) activeColor else inactiveColor
                rect.set(xOffset, dotY, xOffset + barWidth, dotY + SECONDARY_BAR_HEIGHT)
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, barPaint)
            }

            // Top bars representing primary SIM
            if (bar <= primaryNumberOfLevels) {
                val barHeight = baseBarHeight + (BARS_LEVEL_INCREMENT * (bar - 1))
                val barY = dotY - BARS_VERTICAL_PADDING - barHeight
                barPaint.color = if (primaryLevel >= bar) activeColor else inactiveColor
                rect.set(xOffset, barY, xOffset + barWidth, barY + barHeight)
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, barPaint)
            }

            xOffset += barWidth + horizontalPadding
        }

        if (primaryShowExclamation) {
            drawExclamationCutout(canvas, totalLogicalWidth, activeColor)
        }

        canvas.restoreToCount(saveCount)
    }

    private fun drawExclamationCutout(canvas: Canvas, logicalWidth: Float, activeColor: Int) {
        val radius = EXCLAMATION_DIAMETER / 2f
        val totalHeight = EXCLAMATION_HEIGHT + EXCLAMATION_VERTICAL_SPACING + EXCLAMATION_DIAMETER
        val dotCenterX = logicalWidth - EXCLAMATION_HORIZONTAL_OFFSET
        val dotCenterY = ICON_HEIGHT - radius
        val markLeft = dotCenterX - radius
        val markTop = ICON_HEIGHT - totalHeight
        val cutoutCenterY = ICON_HEIGHT - (totalHeight / 2f)

        // Transparent halo cutout
        canvas.drawCircle(dotCenterX, cutoutCenterY, EXCLAMATION_CUTOUT_RADIUS, clearPaint)

        // Exclamation mark bar and dot
        barPaint.color = activeColor
        rect.set(markLeft, markTop, markLeft + EXCLAMATION_DIAMETER, markTop + EXCLAMATION_HEIGHT)
        canvas.drawRoundRect(rect, radius, radius, barPaint)
        canvas.drawCircle(dotCenterX, dotCenterY, radius, barPaint)
    }

    override fun setAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(0, 255)
        if (drawableAlpha != clamped) {
            drawableAlpha = clamped
            invalidateSelf()
        }
    }

    override fun getAlpha(): Int = drawableAlpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        barPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun getColorFilter(): ColorFilter? = barPaint.colorFilter

    override fun setTintList(tint: ColorStateList?) {
        tintList = tint
        if (updateTintColor()) {
            invalidateSelf()
        }
    }

    override fun setTintMode(tintMode: PorterDuff.Mode?) {
        // Tint color is applied directly to active/inactive paints.
    }

    override fun setTintBlendMode(blendMode: BlendMode?) {
        // Tint color is applied directly to active/inactive paints.
    }

    override fun isStateful(): Boolean = (tintList?.isStateful == true) || super.isStateful()

    override fun onStateChange(state: IntArray): Boolean {
        val changed = updateTintColor()
        if (changed) {
            invalidateSelf()
        }
        return changed || super.onStateChange(state)
    }

    override fun onLayoutDirectionChanged(layoutDirection: Int): Boolean {
        invalidateSelf()
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicHeight(): Int {
        return (VIEWPORT_HEIGHT * currentScaledDensity()).roundToInt().coerceAtLeast(1)
    }

    override fun getIntrinsicWidth(): Int {
        val logicalWidth =
            if (currentNumberOfBars() == 5) ICON_WIDTH_FIVE_BARS else ICON_WIDTH_FOUR_BARS
        return ((logicalWidth + START_PADDING) * currentScaledDensity()).roundToInt().coerceAtLeast(1)
    }

    private fun currentNumberOfBars(): Int {
        return (max(primaryNumberOfLevels, secondaryNumberOfLevels) - 1).coerceIn(4, 5)
    }

    private fun currentScaledDensity(): Float {
        val dm = resources.displayMetrics
        return if (dm.scaledDensity > 0f) dm.scaledDensity else dm.density.coerceAtLeast(1f)
    }

    private fun updateTintColor(): Boolean {
        val resolved = tintList?.getColorForState(state, tintList!!.defaultColor) ?: Color.WHITE
        if (tintColor != resolved) {
            tintColor = resolved
            return true
        }
        return false
    }

    companion object {
        private const val DEFAULT_NUM_LEVELS = 5
        private const val INACTIVE_ALPHA_FRACTION = 0.3f

        // Matches status_bar_mobile_signal_size (15sp) while keeping A16 glyph height at 12sp
        private const val VIEWPORT_HEIGHT = 15f
        private const val ICON_HEIGHT = 12f
        private const val BARS_VERTICAL_PADDING = 1.5f
        private const val BARS_LEVEL_INCREMENT = 1f
        private const val SECONDARY_BAR_HEIGHT = 3f

        // Exclamation cutout dimensions (AOSP A16 StackedMobileIconDimensions)
        private const val EXCLAMATION_CUTOUT_RADIUS = 5f
        private const val EXCLAMATION_DIAMETER = 1.5f
        private const val EXCLAMATION_HEIGHT = 4.5f
        private const val EXCLAMATION_VERTICAL_SPACING = 1f
        private const val EXCLAMATION_HORIZONTAL_OFFSET = 1f

        // Bar-count dependent dimensions
        private const val START_PADDING = 1.5f
        private const val ICON_WIDTH_FIVE_BARS = 18.5f
        private const val ICON_WIDTH_FOUR_BARS = 16f
        private const val HORIZONTAL_PADDING_FIVE_BARS = 1.5f
        private const val HORIZONTAL_PADDING_FOUR_BARS = 2f
        private const val BAR_BASE_HEIGHT_FIVE_BARS = 3.5f
        private const val BAR_BASE_HEIGHT_FOUR_BARS = 4.5f

        private fun withAlpha(color: Int, alpha: Int): Int {
            return (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
        }
    }
}
