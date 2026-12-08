package org.papernative.notes.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import org.papernative.notes.preview.PreviewState
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.papernative.model.*
import org.papernative.notes.*
import org.papernative.notes.R
import org.papernative.notes.ink.NotebookCanvasView
import androidx.compose.ui.text.style.TextOverflow

private val Light = lightColorScheme(primary=Color(0xFF2459B8),background=Color(0xFFF5F7FA),surface=Color(0xFFFDFEFF),secondaryContainer=Color(0xFFE4ECFC))
private val Dark = darkColorScheme(primary=Color(0xFFB0C8FF),background=Color(0xFF111820),surface=Color(0xFF18222D),secondaryContainer=Color(0xFF263B5F))

@Composable
fun PaperApp(model: EditorViewModel) {
    val dark=isSystemInDarkTheme()
    val context=LocalContext.current
    val prefs=remember {context.getSharedPreferences("writing",0)}
    MaterialTheme(colorScheme=if(dark) Dark else Light) {
        val state by model.state.collectAsState()
        val view=LocalView.current
        SideEffect {
            val activity=context as? android.app.Activity
            if(activity!=null) WindowCompat.getInsetsController(activity.window,view).apply {
                isAppearanceLightStatusBars=!dark;isAppearanceLightNavigationBars=!dark
            }
        }
        val libraryState=rememberSaveableStateHolder()
        val workspace=MaterialTheme.colorScheme.surfaceContainer.toArgb()
        var finger by rememberSaveable { mutableStateOf(prefs.getBoolean("finger",false)) }
        var left by rememberSaveable { mutableStateOf(prefs.getBoolean("left",false)) }
        var settings by remember {mutableStateOf(false)}
        var titleDialog by remember {mutableStateOf<String?>(null)}
        var title by remember {mutableStateOf("")}
        var confirm by remember {mutableStateOf<(() -> Unit)?>(null)}
        var tool by rememberSaveable {mutableStateOf(Tool.PEN)}
        var colorIndex by rememberSaveable {mutableIntStateOf(0)}
        var width by rememberSaveable {mutableFloatStateOf(3f)}
        var showPages by rememberSaveable {mutableStateOf(true)}
        var inkOptions by remember {mutableStateOf(false)}
        var canvas by remember {mutableStateOf<NotebookCanvasView?>(null)}
        DisposableEffect(model,state.notebookId,canvas) {
            model.attachPdfFrames {generation,frames->canvas?.setPdfFrames(generation,frames)}
            onDispose {model.attachPdfFrames(null)}
        }
        var targetPage by rememberSaveable {mutableStateOf<String?>(null)}
        var targetNotebook by rememberSaveable {mutableStateOf<String?>(null)}
        var selectedElements by remember(state.pageId) {mutableStateOf<List<PageElement>>(emptyList())}
        var textDialog by remember {mutableStateOf(false)}
        var textValue by remember {mutableStateOf("")}
        var textSize by remember {mutableFloatStateOf(28f)}
        var editingText by remember {mutableStateOf<PageElement?>(null)}
        var wholeEraser by rememberSaveable {mutableStateOf(false)}
        var eraserSize by rememberSaveable {mutableFloatStateOf(16f)}
        var pdfDestination by rememberSaveable {mutableStateOf<String?>(null)}
        val pdfImport=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {uris->if(uris.isNotEmpty()) model.importPdfs(uris,pdfDestination)}
        val pdfExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) {uri->if(uri!=null) model.exportPdf(uri)}
        val imageImport=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri->if(uri!=null) model.addImage(uri,targetPage,targetNotebook)}
        val backup=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {uri->if(uri!=null) model.export(uri)}
        val recovery=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {uri->if(uri!=null) model.recoveryExport(uri)}
        val restore=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri->if(uri!=null) model.import(uri)}
        BackHandler(enabled=state.notebookId!=null) {model.home()}
        Surface(modifier=Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                if(state.notebookId==null) {
                    Box(Modifier.weight(1f)) {
                        libraryState.SaveableStateProvider("library") {
                            LibraryScreen(state,model,
                                onNew={title="";titleDialog="create"},
                                onImport={restore.launch(arrayOf("application/zip","application/octet-stream","*/*"))},
                                onPdf={pdfDestination=state.folderId;pdfImport.launch(arrayOf("application/pdf"))},onSettings={settings=true})
                        }
                        if(state.busy) OperationProgress(state,model,Modifier.align(Alignment.BottomCenter))
                    }
                } else {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val compact=maxWidth<600.dp
                    var more by remember {mutableStateOf(false)}
                    val renameAction={title=state.notebooks.firstOrNull {it.id==state.notebookId}?.title ?: "";titleDialog="rename"}
                    Row(Modifier.fillMaxWidth().heightIn(min=64.dp).padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically) {
                        ActionIcon(Icons.AutoMirrored.Filled.ArrowBack,R.string.library,state.canNavigate) {model.home()}
                        Column(Modifier.weight(1f).padding(horizontal=8.dp)) {
                            Text(state.notebooks.firstOrNull {it.id==state.notebookId}?.title ?: "",style=MaterialTheme.typography.titleMedium,maxLines=1)
                            Text(stringResource(if(state.error) R.string.save_error else if(state.busy) R.string.loading else if(state.pending>0) R.string.saving else R.string.saved),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        if(compact) Box {
                            ActionIcon(Icons.Default.MoreVert,R.string.more_actions) {more=true}
                            DropdownMenu(expanded=more,onDismissRequest={more=false}) {
                                DropdownMenuItem(text={Text(stringResource(R.string.rename))},enabled=state.canNavigate,onClick={more=false;renameAction()})
                                DropdownMenuItem(text={Text(stringResource(R.string.export_backup))},enabled=state.canNavigate,onClick={more=false;backup.launch("notebook.paper")})
                                DropdownMenuItem(text={Text(stringResource(R.string.export_pdf))},enabled=state.canNavigate,onClick={more=false;pdfExport.launch("annotated.pdf")})
                                DropdownMenuItem(text={Text(stringResource(R.string.settings))},onClick={more=false;settings=true})
                            }
                        } else {
                            ActionIcon(Icons.Default.Edit,R.string.rename,state.canNavigate,renameAction)
                            ActionIcon(Icons.Default.SaveAlt,R.string.export_backup,state.canNavigate) {backup.launch("notebook.paper")}
                            ActionIcon(Icons.Default.PictureAsPdf,R.string.export_pdf,state.canNavigate) {pdfExport.launch("annotated.pdf")}
                            ActionIcon(Icons.Default.Settings,R.string.settings,true) {settings=true}
                        }
                    }
                    }
                    Row(Modifier.fillMaxWidth().height(60.dp).background(MaterialTheme.colorScheme.surfaceContainerLow).horizontalScroll(rememberScrollState()).padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                        ActionIcon(Icons.Default.Menu,R.string.show_pages) {showPages=!showPages}
                        ToolButton(Icons.Default.Edit,R.string.pen,tool==Tool.PEN,state.canDraw) {tool=Tool.PEN}
                        ToolButton(Icons.Default.Brush,R.string.highlighter,tool==Tool.HIGHLIGHTER,state.canDraw) {tool=Tool.HIGHLIGHTER}
                        ToolButton(Icons.Default.CleaningServices,R.string.partial_eraser,tool==Tool.ERASER,state.canDraw) {tool=Tool.ERASER}
                        ToolButton(Icons.Default.Gesture,R.string.lasso,tool==Tool.LASSO,state.canDraw) {tool=Tool.LASSO}
                        VerticalDivider(Modifier.height(28.dp).padding(horizontal=8.dp))
                        ActionIcon(Icons.Default.Image,R.string.insert_image,state.canNavigate) {targetPage=state.pageId;targetNotebook=state.notebookId;imageImport.launch(arrayOf("image/jpeg","image/png"))}
                        ActionIcon(Icons.Default.TextFields,R.string.insert_text,state.canDraw) {targetPage=state.pageId;targetNotebook=state.notebookId;editingText=null;textValue="";textSize=28f;textDialog=true}
                        if(tool==Tool.LASSO) {
                            ActionIcon(Icons.Default.DeleteOutline,R.string.delete_selection,state.canDraw) {canvas?.deleteSelection()}
                            if(selectedElements.size==1 && selectedElements[0].kind==ElementKind.TEXT) ActionIcon(Icons.Default.EditNote,R.string.edit_text,state.canDraw) {targetPage=state.pageId;targetNotebook=state.notebookId;editingText=selectedElements[0];textValue=selectedElements[0].text;textSize=selectedElements[0].fontSize;textDialog=true}
                        }
                        VerticalDivider(Modifier.height(28.dp).padding(horizontal=4.dp))
                        ActionIcon(Icons.AutoMirrored.Filled.Undo,R.string.undo,state.canDraw&&state.canUndo) {model.undo()}
                        ActionIcon(Icons.AutoMirrored.Filled.Redo,R.string.redo,state.canDraw&&state.canRedo) {model.redo()}
                        ActionIcon(Icons.Default.FitScreen,R.string.fit_page) {canvas?.fitPage()}
                        VerticalDivider(Modifier.height(28.dp).padding(horizontal=8.dp))
                        Box {
                            TextButton(onClick={inkOptions=true},modifier=Modifier.height(48.dp)) {
                                Box(Modifier.size(20.dp).background(Color(listOf(0xFF232F42,0xFF2459B8,0xFFB53B41,0xFF28785D,0xFFE1AD26)[colorIndex]),RoundedCornerShape(50)))
                                Spacer(Modifier.width(10.dp));Text("${width.toInt()} · "+stringResource(R.string.width));Icon(Icons.Default.ExpandMore,null)
                            }
                            DropdownMenu(expanded=inkOptions,onDismissRequest={inkOptions=false}) {
                                Column(Modifier.width(280.dp).padding(12.dp)) {
                                    Row {listOf(0xFF232F42,0xFF2459B8,0xFFB53B41,0xFF28785D,0xFFE1AD26).forEachIndexed {index,value ->
                                        val label=stringResource(R.string.color,index+1)
                                        Box(Modifier.size(48.dp).selectableWithSemantics(colorIndex==index,label) {colorIndex=index},contentAlignment=Alignment.Center) {
                                            Box(Modifier.size(if(colorIndex==index) 27.dp else 21.dp).border(if(colorIndex==index) 3.dp else 1.dp,MaterialTheme.colorScheme.outline,RoundedCornerShape(50)).background(Color(value),RoundedCornerShape(50)))
                                        }
                                    }}
                                    Text(stringResource(R.string.width),style=MaterialTheme.typography.labelMedium)
                                    Slider(value=width,onValueChange={width=it},valueRange=1f..12f,modifier=Modifier.semantics {contentDescription=context.getString(R.string.width)})
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                    BoxWithConstraints(Modifier.weight(1f)) {
                        val expanded=maxWidth>=700.dp
                        val sidebar: @Composable ()->Unit = {
                            if(showPages) PageList(state,model,if(expanded) Modifier.width(166.dp).fillMaxHeight() else Modifier.width(120.dp).fillMaxHeight())
                        }
                        Row(Modifier.fillMaxSize()) {
                            if(expanded && !left) sidebar()
                            key(state.notebookId) {
                                AndroidView(factory={ctx->NotebookCanvasView(ctx).also {canvas=it}},modifier=Modifier.weight(1f).fillMaxHeight().clipToBounds(),update={view->
                                    canvas=view
                                    view.onEdit=model::editPage;view.onActivePage=model::activatePage
                                    view.onVisiblePages=model::visiblePages;view.onRetryPage=model::retryPage
                                    view.onPdfViewport=model::pdfViewport;view.workspaceColor=workspace
                                    view.canEditPage=model::canDrawOn;view.onSelection={selectedElements=it}
                                    view.bind(state.documentGeneration,state.pages,state.scenes,state.pageId,state.navigationSequence,
                                        NotebookCanvasView.Options(tool,listOf(0xFF232F42,0xFF2459B8,0xFFB53B41,0xFF28785D,0xFFE1AD26)[colorIndex].toInt(),
                                            if(tool==Tool.HIGHLIGHTER) width*6 else width,finger,eraserSize,wholeEraser,!state.busy && !state.error && state.pending<64))
                                })
                            }
                            if(expanded && left) sidebar()
                        }
                        if(!expanded && showPages) {
                            Surface(Modifier.align(if(left) Alignment.CenterEnd else Alignment.CenterStart).width(144.dp).fillMaxHeight(),shadowElevation=8.dp) {
                                PageList(state,model,Modifier.fillMaxSize())
                            }
                        }
                        if(state.error) Surface(Modifier.align(Alignment.TopCenter).fillMaxWidth(),color=MaterialTheme.colorScheme.errorContainer) {
                            Column(Modifier.padding(12.dp)) {
                                Text(stringResource(R.string.save_error))
                                Row {TextButton(onClick=model::retry) {Text(stringResource(R.string.retry))};TextButton(onClick={recovery.launch("recovery.paper")}) {Text(stringResource(R.string.recovery_copy))}}
                            }
                        }
                        if(state.busy) OperationProgress(state,model,Modifier.align(Alignment.BottomCenter))
                    }
                }
            }
        }
        if(settings) {
            var langMenu by remember {mutableStateOf(false)}
            val savedLang=prefs.getString("language","system") ?: "system"
            val langLabel = when(savedLang) {"zh"->stringResource(R.string.language_chinese);"en"->stringResource(R.string.language_english);else->stringResource(R.string.language_english)}
            AlertDialog(onDismissRequest={settings=false},title={Text(stringResource(R.string.settings))},text={
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingSwitch(R.string.finger_writing,finger) {finger=it;prefs.edit().putBoolean("finger",it).apply()}
                    Text(stringResource(R.string.finger_hint),style=MaterialTheme.typography.bodySmall)
                    SettingSwitch(R.string.left_hand,left) {left=it;prefs.edit().putBoolean("left",it).apply()}
                    SettingSwitch(R.string.whole_eraser,wholeEraser) {wholeEraser=it}
                    Text(stringResource(R.string.eraser_size));Slider(eraserSize,{eraserSize=it},valueRange=4f..60f)
                    HorizontalDivider(Modifier.padding(vertical=8.dp))
                    Text(stringResource(R.string.language),style=MaterialTheme.typography.titleSmall)
                    Box {
                        OutlinedButton(onClick={langMenu=true},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) {
                            Text(langLabel,Modifier.weight(1f));Icon(Icons.Default.ArrowDropDown,null)
                        }
                        DropdownMenu(expanded=langMenu,onDismissRequest={langMenu=false}) {
                            listOf("en" to R.string.language_english,"zh" to R.string.language_chinese).forEach { (value,label) ->
                                DropdownMenuItem(text={Text(stringResource(label))},onClick={
                                    prefs.edit().putString("language",value).apply();langMenu=false;settings=false;(context as? android.app.Activity)?.recreate()
                                },modifier=Modifier.heightIn(min=48.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp));Text(stringResource(R.string.options_notice),style=MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.pdf_export_hint),style=MaterialTheme.typography.bodySmall)
                }
            },confirmButton={TextButton(onClick={settings=false}) {Text(stringResource(R.string.done))}})
        }
        if(titleDialog=="create") NewNotebookDialog(onDismiss={titleDialog=null},onCreate={name,paper->model.create(name,paper);titleDialog=null})
        if(titleDialog!=null && titleDialog!="create") AlertDialog(onDismissRequest={titleDialog=null},title={Text(stringResource(if(titleDialog=="create") R.string.new_notebook else R.string.rename))},text={
            OutlinedTextField(value=title,onValueChange={if(it.length<=200) title=it},label={Text(stringResource(R.string.notebook_title))},singleLine=true)
        },confirmButton={TextButton(enabled=title.trim().isNotEmpty(),onClick={if(titleDialog=="create") model.create(title) else model.rename(title);titleDialog=null}) {Text(stringResource(R.string.done))}},dismissButton={TextButton(onClick={titleDialog=null}) {Text(stringResource(R.string.cancel))}})
        if(confirm!=null) AlertDialog(onDismissRequest={confirm=null},text={Text(stringResource(R.string.confirm_trash))},confirmButton={TextButton(onClick={confirm?.invoke();confirm=null}) {Text(stringResource(R.string.move_trash))}},dismissButton={TextButton(onClick={confirm=null}) {Text(stringResource(R.string.cancel))}})
        if(textDialog) AlertDialog(onDismissRequest={textDialog=false},title={Text(stringResource(R.string.insert_text))},text={Column {
            OutlinedTextField(textValue,{if(it.length<=20_000) textValue=it},label={Text(stringResource(R.string.text_content))},modifier=Modifier.heightIn(max=240.dp))
            Text(stringResource(R.string.font_size));Slider(textSize,{textSize=it},valueRange=12f..80f)
        }},confirmButton={TextButton(onClick={model.setText(textValue,editingText,size=textSize,targetPageId=targetPage,targetNotebookId=targetNotebook);textDialog=false;canvas?.clearSelection()}) {Text(stringResource(R.string.done))}},dismissButton={TextButton(onClick={textDialog=false}) {Text(stringResource(R.string.cancel))}})
        state.message?.let {message->
            val id=when(message) {"backup_ok"->R.string.backup_ok;"import_ok"->R.string.import_ok;else->R.string.operation_failed}
            AlertDialog(onDismissRequest=model::dismissMessage,text={Text(if(message in setOf("backup_ok","import_ok","operation_failed")) stringResource(id) else message,modifier=Modifier.verticalScroll(rememberScrollState()))},confirmButton={TextButton(onClick=model::dismissMessage) {Text(stringResource(R.string.done))}})
        }
    }
}

@Composable
private fun OperationProgress(state:EditorState,model:EditorViewModel,modifier:Modifier=Modifier) {
    Surface(modifier.fillMaxWidth(),tonalElevation=4.dp) {
        Column {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(state.progress ?: stringResource(R.string.loading),Modifier.weight(1f).padding(8.dp),maxLines=1,overflow=TextOverflow.Ellipsis)
                TextButton(onClick=model::cancelOperation) {Text(stringResource(R.string.cancel))}
            }
        }
    }
}

@Composable
private fun PageList(state: EditorState,model: EditorViewModel,modifier: Modifier) {
    var paperMenu by remember {mutableStateOf(false)}
    val live=remember(state.pages) {state.pages.filterNot {it.trashed}}
    val numbers=remember(live) {live.mapIndexed {index,page->page.id to index+1}.toMap()}
    Column(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow).padding(8.dp)) {
        Text(stringResource(R.string.pages),style=MaterialTheme.typography.titleSmall,modifier=Modifier.padding(8.dp))
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            items(live,key={it.id}) {page->
                val index=numbers.getValue(page.id)
                val previewFlow=remember(page.notebookId,page.id) {model.preview(page.notebookId,page.id,96,136)}
                val preview by previewFlow.collectAsState(initial=PreviewState())
                val selected=page.id==state.pageId
                val label=stringResource(R.string.page_number,index)
                Surface(onClick={model.selectPage(page.id)},enabled=!state.busy,shape=RoundedCornerShape(12.dp),
                    color=if(selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    border=if(selected) BorderStroke(2.dp,MaterialTheme.colorScheme.primary) else null,
                    modifier=Modifier.fillMaxWidth().semantics {contentDescription=label;this.selected=selected}) {
                    Column(Modifier.padding(10.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        Box(Modifier.width(88.dp).aspectRatio(1000f/1414f).background(Color(0xFFFFFEF9)).border(1.dp,MaterialTheme.colorScheme.outlineVariant),contentAlignment=Alignment.Center) {
                            preview.bitmap?.let {Image(it.asImageBitmap(),null,Modifier.fillMaxSize(),contentScale=ContentScale.Fit)}
                                ?: Icon(Icons.Default.Description,null,tint=MaterialTheme.colorScheme.outline)
                        }
                        Text(label,Modifier.padding(top=8.dp),style=MaterialTheme.typography.labelMedium)
                    }
                }
            }
            if(state.pages.any {it.trashed}) {
                item {Text(stringResource(R.string.deleted_pages),style=MaterialTheme.typography.labelSmall)}
                items(state.pages.filter {it.trashed},key={it.id}) {page->TextButton(onClick={model.trashPage(page.id,false)},enabled=state.canNavigate) {Text(stringResource(R.string.restore)+" "+(page.position+1))}}
            }
        }
        ActionIcon(Icons.Default.Add,R.string.add_page,state.canNavigate) {model.addPage()}
        Box {
            TextButton(onClick={paperMenu=true},enabled=state.canNavigate) {Text(stringResource(R.string.paper))}
            DropdownMenu(expanded=paperMenu,onDismissRequest={paperMenu=false}) {
                Paper.entries.forEach {paper->DropdownMenuItem(text={Text(stringResource(when(paper) {Paper.BLANK->R.string.blank;Paper.RULED->R.string.ruled;Paper.GRID->R.string.grid}))},onClick={model.setPaper(paper);paperMenu=false})}
            }
        }
        ActionIcon(Icons.Default.DeleteOutline,R.string.delete_page,state.canNavigate&&state.pages.count {!it.trashed}>1) {state.pageId?.let {model.trashPage(it,true)}}
    }
}

@Composable private fun ActionIcon(icon: ImageVector,label: Int,enabled: Boolean=true,action:()->Unit) {
    IconButton(onClick=action,enabled=enabled,modifier=Modifier.size(48.dp)) {Icon(icon,stringResource(label))}
}
@Composable private fun ToolButton(icon: ImageVector,label: Int,selected: Boolean,enabled: Boolean,action:()->Unit) {
    FilledIconToggleButton(checked=selected,onCheckedChange={action()},enabled=enabled,modifier=Modifier.size(48.dp)) {Icon(icon,stringResource(label))}
}
@Composable private fun SettingSwitch(label: Int,value: Boolean,onChange:(Boolean)->Unit) {
    val description=stringResource(label)
    Row(Modifier.fillMaxWidth().heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(description,Modifier.weight(1f))
        Switch(value,onCheckedChange=onChange,modifier=Modifier.semantics {contentDescription=description})
    }
}
private fun Modifier.selectableWithSemantics(selected: Boolean,label: String,onClick:()->Unit): Modifier = this
    .clickable(onClick=onClick).semantics {contentDescription=label;this.selected=selected;role=Role.RadioButton}
