package org.papernative.notes

import android.app.Application
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.document.NotebookArchive
import org.papernative.document.StrokeEdit
import org.papernative.model.*
import org.papernative.notes.data.NoteRepository
import org.papernative.notes.data.NotesDatabase
import java.io.File
import java.io.IOException

/** Production ViewModel + paper-native.db tests. Only UUID-named fixtures are removed;
 * never clear the application's database or touch pre-existing notebooks. */
@RunWith(AndroidJUnit4::class)
class ContinuousSessionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private suspend fun awaitState(
        vm: EditorViewModel,
        predicate: (EditorState) -> Boolean,
    ): EditorState = withTimeout(30_000) { vm.state.first(predicate) }

    private suspend fun idle(vm: EditorViewModel) {
        val state = awaitState(vm) { !it.busy && (it.pending == 0 || it.error) }
        instrumentation.waitForIdleSync()
        assertFalse(state.message, state.error)
        assertEquals(0, state.pending)
    }

    /** Selection starts asynchronous loading without setting the structural busy flag. */
    private suspend fun ready(vm: EditorViewModel, pageId: String) {
        awaitState(vm) { state ->
            !state.busy && state.scenes[pageId]?.let {
                (it.ready && !it.loading) || it.loadError != null
            } == true
        }
        val scene = requireNotNull(vm.state.value.scenes[pageId])
        assertNull(scene.loadError)
        assertTrue(scene.ready)
        assertFalse(scene.loading)
    }

    private fun stroke(x: Float) = Stroke(
        tool = Tool.PEN,
        color = 0xff235080.toInt(),
        width = 4f,
        points = listOf(InkPoint(x, 100f, 1f, 1), InkPoint(x + 20f, 120f, 1f, 2)),
    )

    private fun text(value: String) = PageElement(
        kind = ElementKind.TEXT, x = 100f, y = 150f, width = 650f, height = 200f,
        text = value,
    )

    private fun assertScene(vm: EditorViewModel, pageId: String, edit: StrokeEdit) {
        val scene = requireNotNull(vm.state.value.scenes[pageId])
        assertEquals(pageId, scene.pageId)
        assertEquals(edit.added, scene.strokes)
        assertEquals(edit.addedElements, scene.elements)
    }

    private suspend fun assertPersisted(
        fixture: Fixture,
        pageId: String,
        edit: StrokeEdit,
        revision: Long = 1L,
    ) {
        assertEquals(edit.added, fixture.repo.strokes(pageId))
        assertEquals(edit.addedElements, fixture.repo.elements(pageId))
        assertEquals(revision, requireNotNull(fixture.db.notes().page(pageId)).revision)
        assertEquals(1, fixture.db.notes().commandExists(edit.id))
    }

    private suspend fun reopen(vm: EditorViewModel, bookId: String) {
        val generation = vm.state.value.documentGeneration
        main {
            vm.home()
            assertNull(vm.state.value.notebookId)
            assertTrue(vm.state.value.scenes.isEmpty())
            vm.open(bookId)
            assertTrue(vm.state.value.busy)
            assertFalse(vm.state.value.canDraw)
        }
        idle(vm)
        assertEquals(bookId, vm.state.value.notebookId)
        assertTrue(vm.state.value.documentGeneration > generation)
        ready(vm, requireNotNull(vm.state.value.pageId))
    }

    @Test fun everyPaperPersistsOnFirstPageAndIsInheritedByAddedPageAfterHomeReopen() = runBlocking {
        val fixture = Fixture()
        try {
            val vm = fixture.start()
            for (paper in Paper.entries) {
                val bookId = fixture.create(paper)
                val firstId = requireNotNull(vm.state.value.pageId)
                assertEquals(paper, vm.state.value.pages.single().paper)
                assertEquals(paper, fixture.repo.pages(bookId).single().paper)

                main {
                    vm.addPage()
                    assertTrue(vm.state.value.busy)
                    assertFalse(vm.canDrawOn(firstId))
                }
                idle(vm)
                val secondId = requireNotNull(vm.state.value.pageId)
                assertNotEquals(firstId, secondId)
                assertEquals(listOf(paper, paper), fixture.repo.pages(bookId).map { it.paper })
                assertEquals(listOf(firstId, secondId), vm.state.value.pages.map { it.id })

                reopen(vm, bookId)
                assertEquals(firstId, vm.state.value.pageId)
                assertEquals(listOf(paper, paper), vm.state.value.pages.map { it.paper })
                main { vm.selectPage(secondId) }
                ready(vm, secondId)
                assertEquals(paper, vm.state.value.pages.single { it.id == secondId }.paper)
                main {
                    assertTrue(vm.canDrawOn(secondId))
                    vm.home()
                }
            }
        } finally {
            fixture.close()
        }
    }

    @Test fun delayedPageASaveDoesNotBlockActivatingSelectingOrEditingPageB() = runBlocking {
        val fixture = Fixture()
        try {
            val vm = fixture.start()
            val bookId = fixture.create(Paper.RULED)
            val pageA = requireNotNull(vm.state.value.pageId)
            main { vm.addPage() }
            idle(vm)
            val pageB = requireNotNull(vm.state.value.pageId)
            main {
                vm.selectPage(pageA)
                vm.visiblePages(listOf(pageA))
            }
            ready(vm, pageA)
            assertFalse(vm.state.value.scenes.containsKey(pageB))

            val entered = fixture.gate()
            val release = fixture.gate()
            val editA = StrokeEdit(added = listOf(stroke(100f)), addedElements = listOf(text("Page A")))
            val editB = StrokeEdit(added = listOf(stroke(400f)), addedElements = listOf(text("Page B")))
            val attempts = mutableListOf<Pair<String, String>>()
            main {
                vm.beforeSave = { pageId, edit ->
                    attempts += pageId to edit.id
                    if (edit.id == editA.id) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
                assertNotNull(vm.editPage(pageA, editA))
            }
            withTimeout(30_000) { entered.await() }
            assertEquals(1, vm.state.value.pending)
            assertTrue(fixture.repo.strokes(pageA).isEmpty())

            val navigation = vm.state.value.navigationSequence
            main { vm.activatePage(pageB) }
            ready(vm, pageB)
            assertEquals(pageB, vm.state.value.pageId)
            assertEquals(navigation, vm.state.value.navigationSequence)
            main {
                vm.selectPage(pageB)
                assertEquals(navigation + 1, vm.state.value.navigationSequence)
                assertFalse(vm.state.value.canNavigate)
                assertTrue(vm.canDrawOn(pageB))
                val receipt = requireNotNull(vm.editPage(pageB, editB))
                assertEquals(pageB, receipt.pageId)
                assertEquals(vm.state.value.documentGeneration, receipt.documentGeneration)
                // A is not the toolbar owner, but its dirty scene must remain pinned.
                vm.visiblePages(listOf(pageB))
                vm.home()
                assertEquals(bookId, vm.state.value.notebookId)
                // Retrying during an in-flight write must not start a second drain.
                vm.retry()
            }
            assertEquals(2, vm.state.value.pending)
            assertScene(vm, pageA, editA)
            assertScene(vm, pageB, editB)
            assertTrue(fixture.repo.strokes(pageB).isEmpty())
            main { assertEquals(listOf(pageA to editA.id), attempts); release.complete(Unit) }
            idle(vm)
            main { assertEquals(listOf(pageA to editA.id, pageB to editB.id), attempts) }
            assertPersisted(fixture, pageA, editA)
            assertPersisted(fixture, pageB, editB)

            reopen(vm, bookId)
            assertScene(vm, pageA, editA)
            main { vm.selectPage(pageB) }
            ready(vm, pageB)
            assertScene(vm, pageB, editB)
        } finally {
            fixture.close()
        }
    }

    @Test fun failedSaveBlocksEditsButAllowsSelectionAndRecoveryOfAllDirtyPagesThenIdempotentRetry() = runBlocking {
        val fixture = Fixture()
        try {
            val vm = fixture.start()
            val bookId = fixture.create(Paper.GRID)
            val pageA = requireNotNull(vm.state.value.pageId)
            main { vm.addPage() }
            idle(vm)
            val pageB = requireNotNull(vm.state.value.pageId)
            main { vm.selectPage(pageA); vm.visiblePages(listOf(pageA)) }
            ready(vm, pageA)

            val entered = fixture.gate()
            val fail = fixture.gate()
            val editA = StrokeEdit(added = listOf(stroke(150f)), addedElements = listOf(text("Unsaved A")))
            val editB = StrokeEdit(added = listOf(stroke(450f)), addedElements = listOf(text("Unsaved B")))
            val attempts = mutableListOf<Pair<String, String>>()
            var failSave = true
            main {
                vm.beforeSave = { pageId, edit ->
                    attempts += pageId to edit.id
                    if (failSave) {
                        entered.complete(Unit)
                        fail.await()
                        throw IOException("ContinuousSessionTest injected save failure")
                    }
                }
                assertNotNull(vm.editPage(pageA, editA))
            }
            withTimeout(30_000) { entered.await() }
            main { vm.activatePage(pageB) }
            ready(vm, pageB)
            main { assertNotNull(vm.editPage(pageB, editB)); fail.complete(Unit) }
            awaitState(vm) { it.error && it.pending == 2 }
            assertEquals(0, fixture.db.notes().commandExists(editA.id))
            assertEquals(0, fixture.db.notes().commandExists(editB.id))
            assertTrue(fixture.repo.strokes(pageA).isEmpty())
            assertTrue(fixture.repo.elements(pageA).isEmpty())
            assertTrue(fixture.repo.strokes(pageB).isEmpty())
            assertTrue(fixture.repo.elements(pageB).isEmpty())

            main {
                assertFalse(vm.state.value.canDraw)
                assertFalse(vm.canDrawOn(pageA))
                assertFalse(vm.canDrawOn(pageB))
                assertNull(vm.editPage(pageA, StrokeEdit(added = listOf(stroke(250f)))))
                assertNull(vm.editPage(pageB, StrokeEdit(addedElements = listOf(text("Rejected")))))
                val navigation = vm.state.value.navigationSequence
                vm.selectPage(pageA)
                assertEquals(pageA, vm.state.value.pageId)
                assertEquals(navigation + 1, vm.state.value.navigationSequence)
                vm.selectPage(pageB)
                vm.visiblePages(listOf(pageB))
                assertEquals(pageB, vm.state.value.pageId)
                assertEquals(navigation + 2, vm.state.value.navigationSequence)
            }
            ready(vm, pageB)
            assertEquals(2, vm.state.value.pending)
            assertScene(vm, pageA, editA)
            assertScene(vm, pageB, editB)

            val recovery = fixture.recoveryFile()
            main { vm.dismissMessage(); vm.recoveryExport(Uri.fromFile(recovery)) }
            awaitState(vm) { it.message == "backup_ok" }
            // recoveryExport does not drain pending saves or clear the error.
            assertTrue(vm.state.value.error)
            assertEquals(2, vm.state.value.pending)
            assertTrue(recovery.length() > 0)
            val archive = recovery.inputStream().use { NotebookArchive.read(it) }
            assertEquals(2, archive.pages.size)
            assertTrue(archive.assets.isEmpty())
            assertEquals(listOf(Paper.GRID, Paper.GRID), archive.pages.map { it.page.paper })
            // Archive.read intentionally remaps IDs. Position and complete payload identify the pages.
            for ((position, edit) in listOf(editA, editB).withIndex()) {
                val page = archive.pages.single { it.page.position == position }
                val savedStroke = page.strokes.single()
                val savedElement = page.elements.single()
                assertEquals(edit.added.single().copy(id = savedStroke.id, groupId = savedStroke.groupId), savedStroke)
                assertEquals(edit.addedElements.single().copy(id = savedElement.id), savedElement)
            }
            assertTrue(fixture.repo.strokes(pageA).isEmpty())
            assertTrue(fixture.repo.strokes(pageB).isEmpty())

            // backup_ok is published just before recoveryCaptured is reset in the same Main turn.
            // Running the retry on Main ensures the recovery coroutine has completed its finally.
            main { failSave = false; vm.retry() }
            idle(vm)
            main {
                assertEquals(listOf(pageA to editA.id, pageA to editA.id, pageB to editB.id), attempts)
                assertTrue(vm.canDrawOn(pageB))
            }
            assertPersisted(fixture, pageA, editA)
            assertPersisted(fixture, pageB, editB)

            // A clean off-screen page may have been evicted after the queue drained.
            // Load it before re-submitting the identical command through the VM.
            main { vm.visiblePages(listOf(pageA, pageB)) }
            ready(vm, pageA)
            main { assertNotNull(vm.editPage(pageA, editA)) }
            idle(vm)
            assertPersisted(fixture, pageA, editA)
            assertPersisted(fixture, pageB, editB)
            reopen(vm, bookId)
            assertScene(vm, pageA, editA)
            main { vm.selectPage(pageB) }
            ready(vm, pageB)
            assertScene(vm, pageB, editB)
        } finally {
            fixture.close()
        }
    }

    private inner class Fixture {
        private val context = instrumentation.targetContext
        val db = NotesDatabase.open(context)
        val repo = NoteRepository(db)
        private val viewModels = ViewModelStore()
        private val titles = mutableSetOf<String>()
        private val gates = mutableListOf<CompletableDeferred<Unit>>()
        private val files = mutableListOf<File>()
        private lateinit var vm: EditorViewModel

        suspend fun start(): EditorViewModel {
            main {
                vm = EditorViewModel(context.applicationContext as Application)
                viewModels.put("continuous-session", vm)
                assertNull(vm.beforeSave)
            }
            idle(vm)
            return vm
        }

        suspend fun create(paper: Paper): String {
            val title = "continuous-session-${newId()}-${paper.name}"
            titles += title
            main { vm.create(title, paper) }
            idle(vm)
            val id = requireNotNull(vm.state.value.notebookId)
            assertEquals(title, requireNotNull(db.notes().notebook(id)).title)
            ready(vm, requireNotNull(vm.state.value.pageId))
            return id
        }

        fun gate() = CompletableDeferred<Unit>().also { gates += it }

        fun recoveryFile(): File = File.createTempFile("continuous-session-", ".paper", context.cacheDir)
            .also { files += it }

        suspend fun close() = withContext(NonCancellable) {
            try {
                main {
                    if (::vm.isInitialized) vm.beforeSave = null
                    gates.forEach { it.cancel() }
                    viewModels.clear()
                }
                // Remove only this fixture's UUID-named books. FK cascades remove their pages,
                // strokes, elements and command rows, without deleting the shared database.
                withContext(Dispatchers.IO) {
                    val ownedBooks = db.notes().observeNotebooks().first().filter { it.title in titles }
                    db.withTransaction {
                        ownedBooks.forEach { book ->
                            db.openHelper.writableDatabase.execSQL(
                                "DELETE FROM notebooks WHERE id = ? AND title = ?",
                                arrayOf(book.id, book.title),
                            )
                        }
                    }
                }
            } finally {
                db.close()
                files.forEach { it.delete() }
            }
        }
    }
}
