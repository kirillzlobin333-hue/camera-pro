package com.example.camerapro

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * SurfaceView, который показывает кадр камеры целиком (с чёрными полями), не растягивая его.
 */
class AutoFitSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var aspectRatio = 0f

    /** Размер буфера камеры в ориентации сенсора (обычно ширина больше высоты). */
    fun setAspectRatio(width: Int, height: Int) {
        require(width > 0 && height > 0) { "Размеры должны быть положительными" }
        aspectRatio = width.toFloat() / height.toFloat()
        holder.setFixedSize(width, height)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (aspectRatio == 0f || width == 0 || height == 0) {
            setMeasuredDimension(width, height)
            return
        }
        // В портретном окне кадр показывается повёрнутым, поэтому пропорции переворачиваем
        val ratio = if (width > height) aspectRatio else 1f / aspectRatio
        if (width > height * ratio) {
            setMeasuredDimension((height * ratio).roundToInt(), height)
        } else {
            setMeasuredDimension(width, (width / ratio).roundToInt())
        }
    }
}
