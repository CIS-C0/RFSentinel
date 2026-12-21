package com.rfsentinel.app.detect

import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers what [f] said about a text. The rules that read names, makers and types run dozens of regexes on the
 * same few hundred strings, every couple of seconds for each device and once a second for each row and chip.
 * [f] must depend on its text alone. Starts over at [max] texts (random names never fill the memory).
 */
class Memo<V>(private val max: Int = 2000, private val f: (String) -> V) {
    private val known = ConcurrentHashMap<String, Any>()

    @Suppress("UNCHECKED_CAST")
    operator fun invoke(text: String): V {
        known[text]?.let { return (if (it === NONE) null else it) as V }
        val v = f(text)
        if (known.size >= max) known.clear()
        known[text] = v ?: NONE
        return v
    }

    private companion object { val NONE = Any() }
}
