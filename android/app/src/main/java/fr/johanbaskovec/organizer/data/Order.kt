package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.R

// The order of todos and lists, with the rules the website had (todo/static/app.js).

enum class Sort { MANUAL, DUE }

/** The default list exists even before it has a record (it gets one when renamed). */
fun listsInOrder(stored: List<TodoList>): List<TodoList> {
    val default = stored.find { it.id == DEFAULT_LIST } ?: TodoList(DEFAULT_LIST, Texts.get(R.string.default_list_name))
    return listOf(default) + stored.filter { it.id != DEFAULT_LIST }.sortedWith(compareBy({ it.created }, { it.id }))
}

/** A todo whose list was deleted on another device shows up in the default list rather than vanishing. */
fun List<Todo>.inList(listId: String, lists: List<TodoList>): List<Todo> {
    val known = lists.mapTo(HashSet()) { it.id }
    return filter { it.list == listId || (listId == DEFAULT_LIST && it.list !in known) }
}

private val byPosition = compareBy<Todo>({ it.position }, { it.id })
private val byDue = compareBy<Todo, String?>(nullsLast()) { t -> t.due?.let { "${it}T${t.dueTime ?: "00:00"}" } }.then(byPosition)

/** Open todos first, in the chosen order, then the done ones. */
fun List<Todo>.sorted(sort: Sort): List<Todo> =
    sortedWith(compareBy<Todo> { it.done }.then(if (sort == Sort.DUE) byDue else byPosition))

/** New and moved-in todos go on top of the list. */
fun List<Todo>.topPosition(): Double = minOfOrNull { it.position }?.minus(1) ?: 0.0

/** A position between two others, or null when there's no number left between them. */
fun between(above: Double?, below: Double?): Double? = when {
    above == null && below == null -> 0.0
    above == null -> below!! - 1
    below == null -> above + 1
    else -> ((above + below) / 2).takeIf { it > above && it < below }
}

/**
 * New positions (id → position) after [movedId] was dropped, [todos] being the
 * list in its new order. Only the moved todo changes, so only it syncs, unless
 * there's no room left between its neighbours: then the list is renumbered.
 */
fun positionsAfterMove(todos: List<Todo>, movedId: String): Map<String, Double> {
    val i = todos.indexOfFirst { it.id == movedId }
    if (i < 0) return emptyMap()
    // Done todos come last whatever their position: they're not neighbours.
    val above = todos.getOrNull(i - 1)
    val below = todos.getOrNull(i + 1)?.takeIf { !it.done }
    between(above?.position, below?.position)?.let { return mapOf(movedId to it) }
    return todos.withIndex().filter { (n, t) -> t.position != n.toDouble() }.associate { (n, t) -> t.id to n.toDouble() }
}
