package com.example.remotectl.webrtc

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * 영역 선택 오버레이. active 일 때 손가락으로 사각형을 드래그하면
 * 선택 영역 밖을 어둡게 덮고 테두리를 그린다. getSelection() 으로 선택 사각형(뷰 픽셀)을 돌려준다.
 */
class SelectionOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    var active = false
        set(v) { field = v; if (!v) hasSel = false; invalidate() }

    private val dim = Paint().apply { color = 0xAA000000.toInt() }
    private val border = Paint().apply {
        color = 0xFF4FC3F7.toInt(); style = Paint.Style.STROKE; strokeWidth = 5f; isAntiAlias = true
    }
    private val hint = Paint().apply {
        color = Color.WHITE; textSize = 38f; isAntiAlias = true; textAlign = Paint.Align.CENTER
    }

    private var sx = 0f; private var sy = 0f; private var ex = 0f; private var ey = 0f
    private var hasSel = false

    private fun rect() = RectF(min(sx, ex), min(sy, ey), max(sx, ex), max(sy, ey))

    /** 선택 사각형(뷰 픽셀). 너무 작으면 null. */
    fun getSelection(): RectF? {
        if (!hasSel) return null
        val r = rect()
        if (r.width() < 24f || r.height() < 24f) return null
        return r
    }

    fun clearSelection() { hasSel = false; invalidate() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!active) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { sx = e.x; sy = e.y; ex = e.x; ey = e.y; hasSel = true; invalidate() }
            MotionEvent.ACTION_MOVE -> { ex = e.x; ey = e.y; invalidate() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { ex = e.x; ey = e.y; invalidate() }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (!active) return
        val w = width.toFloat(); val h = height.toFloat()
        if (!hasSel) {
            canvas.drawRect(0f, 0f, w, h, dim)
            canvas.drawText("보고 싶은 영역을 드래그하세요", w / 2f, h / 2f, hint)
            return
        }
        val r = rect()
        // 선택 영역 밖 4개 밴드를 어둡게
        canvas.drawRect(0f, 0f, w, r.top, dim)
        canvas.drawRect(0f, r.bottom, w, h, dim)
        canvas.drawRect(0f, r.top, r.left, r.bottom, dim)
        canvas.drawRect(r.right, r.top, w, r.bottom, dim)
        canvas.drawRect(r, border)
    }
}
