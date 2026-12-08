package org.papernative.notes.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.papernative.model.Folder
import org.papernative.model.Notebook
import org.papernative.notes.*
import org.papernative.notes.R
import org.papernative.notes.preview.PreviewState
import java.text.DateFormat
import java.text.Collator
import java.util.Date

/** The host retains this screen with SaveableStateProvider("library") across editor navigation. */
@Composable
internal fun LibraryScreen(
    state: EditorState, model: EditorViewModel,
    onNew: () -> Unit, onImport: () -> Unit, onPdf: () -> Unit, onSettings: () -> Unit,
) = LibraryTheme {
    var trash by rememberSaveable { mutableStateOf(false) }
    var recent by rememberSaveable { mutableStateOf(true) }
    var navigation by remember { mutableStateOf(false) }
    var editKind by rememberSaveable { mutableStateOf<String?>(null) }
    var editId by rememberSaveable { mutableStateOf<String?>(null) }
    var editTitle by rememberSaveable { mutableStateOf("") }
    var editColor by rememberSaveable { mutableStateOf("ink") }
    var move by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var confirm by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val directoryStates = rememberSaveableStateHolder()
    val current = state.folders.firstOrNull { it.id == state.folderId && !it.trashed }
    val chain = folderChain(state.folders, current)
    val rootTitle = stringResource(R.string.library_root)
    val title = if (trash) stringResource(R.string.trash) else current?.title ?: rootTitle
    val navigate: (String?) -> Unit = { id -> trash = false; model.folder(id); navigation = false }
    val onAction: (Boolean, String, String, String, LibraryAction) -> Unit = { folder, id, name, color, action ->
        when (action) {
            LibraryAction.Rename -> { editKind = if (folder) "folder" else "notebook"; editId = id; editTitle = name; editColor = color }
            LibraryAction.Color -> { editKind = "color"; editId = id; editTitle = name; editColor = color }
            LibraryAction.Move -> move = folder to id
            LibraryAction.Recycle -> confirm = folder to id
            LibraryAction.Restore -> if (folder) model.trashFolder(id, false) else model.trashNotebook(id, false)
        }
    }
    BackHandler(enabled = trash || state.folderId != null) {
        if (trash) trash = false else if (state.canNavigate) model.goUpFolder()
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints {
            val wide = maxWidth >= 900.dp && LocalDensity.current.fontScale < 1.6f
            var query by rememberSaveable { mutableStateOf("") }
            Row(Modifier.fillMaxSize()) {
                if (wide) LibraryNavigation(state, chain, trash, state.canNavigate, navigate, { trash = true }, onSettings, { query = it }, Modifier.width(244.dp).fillMaxHeight())
                directoryStates.SaveableStateProvider(if (trash) "trash" else "folder:${state.folderId ?: "root"}") {
                    val gridState = rememberLazyGridState()
                    val visibleKeys by remember(gridState) { derivedStateOf { gridState.layoutInfo.visibleItemsInfo.map { it.key }.toSet() } }
                    val collator = remember(LocalConfiguration.current.locales.toLanguageTags()) { Collator.getInstance() }
                    val folderComparator = Comparator<Folder> { a, b -> collator.compare(a.title, b.title) }
                    val bookComparator = Comparator<Notebook> { a, b ->
                        if (recent) compareValues(b.updatedAt, a.updatedAt).takeIf { it != 0 } ?: collator.compare(a.title, b.title)
                        else collator.compare(a.title, b.title)
                    }
                    val folders = state.folders.filter {
                        (if (trash) it.trashed else !it.trashed && it.parentId == state.folderId) && it.title.contains(query, ignoreCase = true)
                    }.sortedWith(folderComparator)
                    val books = state.notebooks.filter {
                        (if (trash) it.trashed else !it.trashed && it.folderId == state.folderId) && it.title.contains(query, ignoreCase = true)
                    }.sortedWith(bookComparator)
                    val recentBooks = books.takeIf { !trash && query.isBlank() }?.take(12) ?: emptyList()
                    val total = folders.size + books.size
                    val newFolder = { editKind = "new"; editId = null; editTitle = ""; editColor = "ink" }
                    val horizontalPadding = if (wide) 32.dp else 20.dp
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(if (LocalDensity.current.fontScale >= 1.5f) 280.dp else 232.dp),
                        state = gridState,
                        modifier = Modifier.weight(1f).fillMaxHeight().semantics { paneTitle = title },
                        contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        // ── Header: greeting + quick actions ──
                        item(key = "heading", span = { GridItemSpan(maxLineSpan) }) {
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (!wide) IconButton(onClick = { navigation = true }, modifier = Modifier.size(48.dp)) {
                                        Icon(Icons.Default.Menu, stringResource(R.string.library_navigation))
                                    }
                                    LibraryBreadcrumb(chain, trash, state.canNavigate, navigate, Modifier.weight(1f))
                                    if (!wide) IconButton(onClick = onSettings, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Settings, stringResource(R.string.settings)) }
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        if (trash) stringResource(R.string.trash) else stringResource(R.string.library_greeting),
                                        style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.semantics { heading() }
                                    )
                                    Text(
                                        stringResource(if (trash) R.string.library_trash_subtitle else R.string.tagline),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                                if (!trash) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        LibraryQuickAction(R.string.new_notebook, Icons.Default.Edit, state.canNavigate, onNew)
                                        LibraryQuickAction(R.string.new_folder, Icons.Default.Folder, state.canNavigate) { newFolder() }
                                        LibraryQuickAction(R.string.import_pdf, Icons.Default.PictureAsPdf, state.canNavigate, onPdf)
                                        LibraryQuickAction(R.string.import_backup, Icons.Default.SaveAlt, state.canNavigate, onImport)
                                        LibraryQuickAction(R.string.library_quick_note, Icons.Default.Brush, state.canNavigate, onNew)
                                    }
                                }
                                if (!wide && !trash) LibraryToolbar(query, { query = it }, recent, { onRecent -> recent = onRecent }, trash, state.canNavigate, onNew, newFolder, onPdf, onImport)
                            }
                        }
                        if (total == 0) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                            LibraryEmpty(trash, query.isNotBlank(), state.busy, state.canNavigate, { query = "" }, onNew)
                        }
                        // ── Recent horizontal row (root view, no search) ──
                        if (recentBooks.isNotEmpty() && !trash && query.isBlank() && current == null) {
                            item(key = "recent-header", span = { GridItemSpan(maxLineSpan) }) {
                                LibrarySectionHeader(
                                    stringResource(R.string.library_recent),
                                    stringResource(if (recent) R.string.library_sort_recent else R.string.library_sort_name),
                                    { recent = !recent }
                                )
                            }
                            item(key = "recent-row", span = { GridItemSpan(maxLineSpan) }) {
                                LazyRow(contentPadding = PaddingValues(end = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    items(recentBooks, key = { "recent:${it.id}" }) { book ->
                                        val preview = LibraryPreview(state, model, book.id, 140, 198)
                                        val summary = state.librarySummaries.firstOrNull { it.notebook.id == book.id }
                                        val date = remember(book.updatedAt, LocalConfiguration.current.locales.toLanguageTags()) {
                                            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(book.updatedAt))
                                        }
                                        val metadata = if (summary == null) stringResource(R.string.library_metadata_loading, date)
                                            else stringResource(R.string.library_notebook_metadata, summary.pageCount, date)
                                        LibraryRecentCard(book.title, metadata, preview, state.canNavigate,
                                            onOpen = { model.open(book.id) },
                                            onAction = { onAction(false, book.id, book.title, "ink", it) })
                                    }
                                }
                            }
                        }
                        // ── Folders grid ──
                        if (folders.isNotEmpty() && !trash) {
                            item(key = "folders-header", span = { GridItemSpan(maxLineSpan) }) {
                                LibrarySectionHeader(stringResource(R.string.library_folders), null) {}
                            }
                        }
                        items(folders, key = { "folder:${it.id}" }, contentType = { "folder" }) { folder ->
                            val direct = state.notebooks.filter { !it.trashed && it.folderId == folder.id }.sortedByDescending { it.updatedAt }
                            val childFolders = state.folders.count { !it.trashed && it.parentId == folder.id }
                            val previews = if ("folder:${folder.id}" in visibleKeys) direct.take(3).map { book -> LibraryPreview(state, model, book.id, 96, 136) } else emptyList()
                            LibraryFolderCard(folder.title, stringResource(R.string.library_folder_count, childFolders, direct.size), folder.colorKey, previews, false, trash, state.canNavigate,
                                onOpen = { navigate(folder.id) }, onAction = { onAction(true, folder.id, folder.title, folder.colorKey, it) })
                        }
                        // ── Notebooks grid (when not in root recent view or search active) ──
                        val showGridBooks = trash || query.isNotBlank() || current != null || recentBooks.size < books.size
                        if (showGridBooks) {
                            items(books, key = { "book:${it.id}" }, contentType = { "book" }) { book ->
                                val preview = if ("book:${book.id}" in visibleKeys) LibraryPreview(state, model, book.id, 160, 226) else null
                                val summary = state.librarySummaries.firstOrNull { it.notebook.id == book.id }
                                val date = remember(book.updatedAt, LocalConfiguration.current.locales.toLanguageTags()) {
                                    DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(book.updatedAt))
                                }
                                val metadata = if (summary == null) stringResource(R.string.library_metadata_loading, date)
                                    else stringResource(R.string.library_notebook_metadata, summary.pageCount, date)
                                LibraryNotebookCard(book.title, metadata, preview, false, trash, state.canNavigate,
                                    onOpen = { model.open(book.id) }, onAction = { onAction(false, book.id, book.title, "ink", it) })
                            }
                        }
                        item(key = "notice", span = { GridItemSpan(maxLineSpan) }) {
                            Text(stringResource(R.string.alpha_notice), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
                        }
                    }
                }
            }
            if (navigation && !wide) AlertDialog(
                onDismissRequest = { navigation = false },
                title = { Text(stringResource(R.string.library_navigation)) },
                text = { LibraryNavigation(state, chain, trash, state.canNavigate, navigate, { trash = true; navigation = false }, { navigation = false; onSettings() }, { query = it }, Modifier.fillMaxWidth().heightIn(max = 460.dp)) },
                confirmButton = { TextButton(onClick = { navigation = false }) { Text(stringResource(R.string.close)) } },
            )
        }
    }
    if (editKind != null) AlertDialog(
        onDismissRequest = { editKind = null },
        title = { Text(stringResource(when (editKind) { "new" -> R.string.new_folder; "color" -> R.string.library_change_color; else -> R.string.rename })) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                if (editKind != "color") OutlinedTextField(
                    value = editTitle, onValueChange = { if (it.length <= 200) editTitle = it },
                    label = { Text(stringResource(if (editKind == "notebook") R.string.notebook_title else R.string.folder_name)) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                ) else Text(editTitle, style = MaterialTheme.typography.titleMedium)
                if (editKind == "new" || editKind == "color") LibraryColorPicker(editColor) { editColor = it }
            }
        },
        confirmButton = {
            TextButton(enabled = state.canNavigate && (editKind == "color" || editTitle.isNotBlank()), onClick = {
                when (editKind) {
                    "new" -> model.createFolder(editTitle.trim(), editColor)
                    "folder" -> model.renameFolder(requireNotNull(editId), editTitle.trim())
                    "notebook" -> model.renameNotebook(requireNotNull(editId), editTitle.trim())
                    "color" -> model.setFolderColor(requireNotNull(editId), editColor)
                }; editKind = null
            }) { Text(stringResource(if (editKind == "new") R.string.create else R.string.done)) }
        },
        dismissButton = { TextButton(onClick = { editKind = null }) { Text(stringResource(R.string.cancel)) } },
    )
    move?.let { target ->
        LibraryFolderPicker(state, target.takeIf { it.first }?.second, { move = null }) { destination ->
            if (target.first) model.moveFolder(target.second, destination) else model.moveNotebook(target.second, destination)
            move = null
        }
    }
    confirm?.let { target -> AlertDialog(
        onDismissRequest = { confirm = null }, title = { Text(stringResource(R.string.move_trash)) },
        text = { Text(stringResource(if (target.first) R.string.folder_trash_hint else R.string.confirm_trash)) },
        confirmButton = { TextButton(enabled = state.canNavigate, onClick = { if (target.first) model.trashFolder(target.second, true) else model.trashNotebook(target.second, true); confirm = null }) { Text(stringResource(R.string.move_trash), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.cancel)) } },
    ) }
}

// ── Quick action pill (Goodnotes-style rounded chip) ──

@Composable
private fun LibraryQuickAction(label: Int, icon: ImageVector, enabled: Boolean, action: () -> Unit) {
    val labelStr = stringResource(label)
    Surface(onClick = action, enabled = enabled, shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.secondaryContainer, tonalElevation = 1.dp,
        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = labelStr }) {
        Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(labelStr, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

// ── Section header with optional sort toggle ──

@Composable
private fun LibrarySectionHeader(title: String, sortLabel: String?, onSort: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (sortLabel != null) {
            val label = stringResource(R.string.library_sort_recent)
            TextButton(onClick = onSort, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(sortLabel, style = MaterialTheme.typography.labelMedium)
                Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp))
            }
        }
    }
}

// ── Recent horizontal card (compact cover + title + date) ──

@Composable
private fun LibraryRecentCard(
    title: String, subtitle: String, preview: Bitmap?, enabled: Boolean,
    onOpen: () -> Unit, onAction: (LibraryAction) -> Unit,
) {
    val description = stringResource(R.string.library_notebook_item, title, subtitle)
    val moreLabel = stringResource(R.string.library_item_actions, title)
    var menu by remember { mutableStateOf(false) }
    Surface(onClick = onOpen, enabled = enabled, shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)),
        shadowElevation = 2.dp,
        modifier = Modifier.width(160.dp).semantics { contentDescription = description }) {
        Column(Modifier.padding(14.dp)) {
            Box(Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                LibraryPaperCover(preview, Modifier.fillMaxHeight().aspectRatio(0.708f).padding(4.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = { menu = true }, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 36.dp)) {
                    Icon(Icons.Default.MoreVert, moreLabel, Modifier.size(20.dp))
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                listOf(LibraryAction.Rename, LibraryAction.Move, LibraryAction.Recycle).forEach { action ->
                    DropdownMenuItem(
                        text = { Text(stringResource(when (action) {
                            LibraryAction.Rename -> R.string.rename
                            LibraryAction.Move -> R.string.move
                            LibraryAction.Recycle -> R.string.move_trash
                            else -> R.string.rename
                        }), color = if (action == LibraryAction.Recycle) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) },
                        onClick = { menu = false; onAction(action) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
        }
    }
}

/** Never opens the editor to acquire a cover. Requests are bounded to the lazy item's lifetime. */
@Composable
private fun LibraryPreview(state: EditorState, model: EditorViewModel, notebookId: String, width: Int, height: Int): Bitmap? {
    val first = state.librarySummaries.firstOrNull { it.notebook.id == notebookId }?.firstPage ?: return null
    return key(notebookId, first, width, height) {
        val request = remember(model, notebookId, first, width, height) { model.preview(notebookId, first.page.id, width, height) }
        val preview by request.collectAsState(initial = PreviewState())
        preview.bitmap
    }
}

@Composable
private fun LibraryBreadcrumb(chain: List<Folder>, trash: Boolean, enabled: Boolean, onNavigate: (String?) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onNavigate(null) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.library_root)) }
        if (trash) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp)); Text(stringResource(R.string.trash), style = MaterialTheme.typography.labelLarge) }
        else chain.forEach { folder ->
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp))
            TextButton(onClick = { onNavigate(folder.id) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(folder.title, maxLines = 1) }
        }
    }
}

@Composable
private fun LibraryNavigation(
    state: EditorState, chain: List<Folder>, trash: Boolean, enabled: Boolean,
    onNavigate: (String?) -> Unit, onTrash: () -> Unit, onSettings: () -> Unit,
    onSearch: (String) -> Unit, modifier: Modifier = Modifier,
) {
    val searchQuery = rememberSaveable { mutableStateOf("") }
    Surface(modifier, color = MaterialTheme.colorScheme.surface) {
        Column {
            // ── Top search box (Goodnotes-style) ──
            OutlinedTextField(
                searchQuery.value, { searchQuery.value = it; onSearch(it) },
                modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 48.dp),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.library_search)) },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = if (searchQuery.value.isNotEmpty()) {
                    { IconButton(onClick = { searchQuery.value = ""; onSearch("") }, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Close, stringResource(R.string.library_clear_search)) } }
                } else null,
                shape = RoundedCornerShape(18.dp),
            )
            LazyColumn(contentPadding = PaddingValues(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(12.dp, 16.dp, 16.dp, 8.dp)) }
                item { LibraryNavItem(stringResource(R.string.library_root), Icons.AutoMirrored.Filled.MenuBook, !trash && state.folderId == null, enabled) { onNavigate(null) } }
                item { LibraryNavItem(stringResource(R.string.trash), Icons.Default.DeleteOutline, trash, enabled, onTrash) }
                item { HorizontalDivider(Modifier.padding(vertical = 12.dp)); Text(stringResource(R.string.library_location), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp, 8.dp)) }
                if (chain.isNotEmpty()) items(chain, key = { "path:${it.id}" }) { folder ->
                    LibraryNavItem(folder.title, Icons.Default.FolderOpen, !trash && state.folderId == folder.id, enabled) { onNavigate(folder.id) }
                }
                else item { Text(stringResource(R.string.library_root), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp)) }
                val children = state.folders.filter { !it.trashed && it.parentId == state.folderId }
                items(children, key = { "child:${it.id}" }) { folder -> LibraryNavItem(folder.title, Icons.Default.Folder, false, enabled) { onNavigate(folder.id) } }
                item { HorizontalDivider(Modifier.padding(vertical = 16.dp)) }
            }
            // ── Bottom status area ──
            Text(
                stringResource(R.string.alpha_notice),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            LibraryNavItem(stringResource(R.string.settings), Icons.Default.Settings, false, true, onSettings)
        }
    }
}

@Composable
private fun LibraryNavItem(title: String, icon: ImageVector, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(12.dp), color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { this.selected = selected }) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryToolbar(
    query: String, onQuery: (String) -> Unit, recent: Boolean, onRecent: (Boolean) -> Unit,
    trash: Boolean, enabled: Boolean, onNew: () -> Unit, onFolder: () -> Unit, onPdf: () -> Unit, onImport: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(query, onQuery, modifier = Modifier.weight(1f), singleLine = true,
            label = { Text(stringResource(if (trash) R.string.library_search_trash else R.string.library_search)) },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = if (query.isNotEmpty()) ({ IconButton(onClick = { onQuery("") }, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Close, stringResource(R.string.library_clear_search)) } }) else null,
            shape = RoundedCornerShape(18.dp))
        LibraryCreateButton(enabled, onNew, onFolder, onPdf, onImport)
    }
}

@Composable
private fun LibraryCreateButton(enabled: Boolean, onNew: () -> Unit, onFolder: () -> Unit, onPdf: () -> Unit, onImport: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Button(onClick = { expanded = true }, enabled = enabled, shape = RoundedCornerShape(16.dp)) {
            Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.library_new)); Icon(Icons.Default.ArrowDropDown, null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            listOf(R.string.new_notebook to onNew, R.string.new_folder to onFolder, R.string.import_pdf to onPdf, R.string.import_backup to onImport).forEach { (label, action) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { expanded = false; action() }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
    }
}

@Composable
private fun LibraryEmpty(trash: Boolean, searching: Boolean, loading: Boolean, enabled: Boolean, onClear: () -> Unit, onNew: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (loading) CircularProgressIndicator(Modifier.size(36.dp)) else Icon(if (searching) Icons.Default.Search else if (trash) Icons.Default.DeleteOutline else Icons.AutoMirrored.Filled.MenuBook, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(if (loading) R.string.loading else if (searching) R.string.library_no_results else if (trash) R.string.empty_trash else R.string.empty_library), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(if (searching) R.string.library_search_hint else if (trash) R.string.library_trash_empty_hint else R.string.library_empty_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (searching) TextButton(onClick = onClear, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.library_clear_search)) }
        else if (!trash && !loading) Button(onClick = onNew, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.new_notebook)) }
    }
}

/** Excludes the moving folder and every descendant; malformed ancestor cycles are rejected too. */
@Composable
private fun LibraryFolderPicker(state: EditorState, excluded: String?, onDismiss: () -> Unit, onSelect: (String?) -> Unit) {
    var parent by rememberSaveable { mutableStateOf<String?>(null) }
    val root = stringResource(R.string.library_root)
    val allowed: (String?) -> Boolean = { id ->
        val seen = hashSetOf<String>()
        var cursor = id
        var valid = true
        while (cursor != null && valid) {
            if (cursor == excluded || !seen.add(cursor)) valid = false
            else {
                val folder = state.folders.firstOrNull { it.id == cursor && !it.trashed }
                if (folder == null) valid = false else cursor = folder.parentId
            }
        }
        valid
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.move)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(state.folders.firstOrNull { it.id == parent }?.title ?: root, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.library_move_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (parent != null) TextButton(onClick = { parent = state.folders.firstOrNull { it.id == parent }?.parentId }, modifier = Modifier.heightIn(min = 48.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.library_parent_folder)) }
            LazyColumn(Modifier.heightIn(max = 300.dp)) {
                items(state.folders.filter { !it.trashed && it.parentId == parent && allowed(it.id) }, key = { it.id }) { folder ->
                    TextButton(onClick = { parent = folder.id }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Icon(Icons.Default.Folder, null); Spacer(Modifier.width(8.dp)); Text(folder.title, modifier = Modifier.weight(1f)); Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }
                }
            }
        }
    }, confirmButton = { TextButton(enabled = state.canNavigate && allowed(parent), onClick = { onSelect(parent) }) { Text(stringResource(R.string.move_here)) } }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

private fun folderChain(folders: List<Folder>, current: Folder?): List<Folder> {
    val chain = mutableListOf<Folder>()
    val seen = hashSetOf<String>()
    var node = current
    while (node != null && seen.add(node.id)) {
        chain.add(0, node)
        node = folders.firstOrNull { it.id == node?.parentId && !it.trashed }
    }
    return chain
}
