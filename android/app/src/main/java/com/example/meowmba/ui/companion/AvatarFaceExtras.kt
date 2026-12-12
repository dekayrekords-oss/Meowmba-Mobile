package com.example.meowmba.ui.companion

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.billing.FacePack
import com.example.meowmba.core.billing.FacePackAccess
import com.example.meowmba.core.billing.FacePackStore
import com.example.meowmba.ui.theme.FilterChip

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun AvatarFaceExtras(
    current: AvatarStyle,
    select: (AvatarStyle) -> Unit,
    preview: @Composable (AvatarStyle) -> Unit,
) {
    if (!BuildConfig.QA_CHAT_CODING && !FacePackAccess.configured) return
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val store = remember(context) { FacePackStore(context) }
    val status by store.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, store) {
        store.connect()
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) store.restore() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            store.close()
        }
    }
    LaunchedEffect(status.owned, current) {
        if (current.pack != null && current.pack !in status.owned) select(AvatarStyle.DEFAULT)
    }
    Text("Paid face packs", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
    for (pack in FacePack.entries) {
        val options = remember(pack) { AvatarStyle.entries.filter { it.pack == pack } }
        var shown by remember(pack) { mutableStateOf(current.takeIf { it.pack == pack } ?: options.first()) }
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(pack.title, style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    options.forEach { option ->
                        FilterChip(selected = shown == option, onClick = { shown = option }, label = { Text(option.label) })
                    }
                }
                preview(shown)
                Text(shown.description, style = MaterialTheme.typography.bodySmall)
                val price = status.prices[pack]
                when {
                    pack in status.owned -> Button(onClick = { select(shown) }, enabled = current != shown) {
                        Text(if (current == shown) "Selected" else "Use this face")
                    }
                    price != null && activity != null -> Button(onClick = { store.buy(activity, pack) }) {
                        Text("Unlock · $price")
                    }
                    else -> Text("Purchases unavailable", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
    if (FacePackAccess.configured) TextButton(onClick = store::restore) { Text("Restore purchases") }
    status.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.takeUnless { it === this }?.findActivity()
    else -> null
}
