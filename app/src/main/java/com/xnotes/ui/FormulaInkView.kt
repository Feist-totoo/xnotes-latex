package com.xnotes.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.xnotes.canvas.InteractionController
import com.xnotes.canvas.StylusButtonLatch
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.EraseRule
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.EraseMode
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig

/** One contact edits a private copy and contributes at most one undo entry. */
internal class FormulaInkView(context: Context, private val box: Rect, val color: Rgba) : View(context) {
    var ink: List<Stroke> = emptyList()
    var eraser = ToolConfig()
    var manualErase = false
    var commit: (List<Stroke>) -> Unit = {}
    private val buttons = StylusButtonLatch()
    private var pointer = -1
    private var lastErase = false
    private var pending = emptyList<Stroke>()
    private val samples = mutableListOf<Sample>()
    private var cursor: Pt? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val zoom get() = minOf(width / box.w, height / box.h)
    private val leftInset get() = (width - box.w * zoom) / 2
    private val topInset get() = (height - box.h * zoom) / 2
    private val radius get() = if (eraser.scale) eraser.baseWidth else eraser.baseWidth / zoom

    init { isFocusableInTouchMode = true }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        buttons.onKey(keyCode, true) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        buttons.onKey(keyCode, false) || super.onKeyUp(keyCode, event)

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
            buttons.onGenericMotion(event)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        buttons.onGenericMotion(event)
        return true
    }

    private fun finishPen() {
        if (samples.isEmpty()) return
        pending = pending + Stroke(Tool.PEN, ToolConfig(rgba = color, baseWidth = 2.5), samples.toList())
        samples.clear()
    }

    private fun sample(x: Float, y: Float, erase: Boolean) {
        val p = Pt(box.x + (x - leftInset) / zoom, box.y + (y - topInset) / zoom)
        cursor = if (erase) p else null
        if (erase) {
            finishPen()
            pending = when (eraser.eraseMode) {
                EraseMode.STROKE -> pending.filterNot { EraseRule.takes(it, p.x, p.y, radius) }
                EraseMode.AREA -> pending.flatMap { it.erasedBy(p.x, p.y, radius) ?: listOf(it) }
            }
        } else if (samples.size < 20000) {
            samples.add(Sample(p.x, p.y, 1.0))
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            if (!isEnabled) return false
            requestFocus()
            pointer = event.getPointerId(0)
            pending = ink
            samples.clear()
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (pointer == -1) return false
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN ||
            (action == MotionEvent.ACTION_UP && InteractionController.isCancelledLift(event))) {
            endContact()
            return true
        }
        val index = event.findPointerIndex(pointer)
        if (index < 0) { endContact(); return true }
        // Some drivers clear buttonState on UP. The lift belongs to the preceding segment.
        if (event.buttonState and InteractionController.STYLUS_BUTTON_MASK != 0) buttons.reset()
        val erase = if (action == MotionEvent.ACTION_UP) lastErase else
            manualErase || event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER || buttons.heldFor(event)
        lastErase = erase
        for (h in 0 until event.historySize) sample(event.getHistoricalX(index,h), event.getHistoricalY(index,h), erase)
        sample(event.getX(index), event.getY(index), erase)
        if (action == MotionEvent.ACTION_UP) {
            finishPen()
            if (pending != ink && pending.size <= com.xnotes.core.model.FormulaInk.MAX_STROKES && pending.sumOf { it.sampleCount.toLong() } <= com.xnotes.core.model.FormulaInk.MAX_SAMPLES) {
                ink = pending
                commit(ink)
            }
            endContact()
        }
        invalidate()
        return true
    }

    private fun endContact() {
        pointer = -1
        samples.clear()
        pending = emptyList()
        cursor = null
        parent?.requestDisallowInterceptTouchEvent(false)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.save()
        canvas.translate(leftInset.toFloat(), topInset.toFloat())
        canvas.scale(zoom.toFloat(), zoom.toFloat())
        canvas.translate(-box.x.toFloat(), -box.y.toFloat())
        fun trace(points: List<Pt>, rgba: Rgba, width: Double) {
            val first = points.firstOrNull() ?: return
            paint.color = android.graphics.Color.argb(rgba.a, rgba.r, rgba.g, rgba.b)
            paint.strokeWidth = width.toFloat()
            if (points.size == 1) {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(first.x.toFloat(), first.y.toFloat(), paint.strokeWidth/2, paint)
            } else {
                paint.style = Paint.Style.STROKE
                val path = Path()
                path.moveTo(first.x.toFloat(), first.y.toFloat())
                for (i in 1 until points.size) path.lineTo(points[i].x.toFloat(), points[i].y.toFloat())
                canvas.drawPath(path, paint)
            }
        }
        for (stroke in if (pointer == -1) ink else pending) {
            stroke.visibleRuns().forEach { trace(it, stroke.config.rgba, stroke.config.baseWidth) }
        }
        trace(samples.map { Pt(it.x,it.y) }, color, 2.5)
        cursor?.let {
            paint.style = Paint.Style.STROKE
            paint.color = android.graphics.Color.GRAY
            paint.strokeWidth = (1 / zoom).toFloat()
            canvas.drawCircle(it.x.toFloat(), it.y.toFloat(), radius.toFloat(), paint)
        }
        canvas.restore()
    }
}
