package studio.fujilink

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.fujilink.data.Library
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LibraryMigrationTest {
    @Test fun migrationPreservesBacklogAndDoesNotMarkItAsNew() = runBlocking {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        val name = "migration-${UUID.randomUUID()}.db"
        val schema = test.context.assets.open("studio.fujilink.data.Library/1.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                val entities = schema.getJSONArray("entities")
                repeat(entities.length()) { index ->
                    val table = entities.getJSONObject(index)
                    fun create(item: JSONObject) {
                        old.execSQL(item.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
                    }
                    create(table)
                    table.optJSONArray("indices")?.let { indices ->
                        repeat(indices.length()) { create(indices.getJSONObject(it)) }
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                repeat(setup.length()) { old.execSQL(setup.getString(it)) }
                old.execSQL("INSERT INTO queue VALUES ('key',1,0,NULL,2,'camera',3,17,0,'DSCF0017.RAF',8192,1,2,12288,300,200,0)")
                old.execSQL("INSERT INTO photos VALUES ('hash','content://test/1','A.JPG','A.JPG','Pictures/',42,1,2,3,'ok',5,1)")
                old.execSQL("INSERT INTO sources VALUES ('source','camera','hash')")
                old.version = 1
            }
            val db = Room.databaseBuilder(context, Library::class.java, name).build()
            try {
                val dao = db.dao()
                val task = dao.tasksFor("camera").single()
                assertEquals("DSCF0017.RAF", task.remote.name)
                assertEquals(2, task.tries)
                assertFalse(task.newCapture)
                val photo = requireNotNull(dao.bySource("source"))
                assertEquals(5, photo.stars)
                assertTrue(photo.favorite)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }
}
