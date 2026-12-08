package org.papernative.notes.data
import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import org.papernative.model.*

@Entity(tableName="notebooks")
data class NotebookRow(@PrimaryKey val id:String,val title:String,val updatedAt:Long,val trashed:Boolean=false,val folderId:String?=null) {
    fun model()=Notebook(id,title,updatedAt,trashed,folderId)
}
@Entity(tableName="folders")
data class FolderRow(@PrimaryKey val id:String,val title:String,val parentId:String?=null,val trashed:Boolean=false,@ColumnInfo(defaultValue="'ink'") val colorKey:String=FolderColors.INK) {fun model()=Folder(id,title,parentId,trashed,colorKey)}
@Entity(tableName="assets")
data class AssetRow(@PrimaryKey val id:String,val mime:String,val bytes:Long,val sha256:String) {fun model()=Asset(id,mime,bytes,sha256)}
@Entity(tableName="pages",foreignKeys=[ForeignKey(entity=NotebookRow::class,parentColumns=["id"],childColumns=["notebookId"],onDelete=ForeignKey.CASCADE)],indices=[Index("notebookId")])
data class PageRow(@PrimaryKey val id:String,val notebookId:String,val position:Int,val paper:String,val revision:Long=0,val trashed:Boolean=false,val pdfAssetId:String?=null,@ColumnInfo(defaultValue="0") val pdfPageIndex:Int=0) {
    fun model()=NotePage(id,notebookId,position,Paper.valueOf(paper),revision,trashed,pdfAssetId,pdfPageIndex)
}
@Entity(tableName="strokes",foreignKeys=[ForeignKey(entity=PageRow::class,parentColumns=["id"],childColumns=["pageId"],onDelete=ForeignKey.CASCADE)],indices=[Index("pageId")])
data class StrokeRow(@PrimaryKey val id:String,val pageId:String,val paintOrder:Long,val payload:ByteArray)
@Entity(tableName="commands",foreignKeys=[ForeignKey(entity=PageRow::class,parentColumns=["id"],childColumns=["pageId"],onDelete=ForeignKey.CASCADE)],indices=[Index("pageId")])
data class CommandRow(@PrimaryKey val id:String,val pageId:String,val revision:Long)
@Entity(tableName="page_elements",foreignKeys=[ForeignKey(entity=PageRow::class,parentColumns=["id"],childColumns=["pageId"],onDelete=ForeignKey.CASCADE)],indices=[Index("pageId")])
data class ElementRow(@PrimaryKey val id:String,val pageId:String,val kind:String,val x:Float,val y:Float,val width:Float,val height:Float,val paintOrder:Long,val assetId:String?,val text:String,val fontSize:Float,val color:Int) {
    fun model()=PageElement(id,ElementKind.valueOf(kind),x,y,width,height,paintOrder,assetId,text,fontSize,color)
    companion object {fun from(page:String,e:PageElement)=ElementRow(e.id,page,e.kind.name,e.x,e.y,e.width,e.height,e.paintOrder,e.assetId,e.text,e.fontSize,e.color)}
}
/** No BLOB or overlay columns: safe to observe for the entire library. */
data class NotebookSummaryRow(
    @Embedded val notebook:NotebookRow,
    val pageCount:Int,
    @Embedded(prefix="first_") val firstPage:PageRow?,
    val pdfSha256:String?,
)
data class PageRevisionRow(@Embedded val page:PageRow,val pdfSha256:String?)
@Dao interface NoteDao {
    @Query("""SELECT n.*,
        (SELECT COUNT(*) FROM pages c WHERE c.notebookId=n.id AND c.trashed=0) AS pageCount,
        p.id AS first_id,p.notebookId AS first_notebookId,p.position AS first_position,
        p.paper AS first_paper,p.revision AS first_revision,p.trashed AS first_trashed,
        p.pdfAssetId AS first_pdfAssetId,p.pdfPageIndex AS first_pdfPageIndex,a.sha256 AS pdfSha256
        FROM notebooks n LEFT JOIN pages p ON p.id=(SELECT f.id FROM pages f
            WHERE f.notebookId=n.id AND f.trashed=0 ORDER BY f.position,f.id LIMIT 1)
        LEFT JOIN assets a ON a.id=p.pdfAssetId ORDER BY n.updatedAt DESC,n.id""")
    fun observeLibrarySummaries():Flow<List<NotebookSummaryRow>>
    @Query("""SELECT p.*,a.sha256 AS pdfSha256 FROM pages p
        JOIN notebooks n ON n.id=p.notebookId LEFT JOIN assets a ON a.id=p.pdfAssetId
        WHERE p.notebookId=:notebookId AND p.trashed=0 AND n.trashed=0 ORDER BY p.position,p.id""")
    fun observePageRevisions(notebookId:String):Flow<List<PageRevisionRow>>
    @Query("""SELECT p.*,a.sha256 AS pdfSha256 FROM pages p
        JOIN notebooks n ON n.id=p.notebookId LEFT JOIN assets a ON a.id=p.pdfAssetId
        WHERE p.notebookId=:notebookId AND p.id=:pageId AND p.trashed=0 AND n.trashed=0""")
    fun observePageRevision(notebookId:String,pageId:String):Flow<PageRevisionRow?>
    @Query("SELECT COUNT(*) FROM pages WHERE notebookId=:id AND trashed=0") suspend fun activePageCount(id:String):Int
    @Query("SELECT * FROM notebooks ORDER BY updatedAt DESC") fun observeNotebooks():Flow<List<NotebookRow>>
    @Query("SELECT * FROM folders ORDER BY title") fun observeFolders():Flow<List<FolderRow>>
    @Query("SELECT * FROM folders") suspend fun folders():List<FolderRow>
    @Query("SELECT * FROM notebooks WHERE id=:id") suspend fun notebook(id:String):NotebookRow?
    @Query("SELECT * FROM pages WHERE notebookId=:id ORDER BY position,id") suspend fun pages(id:String):List<PageRow>
    @Query("SELECT * FROM pages WHERE id=:id") suspend fun page(id:String):PageRow?
    @Query("SELECT * FROM strokes WHERE pageId=:id ORDER BY paintOrder,id") suspend fun strokes(id:String):List<StrokeRow>
    @Query("SELECT * FROM page_elements WHERE pageId=:id ORDER BY paintOrder,id") suspend fun elements(id:String):List<ElementRow>
    @Query("SELECT * FROM assets WHERE id=:id") suspend fun asset(id:String):AssetRow?
    @Query("SELECT (SELECT COUNT(*) FROM pages WHERE pdfAssetId=:id) + (SELECT COUNT(*) FROM page_elements WHERE assetId=:id)") suspend fun assetReferences(id:String):Int
    @Query("SELECT COUNT(*) FROM commands WHERE id=:id") suspend fun commandExists(id:String):Int
    @Insert suspend fun insertNotebook(row:NotebookRow)
    @Insert suspend fun insertPage(row:PageRow)
    @Insert suspend fun insertStroke(row:StrokeRow)
    @Insert suspend fun insertCommand(row:CommandRow)
    @Insert suspend fun insertElement(row:ElementRow)
    @Insert suspend fun insertFolder(row:FolderRow)
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun insertAsset(row:AssetRow)
    @Query("DELETE FROM strokes WHERE pageId=:page AND id IN (:ids)") suspend fun deleteStrokes(page:String,ids:List<String>)
    @Query("DELETE FROM page_elements WHERE pageId=:page AND id IN (:ids)") suspend fun deleteElements(page:String,ids:List<String>)
    @Query("UPDATE pages SET revision=revision+1 WHERE id=:id") suspend fun bumpRevision(id:String)
    @Query("UPDATE notebooks SET updatedAt=:time WHERE id=:id") suspend fun touch(id:String,time:Long)
    @Query("UPDATE notebooks SET title=:title,updatedAt=:time WHERE id=:id") suspend fun rename(id:String,title:String,time:Long)
    @Query("UPDATE notebooks SET trashed=:trashed WHERE id=:id") suspend fun trashNotebook(id:String,trashed:Boolean)
    @Query("UPDATE pages SET trashed=:trashed,revision=revision+1 WHERE id=:id") suspend fun trashPage(id:String,trashed:Boolean)
    @Query("UPDATE pages SET paper=:paper,revision=revision+1 WHERE id=:id") suspend fun setPaper(id:String,paper:String)
    @Query("UPDATE notebooks SET folderId=:folder WHERE id=:id") suspend fun moveNotebook(id:String,folder:String?)
    @Query("UPDATE folders SET parentId=:parent WHERE id=:id") suspend fun moveFolder(id:String,parent:String?)
    @Query("UPDATE folders SET title=:title WHERE id=:id") suspend fun renameFolder(id:String,title:String)
    @Query("UPDATE folders SET colorKey=:colorKey WHERE id=:id") suspend fun setFolderColor(id:String,colorKey:String)
    @Query("UPDATE folders SET trashed=:trashed WHERE id=:id") suspend fun trashFolder(id:String,trashed:Boolean)
    @Query("UPDATE notebooks SET folderId=:parent WHERE folderId=:id AND trashed=0") suspend fun moveFolderBooks(id:String,parent:String?)
    @Query("UPDATE folders SET parentId=:parent WHERE parentId=:id") suspend fun moveFolderChildren(id:String,parent:String?)
}
@Database(entities=[NotebookRow::class,PageRow::class,StrokeRow::class,CommandRow::class,FolderRow::class,AssetRow::class,ElementRow::class],version=3,exportSchema=true)
abstract class NotesDatabase:RoomDatabase() {
    abstract fun notes():NoteDao
    companion object {
        val MIGRATION_1_2=object:Migration(1,2) {
            override fun migrate(db:SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notebooks ADD COLUMN folderId TEXT")
                db.execSQL("ALTER TABLE pages ADD COLUMN pdfAssetId TEXT")
                db.execSQL("ALTER TABLE pages ADD COLUMN pdfPageIndex INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE TABLE IF NOT EXISTS folders (id TEXT NOT NULL PRIMARY KEY,title TEXT NOT NULL,parentId TEXT,trashed INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS assets (id TEXT NOT NULL PRIMARY KEY,mime TEXT NOT NULL,bytes INTEGER NOT NULL,sha256 TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS page_elements (id TEXT NOT NULL PRIMARY KEY,pageId TEXT NOT NULL,kind TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,width REAL NOT NULL,height REAL NOT NULL,paintOrder INTEGER NOT NULL,assetId TEXT,text TEXT NOT NULL,fontSize REAL NOT NULL,color INTEGER NOT NULL,FOREIGN KEY(pageId) REFERENCES pages(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_page_elements_pageId ON page_elements(pageId)")
            }
        }
        val MIGRATION_2_3=object:Migration(2,3) {
            override fun migrate(db:SupportSQLiteDatabase) {
                // Additive only: old stroke payloads, command IDs and attachment references stay intact.
                db.execSQL("ALTER TABLE folders ADD COLUMN colorKey TEXT NOT NULL DEFAULT 'ink'")
            }
        }
        fun open(context:Context)=Room.databaseBuilder(context.applicationContext,NotesDatabase::class.java,"paper-native.db").addMigrations(MIGRATION_1_2,MIGRATION_2_3).setJournalMode(JournalMode.WRITE_AHEAD_LOGGING).build()
    }
}
