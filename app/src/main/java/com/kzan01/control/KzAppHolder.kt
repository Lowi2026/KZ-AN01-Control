package com.kzan01.control

import android.content.Context
import com.kzan01.control.bluetooth.KzBluetoothManager

object KzAppHolder {
    @Volatile
    private var instance: KzBluetoothManager? = null

    fun getBluetoothManager(context: Context): KzBluetoothManager {
        return instance ?: synchronized(this) {
            instance ?: KzBluetoothManager(context.applicationContext).also { instance = it }
        }
    }
}
