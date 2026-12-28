package com.kzan01.control

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import com.kzan01.control.bluetooth.KzBluetoothManager
import com.kzan01.control.service.KzControlService
import com.kzan01.control.ui.KzControlScreen
import com.kzan01.control.ui.KzTheme

class MainActivity : ComponentActivity() {

    private lateinit var btManager: KzBluetoothManager
    private var hasRequiredPermissions by mutableStateOf(false)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        hasRequiredPermissions = checkBluetoothPermissions()
        if (hasRequiredPermissions) {
            startControlServiceAndConnect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        btManager = KzAppHolder.getBluetoothManager(applicationContext)
        hasRequiredPermissions = checkBluetoothPermissions()
        if (!hasRequiredPermissions || !hasNotificationPermission()) {
            requestAllPermissions()
        } else {
            startControlServiceAndConnect()
        }

        setContent {
            val uiState by btManager.state.collectAsState()

            KzTheme {
                KzControlScreen(
                    state = uiState,
                    hasPermission = hasRequiredPermissions,
                    onRequestPermission = { requestAllPermissions() },
                    onRefresh = {
                        if (uiState.connectionState == com.kzan01.control.bluetooth.ConnectionState.CONNECTED_RCSP) {
                            btManager.refreshInfo()
                        } else {
                            btManager.autoFindAndConnect()
                        }
                    },
                    onSelectMode = { mode -> btManager.selectMode(mode) },
                    onVolumeChange = { pct -> btManager.setVolume(pct) },
                    onSelectDevice = { mac -> btManager.connectByAddress(mac) }
                )
            }
        }
    }

    private fun startControlServiceAndConnect() {
        btManager.autoFindAndConnect()
        if (hasNotificationPermission()) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, KzControlService::class.java)
            )
        }
    }

    private fun bluetoothPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun allPermissions(): Array<String> {
        val list = bluetoothPermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun checkBluetoothPermissions(): Boolean {
        return bluetoothPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestAllPermissions() {
        permLauncher.launch(allPermissions())
    }
}
