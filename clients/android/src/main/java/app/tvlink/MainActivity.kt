package app.tvlink

import android.net.wifi.WifiManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tvlink.platform.AndroidPlatform
import app.tvlink.ui.App
import app.tvlink.ui.AppViewModel

class MainActivity : ComponentActivity() {
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidPlatform.init(this)
        // mDNS discovery requires the multicast lock
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        multicastLock =
            wifi.createMulticastLock("tvlink-mdns").apply {
                setReferenceCounted(true)
                acquire()
            }
        setContent {
            val vm: AppViewModel = viewModel { AppViewModel() }
            App(vm)
        }
    }

    override fun onDestroy() {
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
        super.onDestroy()
    }
}
