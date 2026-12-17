package io.github.davidrotner.masach

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import io.github.davidrotner.masach.ui.HomeScreen
import io.github.davidrotner.masach.ui.MasachTheme

class MainActivity : ComponentActivity() {

    private val remoteRuntime
        get() = (application as? MasachApplication)?.remoteRuntime

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawableResource(R.color.base)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        setContent {
            MasachTheme {
                HomeScreen()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        remoteRuntime?.onActivityStarted(this)
    }

    override fun onStop() {
        remoteRuntime?.onActivityStopped(this)
        io.github.davidrotner.masach.ui.updates.UpdatesProcessRegistry.onForegroundLost()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        remoteRuntime?.onWindowFocusChanged(hasFocus)
    }
}
