package com.xnotes.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Functions
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.xnotes.R
import com.xnotes.ui.icons.XnotesIcons

@Composable
fun InlineMathToolbarButton(state: InlineMathState) {
    ToolbarIcon(Icons.Outlined.Functions, stringResource(R.string.math_inline), active = state.enabled) { state.toggle() }
}

@Composable
fun ImageCutToolbarButton(host: SelectionMenuHost) {
    ToolbarIcon(XnotesIcons.scissors, stringResource(R.string.image_cut_tool)) { host.startImageCut() }
}

@Composable
fun SelectedInkRenderButton(host: SelectionMenuHost) {
    var draft by remember(host) { mutableStateOf<com.xnotes.platform.FormulaDraft?>(null) }
    var repair by remember(host) { mutableStateOf<com.xnotes.platform.FormulaDraft?>(null) }
    ToolbarIcon(Icons.Outlined.Functions, "渲染选中笔记", enabled = draft == null && host.canConvertFormula()) { draft = host.createFormulaDraft() }
    draft?.let { current -> if (current.originalFormula != null) FormulaInkEditor(current, host.selectionMenuRect, host.toolConfig(com.xnotes.core.tools.Tool.ERASER)) { draft = null } else DirectFormulaConversion(current, onNeedsEdit = { repair = current }) { draft = null } }
    repair?.let { FormulaInkEditor(it, host.selectionMenuRect, host.toolConfig(com.xnotes.core.tools.Tool.ERASER)) { repair = null } }
}
