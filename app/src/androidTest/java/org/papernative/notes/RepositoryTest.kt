package org.papernative.notes

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.papernative.model.*
import org.papernative.document.*
import org.papernative.notes.data.*
import java.io.*

@RunWith(AndroidJUnit4::class)
class RepositoryTest {
    private lateinit var db: NotesDatabase
    private lateinit var repo: NoteRepository
    @Before fun setup() {db=Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext,NotesDatabase::class.java).build();repo=NoteRepository(db)}
    @After fun cleanup() {db.close()}
    @Test fun completedStrokeAndRetryAreAtomicAndIdempotent() = runBlocking {
        val id=repo.create("Test");val page=repo.pages(id).first()
        val stroke=Stroke(tool=Tool.PEN,color=0xff000000.toInt(),width=3f,points=listOf(InkPoint(10f,20f,1f,1)))
        val edit=StrokeEdit(added=listOf(stroke));repo.apply(page.id,edit);repo.apply(page.id,edit)
        assertEquals(listOf(stroke),repo.strokes(page.id));assertEquals(1,repo.pages(id).first().revision)
        val output=ByteArrayOutputStream();NotebookArchive.write(repo.snapshot(id),output)
        val imported=repo.restore(NotebookArchive.read(ByteArrayInputStream(output.toByteArray())))
        assertNotEquals(id,imported);assertEquals(stroke.points,repo.strokes(repo.pages(imported).first().id).first().points)
    }
    @Test fun failedTransactionDoesNotDeletePreviousStroke() = runBlocking {
        val id=repo.create("Test");val page=repo.pages(id).first()
        val first=Stroke(tool=Tool.PEN,color=0,width=3f,points=listOf(InkPoint(10f,20f,1f,1)))
        val second=first.copy(id=newId());repo.apply(page.id,StrokeEdit(added=listOf(first,second)))
        try {repo.apply(page.id,StrokeEdit(added=listOf(second),removed=listOf(first)));fail("Expected primary-key failure")} catch(_: android.database.sqlite.SQLiteConstraintException) {}
        assertEquals(2,repo.strokes(page.id).size)
    }
    @Test fun onDiskDatabaseReopensCommittedStroke() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="recovery-test-${newId()}.db"
        var disk=Room.databaseBuilder(context,NotesDatabase::class.java,name).build()
        try {
            var repository=NoteRepository(disk)
            val id=repository.create("Reopen test");val page=repository.pages(id).first()
            val stroke=Stroke(tool=Tool.PEN,color=0,width=3f,points=listOf(InkPoint(10f,20f,1f,1)))
            repository.apply(page.id,StrokeEdit(added=listOf(stroke)))
            disk.close();disk=Room.databaseBuilder(context,NotesDatabase::class.java,name).build()
            repository=NoteRepository(disk)
            assertEquals(listOf(stroke),repository.strokes(page.id))
        } finally {disk.close();context.deleteDatabase(name)}
    }
    @Test fun lastPageCannotBeTrashedAndNotebookCanBeRestored() = runBlocking {
        val id=repo.create("Test");val page=repo.pages(id).first()
        try {repo.trashPage(page.id,true);fail("Expected last-page guard")} catch(_: IllegalArgumentException) {}
        val second=repo.addPage(id,Paper.GRID);repo.trashPage(page.id,true)
        assertEquals(second.id,repo.pages(id).first {!it.trashed}.id)
        repo.trashPage(page.id,false);assertEquals(2,repo.pages(id).count {!it.trashed})
        repo.trashNotebook(id,true);repo.trashNotebook(id,false)
        assertEquals(2,repo.snapshot(id).pages.size)
    }
}
