package org.papernative.notes

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.document.StrokeEdit
import org.papernative.model.*
import org.papernative.notes.data.AttachmentStore
import org.papernative.notes.data.NoteRepository
import org.papernative.notes.data.NotesDatabase
import org.papernative.notes.pdf.PdfService
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class UpgradeTest {
    @Test fun schemaOneDatabaseMigratesAndReopensWithoutChangingLegacyContent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "UpgradeTest-v1-${newId()}.db"
        val file = context.getDatabasePath(name)
        val notebook = Notebook("legacy-book", "Original notebook", 123456789L)
        val page = NotePage("legacy-page", notebook.id, 0, Paper.GRID, revision = 7L)
        val stroke = Stroke(id = "legacy-stroke", tool = Tool.PEN, color = Color.BLACK,
            width = 3.5f, points = listOf(
                InkPoint(100f, 200f, 0.25f, 11L, 0.1f, -0.2f),
                InkPoint(350f, 450f, 0.875f, 22L, 0.3f, 0.4f)), paintOrder = 99L)
        val payload = pns1(stroke)
        var db: NotesDatabase? = null
        try {
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
            SQLiteDatabase.openOrCreateDatabase(file, null).use { legacy ->
                legacy.setForeignKeyConstraintsEnabled(true)
                legacy.beginTransaction()
                try {
                    // Exact table/index/setup SQL from app/schemas/
                    // org.papernative.notes.data.NotesDatabase/1.json, with TABLE_NAME substituted.
                    schemaOneSql.forEach { legacy.execSQL(it) }
                    legacy.execSQL("INSERT INTO notebooks (id,title,updatedAt,trashed) VALUES (?,?,?,?)",
                        arrayOf<Any>(notebook.id, notebook.title, notebook.updatedAt, 0))
                    legacy.execSQL("INSERT INTO pages (id,notebookId,position,paper,revision,trashed) VALUES (?,?,?,?,?,?)",
                        arrayOf<Any>(page.id, notebook.id, page.position, page.paper.name, page.revision, 0))
                    legacy.execSQL("INSERT INTO strokes (id,pageId,paintOrder,payload) VALUES (?,?,?,?)",
                        arrayOf<Any>(stroke.id, page.id, stroke.paintOrder, payload))
                    legacy.execSQL("INSERT INTO commands (id,pageId,revision) VALUES (?,?,?)",
                        arrayOf<Any>("legacy-command", page.id, page.revision))
                    legacy.version = 1
                    legacy.setTransactionSuccessful()
                } finally { legacy.endTransaction() }
                assertEquals(1, legacy.version)
                legacy.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("121dda924fe1294df53522d738f90b0a", it.getString(0))
                }
            }
            val expected = ArchivedNotebook(notebook, listOf(ArchivedPage(page, listOf(stroke))))
            repeat(2) {
                // The first actual open must execute Room's migration AND schema validation;
                // the second open also checks the upgraded identity and durable contents.
                val opened = Room.databaseBuilder(context, NotesDatabase::class.java, name)
                    .addMigrations(NotesDatabase.MIGRATION_1_2, NotesDatabase.MIGRATION_2_3).build()
                db = opened
                val sqlite = opened.openHelper.writableDatabase
                assertEquals(3, sqlite.version)
                val repo = NoteRepository(opened)
                assertEquals(listOf(notebook), repo.notebooks.first())
                assertEquals(listOf(page), repo.pages(notebook.id))
                assertEquals(listOf(stroke), repo.strokes(page.id))
                assertTrue(repo.elements(page.id).isEmpty())
                assertTrue(repo.folders.first().isEmpty())
                assertEquals(expected, repo.snapshot(notebook.id))
                sqlite.query("SELECT payload FROM strokes WHERE id='legacy-stroke'").use {
                    assertTrue(it.moveToFirst()); assertArrayEquals(payload, it.getBlob(0))
                }
                sqlite.query("SELECT pageId,revision FROM commands WHERE id='legacy-command'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(page.id, it.getString(0)); assertEquals(7L, it.getLong(1))
                }
                sqlite.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                // A pre-upgrade command remains idempotent; it must not bump the revision,
                // update the notebook timestamp, or try inserting an existing stroke again.
                repo.apply(page.id, StrokeEdit(id = "legacy-command", added = listOf(stroke)))
                assertEquals(expected, repo.snapshot(notebook.id))
                opened.close()
                db = null
            }
        } finally {
            db?.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun schemaTwoUpgradePreservesBlobsCommandsAssetsAndFolderColorAcrossReopen() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="UpgradeTest-v2-${newId()}.db"
        val file=context.getDatabasePath(name)
        val stroke=Stroke(id="v2-stroke",tool=Tool.PEN,color=Color.BLACK,width=2f,
            points=listOf(InkPoint(20f,30f,1f,1)),paintOrder=4)
        val payload=pns1(stroke)
        try {
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
            SQLiteDatabase.openOrCreateDatabase(file,null).use {old->
                schemaOneSql.forEach {old.execSQL(it)}
                listOf(
                    "ALTER TABLE notebooks ADD COLUMN folderId TEXT",
                    "ALTER TABLE pages ADD COLUMN pdfAssetId TEXT",
                    "ALTER TABLE pages ADD COLUMN pdfPageIndex INTEGER NOT NULL DEFAULT 0",
                    "CREATE TABLE folders (id TEXT NOT NULL PRIMARY KEY,title TEXT NOT NULL,parentId TEXT,trashed INTEGER NOT NULL)",
                    "CREATE TABLE assets (id TEXT NOT NULL PRIMARY KEY,mime TEXT NOT NULL,bytes INTEGER NOT NULL,sha256 TEXT NOT NULL)",
                    "CREATE TABLE page_elements (id TEXT NOT NULL PRIMARY KEY,pageId TEXT NOT NULL,kind TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,width REAL NOT NULL,height REAL NOT NULL,paintOrder INTEGER NOT NULL,assetId TEXT,text TEXT NOT NULL,fontSize REAL NOT NULL,color INTEGER NOT NULL,FOREIGN KEY(pageId) REFERENCES pages(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
                    "CREATE INDEX index_page_elements_pageId ON page_elements(pageId)",
                    "INSERT INTO folders VALUES ('folder','Folder',NULL,0)",
                    "INSERT INTO notebooks VALUES ('book','Old PDF notebook',123,0,'folder')",
                    "INSERT INTO pages VALUES ('page','book',0,'GRID',8,0,'pdf',3)",
                    "INSERT INTO assets VALUES ('pdf','application/pdf',100,'pdf-sha')",
                    "INSERT INTO assets VALUES ('image','image/png',20,'image-sha')",
                    "INSERT INTO commands VALUES ('command','page',8)",
                    "INSERT INTO page_elements VALUES ('element','page','IMAGE',1,2,30,40,9,'image','',28,-1)",
                ).forEach {old.execSQL(it)}
                old.execSQL("INSERT INTO strokes VALUES (?,?,?,?)",arrayOf<Any>(stroke.id,"page",stroke.paintOrder,payload))
                old.version=2
            }
            repeat(2) {round->
                val db=Room.databaseBuilder(context,NotesDatabase::class.java,name)
                    .addMigrations(NotesDatabase.MIGRATION_1_2,NotesDatabase.MIGRATION_2_3).build()
                try {
                    val repo=NoteRepository(db)
                    assertEquals(3,db.openHelper.writableDatabase.version)
                    assertEquals(if(round==0) "ink" else "teal",repo.folders.first().single().colorKey)
                    val snapshot=repo.snapshot("book")
                    assertEquals("folder",snapshot.notebook.folderId)
                    assertEquals(8L,snapshot.pages.single().page.revision)
                    assertEquals("pdf",snapshot.pages.single().page.pdfAssetId)
                    assertEquals(3,snapshot.pages.single().page.pdfPageIndex)
                    assertEquals(listOf(stroke),snapshot.pages.single().strokes)
                    assertEquals("image",snapshot.pages.single().elements.single().assetId)
                    assertEquals(setOf("pdf","image"),snapshot.assets.map {it.id}.toSet())
                    db.openHelper.writableDatabase.query("SELECT payload FROM strokes WHERE id='v2-stroke'").use {
                        assertTrue(it.moveToFirst());assertArrayEquals(payload,it.getBlob(0))
                    }
                    assertEquals(1,db.notes().commandExists("command"))
                    repo.apply("page",StrokeEdit(id="command",added=listOf(stroke)))
                    assertEquals(snapshot,repo.snapshot("book"))
                    repo.setFolderColor("folder","teal")
                    expectIllegalArgument {repo.setFolderColor("folder","not-a-palette-key")}
                    db.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use {assertFalse(it.moveToFirst())}
                } finally {db.close()}
            }
        } finally {context.deleteDatabase(name)}
    }

    @Test fun folderCyclesMovesTrashAndRestorePreserveNotebookContents() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        try {
            val repo = NoteRepository(db)
            val root = repo.createFolder("Root", null)
            val middle = repo.createFolder("Middle", root)
            val leaf = repo.createFolder("Leaf", middle)
            val book = repo.create("Folder content", middle)
            val first = repo.pages(book).single()
            val second = repo.addPage(book, Paper.GRID)
            val stroke = Stroke(tool = Tool.PEN, color = Color.BLACK, width = 4f,
                points = listOf(InkPoint(100f, 100f, 1f, 1), InkPoint(400f, 100f, 0.5f, 2)),
                paintOrder = 1L)
            val text = PageElement(kind = ElementKind.TEXT, x = 100f, y = 200f,
                width = 300f, height = 100f, text = "Keep this text", paintOrder = 2L)
            repo.apply(first.id, StrokeEdit(added = listOf(stroke), addedElements = listOf(text)))
            repo.apply(second.id, StrokeEdit(added = listOf(stroke.copy(id = newId(), groupId = newId()))))
            val original = repo.snapshot(book)
            val originalFolders = repo.folders.first().associateBy { it.id }

            expectIllegalArgument { repo.moveFolder(root, leaf) }
            expectIllegalArgument { repo.moveFolder(middle, middle) }
            assertEquals(originalFolders, repo.folders.first().associateBy { it.id })
            assertEquals(original, repo.snapshot(book))

            repo.moveNotebook(book, leaf)
            assertEquals(original.copy(notebook = original.notebook.copy(folderId = leaf)), repo.snapshot(book))
            repo.moveNotebook(book, middle)
            repo.moveFolder(leaf, root)
            assertEquals(root, repo.folders.first().single { it.id == leaf }.parentId)
            repo.moveFolder(leaf, middle)

            // Trashing a folder reparents its direct books and child folders; it does not
            // trash or delete their pages, strokes, elements, or revision metadata.
            repo.trashFolder(middle, true)
            var folders = repo.folders.first().associateBy { it.id }
            assertTrue(folders.getValue(middle).trashed)
            assertFalse(folders.getValue(leaf).trashed)
            assertEquals(root, folders.getValue(leaf).parentId)
            assertEquals(original.copy(notebook = original.notebook.copy(folderId = root)), repo.snapshot(book))
            expectIllegalArgument { repo.moveNotebook(book, middle) }
            expectIllegalArgument { repo.moveFolder(leaf, middle) }
            assertEquals(original.copy(notebook = original.notebook.copy(folderId = root)), repo.snapshot(book))

            repo.trashFolder(middle, false)
            folders = repo.folders.first().associateBy { it.id }
            assertFalse(folders.getValue(middle).trashed)
            assertEquals(root, folders.getValue(middle).parentId)
            // Restoring the folder must not silently pull its former contents back in.
            assertEquals(root, folders.getValue(leaf).parentId)
            repo.moveNotebook(book, middle)
            assertEquals(original, repo.snapshot(book))
            repo.trashNotebook(book, true)
            assertEquals(original.copy(notebook = original.notebook.copy(trashed = true)), repo.snapshot(book))
            repo.trashNotebook(book, false)
            assertEquals(original, repo.snapshot(book))

            repo.trashFolder(root, true)
            assertNull(repo.folders.first().single { it.id == middle }.parentId)
            assertNull(repo.folders.first().single { it.id == leaf }.parentId)
            assertEquals(original, repo.snapshot(book))
            repo.moveNotebook(book, null)
            assertEquals(original.copy(notebook = original.notebook.copy(folderId = null)), repo.snapshot(book))
        } finally { db.close() }
    }

    @Test fun generatedPdfPublishesMapsBothPagesAndExportsFlattenedContent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = AttachmentStore(context)
        val service = PdfService(context, store)
        val assets = mutableListOf<Asset>()
        val db = Room.inMemoryDatabaseBuilder(context, NotesDatabase::class.java).build()
        val exported = File(context.cacheDir, "UpgradeTest-export-${newId()}.pdf")
        try {
            val source = generatedPdf()
            val asset = ByteArrayInputStream(source).use { store.publish(it, "application/pdf") }
                .also { assets.add(it) }
            assertEquals(source.size.toLong(), asset.bytes)
            assertArrayEquals(source, store.file(asset.id).readBytes())
            assertEquals(2, service.pageCount(asset))
            val repo = NoteRepository(db)
            val book = repo.createPdf("Two-page device fixture", null, asset, service.pageCount(asset))
            val pages = repo.pages(book)
            assertEquals(listOf(0, 1), pages.map { it.position })
            assertEquals(listOf(0, 1), pages.map { it.pdfPageIndex })
            assertTrue(pages.all { it.pdfAssetId == asset.id && it.paper == Paper.BLANK })
            assertNull(service.render(pages[0].copy(pdfAssetId = null)))

            for (index in pages.indices) {
                val bitmap = requireNotNull(service.render(pages[index], 707))
                try {
                    assertEquals(500, bitmap.width); assertEquals(707, bitmap.height)
                    if (index == 0) {
                        // 200x400 portrait fits height: canonical x=146.5..853.5.
                        assertColor(bitmap, 500, 700, Color.RED)
                        assertColor(bitmap, 100, 700, Color.WHITE)
                        assertColor(bitmap, 900, 700, Color.WHITE)
                        assertColor(bitmap, 220, 140, Color.MAGENTA)
                    } else {
                        // 400x200 landscape fits width: canonical y=457..957.
                        assertColor(bitmap, 500, 700, Color.BLUE)
                        assertColor(bitmap, 500, 200, Color.WHITE)
                        assertColor(bitmap, 500, 1200, Color.WHITE)
                        assertColor(bitmap, 100, 507, Color.GREEN)
                    }
                } finally { bitmap.recycle() }
            }

            val imageBytes = ByteArrayOutputStream().use { output ->
                val bitmap = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.YELLOW)
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                } finally { bitmap.recycle() }
            }
            val image = ByteArrayInputStream(imageBytes).use { store.publish(it, "image/png") }
                .also { assets.add(it) }
            repo.registerAsset(image)
            val decoded = service.image(image.id)
            try { assertEquals(Color.YELLOW, decoded.getPixel(8, 4)) } finally { decoded.recycle() }
            val ink = Stroke(tool = Tool.PEN, color = Color.BLACK, width = 20f,
                points = listOf(InkPoint(400f, 700f, 1f, 1), InkPoint(550f, 700f, 1f, 2)), paintOrder = 1L)
            val imageElement = PageElement(kind = ElementKind.IMAGE, x = 600f, y = 600f,
                width = 100f, height = 80f, assetId = image.id, paintOrder = 2L)
            val text = PageElement(kind = ElementKind.TEXT, x = 100f, y = 1100f,
                width = 500f, height = 100f, text = "Exported text", fontSize = 40f,
                color = Color.BLACK, paintOrder = 3L)
            repo.apply(pages[0].id, StrokeEdit(added = listOf(ink), addedElements = listOf(imageElement, text)))
            val snapshot = repo.snapshot(book)
            assertEquals(assets.toSet(), snapshot.assets.toSet())
            val progress = mutableListOf<Pair<Int, Int>>()
            exported.outputStream().use { output -> service.export(snapshot, output) { page, total -> progress.add(page to total) } }
            assertEquals(listOf(1 to 2, 2 to 2), progress)
            assertTrue(exported.length() > 0L)
            ParcelFileDescriptor.open(exported, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    assertEquals(2, renderer.pageCount)
                    repeat(2) { index ->
                        renderer.openPage(index).use { pdf ->
                            assertEquals(1000, pdf.width); assertEquals(1414, pdf.height)
                            val bitmap = Bitmap.createBitmap(pdf.width, pdf.height, Bitmap.Config.ARGB_8888)
                            try {
                                bitmap.eraseColor(Color.WHITE)
                                pdf.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                if (index == 0) {
                                    assertColor(bitmap, 500, 700, Color.BLACK)
                                    assertColor(bitmap, 650, 640, Color.YELLOW)
                                    assertColor(bitmap, 500, 900, Color.RED)
                                    assertColor(bitmap, 100, 700, Color.WHITE)
                                    assertColor(bitmap, 220, 140, Color.MAGENTA)
                                    var blackPixels = 0
                                    for (y in 1100 until 1200) for (x in 100 until 600) {
                                        val color = bitmap.getPixel(x, y)
                                        if (Color.red(color) < 60 && Color.green(color) < 60 && Color.blue(color) < 60) blackPixels++
                                    }
                                    assertTrue("Flattened PDF must contain text glyphs", blackPixels > 100)
                                } else {
                                    assertColor(bitmap, 500, 700, Color.BLUE)
                                    assertColor(bitmap, 650, 640, Color.BLUE)
                                    assertColor(bitmap, 500, 200, Color.WHITE)
                                    assertColor(bitmap, 100, 507, Color.GREEN)
                                }
                            } finally { bitmap.recycle() }
                        }
                    }
                }
            }
            // Export flattens a copy; editable PDF references and overlays must be unchanged.
            assertEquals(snapshot, repo.snapshot(book))
        } finally {
            db.close()
            exported.delete()
            assets.forEach { store.deleteUnreferenced(it) }
        }
    }

    private fun generatedPdf(): ByteArray = ByteArrayOutputStream().use { output ->
        val document=PdfDocument()
        try {
            repeat(2) { index ->
                val width = if (index == 0) 200 else 400
                val height = if (index == 0) 400 else 200
                val page = document.startPage(PdfDocument.PageInfo.Builder(width, height, index + 1).create())
                page.canvas.drawColor(if (index == 0) Color.RED else Color.BLUE)
                val marker = Paint().apply { color = if (index == 0) Color.MAGENTA else Color.GREEN }
                page.canvas.drawRect(0f, 0f, width * 0.2f, height * 0.2f, marker)
                document.finishPage(page)
            }
            document.writeTo(output)
        } finally {document.close()}
        output.toByteArray()
    }

    private fun assertColor(bitmap: Bitmap, pageX: Int, pageY: Int, expected: Int) {
        val x = (pageX * bitmap.width / PAGE_WIDTH).toInt()
        val y = (pageY * bitmap.height / PAGE_HEIGHT).toInt()
        val actual = bitmap.getPixel(x, y)
        // Ignore tiny channel rounding from PDF rasterization, not geometry or wrong pages.
        assertTrue("Expected color $expected at page ($pageX,$pageY), got $actual",
            kotlin.math.abs(Color.red(expected) - Color.red(actual)) <= 3 &&
                kotlin.math.abs(Color.green(expected) - Color.green(actual)) <= 3 &&
                kotlin.math.abs(Color.blue(expected) - Color.blue(actual)) <= 3 &&
                Color.alpha(actual) == 255)
    }

    private suspend fun expectIllegalArgument(block: suspend () -> Unit) {
        try { block(); fail("Expected folder guard to reject operation") } catch (_: IllegalArgumentException) { }
    }

    // Independently encode the old PNS1 format; current StrokeCodec.encode writes PNS2.
    private fun pns1(stroke: Stroke): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(0x504E5331)
            output.writeUTF(stroke.id); output.writeUTF(stroke.tool.name)
            output.writeInt(stroke.color); output.writeFloat(stroke.width); output.writeLong(stroke.paintOrder)
            output.writeInt(stroke.points.size)
            stroke.points.forEach { point ->
                output.writeFloat(point.x); output.writeFloat(point.y); output.writeFloat(point.pressure)
                output.writeLong(point.timeMillis); output.writeFloat(point.tilt); output.writeFloat(point.orientation)
            }
        }
        bytes.toByteArray()
    }

    private val schemaOneSql = listOf(
        "CREATE TABLE IF NOT EXISTS `notebooks` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `trashed` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `pages` (`id` TEXT NOT NULL, `notebookId` TEXT NOT NULL, `position` INTEGER NOT NULL, `paper` TEXT NOT NULL, `revision` INTEGER NOT NULL, `trashed` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`notebookId`) REFERENCES `notebooks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE TABLE IF NOT EXISTS `strokes` (`id` TEXT NOT NULL, `pageId` TEXT NOT NULL, `paintOrder` INTEGER NOT NULL, `payload` BLOB NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`pageId`) REFERENCES `pages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE TABLE IF NOT EXISTS `commands` (`id` TEXT NOT NULL, `pageId` TEXT NOT NULL, `revision` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`pageId`) REFERENCES `pages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_pages_notebookId` ON `pages` (`notebookId`)",
        "CREATE INDEX IF NOT EXISTS `index_strokes_pageId` ON `strokes` (`pageId`)",
        "CREATE INDEX IF NOT EXISTS `index_commands_pageId` ON `commands` (`pageId`)",
        "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
        "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '121dda924fe1294df53522d738f90b0a')",
    )
}
