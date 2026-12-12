package com.example.meowmba.core.ring

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.example.meowmba.ui.companion.SmartRingScene
import com.example.meowmba.ui.theme.MeowmbaTheme

/** Dedicated setup page keeps permission requests scoped to the ring feature. */
class SmartRingActivity : ComponentActivity() {
    private val ring by lazy { AndroidSmartRing.get(this) }
    private val display by lazy { AndroidSmartRing.getDisplay(this) }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ring.permissionResult(); display.permissionResult()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        SmartRing.driver = ring
        setContent { MeowmbaTheme { SmartRingScene(onBack = ::finish) } }
    }
    override fun onResume() {
        super.onResume()
        ring.permissionRequest = { permission.launch(ring.permissions()) }
        display.permissionRequest = { permission.launch(display.permissions()) }
    }
    override fun onPause() {
        ring.setTesting(false); ring.stopSensorTest()
        ring.permissionRequest = null
        display.stopSensorTest(); display.permissionRequest = null
        super.onPause()
    }
}
