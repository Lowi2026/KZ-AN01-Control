package com.kzan01.control.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat

class BtConnectionReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) return
        val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val name = try {
            device?.name?.lowercase()
        } catch (_: SecurityException) {
            null
        } ?: return

        if (!name.contains("an01") && !name.contains("kz")) return

        when (state) {
            BluetoothProfile.STATE_CONNECTED -> {
                val svcIntent = Intent(context, KzControlService::class.java)
                ContextCompat.startForegroundService(context, svcIntent)
            }
            BluetoothProfile.STATE_DISCONNECTED -> {
                val stopIntent = Intent(context, KzControlService::class.java).apply {
                    action = KzControlService.ACTION_STOP
                }
                context.startService(stopIntent)
            }
        }
    }
}
