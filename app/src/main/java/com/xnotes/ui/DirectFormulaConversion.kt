package com.xnotes.ui

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import com.xnotes.R
import com.xnotes.core.model.ImageItem
import com.xnotes.platform.FormulaDraft
import com.xnotes.platform.OfflineMathModel
import com.xnotes.platform.OfflineMathRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DirectFormulaConversion(draft: FormulaDraft, onNeedsEdit: () -> Unit, onFinished: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(draft) {
        var pending: ImageItem? = null
        try {
            if (!OfflineMathModel.installed(context)) {
                Toast.makeText(context, R.string.math_pack_needed, Toast.LENGTH_LONG).show()
                if (draft.hasPenInput) onNeedsEdit()
                return@LaunchedEffect
            }
            withContext(Dispatchers.Default) {
                val strokes = draft.recognitionStrokes().takeIf { it.isNotEmpty() }
                val image = if (strokes == null) draft.inkBitmap() else null
                val prediction = try {
                    OfflineMathRecognizer.recognize(context, image, strokes)
                } finally {
                    image?.recycle()
                }
                val rendered = draft.render(prediction.latex)
                try {
                    pending = draft.block(rendered, keepInk = false)
                } finally {
                    rendered.bitmap.recycle()
                }
            }
            if (draft.apply(checkNotNull(pending), false)) pending = null
            else Toast.makeText(context, R.string.formula_stale, Toast.LENGTH_SHORT).show()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            onNeedsEdit()
            Toast.makeText(context, R.string.math_inline_failed, Toast.LENGTH_LONG).show()
        } finally {
            pending?.image?.file?.delete()
            onFinished()
        }
    }
}
