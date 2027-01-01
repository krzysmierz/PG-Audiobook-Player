package pg.audiobook.domain

import kotlinx.serialization.Serializable

/** Changes known to a device, as one counter per installation. A device raises only its own. */
@Serializable
@JvmInline
value class Revision(val counters: Map<String, Long> = emptyMap()) {
    enum class Order { EQUAL, OLDER, NEWER, INDEPENDENT }

    operator fun get(installation: String): Long = counters[installation] ?: 0

    fun comparedTo(other: Revision): Order {
        val ids = counters.keys + other.counters.keys
        val less = ids.any { this[it] < other[it] }
        val more = ids.any { this[it] > other[it] }
        return when {
            less && more -> Order.INDEPENDENT
            less -> Order.OLDER
            more -> Order.NEWER
            else -> Order.EQUAL
        }
    }

    fun joinedWith(other: Revision) = Revision(
        (counters.keys + other.counters.keys).associateWith { maxOf(this[it], other[it]) }.filterValues { it != 0L },
    )

    fun setting(installation: String, counter: Long) = Revision(counters + (installation to counter))
}
