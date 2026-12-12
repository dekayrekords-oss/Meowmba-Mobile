package com.meowmba.shared

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.viewinterop.UIKitViewController
import com.meowmba.shared.ui.LivingFaces
import platform.UIKit.UIViewController

interface LivingFaceDriver {
    fun showPicker(onSelect: () -> Unit)
    fun makeFaceController(): UIViewController
    fun updateFaceController(controller: UIViewController, mood: String, speaking: Boolean, scale: Float)
}

object NativeLivingFaces {
    @OptIn(ExperimentalComposeUiApi::class)
    fun install(driver: LivingFaceDriver) {
        LivingFaces.openPicker = driver::showPicker
        LivingFaces.renderer = { modifier, mood, speaking, scale ->
            UIKitViewController(
                factory = driver::makeFaceController,
                modifier = modifier,
                update = { driver.updateFaceController(it, mood, speaking, scale) },
            )
        }
    }
}
