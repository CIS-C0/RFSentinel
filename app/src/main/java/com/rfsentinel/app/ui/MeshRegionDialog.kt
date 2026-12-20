package com.rfsentinel.app.ui

object MeshRegionDialog {
    /**
     * A node without a LoRa region won't transmit: the user picks theirs (the SIM's country suggests one) and RF Sentinel
     * writes it, so the Meshtastic app isn't needed. Which bands are legal where they are is theirs to know.
     */
    fun show(a: android.app.Activity) {
        val regions = com.rfsentinel.app.link.MeshProto.REGIONS
        val tm = a.getSystemService(android.telephony.TelephonyManager::class.java)
        val country = listOf(tm?.networkCountryIso, tm?.simCountryIso, java.util.Locale.getDefault().country).firstOrNull { !it.isNullOrBlank() }
        val codes = regions.keys.toList()
        var picked = codes.indexOf(com.rfsentinel.app.link.MeshProto.regionFor(country) ?: -1)
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(a)
            .setTitle("LoRa region of the node")
            .setSingleChoiceItems(regions.values.toTypedArray(), picked) { d, i ->
                picked = i
                (d as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = true
            }
            .setPositiveButton("Set") { _, _ -> codes.getOrNull(picked)?.let { com.rfsentinel.app.link.MeshNode.setRegion(it) } }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Why?") { _, _ ->
                com.google.android.material.dialog.MaterialAlertDialogBuilder(a)
                    .setMessage("A new Meshtastic board doesn't transmit until it knows its region: each country allows LoRa on " +
                        "different frequencies. Pick the one where you use it; following its rules is up to you. The board saves " +
                        "it and restarts. You can change it later in the Meshtastic app.")
                    .setPositiveButton("OK") { _, _ -> show(a) }.show()
            }
            .show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = picked >= 0
    }
}
