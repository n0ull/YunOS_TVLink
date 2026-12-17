package app.n0ull140.tvlink

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import app.n0ull140.tvlink.host.TvLinkHost
import app.n0ull140.tvlink.host.TvLinkHostViewModel

/**
 * Launcher entry: mounts the new [TvLinkHost] under its stable ViewModel owner.
 * The multicast lock, app start and close all belong to that owner; this Activity
 * only forwards pause (release held remote inputs) and nothing else.
 */
class MainActivity : ComponentActivity() {
    private lateinit var hostViewModel: TvLinkHostViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hostViewModel =
            ViewModelProvider(this, TvLinkHostViewModel.factory(application))[TvLinkHostViewModel::class.java]
        setContent { TvLinkHost(hostViewModel) }
    }

    override fun onPause() {
        hostViewModel.onHostPause()
        super.onPause()
    }
}
