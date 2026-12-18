package app.n0ull140.tvlink.host

import android.app.Application
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import app.tvlink.app.TvLinkApp
import app.tvlink.app.createApp
import app.tvlink.app.historyFailureMessage
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Activity-stable owner behind [TvLinkHostViewModel]: it acquires the multicast lock
 * and starts the app exactly once, forwards pause to the app's remote-input release, and
 * on true destruction releases the lock and closes the app asynchronously (the app's own
 * shared 5-second deadline bounds the close). Pure Kotlin apart from its lambdas, so the
 * lifecycle rules are unit-testable without an Android runtime.
 *
 * The close work deliberately does not run in `viewModelScope`: that scope is cancelled
 * when the ViewModel clears, which is exactly when this close starts.
 */
internal class HostAppOwner(
    private val app: TvLinkApp,
    private val acquireMulticastLock: () -> Unit,
    private val releaseMulticastLock: () -> Unit,
    private val scope: CoroutineScope,
    private val showHistoryFailure: suspend (String) -> Unit,
) {
    private val lock = Any()

    private var isClosed = false

    init {
        acquireMulticastLock()
        scope.launch { app.start() }
    }

    /** Pause (not destroy): release held remote inputs, keep cast/pickers/sessions alive. */
    fun pauseRemoteInputs() {
        app.pauseRemoteInputs()
    }

    /** True destruction: release the lock once and close the app once, asynchronously. */
    fun close() {
        val shouldClose =
            synchronized(lock) {
                if (isClosed) {
                    false
                } else {
                    isClosed = true
                    true
                }
            }
        if (!shouldClose) return
        releaseMulticastLock()
        scope.launch {
            try {
                val message = app.close().historyFailureMessage
                if (message != null) showHistoryFailure(message)
            } finally {
                scope.cancel()
            }
        }
    }
}

/**
 * Stable owner across rotations and unexpected Activity recreation: owns the platform
 * services, the [TvLinkApp], the media picker and the multicast lock for exactly the
 * ViewModel's lifetime, so startup happens
 * once instead of once per composition.
 */
class TvLinkHostViewModel(
    application: Application,
) : AndroidViewModel(application) {
    val services: AndroidPlatformServices = AndroidPlatformServices(application)

    val app: TvLinkApp = createApp(services)

    val multicastLock: MulticastLock = MulticastLock(application)

    // The owner scope is the host's own IO pool for blocking socket/file work (ADR 0001).
    @Suppress("InjectDispatcher")
    private val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val owner =
        HostAppOwner(
            app = app,
            acquireMulticastLock = { multicastLock.acquire() },
            releaseMulticastLock = { multicastLock.release() },
            scope = ownerScope,
            showHistoryFailure = { message ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(application.applicationContext, message, Toast.LENGTH_LONG).show()
                }
            },
        )

    init {
        // COMPAT(停止支持从复制投屏版本升级): 旧版本异常退出时可能留下大文件。
        ownerScope.launch { clearLegacyCastFiles(File(application.cacheDir, "cast")) }
    }

    /** Activity pause hook: releases held remote inputs without closing anything. */
    fun onHostPause() {
        owner.pauseRemoteInputs()
    }

    override fun onCleared() {
        owner.close()
        super.onCleared()
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST") // Factory is only ever asked for this ViewModel.
                override fun <T : ViewModel> create(modelClass: Class<T>): T = TvLinkHostViewModel(application) as T
            }
    }
}

internal fun clearLegacyCastFiles(directory: File) {
    directory.listFiles()?.forEach { file ->
        if (file.name.startsWith("cast-") && file.extension in setOf("cache", "tmp")) file.delete()
    }
}
