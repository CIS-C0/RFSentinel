package com.rfsentinel.app.ui

/** How the app's name and the GPS text share the title bar: [beside] each other or one under the other, never cut off. */
class BarFit(val beside: Boolean, val nameScale: Float) {
    companion object {
        /** [room], and the [name]'s and the widest [gps] text's widths, in px. */
        fun of(room: Float, name: Float, gps: Float) = BarFit(name + gps <= room, (room / name.coerceAtLeast(1f)).coerceIn(0.6f, 1f))
    }
}
