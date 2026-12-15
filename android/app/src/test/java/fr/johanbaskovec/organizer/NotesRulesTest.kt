package fr.johanbaskovec.organizer

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import fr.johanbaskovec.organizer.data.*
import fr.johanbaskovec.organizer.ui.MdBlock
import fr.johanbaskovec.organizer.ui.continueList
import fr.johanbaskovec.organizer.ui.parseMarkdown
import fr.johanbaskovec.organizer.ui.toggleLinePrefix
import fr.johanbaskovec.organizer.ui.wrap
import org.junit.Assert.*
import org.junit.Test

/** The notes' rules, shared with the website (model.js, editor.js, store.js). */
class NotesRulesTest {
    private fun note(body: String, tags: List<String> = emptyList(), pinned: Boolean = false, at: String = "2027-01-01T00:00:00.000Z") =
        Note(body.take(8), body, pinned, tags, updatedAt = at)

    @Test fun tags() {
        assertEquals("Road-trip", normalizeTag("  ##Road trip "))
        assertEquals("", normalizeTag(" # "))
        assertEquals(listOf("Work", "home"), uniqueTags(listOf("Work", "#work", "home", " ")))
        assertEquals(listOf("été", "Home", "work"), allTags(listOf(note("a", listOf("work", "été")), note("b", listOf("Home", "Work")))))
    }

    @Test fun `search, order`() {
        val recipe = note("Pancakes\nflour, eggs", listOf("cooking"))
        assertTrue(recipe.matches("eggs pancakes"))
        assertTrue(recipe.matches("#coo"))
        assertFalse(recipe.matches("#flour"))
        assertTrue(recipe.matches("cook flour")) // any kind of space
        assertFalse(recipe.matches("eggs milk"))
        val old = note("old", at = "2027-01-01T00:00:00.000Z")
        val new = note("new", at = "2027-02-01T00:00:00.000Z")
        val pinned = note("pinned", pinned = true, at = "2026-01-01T00:00:00.000Z")
        assertEquals(listOf("pinned", "new", "old"), listOf(old, new, pinned).sortedWith(byPinnedThenRecent).map { it.body })
    }

    @Test fun `merging two devices' edits`() {
        val base = NoteContent("text", false, listOf("a", "b"))
        // Text changed on one side, pin and tags on the other: everything is kept.
        assertEquals(NoteContent("text 2", true, listOf("a", "c")),
            mergeEdits(base, NoteContent("text", true, listOf("a", "c")), NoteContent("text 2", false, listOf("a", "b"))))
        assertEquals(NoteContent("mine", false, listOf("a", "b", "x")),
            mergeEdits(base, NoteContent("mine", false, listOf("a", "b")), NoteContent("text", false, listOf("a", "b", "x"))))
        // Both changed the text: a conflict, unless they agree.
        assertNull(mergeEdits(base, base.copy(body = "mine"), base.copy(body = "theirs")))
        assertEquals("same", mergeEdits(base, base.copy(body = "same"), base.copy(body = "same"))?.body)
        assertNull("unknown base", mergeEdits(null, base.copy(body = "mine"), base))
    }

    @Test fun `titles and checklists`() {
        assertEquals("Shopping list" to "eggs milk", summary("\n## **Shopping** list\n- [ ] eggs\n- [x] [milk](https://example.com)\n- bread"))
        val text = "- [ ] a\n```\n- [ ] in code\n```\n1. [x] b"
        assertEquals("- [ ] a\n```\n- [ ] in code\n```\n1. [ ] b", toggleTask(text, 1))
        assertEquals("- [x] a\n```\n- [ ] in code\n```\n1. [x] b", toggleTask(text, 0))
        assertEquals(text, toggleTask(text, 2))
        // The preview counts the boxes the same way.
        val items = parseMarkdown(text).filterIsInstance<MdBlock.Item>()
        assertEquals(listOf(false to 0, true to 1), items.map { it.task to it.index })
    }

    @Test fun `the Markdown preview's blocks`() {
        val blocks = parseMarkdown("# Title\n\nSome *text*\nnext line\n\n> quoted\n> more\n\n---\n- one\n  continued\n  - nested\n\n<script>x</script>")
        assertEquals(listOf(
            MdBlock.Heading(1, "Title"),
            MdBlock.Paragraph("Some *text*\nnext line"),
            MdBlock.Quote("quoted\nmore"),
            MdBlock.Rule,
            MdBlock.Item(0, "-", null, -1, "one\ncontinued"),
            MdBlock.Item(1, "-", null, -1, "nested"),
            MdBlock.Paragraph("<script>x</script>"), // shown as text
        ), blocks)
    }

    @Test fun `editing helpers`() {
        val v = TextFieldValue("say hello", TextRange(4, 9))
        assertEquals(TextFieldValue("say **hello**", TextRange(6, 11)), v.wrap("**", "**", "bold text"))
        assertEquals(TextFieldValue("say **bold text**", TextRange(6, 15)), TextFieldValue("say ", TextRange(4)).wrap("**", "**", "bold text"))
        assertEquals("- a\n- b\nc", TextFieldValue("a\nb\nc", TextRange(0, 3)).toggleLinePrefix("- ").text)
        assertEquals("a\nb", TextFieldValue("- a\n- b", TextRange(0, 7)).toggleLinePrefix("- ").text)
        assertEquals(TextFieldValue("## title", TextRange(8)), TextFieldValue("title", TextRange(5)).toggleLinePrefix("## "))

        fun enter(text: String): TextFieldValue? {
            val old = TextFieldValue(text, TextRange(text.length))
            return continueList(old, TextFieldValue("$text\n", TextRange(text.length + 1)))
        }
        assertEquals(TextFieldValue("- [x] a\n- [ ] ", TextRange(14)), enter("- [x] a"))
        assertEquals(TextFieldValue("  9. a\n  10. ", TextRange(13)), enter("  9. a"))
        assertEquals("an empty item ends the list", TextFieldValue("x\n", TextRange(2)), enter("x\n- "))
        assertNull(enter("plain"))
        // Not a new line typed at the cursor (pasted text): left alone.
        assertNull(continueList(TextFieldValue("- a", TextRange(3)), TextFieldValue("- a\nb", TextRange(5))))
    }

    @Test fun `the list fingerprint is the server's`() {
        assertEquals("\"cbf29ce484222325\"", NotesRepository.fingerprint(emptyList()))
        assertEquals("\"e50c2bc55fa10d71\"", NotesRepository.fingerprint(listOf("a" to 1L, "b" to 22L)))
    }
}
