package com.meowmba.multi

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import com.meowmba.shared.core.AppStorage
import com.meowmba.shared.ui.CompanionScreen
import com.meowmba.shared.ui.CompanionViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Storage has no ambient context on Android, so the seam is primed here
        // before any store is constructed.
        AppStorage.init(this)
        setContent {
            // Remembered so recomposition does not build a fresh ViewModel and
            // throw away the conversation.
            val viewModel = remember { CompanionViewModel() }
            CompanionScreen(viewModel)
        }
    }
}
