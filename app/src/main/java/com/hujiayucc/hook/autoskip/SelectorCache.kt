package com.hujiayucc.hook.autoskip

/** Single evaluation thread. Cache failures too, but never cache node snapshots. */
internal class SelectorCache<T : Any>(private val capacity: Int = 512) {
    private val values = object : LinkedHashMap<String, T?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T?>?): Boolean =
            size > capacity
    }

    fun getOrPut(source: String, parse: () -> T?): T? {
        if (values.containsKey(source)) return values[source]
        return parse().also { values[source] = it }
    }
}
