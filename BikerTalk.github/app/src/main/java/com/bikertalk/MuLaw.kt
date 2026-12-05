package com.bikertalk

/**
 * G.711 µ-law codec. Squeezes 16-bit speech into 8 bits so a 16 kHz voice stream
 * needs only ~128 kbit/s, which a Bluetooth Classic RFCOMM link carries comfortably.
 */
object MuLaw {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    private val decodeTable = ShortArray(256) { decodeSlow(it.toByte()) }

    fun encode(sample: Int): Byte {
        var s = sample
        val sign = if (s < 0) {
            s = -s
            0x80
        } else 0
        if (s > CLIP) s = CLIP
        s += BIAS
        var exp = 7
        var mask = 0x4000
        while (exp > 0 && (s and mask) == 0) {
            exp--
            mask = mask shr 1
        }
        val mant = (s shr (exp + 3)) and 0x0F
        return (sign or (exp shl 4) or mant).inv().toByte()
    }

    fun decode(b: Byte): Short = decodeTable[b.toInt() and 0xFF]

    private fun decodeSlow(b: Byte): Short {
        val u = b.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exp = (u shr 4) and 0x07
        val mant = u and 0x0F
        var s = ((mant shl 3) + BIAS) shl exp
        s -= BIAS
        return (if (sign != 0) -s else s).toShort()
    }
}
