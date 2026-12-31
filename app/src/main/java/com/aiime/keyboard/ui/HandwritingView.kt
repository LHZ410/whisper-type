package com.aiime.keyboard.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.view.MotionEvent
import android.view.View

/**
 * 手写画板：收集笔迹，导出白底黑字位图给 OCR。
 * 只做绘制与导出，不做识别。
 */
class HandwritingView(context: Context) : View(context) {

    private data class Stroke(val path: Path)

    private val strokes = mutableListOf<Stroke>()
    private var current: Path? = null
    private var backingBitmap: Bitmap? = null
    private var backingCanvas: Canvas? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.BLACK
    }

    var onStrokesChanged: (() -> Unit)? = null

    init {
        setBackgroundResource(com.aiime.keyboard.R.drawable.bg_hw_area)
        setPadding(24, 24, 24, 24)
    }

    fun isEmpty(): Boolean = strokes.isEmpty()

    fun undo() {
        if (strokes.isNotEmpty()) {
            strokes.removeAt(strokes.size - 1)
            redrawBacking()
            invalidate()
            onStrokesChanged?.invoke()
        }
    }

    fun clear() {
        strokes.clear()
        current = null
        backingCanvas?.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        invalidate()
        onStrokesChanged?.invoke()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) {
            releaseBacking()
            return
        }
        val old = backingBitmap
        if (old == null || old.width != w || old.height != h) {
            releaseBacking()
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            backingBitmap = bmp
            backingCanvas = Canvas(bmp)
            redrawBacking()
        }
    }

    override fun onDetachedFromWindow() {
        releaseBacking()
        super.onDetachedFromWindow()
    }

    private fun releaseBacking() {
        backingBitmap?.recycle()
        backingBitmap = null
        backingCanvas = null
    }

    private fun ensureBacking(): Canvas? {
        if (backingCanvas == null && width > 0 && height > 0) {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            backingBitmap = bmp
            backingCanvas = Canvas(bmp)
            redrawBacking()
        }
        return backingCanvas
    }

    private fun redrawBacking() {
        val c = backingCanvas ?: return
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        for (i in 0 until strokes.size) {
            val path = strokes[i].path
            if (path !== current) c.drawPath(path, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val path = Path().apply { moveTo(event.x, event.y) }
                current = path
                strokes.add(Stroke(path))
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                current?.lineTo(event.x, event.y)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                current?.let { path ->
                    path.lineTo(event.x, event.y)
                    ensureBacking()?.drawPath(path, paint)
                }
                current = null
                invalidate()
                onStrokesChanged?.invoke()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (backingBitmap == null && strokes.isNotEmpty() && width > 0 && height > 0) {
            ensureBacking()
        }
        backingBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        current?.let { canvas.drawPath(it, paint) }
    }

    /** 导出成正方形白底位图，空白区裁掉一点，提升识别率。 */
    fun exportBitmap(size: Int = 640): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val scale = size.toFloat() / width.coerceAtLeast(1)
        canvas.scale(scale, scale)
        for (i in 0 until strokes.size) {
            canvas.drawPath(strokes[i].path, paint)
        }
        return bmp
    }
}
