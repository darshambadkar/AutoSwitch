package com.darsh.autoswitch.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.lifecycleScope
import com.darsh.autoswitch.App
import com.darsh.autoswitch.Engine
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    /** Bumped whenever something outside Compose may have changed (permissions, Shizuku). */
    private val tick = mutableIntStateOf(0)
    private val main = Handler(Looper.getMainLooper())

    private val onBinder = Shizuku.OnBinderReceivedListener { tick.intValue++ }
    private val onDead = Shizuku.OnBinderDeadListener { tick.intValue++ }
    private val onPermission = Shizuku.OnRequestPermissionResultListener { _, _ ->
        tick.intValue++
        (application as App).shizukuReady()
        lifecycleScope.launch { Engine.arm(applicationContext, fromUi = true) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Shizuku.addBinderReceivedListenerSticky(onBinder, main)
        Shizuku.addBinderDeadListener(onDead, main)
        Shizuku.addRequestPermissionResultListener(onPermission, main)
        setContent {
            AutoSwitchTheme {
                MainScreen(tick = tick.intValue)
            }
        }
        lifecycleScope.launch { Engine.arm(applicationContext, fromUi = true) }
    }

    override fun onResume() {
        super.onResume()
        tick.intValue++
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(onBinder)
        Shizuku.removeBinderDeadListener(onDead)
        Shizuku.removeRequestPermissionResultListener(onPermission)
        super.onDestroy()
    }
}
