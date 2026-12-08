package org.papernative.notes.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.papernative.model.Paper
import org.papernative.notes.R

/** Retains the existing one-notebook creation contract and the three native paper templates. */
@Composable
internal fun NewNotebookDialog(onDismiss: () -> Unit, onCreate: (String, Paper) -> Unit) = LibraryTheme {
    var title by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(Paper.RULED) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Filled.MenuBook, null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text(stringResource(R.string.new_notebook), modifier = Modifier.semantics { heading() }) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Text(stringResource(R.string.notebook_creation_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = title,
                    onValueChange = { if (it.length <= 200) title = it },
                    label = { Text(stringResource(R.string.notebook_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    supportingText = {
                        Text(stringResource(R.string.notebook_creation_title_hint), style = MaterialTheme.typography.bodySmall)
                    },
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.paper), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                    Text(stringResource(R.string.notebook_creation_paper_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Paper.entries.forEach { paper ->
                        NotebookPaperOption(paper, selected == paper) { selected = paper }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = title.isNotBlank(), onClick = { onCreate(title.trim(), selected) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.cancel)) }
        },
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(24.dp),
    )
}

@Composable
private fun NotebookPaperOption(paper: Paper, selected: Boolean, onSelect: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val name = stringResource(when (paper) {
        Paper.BLANK -> R.string.blank
        Paper.RULED -> R.string.ruled
        Paper.GRID -> R.string.grid
    })
    val description = stringResource(when (paper) {
        Paper.BLANK -> R.string.notebook_creation_blank_hint
        Paper.RULED -> R.string.notebook_creation_ruled_hint
        Paper.GRID -> R.string.notebook_creation_grid_hint
    })
    Row(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
            .border(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .semantics(mergeDescendants = true) {}
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NotebookTemplatePreview(paper, Modifier.size(48.dp, 68.dp).clearAndSetSemantics {})
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(description, style = MaterialTheme.typography.bodySmall, color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // The entire option is the single radio target; the visual radio never takes a second focus.
        RadioButton(selected = selected, onClick = null, modifier = Modifier.clearAndSetSemantics {})
    }
}

@Composable
private fun NotebookTemplatePreview(paper: Paper, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(3.dp)
    val line = Color(0xFFB5C6D8)
    Canvas(modifier.clip(shape).background(Color(0xFFFFFEF9)).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)) {
        val inset = 5.dp.toPx()
        val step = 8.dp.toPx()
        if (paper != Paper.BLANK) {
            var y = step
            while (y < size.height - inset) {
                drawLine(line, Offset(inset, y), Offset(size.width - inset, y), 0.7.dp.toPx())
                y += step
            }
            if (paper == Paper.GRID) {
                var x = step
                while (x < size.width - inset) {
                    drawLine(line, Offset(x, inset), Offset(x, size.height - inset), 0.7.dp.toPx())
                    x += step
                }
            }
        }
    }
}
