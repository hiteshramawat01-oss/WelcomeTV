package com.guestexperience.host.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.guestexperience.host.hostContainer

class MainActivity : ComponentActivity() {
    private val vm: HostViewModel by viewModels {
        viewModelFactory { initializer { HostViewModel(hostContainer) } }
    }
    private val cloudVm: CloudViewModel by viewModels {
        viewModelFactory { initializer { CloudViewModel(hostContainer) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is always dark, so the status and navigation bar icons are always light.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            HostTheme { HostRoot(vm, cloudVm) }
        }
    }

    // DNS-SD discovery runs only while the app is visible.
    override fun onStart() {
        super.onStart()
        vm.onForeground()
        cloudVm.onForeground()
    }

    override fun onStop() {
        vm.onBackground()
        super.onStop()
    }
}
