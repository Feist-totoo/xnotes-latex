package com.xnotes.core.formula

/** Sparse, vocabulary-bound logit adjustments. Multi-letter functions only receive
 * support at one position when the other letters already match on the same baseline. */
internal class FormulaSymbolBias(weights: Map<String, Float>, vocabulary: List<String>) {
    private val opensGroup = vocabulary.map { token -> token.any { it in "{^_" } }
    private val closesGroup = vocabulary.map { '}' in it }
    private val rules = weights.mapNotNull { (phrase, weight) ->
        val ids = phrase.split(' ').map(vocabulary::indexOf)
        if (ids.any { it <= 2 }) null else ids.toIntArray() to weight
    }

    fun apply(symbols: LongArray, modifiers: LongArray, masked: BooleanArray, offset: Int,
              length: Int, logits: FloatArray, vocabSize: Int) {
        val end = (0 until length).firstOrNull { symbols[offset + it] == 0L || modifiers[offset + it] == 0L } ?: length
        val winners = symbols.copyOfRange(offset, offset + end)
        val scores = FloatArray(end) { i -> logits[(offset + i) * vocabSize + winners[i].toInt()] }
        for ((ids, weight) in rules) {
            for (start in 0..end - ids.size) {
                var missing = -1
                var supported = true
                for (j in ids.indices) {
                    val pos = offset + start + j
                    if (j > 0 && (opensGroup[modifiers[pos].toInt()] || closesGroup[modifiers[pos - 1].toInt()])) {
                        supported = false
                        break
                    }
                    if (symbols[pos].toInt() == ids[j]) continue
                    if (missing >= 0 || !masked[pos]) { supported = false; break }
                    missing = j
                }
                if (!supported) continue
                for (j in ids.indices) {
                    if (missing >= 0 && j != missing) continue
                    val i = start + j
                    if (!masked[offset + i]) continue
                    val score = logits[(offset + i) * vocabSize + ids[j]] + weight
                    if (score > scores[i]) { scores[i] = score; winners[i] = ids[j].toLong() }
                }
            }
        }
        winners.copyInto(symbols, offset)
    }
}
