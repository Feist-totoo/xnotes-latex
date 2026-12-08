package com.xnotes.platform

import com.xnotes.core.geometry.Pt

/** Horizontal whitespace between complete strokes. A fraction bar or radical spans its children. */
internal class LongInkLayout private constructor(val groups: List<List<List<Pt>>>, val height: Double) {
    companion object {
        fun find(strokes: List<List<Pt>>, minAspect: Double = 4.0): LongInkLayout? {
            val ordered = strokes.filter { it.isNotEmpty() }.map { points ->
                Triple(points.minOf { it.x }, points.maxOf { it.x }, points)
            }.sortedBy { it.first }
            if (ordered.isEmpty()) return null
            val height = ordered.maxOf { it.third.maxOf { p -> p.y } } - ordered.minOf { it.third.minOf { p -> p.y } }
            if (height <= 0 || ordered.maxOf { it.second } - ordered.first().first < minAspect * height) return null
            val groups = mutableListOf<MutableList<List<Pt>>>()
            var edge = Double.NEGATIVE_INFINITY
            for ((left, right, points) in ordered) {
                if (left - edge > height * 0.10) groups.add(mutableListOf())
                groups.last().add(points)
                edge = maxOf(edge, right)
            }
            return LongInkLayout(groups, height)
        }
    }

    /** Split only across empty columns with ink on both sides at the same vertical level.
     * This leaves a bar and its denominator together, and avoids detaching a raised suffix. */
    fun split(): Pair<List<List<Pt>>, List<List<Pt>>>? {
        var widest = 0.0
        var cut = -1
        for (i in 1 until groups.size) {
            val a = groups[i - 1]
            val b = groups[i]
            val gap = b.minOf { it.minOf(Pt::x) } - a.maxOf { it.maxOf(Pt::x) }
            val overlap = minOf(a.maxOf { it.maxOf(Pt::y) }, b.maxOf { it.maxOf(Pt::y) }) -
                maxOf(a.minOf { it.minOf(Pt::y) }, b.minOf { it.minOf(Pt::y) })
            if (overlap > height * 0.14 && gap > widest) { widest = gap; cut = i }
        }
        return if (cut < 0) null else groups.take(cut).flatten() to groups.drop(cut).flatten()
    }

    /** A separate, raised group after a single base. Require clear horizontal AND vertical
     * separation and enough symbols to benefit from a second independent reading. */
    fun raisedSuffix(): Pair<List<List<Pt>>, List<List<Pt>>>? {
        val ink = groups.flatten().sortedBy { it.minOf(Pt::x) }
        for (n in 1..minOf(3, ink.size - 4)) {
            val base = ink.take(n)
            val exponent = ink.drop(n)
            val top = base.minOf { it.minOf(Pt::y) }
            val right = base.maxOf { it.maxOf(Pt::x) }
            if (exponent.minOf { it.minOf(Pt::x) } >= right - height * 0.04 &&
                exponent.maxOf { it.maxOf(Pt::y) } < top + height * 0.035) return base to exponent
        }
        return null
    }

    /** Find a tall leading operator with separate upper/lower ink and a fraction bar
     * in its upper limit. The recognizer must independently confirm the operator. */
    fun boundedFraction(): Pair<List<Pt>, List<List<Pt>>>? = groups.mapNotNull { group ->
        val op = group.first()
        val top = op.minOf(Pt::y)
        val bottom = op.maxOf(Pt::y)
        val tall = bottom - top
        val right = op.maxOf(Pt::x)
        if (tall < height * 0.5 || right - op.minOf(Pt::x) > tall * 0.55) return@mapNotNull null
        val bounds = group.drop(1)
        if (bounds.any { it.minOf(Pt::x) < right - height * 0.05 }) return@mapNotNull null
        val (upper, lower) = bounds.partition { it.maxOf(Pt::y) < (top + bottom) / 2 }
        if (lower.isEmpty() || lower.any { it.minOf(Pt::y) < (top + bottom) / 2 }) return@mapNotNull null
        val hasBar = upper.any { bar ->
            val width = bar.maxOf(Pt::x) - bar.minOf(Pt::x)
            width > tall * 0.55 && bar.maxOf(Pt::y) - bar.minOf(Pt::y) < width * 0.12 &&
                upper.any { it.maxOf(Pt::y) < bar.minOf(Pt::y) } &&
                upper.any { it.minOf(Pt::y) > bar.maxOf(Pt::y) }
        }
        if (hasBar) op to upper else null
    }.singleOrNull()

    fun isolatedExponent(): List<List<Pt>>? = groups.mapIndexedNotNull { index, group ->
        val raised = LongInkLayout(listOf(group), height).raisedSuffix() ?: return@mapIndexedNotNull null
        val top = raised.first.minOf { it.minOf(Pt::y) }
        val suffix = groups.drop(index + 1).takeWhile { g -> g.maxOf { it.maxOf(Pt::y) } < top }
        raised.second + suffix.flatten()
    }.singleOrNull()

    // A token range is replaced only when both the image region and the corresponding
    // top-level TeX structure are unambiguous.
    fun refine(source: String, read: (List<List<Pt>>) -> String?): String {
        var result = source
        val broken = Regex("""\\frac(?=[_^])""").findAll(source).singleOrNull()
        val bounds = if (broken != null) boundedFraction() else null
        if (bounds != null && broken != null) {
            val start = broken.range.first
            val old = limits(source, start + 5)
            if (old?.lower != null && old.upper != null && read(listOf(bounds.first)) == "\\int") {
                val upper = read(bounds.second)
                if (upper != null && upper.startsWith("\\frac{")) {
                    result = source.replaceRange(start, old.end, "\\int_{${old.lower}}^{${upper}}")
                }
            }
        }
        var depth = 0
        val powers = mutableListOf<IntRange>()
        for ((index, ch) in result.withIndex()) {
            if (depth == 0 && ch == '^' && index > 0 && result[index - 1].isLetterOrDigit()) {
                val end = limits(result, index)
                if (end?.upper != null && end.lower == null && end.upper.length >= 10) powers.add(index until end.end)
            }
            if (ch == '{') depth++
            if (ch == '}') depth--
        }
        val power = powers.singleOrNull() ?: return result
        val exponent = isolatedExponent() ?: return result
        val local = read(exponent) ?: return result
        if (local.length in (power.last - power.first) / 2..(power.last - power.first) * 2) {
            result = result.replaceRange(power, "^{${local}}")
        }
        return result
    }

    /** Recover a fractional limit only when a local reread identifies the same leading
     * integral, the same other limit, and the whole line had retained just its numerator. */
    fun refineIntegral(source: String, local: String): String {
        val old = integral(source) ?: return source
        val read = integral(local) ?: return source
        if (read.end != local.length || old.lower != read.lower || old.upper == null || read.upper == null) return source
        if (!read.upper.startsWith("\\frac{" + old.upper + "}{")) return source
        return local + source.substring(old.end)
    }

    private data class Limits(val lower: String?, val upper: String?, val end: Int)
    private fun integral(source: String): Limits? {
        if (!source.startsWith("\\int")) return null
        return limits(source, 4)
    }

    private fun limits(source: String, offset: Int): Limits? {
        var pos = offset
        var lower: String? = null
        var upper: String? = null
        while (pos < source.length && source[pos] in "_^") {
            val type = source[pos++]
            if (source.getOrNull(pos++) != '{') return null
            val start = pos
            var depth = 1
            while (depth > 0 && pos < source.length) {
                when (source[pos++]) { '{' -> depth++; '}' -> depth-- }
            }
            if (depth != 0) return null
            val value = source.substring(start, pos - 1)
            if (type == '_') lower = value else upper = value
        }
        return Limits(lower, upper, pos)
    }
}
