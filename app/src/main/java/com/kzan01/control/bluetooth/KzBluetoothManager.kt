package com.kzan01.control.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import com.jieli.bluetooth.impl.RcspAuth
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED_A2DP_ONLY,
    CONNECTED_RCSP
}

data class KzUiState(
    val deviceName: String = "KZ AN01",
    val deviceAddress: String? = null,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val transportLabel: String = "Sin conexión",
    val activeMode: SoundMode = SoundMode.STANDARD,
    val gamingEnabled: Boolean = false,
    val battery: BatteryState = BatteryState(),
    val volumePercent: Int = 65,
    val statusLog: String = "Listo para conectar con KZ AN01",
    val bondedDevices: List<Pair<String, String>> = emptyList()
)

@SuppressLint("MissingPermission")
class KzBluetoothManager(private val context: Context) {

    private val _state = MutableStateFlow(KzUiState())
    val state: StateFlow<KzUiState> = _state.asStateFlow()

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val io = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var sppSocket: BluetoothSocket? = null
    private var sppOut: OutputStream? = null
    private var sppIn: InputStream? = null
    private var sppThread: Thread? = null

    private var a2dpProxy: BluetoothA2dp? = null
    private var targetDevice: BluetoothDevice? = null

    private var auth: RcspAuth? = null
    private var authRandom: ByteArray? = null
    private var authDone = false
    private var authInProgress = false
    private val seq = AtomicInteger(1)
    private val rxBuffer = ByteArrayOutputStream()
    private val writeLock = Any()

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val stateInt = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    val dev = getParcelableDevice(intent)
                    if (dev != null && isMatchingDevice(dev)) {
                        if (stateInt == BluetoothProfile.STATE_CONNECTED) {
                            connectToDevice(dev)
                        } else if (stateInt == BluetoothProfile.STATE_DISCONNECTED) {
                            disconnect()
                        }
                    }
                }
                "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED" -> {
                    val dev = getParcelableDevice(intent)
                    val level = intent.getIntExtra("android.bluetooth.device.extra.BATTERY_LEVEL", -1)
                    if (dev != null && isMatchingDevice(dev) && level in 0..100) {
                        _state.update { it.copy(battery = it.battery.copy(hfpGlobal = level)) }
                    }
                }
            }
        }
    }

    init {
        registerReceivers()
        setupA2dpProxy()
        refreshVolumeFromSystem()
    }

    private fun getParcelableDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun registerReceivers() {
        val filter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(btReceiver, filter)
        }
    }

    private fun setupA2dpProxy() {
        adapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                if (profile == BluetoothProfile.A2DP) {
                    a2dpProxy = proxy as? BluetoothA2dp
                    autoFindAndConnect()
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.A2DP) a2dpProxy = null
            }
        }, BluetoothProfile.A2DP)
    }

    fun refreshBondedDevices() {
        val bonded = adapter?.bondedDevices?.map {
            (it.name ?: "Dispositivo BT") to it.address
        } ?: emptyList()
        _state.update { it.copy(bondedDevices = bonded) }
    }

    fun autoFindAndConnect() {
        refreshBondedDevices()
        val connectedA2dp = try {
            a2dpProxy?.connectedDevices?.firstOrNull { isMatchingDevice(it) }
        } catch (_: Throwable) {
            null
        }
        val candidate = connectedA2dp ?: adapter?.bondedDevices?.firstOrNull { isMatchingDevice(it) }
        if (candidate != null) {
            connectToDevice(candidate)
        } else {
            _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    statusLog = "No se encontró KZ AN01 emparejado. Selecciónalo manualmente."
                )
            }
        }
    }

    fun connectByAddress(address: String) {
        val dev = adapter?.getRemoteDevice(address) ?: return
        connectToDevice(dev)
    }

    private fun isMatchingDevice(device: BluetoothDevice): Boolean {
        val n = device.name?.lowercase() ?: return false
        return n.contains("an01") || n.contains("kz")
    }

    fun connectToDevice(device: BluetoothDevice) {
        disconnectInternal(keepStateReset = false)
        targetDevice = device
        authDone = false
        authInProgress = false
        rxBuffer.reset()

        _state.update {
            it.copy(
                deviceName = device.name ?: "KZ AN01",
                deviceAddress = device.address,
                connectionState = ConnectionState.CONNECTING,
                transportLabel = "Conectando BLE GATT...",
                statusLog = "Iniciando enlace RCSP con ${device.name ?: device.address}"
            )
        }

        // Try BLE GATT first (standard for JieLi TWS/hooks like KZ AN01)
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)

        // Fallback to Classic SPP if BLE GATT doesn't authenticate within 4s
        scope.launch {
            delay(4000)
            if (!authDone && sppOut == null && targetDevice?.address == device.address) {
                _state.update { it.copy(statusLog = "BLE sin respuesta RCSP, intentando Classic SPP...") }
                openSppFallback(device)
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.CONNECTED_A2DP_ONLY,
                        transportLabel = "BLE conectado · Descubriendo servicios",
                        statusLog = "GATT conectado, buscando servicio AE00/AE80..."
                    )
                }
                g.requestMtu(247)
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (sppOut == null) {
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.DISCONNECTED,
                            transportLabel = "Desconectado",
                            statusLog = "Enlace BLE cerrado (status=$status)"
                        )
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val svc = g.getService(JlProtocol.SVC_UUID) ?: g.getService(JlProtocol.SVC_ALT_UUID)
            if (svc == null) {
                _state.update { it.copy(statusLog = "Servicio JieLi AE00/AE80 no encontrado en BLE") }
                return
            }
            val wr = svc.getCharacteristic(JlProtocol.WRITE_UUID) ?: svc.getCharacteristic(JlProtocol.WRITE_ALT_UUID)
            val nt = svc.getCharacteristic(JlProtocol.NOTIFY_UUID) ?: svc.getCharacteristic(JlProtocol.NOTIFY_ALT_UUID)
            if (wr == null || nt == null) return

            writeChar = wr
            g.setCharacteristicNotification(nt, true)
            val cccd = nt.getDescriptor(JlProtocol.CCCD_UUID)
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            } else {
                startAuth()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == JlProtocol.CCCD_UUID && status == BluetoothGatt.GATT_SUCCESS) {
                startAuth()
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            onIncomingBytes(data)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            onIncomingBytes(value)
        }
    }

    private fun openSppFallback(device: BluetoothDevice) {
        io.execute {
            try {
                val sock = device.createRfcommSocketToServiceRecord(JlProtocol.SPP_UUID)
                adapter?.cancelDiscovery()
                sock.connect()
                sppSocket = sock
                sppOut = sock.outputStream
                sppIn = sock.inputStream
                _state.update {
                    it.copy(
                        transportLabel = "Classic SPP conectado · Autenticando",
                        statusLog = "SPP abierto, iniciando handshake RCSP..."
                    )
                }
                startAuth()
                sppThread = Thread {
                    val buf = ByteArray(1024)
                    try {
                        while (sppIn != null) {
                            val n = sppIn?.read(buf) ?: -1
                            if (n <= 0) break
                            onIncomingBytes(buf.copyOfRange(0, n))
                        }
                    } catch (_: Throwable) {
                    }
                }.apply { start() }
            } catch (e: Throwable) {
                _state.update {
                    it.copy(statusLog = "SPP falló: ${e.message ?: "no disponible"}")
                }
            }
        }
    }

    private fun ensureAuth(): RcspAuth? {
        if (auth == null) {
            try {
                auth = RcspAuth().apply { nativeInit() }
            } catch (e: Throwable) {
                _state.update { it.copy(statusLog = "Error cargando libjl_bluetooth.so: ${e.message}") }
            }
        }
        return auth
    }

    private fun startAuth() {
        if (authDone || authInProgress) return
        authInProgress = true
        io.execute {
            val a = ensureAuth() ?: return@execute
            val rand = a.getRandomAuthData()
            authRandom = rand
            if (rand != null && rand.isNotEmpty()) {
                writeRaw(rand)
            }
        }
    }

    private fun onIncomingBytes(chunk: ByteArray) {
        synchronized(rxBuffer) {
            rxBuffer.write(chunk)
            val d = rxBuffer.toByteArray()
            var i = 0
            while (i < d.size) {
                if (i + 7 < d.size &&
                    d[i] == JlProtocol.PRE0 &&
                    d[i + 1] == JlProtocol.PRE1 &&
                    d[i + 2] == JlProtocol.PRE2
                ) {
                    val end = (i + 7 until d.size).firstOrNull { d[it] == JlProtocol.END } ?: -1
                    if (end < 0) break
                    handleRcspFrame(d.copyOfRange(i, end + 1))
                    i = end + 1
                    continue
                }
                val left = d.size - i
                if (left >= 5 && d[i] == 2.toByte()) {
                    val frame = d.copyOfRange(i, i + 5)
                    handleAuthBytes(frame)
                    i += 5
                    continue
                }
                if (left >= 17 && (d[i] == 0.toByte() || d[i] == 1.toByte())) {
                    val frame = d.copyOfRange(i, i + 17)
                    handleAuthBytes(frame)
                    i += 17
                    continue
                }
                if (left < 17) break
                i++
            }
            rxBuffer.reset()
            if (i < d.size) rxBuffer.write(d, i, d.size - i)
        }
    }

    private fun handleAuthBytes(b: ByteArray) {
        if (authDone) return
        val a = auth ?: return
        if (b.contentEquals(JlProtocol.AUTH_OK)) {
            authDone = true
            authInProgress = false
            _state.update {
                it.copy(
                    connectionState = ConnectionState.CONNECTED_RCSP,
                    transportLabel = if (sppOut != null) "Conectado · Classic SPP RCSP" else "Conectado · BLE RCSP",
                    statusLog = "Autenticación JieLi completada"
                )
            }
            refreshInfo()
            return
        }
        if (b.size == 17 && b[0] == 1.toByte() && authRandom != null) {
            val expected = a.getEncryptedAuthData(authRandom)
            if (expected != null && expected.contentEquals(b)) {
                io.execute { writeRaw(JlProtocol.AUTH_OK) }
            }
            return
        }
        if (b.size == 17 && b[0] == 0.toByte()) {
            val enc = a.getEncryptedAuthData(b)
            if (enc != null) {
                io.execute { writeRaw(enc) }
            }
        }
    }

    private fun handleRcspFrame(pkt: ByteArray) {
        if (pkt.size < 10) return
        val flags = pkt[3].toInt() and 0xFF
        val opcode = pkt[4].toInt() and 0xFF
        val len = ((pkt[5].toInt() and 0xFF) shl 8) or (pkt[6].toInt() and 0xFF)
        val isResponse = (flags and 0x80) == 0
        val headerOverhead = if (isResponse) 2 else 1 // sn + status (if response)
        val paramStart = 7 + headerOverhead
        val paramEnd = (7 + len).coerceAtMost(pkt.size - 1)
        if (paramStart > paramEnd) return
        val param = pkt.copyOfRange(paramStart, paramEnd)

        when (opcode) {
            JlProtocol.CMD_GET_SYS_INFO, JlProtocol.CMD_SET_SYS_INFO -> parseSysInfo(param)
            JlProtocol.CMD_ADV_GET_INFO, JlProtocol.CMD_ADV_SETTINGS -> parseAdvInfo(param)
        }
    }

    private fun parseSysInfo(param: ByteArray) {
        if (param.isEmpty()) return
        var idx = 1 // skip function byte (0xFF)
        while (idx + 1 < param.size) {
            val size = param[idx].toInt() and 0xFF
            val type = param[idx + 1].toInt() and 0xFF
            if (size < 1 || idx + 1 + size > param.size) break
            val value = param.copyOfRange(idx + 2, idx + 1 + size)
            when (type) {
                JlProtocol.ATTR_BATTERY -> if (value.isNotEmpty()) {
                    val l = value[0].toInt() and 0xFF
                    val r = if (value.size > 1) value[1].toInt() and 0xFF else l
                    val c = if (value.size > 2) value[2].toInt() and 0xFF else null
                    _state.update {
                        it.copy(battery = it.battery.copy(left = l, right = r, caseLevel = c))
                    }
                }
                JlProtocol.ATTR_NOISE -> if (value.isNotEmpty()) {
                    val modeCode = value[0].toInt() and 0xFF
                    val resolved = when (modeCode) {
                        1 -> SoundMode.ANC
                        2 -> SoundMode.TRANSPARENCY
                        else -> if (_state.value.gamingEnabled) SoundMode.GAMING else SoundMode.STANDARD
                    }
                    _state.update { it.copy(activeMode = resolved) }
                }
                JlProtocol.ATTR_VOLUME -> if (value.isNotEmpty()) {
                    val step = (value[0].toInt() and 0xFF).coerceIn(0, 31)
                    val pct = (step * 100) / 31
                    _state.update { it.copy(volumePercent = pct) }
                }
            }
            idx += 1 + size
        }
    }

    private fun parseAdvInfo(param: ByteArray) {
        var idx = 0
        while (idx + 1 < param.size) {
            val size = param[idx].toInt() and 0xFF
            val type = param[idx + 1].toInt() and 0xFF
            if (size < 1 || idx + 1 + size > param.size) break
            val value = param.copyOfRange(idx + 2, idx + 1 + size)
            if (type == JlProtocol.ADV_WORK && value.isNotEmpty()) {
                val isGaming = (value[0].toInt() and 0xFF) == 2
                _state.update {
                    it.copy(
                        gamingEnabled = isGaming,
                        activeMode = if (isGaming) SoundMode.GAMING else it.activeMode
                    )
                }
            }
            idx += 1 + size
        }
    }

    fun refreshInfo() {
        if (!authDone) return
        io.execute {
            writeRaw(JlProtocol.getInfo(nextSn()))
            Thread.sleep(150)
            writeRaw(JlProtocol.getAdvAll(nextSn()))
        }
    }

    fun selectMode(mode: SoundMode) {
        _state.update { it.copy(activeMode = mode) }
        if (!authDone) {
            _state.update { it.copy(statusLog = "Modo ${mode.name} seleccionado (sin enlace RCSP activo)") }
            return
        }
        io.execute {
            when (mode) {
                SoundMode.GAMING -> {
                    _state.update { it.copy(gamingEnabled = true, statusLog = "Enviando ADV_WORK=2 (Modo Gaming)") }
                    writeRaw(JlProtocol.setWorkMode(gaming = true, sn = nextSn()))
                }
                SoundMode.ANC, SoundMode.TRANSPARENCY, SoundMode.STANDARD -> {
                    if (_state.value.gamingEnabled) {
                        writeRaw(JlProtocol.setWorkMode(gaming = false, sn = nextSn()))
                        Thread.sleep(120)
                    }
                    _state.update {
                        it.copy(
                            gamingEnabled = false,
                            statusLog = "Enviando ATTR_NOISE=${mode.ancValue} (${mode.name})"
                        )
                    }
                    writeRaw(JlProtocol.setAncMode(mode.ancValue, nextSn()))
                }
            }
        }
    }

    fun setVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        _state.update { it.copy(volumePercent = clamped) }
        if (authDone) {
            val step = (clamped * 31) / 100
            io.execute { writeRaw(JlProtocol.setVolume(step, nextSn())) }
        } else {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = (clamped * max) / 100
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
    }

    private fun refreshVolumeFromSystem() {
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        _state.update { it.copy(volumePercent = (cur * 100) / max) }
    }

    private fun nextSn(): Int = seq.getAndIncrement() and 0xFF

    private fun writeRaw(bytes: ByteArray): Boolean {
        synchronized(writeLock) {
            sppOut?.let { out ->
                return try {
                    out.write(bytes)
                    out.flush()
                    true
                } catch (_: Throwable) {
                    false
                }
            }
            val g = gatt ?: return false
            val ch = writeChar ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                ch.value = bytes
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
        }
    }

    fun disconnect() {
        disconnectInternal(keepStateReset = true)
    }

    private fun disconnectInternal(keepStateReset: Boolean) {
        try { gatt?.disconnect(); gatt?.close() } catch (_: Throwable) {}
        gatt = null
        writeChar = null
        try { sppSocket?.close() } catch (_: Throwable) {}
        sppSocket = null
        sppOut = null
        sppIn = null
        sppThread?.interrupt()
        sppThread = null
        authDone = false
        authInProgress = false
        if (keepStateReset) {
            _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    transportLabel = "Desconectado",
                    statusLog = "Desconectado de KZ AN01"
                )
            }
        }
    }

    fun release() {
        disconnect()
        try { context.unregisterReceiver(btReceiver) } catch (_: Throwable) {}
        scope.cancel()
        io.shutdownNow()
    }
}
