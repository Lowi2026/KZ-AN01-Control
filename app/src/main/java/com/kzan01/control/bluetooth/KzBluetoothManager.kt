package com.kzan01.control.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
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
import java.util.UUID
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
    private var leScanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null

    private var sppSocket: BluetoothSocket? = null
    private var sppOut: OutputStream? = null
    private var sppIn: InputStream? = null
    private var sppThread: Thread? = null

    private var a2dpProxy: BluetoothA2dp? = null
    private var targetDevice: BluetoothDevice? = null

    private var auth: RcspAuth? = null
    private var authRandom: ByteArray? = null
    @Volatile private var authDone = false
    @Volatile private var authInProgress = false
    @Volatile private var rcspSeen = false
    private val seq = AtomicInteger(1)
    private val rxBuffer = ByteArrayOutputStream()
    private val writeLock = Any()

    private val sppUuidCandidates = listOf(
        JlProtocol.SVC_UUID,
        JlProtocol.SVC_ALT_UUID,
        UUID.fromString("0000fe01-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("00001107-d102-11e1-9b23-00025b00a5a5"),
        JlProtocol.SPP_UUID
    )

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
        rcspSeen = false
        rxBuffer.reset()

        _state.update {
            it.copy(
                deviceName = device.name ?: "KZ AN01",
                deviceAddress = device.address,
                connectionState = ConnectionState.CONNECTING,
                transportLabel = "Buscando enlace RCSP...",
                statusLog = "Conectando con ${device.name ?: device.address}"
            )
        }

        // 1. Try direct BLE GATT on the device MAC
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)

        // 2. Also scan BLE in case the earbuds advertise BLE on a different MAC than Classic A2DP
        startBleScanForTarget()

        // 3. Fallback to JieLi Classic SPP if BLE GATT hasn't connected within 3s
        scope.launch {
            delay(3000)
            if (writeChar == null && !rcspSeen && sppOut == null && targetDevice?.address == device.address) {
                _state.update { it.copy(statusLog = "Intentando enlace Classic SPP JieLi...") }
                openSppFallback(device)
            }
        }
    }

    private fun startBleScanForTarget() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        leScanner = scanner
        stopBleScan()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (writeChar != null || rcspSeen) {
                    stopBleScan()
                    return
                }
                val dev = result.device ?: return
                val name = (result.scanRecord?.deviceName ?: dev.name ?: "").lowercase()
                val hasJlUuid = result.scanRecord?.serviceUuids?.any {
                    it.uuid == JlProtocol.SVC_UUID || it.uuid == JlProtocol.SVC_ALT_UUID
                } == true
                if (name.contains("an01") || name.contains("kz") || hasJlUuid) {
                    stopBleScan()
                    if (dev.address != targetDevice?.address) {
                        _state.update { it.copy(statusLog = "BLE encontrado en ${dev.address}, conectando...") }
                        try { gatt?.disconnect(); gatt?.close() } catch (_: Throwable) {}
                        gatt = dev.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                    }
                }
            }
        }
        scanCallback = cb
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, cb)
            scope.launch {
                delay(8000)
                stopBleScan()
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopBleScan() {
        val cb = scanCallback ?: return
        scanCallback = null
        try {
            leScanner?.stopScan(cb)
        } catch (_: Throwable) {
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
            stopBleScan()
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
                startAuth(viaSpp = false)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == JlProtocol.CCCD_UUID && status == BluetoothGatt.GATT_SUCCESS) {
                startAuth(viaSpp = false)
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
            if (writeChar != null || rcspSeen) return@execute
            try {
                adapter?.cancelDiscovery()
            } catch (_: Throwable) {
            }

            val candidates = LinkedHashSet<UUID>(sppUuidCandidates)
            try {
                device.uuids?.forEach { p ->
                    val u = p?.uuid ?: return@forEach
                    val s = u.toString().lowercase()
                    if (!s.startsWith("0000110b") && !s.startsWith("0000110e") &&
                        !s.startsWith("0000111e") && !s.startsWith("00001108") &&
                        !s.startsWith("0000110c") && !s.startsWith("0000110f")
                    ) {
                        candidates.add(u)
                    }
                }
            } catch (_: Throwable) {
            }

            for (uuid in candidates) {
                if (writeChar != null || rcspSeen) return@execute
                if (tryConnectSpp(device, uuid, insecure = false) ||
                    tryConnectSpp(device, uuid, insecure = true)
                ) {
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.CONNECTED_A2DP_ONLY,
                            transportLabel = "Classic SPP conectado · Autenticando",
                            statusLog = "SPP conectado (${uuid.toString().substring(0, 8)}), autenticando..."
                        )
                    }
                    // Reset auth flags so SPP starts fresh
                    authDone = false
                    authInProgress = false
                    startAuth(viaSpp = true)
                    return@execute
                }
            }

            _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    transportLabel = "Solo audio A2DP (sin RCSP)",
                    statusLog = "No se pudo abrir canal RCSP BLE ni SPP"
                )
            }
        }
    }

    private fun tryConnectSpp(device: BluetoothDevice, uuid: UUID, insecure: Boolean): Boolean {
        var sock: BluetoothSocket? = null
        return try {
            sock = if (insecure) {
                device.createInsecureRfcommSocketToServiceRecord(uuid)
            } else {
                device.createRfcommSocketToServiceRecord(uuid)
            }
            val target = sock
            val killer = Thread {
                try {
                    Thread.sleep(2500)
                    if (!target.isConnected) {
                        try { target.close() } catch (_: Throwable) {}
                    }
                } catch (_: InterruptedException) {}
            }.apply { isDaemon = true; start() }

            sock.connect()
            killer.interrupt()

            sppSocket = sock
            sppOut = sock.outputStream
            sppIn = sock.inputStream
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
            }.apply { isDaemon = true; start() }
            true
        } catch (_: Throwable) {
            try { sock?.close() } catch (_: Throwable) {}
            false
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

    private fun startAuth(viaSpp: Boolean) {
        if (authDone) {
            afterAuth()
            return
        }
        if (authInProgress) return
        authInProgress = true
        io.execute {
            var sent = false
            try {
                val a = ensureAuth()
                if (a != null) {
                    val rand = a.getRandomAuthData()
                    authRandom = rand
                    if (rand != null && rand.isNotEmpty()) {
                        sent = writeRaw(rand)
                    }
                }
            } catch (_: Throwable) {
            }

            // Match BleBridge.java: if chip doesn't reply AUTH_OK within 1.6s, proceed to query info anyway
            try {
                Thread.sleep(if (sent) 1600 else 300)
            } catch (_: InterruptedException) {
            }

            if (!authDone && (writeChar != null || sppOut != null)) {
                _state.update {
                    it.copy(
                        statusLog = if (viaSpp) {
                            "Sin respuesta auth SPP, consultando RCSP directo..."
                        } else {
                            "Sin respuesta auth BLE, consultando RCSP directo..."
                        }
                    )
                }
                afterAuth()
            } else if (!authDone) {
                authInProgress = false
            }
        }
    }

    private fun afterAuth() {
        authDone = true
        authInProgress = false
        _state.update {
            it.copy(
                connectionState = ConnectionState.CONNECTED_RCSP,
                transportLabel = if (sppOut != null) "Conectado · Classic SPP RCSP" else "Conectado · BLE RCSP",
                statusLog = "Enlace RCSP listo"
            )
        }
        refreshInfo()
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
            afterAuth()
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
        if (pkt.size < 9) return
        rcspSeen = true
        if (!authDone) {
            afterAuth()
        }
        val flags = pkt[3].toInt() and 0xFF
        val opcode = pkt[4].toInt() and 0xFF
        val isCmd = (flags and 0x80) != 0
        val off = if (isCmd) 8 else 9
        if (off >= pkt.size - 1) return
        val param = pkt.copyOfRange(off, pkt.size - 1)

        when (opcode) {
            JlProtocol.CMD_GET_SYS_INFO, JlProtocol.CMD_SET_SYS_INFO -> parseSysInfo(param)
            JlProtocol.CMD_ADV_GET_INFO, JlProtocol.CMD_ADV_SETTINGS -> parseAdvInfo(param)
        }
    }

    private fun parseSysInfo(param: ByteArray) {
        if (param.size < 2) return
        val b0 = param[0].toInt() and 0xFF
        val skip = b0 == 0xFF || b0 == 0x00
        if (!parseSys(param, skip) && skip) {
            parseSys(param, false)
        }
    }

    private fun parseSys(param: ByteArray, skipFunc: Boolean): Boolean {
        var idx = if (skipFunc && param.size >= 3) 1 else 0
        var parsedAny = false
        while (idx + 2 <= param.size) {
            val size = param[idx].toInt() and 0xFF
            val type = param[idx + 1].toInt() and 0xFF
            if (size < 1 || idx + 1 + size > param.size) break
            val value = param.copyOfRange(idx + 2, idx + 1 + size)
            when (type) {
                JlProtocol.ATTR_BATTERY -> if (value.isNotEmpty()) {
                    parsedAny = true
                    val l = value[0].toInt() and 0xFF
                    val r = if (value.size > 1) value[1].toInt() and 0xFF else l
                    val c = if (value.size > 2) value[2].toInt() and 0xFF else null
                    _state.update {
                        it.copy(battery = it.battery.copy(left = l, right = r, caseLevel = c))
                    }
                }
                JlProtocol.ATTR_NOISE -> if (value.isNotEmpty()) {
                    parsedAny = true
                    val modeCode = value[0].toInt() and 0xFF
                    val resolved = when (modeCode) {
                        1 -> SoundMode.ANC
                        2 -> SoundMode.TRANSPARENCY
                        else -> if (_state.value.gamingEnabled) SoundMode.GAMING else SoundMode.STANDARD
                    }
                    _state.update { it.copy(activeMode = resolved) }
                }
                JlProtocol.ATTR_VOLUME -> if (value.isNotEmpty()) {
                    parsedAny = true
                    val step = (value[0].toInt() and 0xFF).coerceIn(0, 31)
                    val pct = (step * 100) / 31
                    _state.update { it.copy(volumePercent = pct) }
                }
            }
            idx += 1 + size
        }
        return parsedAny
    }

    private fun parseAdvInfo(param: ByteArray) {
        var idx = 0
        while (idx + 2 <= param.size) {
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
        stopBleScan()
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
        rcspSeen = false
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
