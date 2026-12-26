package com.kzan01.control.bluetooth

import java.util.UUID

enum class SoundMode(val ancValue: Int) {
    STANDARD(0),
    ANC(1),
    TRANSPARENCY(2),
    GAMING(0) // Gaming uses ADV_WORK = 2, and typically standard ANC off
}

data class BatteryState(
    val left: Int? = null,
    val right: Int? = null,
    val caseLevel: Int? = null,
    val hfpGlobal: Int? = null
)

object JlProtocol {
    val SVC_UUID: UUID = UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb")
    val WRITE_UUID: UUID = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb")
    val NOTIFY_UUID: UUID = UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb")

    val SVC_ALT_UUID: UUID = UUID.fromString("0000ae80-0000-1000-8000-00805f9b34fb")
    val WRITE_ALT_UUID: UUID = UUID.fromString("0000ae81-0000-1000-8000-00805f9b34fb")
    val NOTIFY_ALT_UUID: UUID = UUID.fromString("0000ae82-0000-1000-8000-00805f9b34fb")

    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    const val PRE0: Byte = 0xFE.toByte()
    const val PRE1: Byte = 0xDC.toByte()
    const val PRE2: Byte = 0xBA.toByte()
    const val END: Byte = 0xEF.toByte()

    const val CMD_GET_SYS_INFO = 0x07
    const val CMD_SET_SYS_INFO = 0x08
    const val CMD_ADV_SETTINGS = 0xC0
    const val CMD_ADV_GET_INFO = 0xC1

    const val FUNC_PUBLIC = 0xFF

    const val ATTR_BATTERY = 0
    const val ATTR_VOLUME = 1
    const val ATTR_NOISE = 13

    const val ADV_WORK = 5

    val AUTH_OK = byteArrayOf(2, 'p'.code.toByte(), 'a'.code.toByte(), 's'.code.toByte(), 's'.code.toByte())

    fun pack(opcode: Int, param: ByteArray, sn: Int, needResp: Boolean = true): ByteArray {
        val paramLen = 1 + param.size
        var flags = 0x80
        if (needResp) flags = flags or 0x40
        val out = ByteArray(4 + paramLen + 4)
        out[0] = PRE0
        out[1] = PRE1
        out[2] = PRE2
        out[3] = flags.toByte()
        out[4] = (opcode and 0xFF).toByte()
        out[5] = ((paramLen shr 8) and 0xFF).toByte()
        out[6] = (paramLen and 0xFF).toByte()
        out[7] = (sn and 0xFF).toByte()
        if (param.isNotEmpty()) {
            System.arraycopy(param, 0, out, 8, param.size)
        }
        out[out.size - 1] = END
        return out
    }

    fun attr(type: Int, data: ByteArray): ByteArray {
        val a = ByteArray(data.size + 2)
        a[0] = (data.size + 1).toByte()
        a[1] = (type and 0xFF).toByte()
        if (data.isNotEmpty()) {
            System.arraycopy(data, 0, a, 2, data.size)
        }
        return a
    }

    fun setSys(function: Int, attrBytes: ByteArray, sn: Int): ByteArray {
        val p = ByteArray(1 + attrBytes.size)
        p[0] = (function and 0xFF).toByte()
        System.arraycopy(attrBytes, 0, p, 1, attrBytes.size)
        return pack(CMD_SET_SYS_INFO, p, sn, true)
    }

    fun getSys(function: Int, mask: Int, sn: Int): ByteArray {
        val p = byteArrayOf(
            (function and 0xFF).toByte(),
            ((mask ushr 24) and 0xFF).toByte(),
            ((mask ushr 16) and 0xFF).toByte(),
            ((mask ushr 8) and 0xFF).toByte(),
            (mask and 0xFF).toByte()
        )
        return pack(CMD_GET_SYS_INFO, p, sn, true)
    }

    fun getInfo(sn: Int): ByteArray {
        val mask = (1 shl ATTR_BATTERY) or (1 shl ATTR_VOLUME) or (1 shl ATTR_NOISE)
        return getSys(FUNC_PUBLIC, mask, sn)
    }

    fun getAdvAll(sn: Int): ByteArray {
        val p = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        return pack(CMD_ADV_GET_INFO, p, sn, true)
    }

    /** 0 = Standard/Off, 1 = ANC, 2 = Transparency */
    fun setAncMode(mode: Int, sn: Int): ByteArray {
        val m = mode.coerceIn(0, 2)
        return setSys(FUNC_PUBLIC, attr(ATTR_NOISE, byteArrayOf(m.toByte())), sn)
    }

    /** 1 = Normal, 2 = Gaming (Low Latency) */
    fun setWorkMode(gaming: Boolean, sn: Int): ByteArray {
        val v = if (gaming) 2 else 1
        return pack(CMD_ADV_SETTINGS, attr(ADV_WORK, byteArrayOf(v.toByte())), sn, true)
    }

    /** Firmware DAC 0..31 */
    fun setVolume(step: Int, sn: Int): ByteArray {
        val v = step.coerceIn(0, 31)
        return setSys(FUNC_PUBLIC, attr(ATTR_VOLUME, byteArrayOf(v.toByte())), sn)
    }
}
