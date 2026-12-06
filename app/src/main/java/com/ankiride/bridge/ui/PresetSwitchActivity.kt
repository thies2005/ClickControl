package com.ankiride.bridge.ui

import android.app.AlertDialog
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.ankiride.bridge.core.ButtonMappingStore
import com.ankiride.bridge.core.PresetStore
import com.ankiride.bridge.service.BridgeForegroundService

/** Notification action opens a dialog over the current activity. */
class PresetSwitchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = if (BridgeForegroundService.isRunningFlow.value) BridgeForegroundService.currentConfig
            else ButtonMappingStore.loadFullConfiguration(this)
        val presets = config.presets
        AlertDialog.Builder(this)
            .setTitle("Active preset")
            .setSingleChoiceItems(
                presets.map { it.name }.toTypedArray(),
                presets.indexOfFirst { it.id == PresetStore.active(config)?.id }
            ) { dialog, index ->
                BridgeForegroundService.selectPreset(this, presets[index].id)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .create()
            .apply {
                setOnDismissListener { finish() }
                show()
            }
    }
}
