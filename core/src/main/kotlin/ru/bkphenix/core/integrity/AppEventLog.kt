package ru.bkphenix.core.integrity

/** Событие ленты диагностики: смена целостности, запрет, якорь, режим, выгрузка. */
public data class AppEvent(
    val timeMillis: Long,
    val kind: String,
    val message: String,
)

/** Кольцевая лента последних событий. Без координат и персональных сведений. */
public class AppEventLog(private val limit: Int = 50) {
    private val items = ArrayDeque<AppEvent>()

    public val events: List<AppEvent> get() = items.toList()

    public fun add(timeMillis: Long, kind: String, message: String) {
        if (items.isNotEmpty()) {
            val last = items.last()
            if (last.kind == kind && last.message == message) return
        }
        items.addLast(AppEvent(timeMillis, kind, message))
        while (items.size > limit) items.removeFirst()
    }

    public fun clear() {
        items.clear()
    }
}
