package com.kzan01.control.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.kzan01.control.KzAppHolder
import com.kzan01.control.MainActivity
import com.kzan01.control.bluetooth.ConnectionState
import com.kzan01.control.bluetooth.KzUiState
import com.kzan01.control.bluetooth.SoundMode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

class KzControlService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val btManager = KzAppHolder.getBluetoothManager(this)
        val initialNotif = buildNotification(btManager.state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                initialNotif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIF_ID, initialNotif)
        }

        scope.launch {
            btManager.state.collectLatest { uiState ->
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(uiState))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val btManager = KzAppHolder.getBluetoothManager(this)
        when (intent?.action) {
            ACTION_MODE_ANC -> btManager.selectMode(
                if (btManager.state.value.activeMode == SoundMode.ANC) SoundMode.STANDARD else SoundMode.ANC
            )
            ACTION_MODE_TRANSPARENCY -> btManager.selectMode(
                if (btManager.state.value.activeMode == SoundMode.TRANSPARENCY) SoundMode.STANDARD else SoundMode.TRANSPARENCY
            )
            ACTION_MODE_GAMING -> btManager.selectMode(
                if (btManager.state.value.activeMode == SoundMode.GAMING) SoundMode.STANDARD else SoundMode.GAMING
            )
            ACTION_MODE_STANDARD -> btManager.selectMode(SoundMode.STANDARD)
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (btManager.state.value.connectionState == ConnectionState.DISCONNECTED) {
                    btManager.autoFindAndConnect()
                }
            }
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Estado de KZ AN01",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Muestra la batería (L/R/Estuche) y controles rápidos mientras los KZ AN01 están conectados"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(state: KzUiState): Notification {
        val modeName = when (state.activeMode) {
            SoundMode.ANC -> "ANC"
            SoundMode.TRANSPARENCY -> "Transparencia"
            SoundMode.GAMING -> "Gaming"
            SoundMode.STANDARD -> "Estándar"
        }

        val batteryLine = buildString {
            val l = state.battery.left
            val r = state.battery.right
            val c = state.battery.caseLevel
            val hfp = state.battery.hfpGlobal
            when {
                l != null || r != null || c != null -> {
                    append("L ${l?.let { "$it%" } ?: "--"}")
                    append("  •  R ${r?.let { "$it%" } ?: "--"}")
                    append("  •  Estuche ${c?.let { "$it%" } ?: "--"}")
                }
                hfp != null -> append("Batería general: $hfp%")
                state.connectionState == ConnectionState.DISCONNECTED -> append("Desconectado")
                else -> append("Leyendo batería...")
            }
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Standard system-styled notification without setColorized(true) or opaque RemoteViews
        // so HyperOS 4 renders it with native translucent blur and adaptive light/dark contrast.
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("${state.deviceName} · $modeName")
            .setContentText(batteryLine)
            .setSubText(state.transportLabel)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$batteryLine\nModo activo: $modeName\nEnlace: ${state.transportLabel}")
            )
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        builder.addAction(
            0,
            if (state.activeMode == SoundMode.ANC) "✓ ANC" else "ANC",
            actionPendingIntent(ACTION_MODE_ANC, 1)
        )
        builder.addAction(
            0,
            if (state.activeMode == SoundMode.TRANSPARENCY) "✓ Transp." else "Transp.",
            actionPendingIntent(ACTION_MODE_TRANSPARENCY, 2)
        )
        builder.addAction(
            0,
            if (state.activeMode == SoundMode.GAMING) "✓ Estándar" else "Gaming",
            actionPendingIntent(
                if (state.activeMode == SoundMode.GAMING) ACTION_MODE_STANDARD else ACTION_MODE_GAMING,
                3
            )
        )

        return builder.build()
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, KzControlService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    companion object {
        private const val CHANNEL_ID = "kz_an01_status"
        private const val NOTIF_ID = 1001

        const val ACTION_MODE_ANC = "com.kzan01.control.ACTION_MODE_ANC"
        const val ACTION_MODE_TRANSPARENCY = "com.kzan01.control.ACTION_MODE_TRANSPARENCY"
        const val ACTION_MODE_GAMING = "com.kzan01.control.ACTION_MODE_GAMING"
        const val ACTION_MODE_STANDARD = "com.kzan01.control.ACTION_MODE_STANDARD"
        const val ACTION_STOP = "com.kzan01.control.ACTION_STOP"
    }
}
