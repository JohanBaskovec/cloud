package fr.johanbaskovec.organizer

import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.ShoppingCategory
import fr.johanbaskovec.organizer.data.ShoppingItem
import fr.johanbaskovec.organizer.data.doneItems
import fr.johanbaskovec.organizer.data.groupedOpen
import fr.johanbaskovec.organizer.data.topShoppingPosition
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
class ShoppingRulesTest {
    @Test
    fun `groups open items by supermarket aisle and puts done items aside`() {
        val items = listOf(
            ShoppingItem("1", "Parmesan", "dairy", done = false, position = 2.0),
            ShoppingItem("2", "Carrots", "produce", done = false, position = 1.0),
            ShoppingItem("3", "Milk", "dairy", done = false, position = 1.0),
            ShoppingItem("4", "Bread", "bakery", done = true, position = 0.0),
            ShoppingItem("5", "Deleted", "produce", deleted = true, position = 0.0),
            ShoppingItem("6", "Batteries", "electronics", done = false, position = 0.0),
        )
        val grouped = items.groupedOpen()
        assertEquals(listOf("produce", "dairy", "electronics"), grouped.map { it.first })
        assertEquals(listOf("Carrots"), grouped[0].second.map { it.title })
        assertEquals(listOf("Milk", "Parmesan"), grouped[1].second.map { it.title })
        assertEquals(listOf("Batteries"), grouped[2].second.map { it.title })
        assertEquals(listOf("Bread"), items.doneItems().map { it.title })
        assertEquals(-1.0, items.topShoppingPosition(), 0.0)
    }

    @Test
    @Config(qualifiers = "fr-rFR")
    fun `aisle labels follow the app language`() {
        assertEquals("Fruits & légumes", ShoppingCategory.label("produce"))
        assertEquals("Frais & crèmerie", ShoppingCategory.label("dairy"))
        assertEquals("Épicerie", ShoppingCategory.label("pantry"))
        assertEquals("Electronics", ShoppingCategory.label("electronics"))
    }
}
