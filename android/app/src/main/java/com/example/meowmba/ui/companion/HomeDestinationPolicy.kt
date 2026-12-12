package com.example.meowmba.ui.companion

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.example.meowmba.core.setup.WirelessAvatarMonitor

internal object HomeDestinationPolicy {
    fun destination(current: AppTheme, manualAvatar: Boolean, docked: Boolean): AppTheme =
        if (docked) AppTheme.COMPANION
        else if (manualAvatar && current in setOf(AppTheme.COMPANION, AppTheme.PROFESSIONAL)) current
        else AppTheme.FLOW

    /** USB debugging/ordinary wired charging is not a dock. Existing charger opt-in is respected. */
    fun docked(context: Context): Boolean = runCatching {
        val dock = context.registerReceiver(null, IntentFilter(Intent.ACTION_DOCK_EVENT))
            ?.getIntExtra(Intent.EXTRA_DOCK_STATE, Intent.EXTRA_DOCK_STATE_UNDOCKED) ?: Intent.EXTRA_DOCK_STATE_UNDOCKED
        if (dock != Intent.EXTRA_DOCK_STATE_UNDOCKED) true
        else {
            val enabled = context.getSharedPreferences(WirelessAvatarMonitor.PREFS, Context.MODE_PRIVATE)
                .getBoolean(WirelessAvatarMonitor.ENABLED, false)
            val plugged = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            enabled && plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0
        }
    }.getOrDefault(false)
}
