package com.example.meowmba.ui.companion

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast

/** Android owns confirmation and decides which packages can be removed. */
internal fun requestAppUninstall(context: Context, packageName: String) {
    val intent = Intent(Intent.ACTION_DELETE, Uri.fromParts("package", packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, "Open App info to manage or uninstall this app.", Toast.LENGTH_LONG).show()
        openDrawerAppInfo(context, packageName)
    }
}

internal fun openDrawerAppInfo(context: Context, packageName: String) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { Toast.makeText(context, "Android could not open this app's settings.", Toast.LENGTH_LONG).show() }
}
