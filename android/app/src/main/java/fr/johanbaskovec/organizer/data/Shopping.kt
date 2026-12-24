package fr.johanbaskovec.organizer.data

import androidx.annotation.StringRes
import fr.johanbaskovec.organizer.R
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Virtual list id for the plaintext shopping list shown alongside todo lists. */
const val SHOPPING_LIST = "shopping"
const val DEFAULT_SHOPPING_CATEGORY = "other"

/** Supermarket aisles in display order. The ids are stored on the server. */
enum class ShoppingCategory(val id: String, @param:StringRes val label: Int) {
    PRODUCE("produce", R.string.cat_produce),
    BAKERY("bakery", R.string.cat_bakery),
    MEAT("meat", R.string.cat_meat),
    DAIRY("dairy", R.string.cat_dairy),
    PANTRY("pantry", R.string.cat_pantry),
    FROZEN("frozen", R.string.cat_frozen),
    DRINKS("drinks", R.string.cat_drinks),
    HOUSEHOLD("household", R.string.cat_household),
    OTHER("other", R.string.cat_other),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }

        fun fromId(id: String): ShoppingCategory? = byId[id]

        fun label(id: String): String =
            byId[id]?.let { Texts.get(it.label) }
                ?: id.replaceFirstChar { it.uppercase() }.ifBlank { Texts.get(OTHER.label) }

        fun order(id: String): Int = byId[id]?.ordinal ?: entries.size
    }
}

/** A plaintext shopping list item, synced via POST /api/shopping/sync. */
@Serializable
data class ShoppingItem(
    val id: String,
    val title: String = "",
    val category: String = DEFAULT_SHOPPING_CATEGORY,
    val done: Boolean = false,
    val position: Double = 0.0,
    val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long = 0,
)

@Serializable
data class ShoppingSyncRequest(val cursor: Long, val items: List<ShoppingItem>)

@Serializable
data class ShoppingSyncReply(val cursor: Long, val items: List<ShoppingItem>)

@Serializable
data class ShoppingTokenStatus(
    @SerialName("has_token") val hasToken: Boolean,
    @SerialName("created_at") val createdAt: Long? = null,
)

@Serializable
data class ShoppingTokenCreated(
    val token: String,
    @SerialName("created_at") val createdAt: Long,
)

data class ShoppingData(
    val loaded: Boolean = false,
    val items: List<ShoppingItem> = emptyList(),
)

private val byShoppingOrder = compareBy<ShoppingItem>({ it.position }, { it.id })

/** Open items grouped by supermarket aisle, in aisle order. Empty aisles are omitted. */
fun List<ShoppingItem>.groupedOpen(): List<Pair<String, List<ShoppingItem>>> =
    filter { !it.deleted && !it.done }
        .groupBy { it.category.ifBlank { DEFAULT_SHOPPING_CATEGORY } }
        .entries
        .sortedWith(compareBy({ ShoppingCategory.order(it.key) }, { it.key }))
        .map { (cat, list) -> cat to list.sortedWith(byShoppingOrder) }

/** Checked items, shown together at the bottom so they stay out of the aisles. */
fun List<ShoppingItem>.doneItems(): List<ShoppingItem> =
    filter { !it.deleted && it.done }.sortedWith(byShoppingOrder)

fun List<ShoppingItem>.topShoppingPosition(): Double =
    minOfOrNull { it.position }?.minus(1.0) ?: 0.0
