package com.yizhen.frame.ui

import android.content.Context
import android.graphics.Matrix
import android.view.TextureView

/** 把视频按原始宽高比居中铺在 TextureView 里，避免被拉伸变形。 */
class FitTextureView(context: Context) : TextureView(context) {
    private var videoWidth = 0
    private var videoHeight = 0

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        applyFit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyFit()
    }

    private fun applyFit() {
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        // TextureView 默认把视频缓冲铺满整个 View；乘上下面两个比例后恢复原宽高比并居中
        val fit = minOf(width.toFloat() / videoWidth, height.toFloat() / videoHeight)
        val sx = videoWidth * fit / width
        val sy = videoHeight * fit / height
        val m = Matrix()
        m.setScale(sx, sy, width / 2f, height / 2f)
        setTransform(m)
    }
}