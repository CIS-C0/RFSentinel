package com.rfsentinel.app.ui

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.data.AlertLog
import com.rfsentinel.app.util.Prefs

/** An alert of Watch this place, tapped: what it is, and the way out of too many of them. */
object PlaceAlert {
    /** It comes from this phone's own watch, not from another Sentinel's. */
    fun fromHere(key: String) = key.startsWith("place:BACK:") || key.startsWith("place:MOVED:")

    fun show(a: Activity, e: AlertLog.Entry, done: () -> Unit) {
        val b = MaterialAlertDialogBuilder(a).setTitle(e.label).setNegativeButton("Close", null)
        if (!fromHere(e.key)) b.setMessage("${e.evidence}\n\nAnother Sentinel is watching a place. To stop these alerts, turn off Watch this place on that phone.")
        else if (!Prefs.placeWatch(a)) b.setMessage("${e.evidence}\n\nWatch this place is off now: no more of these.")
        else {
            val min = Prefs.placeWatchSettings(a).learnMs / 60_000
            fun then(act: () -> Unit) { act(); AlertLog.forget(a, "place:BACK:"); AlertLog.forget(a, "place:MOVED:"); done() }
            b.setMessage("${e.evidence}\n\nWatch this place is on: it learned what is around here, and alerts when something new comes, or comes back.\n\n" +
                "Learn again forgets all that and takes $min min to learn what is around now.")
                .setPositiveButton("Learn again") { _, _ -> then { Prefs.relearnPlace(a) } }
                .setNeutralButton("Turn it off") { _, _ -> then { Prefs.setPlaceWatch(a, false) } }
        }
        b.show()
    }
}
