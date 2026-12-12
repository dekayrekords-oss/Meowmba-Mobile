package com.example.meowmba.ui.companion

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.update.*

@Composable
fun AppUpdateNotice(state: AppUpdateNoticeState, onUpdate: () -> Unit, onLater: () -> Unit) {
    if (!state.visible) return
    Card(Modifier.widthIn(max = 480.dp).fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Meowmba update available", style = MaterialTheme.typography.titleMedium)
            Text("Get the latest version from Google Play.", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onUpdate) { Text("Update") }
                TextButton(onClick = onLater) { Text("Later") }
            }
        }
    }
}

internal fun openPlayUpdateListing(context: Context) {
    val opened = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${context.packageName}"))
            .setPackage("com.android.vending"))
    }.isSuccess || runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=${context.packageName}")))
    }.isSuccess
    if (!opened) Toast.makeText(context, "Unable to open Google Play.", Toast.LENGTH_SHORT).show()
}
