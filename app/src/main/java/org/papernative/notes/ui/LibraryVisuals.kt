package org.papernative.notes.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.papernative.notes.R

internal enum class LibraryAction { Rename, Move, Color, Recycle, Restore }

/** A presentation-only folder. Images must belong to at most three direct child documents. */
@Composable
internal fun LibraryFolderCard(
    title: String,
    subtitle: String,
    colorKey: String,
    previews: List<Bitmap?>,
    list: Boolean,
    trashed: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onAction: (LibraryAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    LibraryItemCard(title, subtitle, list, trashed, true, enabled, onOpen, onAction, modifier) {
        LibraryFolderArtwork(colorKey, previews, Modifier.fillMaxSize())
    }
}

@Composable
internal fun LibraryNotebookCard(
    title: String,
    subtitle: String,
    preview: Bitmap?,
    list: Boolean,
    trashed: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onAction: (LibraryAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    LibraryItemCard(title, subtitle, list, trashed, false, enabled, onOpen, onAction, modifier) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // Offset stack gives the cover physical depth, Goodnotes-style.
            Box(Modifier.fillMaxSize().offset(x = 6.dp, y = 8.dp).clip(RoundedCornerShape(topStart = 4.dp, topEnd = 10.dp, bottomEnd = 10.dp, bottomStart = 4.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f)))
            LibraryPaperCover(preview, Modifier.fillMaxHeight().aspectRatio(0.708f))
        }
    }
}

@Composable
private fun LibraryItemCard(
    title: String,
    subtitle: String,
    list: Boolean,
    trashed: Boolean,
    folder: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onAction: (LibraryAction) -> Unit,
    modifier: Modifier,
    artwork: @Composable () -> Unit,
) {
    val description = stringResource(if (folder) R.string.library_folder_item else R.string.library_notebook_item, title, subtitle)
    val moreLabel = stringResource(R.string.library_item_actions, title)
    var menu by remember { mutableStateOf(false) }
    val content: @Composable () -> Unit = {
        if (list) Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.size(84.dp, 112.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) { artwork() }
            Column(Modifier.weight(1f).clearAndSetSemantics { contentDescription = description }) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ItemMenu(menu, { menu = it }, moreLabel, folder, trashed, enabled, onAction)
        } else Column(Modifier.padding(14.dp)) {
            Box(Modifier.fillMaxWidth().height(196.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow).clearAndSetSemantics {}, contentAlignment = Alignment.Center) { artwork() }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f).clearAndSetSemantics { contentDescription = description }) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                ItemMenu(menu, { menu = it }, moreLabel, folder, trashed, enabled, onAction)
            }
        }
    }
    val border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f))
    if (trashed) Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface, border = border, content = content)
    else Surface(onClick = onOpen, enabled = enabled, modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface, border = border, shadowElevation = 2.dp, content = content)
}

@Composable
private fun ItemMenu(
    expanded: Boolean, onExpanded: (Boolean) -> Unit, label: String,
    folder: Boolean, trashed: Boolean, enabled: Boolean, onAction: (LibraryAction) -> Unit,
) {
    Box {
        IconButton(onClick = { onExpanded(true) }, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
            Icon(Icons.Default.MoreVert, label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpanded(false) }) {
            val actions = if (trashed) listOf(LibraryAction.Restore) else buildList {
                add(LibraryAction.Rename); add(LibraryAction.Move)
                if (folder) add(LibraryAction.Color)
                add(LibraryAction.Recycle)
            }
            actions.forEach { action ->
                DropdownMenuItem(
                    text = { Text(stringResource(when (action) {
                        LibraryAction.Rename -> R.string.rename
                        LibraryAction.Move -> R.string.move
                        LibraryAction.Color -> R.string.library_change_color
                        LibraryAction.Recycle -> R.string.move_trash
                        LibraryAction.Restore -> R.string.restore
                    }), color = if (action == LibraryAction.Recycle) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) },
                    onClick = { onExpanded(false); onAction(action) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}

/** Original vector folder silhouette: offset back, label ear, paper peeks, front pocket. */
@Composable
internal fun LibraryFolderArtwork(colorKey: String, previews: List<Bitmap?>, modifier: Modifier = Modifier) {
    val color = libraryFolderColor(colorKey)
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val w = maxWidth.coerceAtMost(240.dp)
        val h = maxHeight.coerceAtMost(180.dp)
        Box(Modifier.size(w, h)) {
            Canvas(Modifier.fillMaxSize()) {
                val back = Path().apply {
                    moveTo(size.width * .04f, size.height * .22f)
                    quadraticTo(size.width * .04f, size.height * .14f, size.width * .11f, size.height * .14f)
                    lineTo(size.width * .35f, size.height * .14f)
                    lineTo(size.width * .43f, size.height * .23f)
                    lineTo(size.width * .91f, size.height * .23f)
                    quadraticTo(size.width * .97f, size.height * .23f, size.width * .97f, size.height * .31f)
                    lineTo(size.width * .97f, size.height * .89f)
                    lineTo(size.width * .04f, size.height * .89f); close()
                }
                drawPath(back, color.copy(alpha = .64f))
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = w * .12f).padding(top = h * .25f), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Top) {
                // No synthetic writing, sample documents, or indirect descendant previews.
                previews.take(3).forEachIndexed { index, bitmap ->
                    Box(Modifier.weight(1f).height(h * .53f).rotate((index - 1) * 4f)) {
                        if (bitmap != null) LibraryPaperCover(bitmap, Modifier.fillMaxSize())
                    }
                }
            }
            Canvas(Modifier.fillMaxSize()) {
                val front = Path().apply {
                    moveTo(size.width * .03f, size.height * .46f)
                    quadraticTo(size.width * .03f, size.height * .39f, size.width * .10f, size.height * .39f)
                    lineTo(size.width * .90f, size.height * .39f)
                    quadraticTo(size.width * .97f, size.height * .39f, size.width * .97f, size.height * .46f)
                    lineTo(size.width * .94f, size.height * .88f)
                    quadraticTo(size.width * .94f, size.height * .95f, size.width * .87f, size.height * .95f)
                    lineTo(size.width * .12f, size.height * .95f)
                    quadraticTo(size.width * .05f, size.height * .95f, size.width * .05f, size.height * .88f); close()
                }
                drawPath(front, color)
                drawPath(front, Color.White.copy(alpha = .16f), style = Stroke(1.dp.toPx()))
                drawLine(Color.White.copy(alpha = .38f), androidx.compose.ui.geometry.Offset(size.width * .13f, size.height * .56f), androidx.compose.ui.geometry.Offset(size.width * .35f, size.height * .56f), 2.dp.toPx())
            }
        }
    }
}

@Composable
internal fun LibraryPaperCover(bitmap: Bitmap?, modifier: Modifier = Modifier) {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val shape = RoundedCornerShape(topStart = 4.dp, topEnd = 10.dp, bottomEnd = 10.dp, bottomStart = 4.dp)
    val paper = if (dark) Color(0xFFF2F0E8) else Color(0xFFFFFEFA)
    val edge = if (dark) Color(0xFFB8B5AA) else Color(0xFFD4D8DF)
    val ruled = Color(0xFF8FA3BA).copy(alpha = if (dark) .24f else .30f)
    val ink = if (dark) Color(0xFF62758F) else Color(0xFF7E91AC)
    Box(modifier.shadow(6.dp, shape).clip(shape).background(paper).border(1.dp, edge, shape)) {
        if (bitmap != null && !bitmap.isRecycled) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Canvas(Modifier.fillMaxSize()) {
            // Blank paper reads as stationery: faint ruled sheet, no competing icon.
            for (y in 0..9) drawLine(ruled, androidx.compose.ui.geometry.Offset(size.width * .16f, size.height * (.22f + y * .065f)), androidx.compose.ui.geometry.Offset(size.width * .84f, size.height * (.22f + y * .065f)), 1.dp.toPx())
            drawLine(ruled, androidx.compose.ui.geometry.Offset(size.width * .16f, size.height * .175f), androidx.compose.ui.geometry.Offset(size.width * .84f, size.height * .175f), 1.5f.dp.toPx())
        }
        // Bookmark ribbon grounds the blank cover's bottom-right corner.
        Canvas(Modifier.align(Alignment.BottomEnd).padding(end = 8.dp, bottom = 8.dp).size(4.dp, 26.dp)) {
            drawRect(ink.copy(alpha = .55f))
            val fold = size.width / 3
            drawRect(ink.copy(alpha = .35f), topLeft = androidx.compose.ui.geometry.Offset(fold, size.height - fold), size = androidx.compose.ui.geometry.Size(size.width - fold, fold))
        }
        Box(Modifier.fillMaxHeight().width(7.dp).background((if (dark) Color(0xFF8293AD) else Color(0xFF365C89)).copy(alpha = .30f)))
        Box(Modifier.fillMaxHeight().width(1.dp).padding(start = 7.dp).background(Color.White.copy(alpha = .55f)))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryColorPicker(selected: String, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.library_folder_color), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            LibraryFolderColors.forEach { color ->
                val label = stringResource(color.label)
                val checked = selected == color.key
                Surface(onClick = { onSelect(color.key) }, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics {
                    contentDescription = label; role = Role.RadioButton; this.selected = checked
                }, shape = RoundedCornerShape(12.dp), color = if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                    Box(Modifier.padding(10.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(28.dp).background(libraryFolderColor(color.key), RoundedCornerShape(8.dp)))
                        if (checked) Icon(Icons.Default.Check, null, tint = Color(0xFF101C2A), modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
        Text(stringResource((LibraryFolderColors.firstOrNull { it.key == selected } ?: LibraryFolderColors.first()).label), style = MaterialTheme.typography.bodySmall)
    }
}
