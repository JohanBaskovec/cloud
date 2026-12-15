package fr.johanbaskovec.organizer

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.DEFAULT_LIST
import fr.johanbaskovec.organizer.data.LocalDb
import fr.johanbaskovec.organizer.data.Todo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalDbTest {
    private val app = ApplicationProvider.getApplicationContext<TestApp>()

    /** Database files in which the text can be read. */
    private fun filesWith(text: String) = app.getDatabasePath("raw.db").parentFile!!.listFiles()!!
        .filter { it.name.startsWith("raw.db") && String(it.readBytes(), Charsets.ISO_8859_1).contains(text) }.map { it.name }

    @Test fun `after logging out, the text is gone from the files too`() {
        val db = LocalDb(app, "raw.db")
        for (i in 1..200) db.put(Todo(id = "t$i", title = "my secret $i", list = DEFAULT_LIST))
        for (i in 1..200) db.put(Todo(id = "t$i", title = "another secret $i", list = DEFAULT_LIST))
        assertTrue(filesWith("secret").isNotEmpty())
        db.clear()
        assertEquals(0, db.todos().size)
        assertEquals(emptyList<String>(), filesWith("secret"))
    }
}
