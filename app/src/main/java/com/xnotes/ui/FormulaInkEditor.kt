package com.xnotes.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.input.key.onPreviewKeyEvent
import com.xnotes.canvas.StylusButtonLatch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.geometry.*
import com.xnotes.core.model.*
import com.xnotes.core.tools.ToolConfig
import com.xnotes.platform.*
import kotlinx.coroutines.*

private data class InkEdit(val ink: List<Stroke>, val latex: String, val manual: Boolean)

/** Draft edits remain private until one guarded, undoable replacement commits. */
@Composable
fun FormulaInkEditor(draft: FormulaDraft, anchor: Rect?, eraserConfig: ToolConfig, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val initial = remember(draft) { draft.editableInk() }
    val box = remember(draft) { initial.map { it.bounds() }.reduceOrNull(Rect::union)?.outset(16.0) ?: draft.bounds }
    var edit by remember(draft) { mutableStateOf(InkEdit(initial, draft.initialLatex, initial.isEmpty())) }
    val undo = remember(draft) { mutableStateListOf<InkEdit>() }
    val redo = remember(draft) { mutableStateListOf<InkEdit>() }
    fun change(next: InkEdit) { if (next != edit) { undo.add(edit); if (undo.size > 100) undo.removeAt(0); edit = next; redo.clear() } }
    var latexOpen by remember { mutableStateOf(initial.isEmpty()) }
    var erase by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val buttons = remember { StylusButtonLatch() }
    DisposableEffect(draft) { onDispose { StylusButtonLatch.releaseKey() } }
    Popup(alignment=Alignment.TopEnd, onDismissRequest={ if (!working) dismiss() }, properties=PopupProperties(focusable=true)) {
        BoxWithConstraints(Modifier.fillMaxSize().imePadding().padding(12.dp).onPreviewKeyEvent {
            val key = it.nativeKeyEvent
            buttons.onKey(key.keyCode, key.action == android.view.KeyEvent.ACTION_DOWN)
        }, contentAlignment=Alignment.TopEnd) {
            val width = with(density) { ((anchor?.w ?: 300.0)*1.5).toFloat().toDp() }.coerceIn(280.dp, maxWidth.coerceAtLeast(280.dp))
            val height = with(density) { ((anchor?.h ?: 120.0)*1.5).toFloat().toDp() }.coerceIn(130.dp, (maxHeight-200.dp).coerceAtLeast(130.dp))
            Surface(Modifier.width(width).testTag("formula-ink-editor"), shape=MaterialTheme.shapes.medium, tonalElevation=8.dp, shadowElevation=8.dp) {
                Column(Modifier.padding(start=12.dp, bottom=12.dp, end=4.dp, top=4.dp)) {
                    if (latexOpen) OutlinedTextField(value=edit.latex, onValueChange={ if (it.length <= 4096) change(InkEdit(emptyList(), it, true)) },
                        enabled=!working, label={ Text("LaTeX（修改后仅保留源码）") }, modifier=Modifier.fillMaxWidth().testTag("formula-edit-latex"), maxLines=4)
                    if (!edit.manual) AndroidView(
                        modifier = Modifier.fillMaxWidth().height(height).clipToBounds().testTag("formula-edit-ink"),
                        factory = { FormulaInkView(it, box, draft.color) },
                        update = { view ->
                            view.ink = edit.ink
                            view.eraser = eraserConfig
                            view.manualErase = erase
                            view.isEnabled = !working
                            view.commit = { change(edit.copy(ink = it)) }
                            view.invalidate()
                        },
                    )
                    if (edit.manual) Text("原笔迹已清除，仅编辑 LaTeX；可撤销恢复。",style=MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(modifier=Modifier.width(40.dp), contentPadding=PaddingValues(0.dp), enabled=!working && undo.isNotEmpty(),onClick={ redo.add(edit); edit=undo.removeAt(undo.lastIndex) }) { Text("↶") }
                        TextButton(modifier=Modifier.width(40.dp), contentPadding=PaddingValues(0.dp), enabled=!working && redo.isNotEmpty(),onClick={ undo.add(edit); edit=redo.removeAt(redo.lastIndex) }) { Text("↷") }
                        TextButton(modifier=Modifier.width(40.dp), contentPadding=PaddingValues(0.dp), enabled=!working && !edit.manual,onClick={ erase=!erase }) { Text(if(erase) "笔" else "擦") }
                        TextButton(modifier=Modifier.width(40.dp), contentPadding=PaddingValues(0.dp), enabled=!working,onClick={ latexOpen=!latexOpen }) { Text("TeX") }
                        TextButton(modifier=Modifier.width(40.dp), contentPadding=PaddingValues(0.dp), enabled=!working,onClick=dismiss) { Text("×") }
                        TextButton(modifier=Modifier.width(40.dp).testTag("formula-edit-apply"), contentPadding=PaddingValues(0.dp), enabled=!working && (edit.manual || edit.ink.isNotEmpty()),onClick={
                            working=true; error=false
                            scope.launch {
                                var block: ImageItem?=null
                                try {
                                    val source=if(edit.manual) edit.latex else OfflineMathRecognizer.recognize(context,strokes=edit.ink.flatMap { it.visibleRuns() },config=OfflineMathSettings.load(context)).latex
                                    val rendered=withContext(Dispatchers.Default) { draft.render(source) }
                                    try { withContext(Dispatchers.IO) { block=draft.block(rendered,false) } } finally { rendered.bitmap.recycle() }
                                    val item=block!!
                                    // Frozen source is expressed relative to the newly rendered block.
                                    val updated = ImageItem(item.image,item.rect,item.orientation,item.angle,item.flip,item.part,
                                        item.formula!!.copy(ink=if(edit.manual) null else requireNotNull(FormulaInk.valid(item.rect, edit.ink))))
                                    updated.group=item.group; updated.sync=item.sync
                                    ensureActive(); check(draft.apply(updated,false)); block=null; dismiss()
                                } catch(c: CancellationException) { throw c }
                                catch(_: Exception) { error=true }
                                finally { block?.image?.file?.delete(); working=false }
                            }
                        }) { Text("✓") }
                    }
                    if(working) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if(error) Text("未能渲染，修改已保留，请重试。",color=MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
