package com.xnotes.platform

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.xnotes.core.formula.*
import com.xnotes.core.geometry.Pt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.exp
import kotlin.math.ln

data class OfflineMathRecognition(val latex: String, val uncertain: Boolean, val elapsedMs: Long,
    val loadMs: Long = 0, val encodeMs: Long = 0, val decodeMs: Long = 0, val warm: Boolean = false,
    val candidates: List<FormulaCandidate> = emptyList())

/** On-device recognition; model weights are downloaded explicitly in Preferences. */
object OfflineMathRecognizer {
    private const val LENGTH = 150
    private const val VOCAB = 287
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "offline-formula").apply { isDaemon = true } }
    private val environment by lazy { OrtEnvironment.getEnvironment() }
    private data class Engine(val encoder: OrtSession, val decoder: OrtSession, val vocabulary: List<String>)
    @Volatile private var engine: Engine? = null // accessed on worker only
    private var engineThreads = 0
    private var idleRelease: ScheduledFuture<*>? = null
    @Volatile private var registered = false

    private fun unload() { engine?.let { it.decoder.close(); it.encoder.close() }; engine = null }
    fun releaseMemory() { if (registered) worker.execute { idleRelease?.cancel(false); unload() } }
    internal suspend fun releaseAndAwait() {
        if (!registered) return
        suspendCancellableCoroutine<Unit> { continuation ->
            worker.execute {
                idleRelease?.cancel(false)
                unload()
                continuation.resume(Unit)
            }
        }
    }
    @Synchronized private fun register(context: Context) {
        if (registered) return
        context.applicationContext.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(configuration: Configuration) {}
            override fun onLowMemory() = releaseMemory()
            override fun onTrimMemory(level: Int) { if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) releaseMemory() }
        })
        registered = true
    }

    suspend fun recognize(context: Context, bitmap: Bitmap? = null, strokes: List<List<Pt>>? = null,
        config: OfflineMathConfig = OfflineMathSettings.load(context)): OfflineMathRecognition = mutex.withLock {
        val started = SystemClock.elapsedRealtime()
        val folder = OfflineMathModel.directory(context.applicationContext)
        val pixels = withContext(Dispatchers.Default) {
            if (strokes != null) FormulaInkRaster.pixels(strokes) else rasterPixels(requireNotNull(bitmap))
        }
        currentCoroutineContext().ensureActive()
        register(context)
        val cancelled = AtomicBoolean(false)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancelled.set(true) }
            worker.execute {
                idleRelease?.cancel(false)
                try {
                    val prediction = recognizeLayout(context.applicationContext, folder, pixels, strokes, started, cancelled, config)
                    continuation.resume(prediction)
                } catch (error: Exception) {
                    if (error !is CancellationException) unload()
                    continuation.resumeWithException(error)
                } catch (error: LinkageError) {
                    // A native loader failure must finish the coroutine, not leave a spinner.
                    runCatching { unload() }
                    continuation.resumeWithException(IllegalStateException("This device cannot load the offline recognition engine",error))
                } finally { idleRelease = worker.schedule({ unload() }, 120, TimeUnit.SECONDS) }
            }
        }
    }

    private class IncompleteFormula : IllegalArgumentException("No renderable formula")

    private class RecognitionTimeout : IllegalStateException("Recognition timed out")

    private fun recognizeLayout(context: Context, folder: File, pixels: FloatArray, strokes: List<List<Pt>>?,
        started: Long, cancelled: AtomicBoolean, config: OfflineMathConfig): OfflineMathRecognition {
        val layout = strokes?.let(LongInkLayout::find)
        val packs = if (config.useSubjectPacks) {
            val catalog = FormulaPacks.load(context)
            val selected = FormulaPacks.selected(context, catalog)
            catalog.filter { it.id in selected && it.recognition != null }
        } else emptyList()
        val automatic = FormulaPacks.automatic(context)
        fun read(input: FloatArray) = infer(context, folder, input, started, cancelled, config, packs, automatic)
        var attempts = 0
        fun readPart(ink: List<List<Pt>>, depth: Int): OfflineMathRecognition {
            if (++attempts > 12 || depth > 3) throw IncompleteFormula()
            val region = LongInkLayout.find(ink, minAspect = 1.0)
            val raised = region?.raisedSuffix()
            if (raised != null) {
                val base = try { read(FormulaInkRaster.pixels(raised.first)) } catch (_: IncompleteFormula) { null }
                if (base != null && base.latex.matches(Regex("[a-zA-Z0-9]"))) {
                    val power = try { read(FormulaInkRaster.pixels(raised.second)) } catch (_: IncompleteFormula) { null }
                    if (power != null) return base.copy(latex = base.latex + "^{" + power.latex + "}", candidates = emptyList())
                }
            }
            try { return read(FormulaInkRaster.pixels(ink)) } catch (failure: IncompleteFormula) {
                val split = region?.split() ?: throw failure
                val left = readPart(split.first, depth + 1)
                val right = readPart(split.second, depth + 1)
                val latex = LatexSource.clean(left.latex + " " + right.latex)
                if (!LatexInternals.recognizesMath(latex) || LatexSource.problem(latex) != null) throw failure
                return left.copy(latex = latex, candidates = emptyList())
            }
        }
        var usedParts = false
        val full = try {
            read(pixels)
        } catch (failure: IncompleteFormula) {
            if (layout == null) throw failure
            fun stretched() = read(FormulaInkRaster.pixels(strokes, verticalStretch = 1.35))
            fun separated(): OfflineMathRecognition {
                val split = layout.split() ?: throw failure
                val left = readPart(split.first, 1)
                val right = readPart(split.second, 1)
                val latex = LatexSource.clean(left.latex + " " + right.latex)
                if (LatexSource.problem(latex) != null || !LatexInternals.recognizesMath(latex)) throw failure
                usedParts = true
                return left.copy(latex = latex, elapsedMs = SystemClock.elapsedRealtime() - started, candidates = emptyList())
            }
            if (layout.groups.size >= 4) {
                try { separated() } catch (_: IncompleteFormula) { stretched() }
            } else {
                try { stretched() } catch (_: IncompleteFormula) { separated() }
            }
        }
        if (layout == null) return full
        fun optionalRead(ink: List<List<Pt>>): String? = try {
            read(FormulaInkRaster.pixels(ink)).latex
        } catch (_: IncompleteFormula) { null }
          catch (_: RecognitionTimeout) { null }
        var refined = if (usedParts || full.latex.contains("\\frac_")) layout.refine(full.latex, ::optionalRead) else full.latex
        val first = layout.groups.first()
        if (refined.startsWith("\\int") && refined.contains('^') && layout.groups.size >= 2 && first.size >= 3 &&
            first.maxOf { it.maxOf(Pt::x) } - first.minOf { it.minOf(Pt::x) } <= 1.5 * layout.height) {
            optionalRead(first)?.let { refined = layout.refineIntegral(refined, it) }
        }
        if (LatexSource.problem(refined) != null || !LatexInternals.recognizesMath(refined)) refined = full.latex
        return full.copy(latex = refined, elapsedMs = SystemClock.elapsedRealtime() - started,
            candidates = if (refined == full.latex) full.candidates else emptyList())
    }

    private fun infer(context: Context, folder: File, pixels: FloatArray, started: Long, cancelled: AtomicBoolean,
        config: OfflineMathConfig, packs: List<FormulaPack>, automatic: Boolean): OfflineMathRecognition {
        val BEAMS = config.mode.beams
        val STEPS = config.mode.steps
        if (engineThreads != config.threads) unload()
        fun checkpoint() {
            if (cancelled.get()) throw CancellationException("Recognition cancelled")
            if (SystemClock.elapsedRealtime() - started >= 60_000) throw RecognitionTimeout()
        }
        checkpoint()
        val warm = engine != null
        val loading = SystemClock.elapsedRealtime()
        if (engine == null) {
            OfflineMathModel.validatedDirectory(context)
            val vocabulary = JSONArray(context.assets.open("offline-math/vocabulary.json").bufferedReader().use { it.readText() }).let { a -> List(a.length()) { a.getString(it) } }
            check(vocabulary.size == VOCAB && sha256((vocabulary.joinToString("\n") + "\n").toByteArray()) == FormulaRecognitionPrior.VOCABULARY_SHA256)
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(config.threads.coerceIn(1, 4))
                engineThreads = config.threads
                options.setInterOpNumThreads(1)
                val encoder = environment.createSession(File(folder, "encoder-q8.onnx").path, options)
                try { engine = Engine(encoder, environment.createSession(File(folder, "decoder-q8.onnx").path, options), vocabulary) }
                catch (error: Exception) { encoder.close(); throw error }
            }
        }
        val loaded = SystemClock.elapsedRealtime()
        val model = engine!!
        val symbols = LongArray(BEAMS * LENGTH) { 1 }
        val modifiers = symbols.copyOf()
        val random = intArrayOf(1, 17, 37, 101).map { FormulaMaskRandom(it) }
        var symbolLogits = FloatArray(0)
        var modifierLogits = FloatArray(0)
        val visualScores = DoubleArray(BEAMS)
        var bias: FormulaSymbolBias? = null
        val hasBias = packs.any { it.recognition?.symbolBias?.isNotEmpty() == true }
        fun latex(offset: Int, count: Int): String {
            val tokens = ArrayList<String>()
            for (i in offset until offset + count) {
                val modifier = model.vocabulary[modifiers[i].toInt()]
                tokens.addAll(modifier.filter { it in "{^_" }.map { it.toString() })
                tokens.add(model.vocabulary[symbols[i].toInt()])
                tokens.addAll(modifier.filter { it == '}' }.map { it.toString() })
            }
            return LatexSource.clean(tokens.joinToString(" "))
        }
        fun decoder(s: LongArray, m: LongArray, keys: OnnxTensor, values: OnnxTensor): Pair<FloatArray, FloatArray> {
            OnnxTensor.createTensor(environment, LongBuffer.wrap(s), longArrayOf(BEAMS.toLong(), LENGTH.toLong())).use { st ->
                OnnxTensor.createTensor(environment, LongBuffer.wrap(m), longArrayOf(BEAMS.toLong(), LENGTH.toLong())).use { mt ->
                    model.decoder.run(mapOf("symbols" to st,"modifiers" to mt,"keys" to keys,"values" to values)).use { out ->
                        return FloatArray(BEAMS*LENGTH*VOCAB).also { (out[0] as OnnxTensor).floatBuffer.get(it) } to
                            FloatArray(BEAMS*LENGTH*VOCAB).also { (out[1] as OnnxTensor).floatBuffer.get(it) }
                    }
                }
            }
        }
        fun logProbability(logits: FloatArray, base: Int, id: Int): Double {
            var max = Double.NEGATIVE_INFINITY
            for (j in 0 until VOCAB) max = maxOf(max, logits[base+j].toDouble())
            var sum = 0.0
            for (j in 0 until VOCAB) sum += exp(logits[base+j] - max)
            return logits[base+id] - max - ln(sum)
        }
        var encoded = loaded
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(pixels), longArrayOf(1, 3, 224, 224)).use { input ->
            model.encoder.run(mapOf("pixels" to input)).use { memory ->
                encoded = SystemClock.elapsedRealtime()
                val keys = memory[0] as OnnxTensor
                val values = memory[1] as OnnxTensor
                repeat(STEPS) { step ->
                    checkpoint()
                    val logits = decoder(symbols,modifiers,keys,values)
                    symbolLogits=logits.first;modifierLogits=logits.second
                    val eligible = if (hasBias && step >= STEPS / 2 && (step == STEPS / 2 || bias != null))
                        BooleanArray(symbols.size) { symbols[it] == 1L } else null
                    for ((ids, output) in listOf(symbols to symbolLogits, modifiers to modifierLogits)) {
                        for (i in ids.indices) if (ids[i] == 1L) {
                            val offset = i * VOCAB
                            var best = 0
                            for (j in 1 until VOCAB) if (output[offset+j] > output[offset+best]) best = j
                            ids[i] = best.toLong()
                        }
                    }
                    if (eligible != null) {
                        if (step == STEPS / 2) {
                            val count = (0 until LENGTH).firstOrNull { symbols[it] == 0L || modifiers[it] == 0L } ?: LENGTH
                            val primary = if (automatic) FormulaPackRouter.recommend(latex(0, count), packs).firstOrNull()?.id else null
                            val weights = mutableMapOf<String, Float>()
                            for (pack in packs.filter { !automatic || it.id == primary }) {
                                for ((phrase, weight) in pack.recognition!!.symbolBias) {
                                    weights[phrase] = maxOf(weights[phrase] ?: 0f, weight)
                                }
                            }
                            if (weights.isNotEmpty()) bias = FormulaSymbolBias(weights, model.vocabulary)
                        }
                        // Keep an unbiased candidate whenever the selected mode has multiple beams.
                        for (beam in (if (BEAMS == 1) 0 else 1) until BEAMS) {
                            bias?.apply(symbols, modifiers, eligible, beam * LENGTH, LENGTH, symbolLogits, VOCAB)
                        }
                    }
                    val probability = 1.0 - (step + 1).toDouble() / STEPS
                    // Head-major RNG order is part of the frozen decoding contract.
                    for (ids in listOf(symbols, modifiers)) for (beam in 0 until BEAMS) for (position in 0 until LENGTH) {
                        if (random[beam].next() < probability) ids[beam * LENGTH + position] = 1
                    }
                }
                val ends=IntArray(BEAMS) { beam -> (0 until LENGTH).firstOrNull {
                    symbols[beam*LENGTH+it]==0L || modifiers[beam*LENGTH+it]==0L
                } ?: LENGTH }
                val diverse=(0 until BEAMS).map { beam ->
                    (0 until ends[beam]).map { symbols[beam*LENGTH+it] } to
                        (0 until ends[beam]).map { modifiers[beam*LENGTH+it] }
                }.distinct().size>1
                if (diverse) {
                    // Rescore without allowing a token to see its own predicted identity.
                    // Reuse the same encoded image; identical candidates need no extra passes.
                    repeat(4) { phase ->
                        checkpoint()
                        val hiddenS=symbols.copyOf();val hiddenM=modifiers.copyOf()
                        for (i in hiddenS.indices) if ((i%LENGTH)%4==phase) { hiddenS[i]=1;hiddenM[i]=1 }
                        val logits=decoder(hiddenS,hiddenM,keys,values)
                        for (beam in 0 until BEAMS) {
                            val end=minOf(ends[beam],LENGTH-1)
                            for (position in phase..end step 4) {
                                val i=beam*LENGTH+position
                                visualScores[beam]+=logProbability(logits.first,i*VOCAB,symbols[i].toInt()) +
                                    logProbability(logits.second,i*VOCAB,modifiers[i].toInt())
                            }
                        }
                    }
                    for (beam in 0 until BEAMS) visualScores[beam]/=2*minOf(ends[beam]+1,LENGTH)
                }
            }
        }
        checkpoint()
        val candidates = (0 until BEAMS).mapNotNull { beam ->
            val offset = beam * LENGTH
            val end = (0 until LENGTH).firstOrNull { symbols[offset+it] == 0L || modifiers[offset+it] == 0L } ?: return@mapNotNull null
            if (end == 0) return@mapNotNull null
            val s = IntArray(end) { symbols[offset+it].toInt() }
            val m = IntArray(end) { modifiers[offset+it].toInt() }
            if (s.any { it == 1 } || m.any { it == 1 }) return@mapNotNull null
            val latex = latex(offset, end)
            if (latex.isBlank() || latex.length > 4096) return@mapNotNull null
            FormulaCandidate(latex, visualScores[beam], s, m)
        }.sortedByDescending { it.visualScore }.distinctBy { it.latex }
        if (candidates.isEmpty()) throw IncompleteFormula()
        val finished = SystemClock.elapsedRealtime()
        val ranked = FormulaCandidateRanking.rank(candidates, packs, automatic).candidates
        val best = ranked.firstOrNull { LatexSource.problem(it.latex) == null && LatexInternals.recognizesMath(it.latex) }
            ?: throw IncompleteFormula()
        return OfflineMathRecognition(best.latex, true, finished-started,
            loaded-loading, encoded-loaded, finished-encoded, warm, ranked)
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    /** Bitmap fallback; the lasso path uses the original pen coordinates instead. */
    internal fun rasterPixels(image: Bitmap): FloatArray {
        require(image.width in 1..4096 && image.height in 1..4096)
        val colors = IntArray(image.width * image.height)
        image.getPixels(colors, 0, image.width, 0, 0, image.width, image.height)
        val gray = IntArray(colors.size)
        var left = image.width; var top = image.height; var right = -1; var bottom = -1
        colors.forEachIndexed { i, p ->
            val a = Color.alpha(p)
            val r = (Color.red(p)*a+255*(255-a))/255; val g = (Color.green(p)*a+255*(255-a))/255; val b = (Color.blue(p)*a+255*(255-a))/255
            gray[i] = (299*r+587*g+114*b)/1000
            if (gray[i] < 180) { val x = i%image.width; val y = i/image.width; left=minOf(left,x); top=minOf(top,y); right=maxOf(right,x); bottom=maxOf(bottom,y) }
        }
        require(right >= left) { "No ink selected" }
        val w = right-left+1; val h = bottom-top+1
        val scale = 224.0/maxOf(w,h)
        val rw = (w*scale).toInt().coerceIn(1,224); val rh=(h*scale).toInt().coerceIn(1,224)
        val out = FloatArray(3*224*224)
        for (y in 0 until rh) for (x in 0 until rw) {
            val source = (top+(y*h/rh).coerceAtMost(h-1))*image.width+left+(x*w/rw).coerceAtMost(w-1)
            val v=1f-gray[source]/255f
            for (c in 0..2) out[c*224*224+y*224+x]=v
        }
        return out
    }
}
