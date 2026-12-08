package com.xnotes

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.EraseMode
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.ui.FormulaInkView
import org.junit.Assert.*
import org.junit.Test

class FormulaEditorEraserTest {
    @Test fun heldButtonUsesBoardModeAndSizeAndReleaseWritesAgain() {
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.runOnMainSync {
            val pad = FormulaInkView(runner.targetContext, Rect(0.0, 0.0, 100.0, 100.0), Rgba(0, 0, 0))
            pad.layout(0, 0, 200, 200)
            val original = Stroke(Tool.PEN, ToolConfig(), (5..95).map { Sample(it.toDouble(), 50.0, 1.0) })
            fun event(action: Int, button: Int, x: Float = 100f, y: Float = 100f) {
                val time = SystemClock.uptimeMillis()
                val prop = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS }
                val coords = MotionEvent.PointerCoords().also { it.x = x; it.y = y; it.pressure = 1f }
                val e = MotionEvent.obtain(time, time, action, 1, arrayOf(prop), arrayOf(coords), 0, button,
                    1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
                try { pad.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            fun erase(mode: EraseMode, width: Double, scale: Boolean = true): List<Stroke> {
                pad.ink = listOf(original)
                pad.eraser = ToolConfig(baseWidth = width, scale = scale, eraseMode = mode)
                event(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_STYLUS_PRIMARY)
                event(MotionEvent.ACTION_UP, 0)
                return pad.ink
            }
            assertTrue(erase(EraseMode.STROKE, 2.0).isEmpty())
            val small = erase(EraseMode.AREA, 3.0)
            val large = erase(EraseMode.AREA, 12.0)
            assertEquals(2, large.size)
            assertTrue(large.sumOf { it.sampleCount } < small.sumOf { it.sampleCount })
            assertEquals(large.sumOf { it.sampleCount }, erase(EraseMode.AREA, 24.0, false).sumOf { it.sampleCount })
            event(MotionEvent.ACTION_DOWN, 0, 40f, 40f)
            event(MotionEvent.ACTION_UP, 0, 50f, 40f)
            assertEquals(3, pad.ink.size)
            val before = pad.ink
            event(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_STYLUS_SECONDARY, 40f, 40f)
            event(MotionEvent.ACTION_CANCEL, 0)
            assertSame(before, pad.ink)

            // Change tools during one continuous contact, then resume the pen before lifting.
            pad.ink = listOf(original)
            pad.eraser = ToolConfig(baseWidth = 2.0, eraseMode = EraseMode.STROKE)
            var commits = 0
            pad.commit = { commits++ }
            event(MotionEvent.ACTION_DOWN, 0, 10f, 10f)
            event(MotionEvent.ACTION_MOVE, MotionEvent.BUTTON_STYLUS_PRIMARY)
            event(MotionEvent.ACTION_MOVE, 0, 175f, 175f)
            event(MotionEvent.ACTION_UP, 0, 180f, 180f)
            assertEquals(1, commits)
            assertEquals(2, pad.ink.size)
            assertFalse(original in pad.ink)
        }
    }
}
