package com.rfsentinel.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Asks for Android's "Display over other apps", for the floating map and the threat bubble (Settings and the setup wizard). */
object OverlayPermission {

    /**
     * [what] needs it ("floating map"); [then] says what to do once it's on. Android 13+ greys the switch out for an app
     * installed from an APK until "Allow restricted settings" is picked in App info, so that way is said and one tap away.
     */
    fun ask(a: AppCompatActivity, what: String, then: String) {
        fun open(action: String) = runCatching { a.startActivity(Intent(action, Uri.parse("package:${a.packageName}"))) }
        val restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        MaterialAlertDialogBuilder(a)
            .setTitle("Allow the $what")
            .setMessage("Android needs the \"Display over other apps\" permission for the $what. " +
                "Turn it on for RF Sentinel on the next screen, then $then." +
                (if (restricted) "\n\nGreyed out, or \"Restricted setting\"? Come back to this message and tap App info, " +
                    "then ⋮ at the top right, Allow restricted settings, and turn it on again." else ""))
            .setPositiveButton("Open settings") { _, _ -> open(Settings.ACTION_MANAGE_OVERLAY_PERMISSION) }
            .apply { if (restricted) setNeutralButton("App info") { _, _ -> open(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) } }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
