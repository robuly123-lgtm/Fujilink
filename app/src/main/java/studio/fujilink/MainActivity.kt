package studio.fujilink

import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.Color
import studio.fujilink.ui.FujilinkApp

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val hub get() = (application as Fujilink).hub
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) hub.offerModes()
        val dark = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = dark, navigationBarStyle = dark)
        window.isNavigationBarContrastEnforced = false
        setContent {
            Surface(color = Color.Black, contentColor = Color.White) { FujilinkApp(vm) }
        }
    }

    override fun onStart() {
        super.onStart()
        hub.discover()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_MAIN) hub.offerModes()
        if (intent.action == Intent.ACTION_MAIN || intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED)
            vm.openMonitor()
        hub.discover()
    }
}
