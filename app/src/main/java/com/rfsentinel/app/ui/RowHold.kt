package com.rfsentinel.app.ui

/** Shows what it's given at once, or the latest of it once the finger and the scroll are done. Main thread. */
class RowHold<T : Any>(private val show: (T) -> Unit) {
    var touched = false
        set(v) { field = v; release() }
    var scrolling = false
        set(v) { field = v; release() }
    private var waiting: T? = null

    fun submit(rows: T) { waiting = rows; release() }

    private fun release() {
        if (touched || scrolling) return
        waiting?.let { waiting = null; show(it) }
    }
}
