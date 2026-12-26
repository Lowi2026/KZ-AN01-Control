package com.kzan01.control

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.kzan01.control.bluetooth.KzBluetoothManager
import com.kzan01.control.ui.KzControlScreen

class MainActivity : ComponentActivity() {

    private lateinit var btManager: KzBluetoothManager
    private var hasBtPermission by mutableStateOf(false)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasBtPermission = results.values.all { it }
        if (hasBtPermission) {
            btManager.autoFindAndConnect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        btManager = KzBluetoothManager(applicationContext)
        hasBtPermission = checkBluetoothPermissions()
        if (!hasBtPermission) {
            requestBluetoothPermissions()
        } else {
            btManager.autoFindAndConnect()
        }

        setContent {
            val context = LocalContext.current
            val darkTheme = isSystemInDarkTheme()
            val colorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                if (darkTheme) darkColorScheme() else lightColorScheme()
            }

            val uiState by btManager.state.collectAsState()

            MaterialTheme(colorScheme = colorScheme) {
                KzControlScreen(
                    state = uiState,
                    hasPermission = hasBtPermission,
                    onRequestPermission = { requestBluetoothPermissions() },
                    onRefresh = {
                        if (uiState.deviceAddress != null) {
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

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun checkBluetoothPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBluetoothPermissions() {
        permLauncher.launch(requiredPermissions())
    }

    override fun onDestroy() {
        super.onDestroy()
        btManager.release()
    }
}
