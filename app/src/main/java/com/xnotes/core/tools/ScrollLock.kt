package com.xnotes.core.tools

import com.xnotes.core.geometry.Pt

enum class ScrollLock(val locksX: Boolean, val locksY: Boolean) {
    NONE(false, false), HORIZONTAL(true, false), VERTICAL(false, true), BOTH(true, true);

    fun dx(delta: Double) = if (locksX) 0.0 else delta
    fun dy(delta: Double) = if (locksY) 0.0 else delta

    fun pinchFocus(start: Pt, current: Pt) =
        Pt(if (locksX) start.x else current.x, if (locksY) start.y else current.y)
}
