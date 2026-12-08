package com.xnotes.core.formula

import com.xnotes.core.geometry.Pt
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FormulaRecognitionTest {
    private fun data() = JSONObject("""{"engine":"gryphone-sat-q8-v1","scoring":"masked-quarter-v1","vocabularySha256":"bab4047952478a4ac78a8391da0bbf3ffaaec189b562dae6288d4305fbe3b07c","vocabularySize":287,"strength":0.03,"maxVisualGap":0.001,"alpha":0.25,"pairs":[[3,4,100],[3,5,1]]}""")
    private fun pack() = FormulaPack("calculus",2,"高数","Calculus","review","review",mapOf("\\int" to 5), emptyList(),emptyList(),FormulaRecognitionPrior.parse(data()))
    private fun candidate(tex: String, score: Double, modifier: Int) = FormulaCandidate(tex,score,intArrayOf(3),intArrayOf(modifier))

    @Test fun priorsOnlyRerankExistingCloseCandidatesAndRespectSelection() {
        val a=candidate("\\int x",-.001,5);val b=candidate("\\int y",-.0015,4)
        assertSame(b,FormulaCandidateRanking.rank(listOf(a,b),listOf(pack()),true).candidates.first())
        assertSame(a,FormulaCandidateRanking.rank(listOf(a,b),emptyList(),true).candidates.first())
        val far=candidate("\\int z",-.1,4)
        assertSame(a,FormulaCandidateRanking.rank(listOf(a,far),listOf(pack()),true).candidates.first())
        val plain=candidate("x",-.001,5)
        assertSame(plain,FormulaCandidateRanking.rank(listOf(plain,b),listOf(pack()),true).candidates.first())
        assertSame(b,FormulaCandidateRanking.rank(listOf(plain,b),listOf(pack()),false).candidates.first())
    }

    @Test fun contextOnlyTipsVisuallyCloseLettersInsideTheSameFunction() {
        val vocab = listOf("<end>", "<mask>", "", "c", "o", "s", "0", "^{")
        val bias = FormulaSymbolBias(mapOf("c o s" to .85f), vocab)
        fun read(middleScore: Float, modifier: Long = 2, suffix: Long = 5): Long {
            val symbols = longArrayOf(3, 6, suffix, 0)
            val logits = FloatArray(symbols.size * vocab.size) { -10f }
            logits[vocab.size + 6] = 1f
            logits[vocab.size + 4] = middleScore
            bias.apply(symbols, longArrayOf(2, modifier, 2, 2), booleanArrayOf(false,true,false,false),
                0, symbols.size, logits, vocab.size)
            return symbols[1]
        }
        assertEquals(4L, read(.4f))
        assertEquals(6L, read(-.2f))
        assertEquals(6L, read(.4f, modifier = 7))
        assertEquals(6L, read(.4f, suffix = 3))
    }

    @Test fun incompatibleOrUnboundedStatisticsCannotAffectRecognition() {
        for (bad in listOf(data().put("symbolBias",JSONObject().put("x",4)),data().put("engine","executable"),data().put("strength",100),data().put("maxVisualGap",1),
            data().put("vocabularySha256","other"),data().put("pairs",org.json.JSONArray("[[3,4,1],[3,4,2]]")))) {
            assertThrows(IllegalArgumentException::class.java) { FormulaRecognitionPrior.parse(bad) }
        }
    }

    @Test fun sequenceStatisticsUseSymbolHistoryAndEndOfFormula() {
        val prior = FormulaRecognitionPrior.parse(data().put("kind", "symbol-bigram-v1").put("strength", .01)
            .put("pairs", org.json.JSONArray("[[0,3,100],[3,4,100],[4,0,100],[3,5,1],[5,0,1]]")))
        val preferred = prior.logLikelihood(intArrayOf(3,4), intArrayOf(8,8))
        assertTrue(preferred > prior.logLikelihood(intArrayOf(3,5), intArrayOf(8,8)))
        assertEquals(preferred, prior.logLikelihood(intArrayOf(3,4), intArrayOf(9,10)), 0.0)
        assertTrue(preferred > prior.logLikelihood(intArrayOf(3,4,3), intArrayOf(8,8,8)))
        assertThrows(IllegalArgumentException::class.java) { FormulaRecognitionPrior.parse(data().put("kind", "executable")) }
    }

    @Test fun penCoordinatesAreTranslationAndScaleInvariantAndSeparateStrokesStaySeparate() {
        val strokes=listOf(listOf(Pt(0.0,0.0),Pt(20.0,20.0)),listOf(Pt(0.0,20.0),Pt(20.0,0.0)))
        val pixels=FormulaInkRaster.pixels(strokes)
        assertArrayEquals(pixels,FormulaInkRaster.pixels(strokes.map { it.map { p -> p*3.0+Pt(100.0,71.0) } }),0f)
        assertEquals(0f,pixels[224*100+50],0f)
        assertEquals(1f,pixels[224*100+100],0f)
        assertThrows(IllegalArgumentException::class.java) { FormulaInkRaster.pixels(listOf(listOf(Pt(Double.NaN,0.0)))) }
    }

    @Test fun randomMaskScheduleHasPortableUnsignedSequence() {
        val random=FormulaMaskRandom(1)
        assertEquals(270369.0/4294967296.0,random.next(),0.0)
        assertEquals(67634689.0/4294967296.0,random.next(),0.0)
        assertEquals(2647435461.0/4294967296.0,random.next(),0.0)
    }
}
