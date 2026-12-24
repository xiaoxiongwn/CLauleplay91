/*
 * DST (Direct Stream Transfer) 解码器，ISO/IEC 14496-3 Subpart 10。
 * 由 FFmpeg libavcodec/dstdec.c 移植为 Kotlin。
 * Copyright (c) 2014 Peter Ross <pross@xvid.org>
 * 本文件按 GNU LGPL 2.1 或更高版本授权：https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html
 */
package com.hifimusic.player

private const val CHANNELS = 2
private const val SAMPLES = 37632          // DSD64 每帧每声道的比特数
private const val ELEMENTS = 12

/** 一个实例只能在一个线程里使用。输出为左右声道按字节交错、高位在前的 DSD。 */
class DstDecoder {
    private class Table {
        var elements = 1
        val length = IntArray(ELEMENTS)
        val coeff = Array(ELEMENTS) { IntArray(128) }
    }

    private val fsets = Table()
    private val probs = Table()
    private val filter = Array(ELEMENTS) { ShortArray(16 * 256) }
    private val map = IntArray(CHANNELS)
    private var data = ByteArray(0)
    private var size = 0
    private var bit = 0

    private fun bit1(): Int {
        val i = bit shr 3
        val v = if (i < size) (data[i].toInt() shr (7 - (bit and 7))) and 1 else 0
        bit++
        return v
    }

    private fun bits(n: Int): Int {
        var v = 0
        repeat(n) { v = (v shl 1) or bit1() }
        return v
    }

    fun decode(input: ByteArray, length: Int, out: ByteArray) {
        require(length > 1) { "DST 帧过短" }
        data = input; size = length; bit = 0
        if (bit1() == 0) {                  // 本帧未压缩
            bit1()
            require(bits(6) == 0) { "DST 帧头错误" }
            out.fill(0x69)
            System.arraycopy(input, 1, out, 0, minOf(length - 1, out.size))
            return
        }
        require(bit1() == 1 && bit1() == 1 && bit1() == 1) { "不支持的 DST 分段方式" }
        val sameMap = bit1() == 1
        readMap(fsets)
        val felem = map.copyOf()
        val pelem = if (sameMap) { probs.elements = fsets.elements; felem } else { readMap(probs); map.copyOf() }
        val halfProb = BooleanArray(CHANNELS) { bit1() == 1 }
        readTable(fsets, FSET_PRED, 7, 9, true, 0)
        readTable(probs, PROB_PRED, 6, 7, false, 1)
        require(bit1() == 0) { "DST 数据错误" }
        var a = 4095
        var c = bits(12)
        buildFilters()
        out.fill(0)

        // 算术解码：先丢弃第一个符号
        var p = (Integer.reverse(fsets.coeff[0][0] and 127) ushr 25) + 1
        var q = ((a shr 8) or ((a shr 7) and 1)) * p
        if (c < a - q) a -= q else { c -= a - q; a = q }
        if (a < 2048) { val n = Integer.numberOfLeadingZeros(a) - 20; a = a shl n; c = (c shl n) or bits(n) }

        val lo = LongArray(CHANNELS) { -0x5555555555555556L }   // 0xAAAA…
        val hi = LongArray(CHANNELS) { -0x5555555555555556L }
        for (i in 0 until SAMPLES) {
            for (ch in 0 until CHANNELS) {
                val e = felem[ch]
                val t = filter[e]
                val l = lo[ch]
                val h = hi[ch]
                var sum = 0
                for (j in 0 until 8) {
                    sum += t[(j shl 8) or ((l ushr (j * 8)).toInt() and 255)]
                    sum += t[((j + 8) shl 8) or ((h ushr (j * 8)).toInt() and 255)]
                }
                val predict = sum.toShort().toInt()
                p = if (!halfProb[ch] || i >= fsets.length[e]) {
                    val pe = pelem[ch]
                    probs.coeff[pe][minOf(Math.abs(predict) shr 3, probs.length[pe] - 1)]
                } else 128
                q = ((a shr 8) or ((a shr 7) and 1)) * p
                val aq = a - q
                val residual: Int
                if (c < aq) { residual = 1; a = aq } else { residual = 0; a = q; c -= aq }
                if (a < 2048) { val n = Integer.numberOfLeadingZeros(a) - 20; a = a shl n; c = (c shl n) or bits(n) }
                val v = ((predict shr 15) xor residual) and 1
                val at = (i shr 3) * CHANNELS + ch
                out[at] = (out[at].toInt() or (v shl (7 - (i and 7)))).toByte()
                hi[ch] = (h shl 1) or (l ushr 63)
                lo[ch] = (l shl 1) or v.toLong()
            }
        }
    }

    private fun readMap(t: Table) {
        t.elements = 1
        map.fill(0)
        if (bit1() == 0) for (ch in 1 until CHANNELS) {
            map[ch] = bits(32 - Integer.numberOfLeadingZeros(t.elements))
            require(map[ch] <= t.elements) { "DST 映射错误" }
            if (map[ch] == t.elements) t.elements++
        }
    }

    private fun golomb(k: Int): Int {
        var zeros = 0
        while (bit1() == 0) { zeros++; require(bit < size * 8) { "DST 数据截断" } }
        val v = bits(k) + (zeros shl k)
        return if (v != 0 && bit1() == 1) -v else v
    }

    private fun readTable(t: Table, pred: Array<IntArray>, lengthBits: Int, coeffBits: Int, signed: Boolean, offset: Int) {
        fun raw(): Int {
            val v = bits(coeffBits)
            return (if (signed) (v shl (32 - coeffBits)) shr (32 - coeffBits) else v) + offset
        }
        for (i in 0 until t.elements) {
            val len = bits(lengthBits) + 1
            t.length[i] = len
            val coeff = t.coeff[i]
            if (bit1() == 0) {
                for (j in 0 until len) coeff[j] = raw()
            } else {
                val method = bits(2)
                require(method != 3) { "DST 系数错误" }
                for (j in 0..method) coeff[j] = raw()
                val lsb = bits(3)
                for (j in method + 1 until len) {
                    var x = 0
                    for (k in 0..method) x += pred[method][k] * coeff[j - k - 1]
                    var c = golomb(lsb)
                    if (x >= 0) c -= (x + 4) / 8 else c += (-x + 3) / 8
                    require(signed || (c >= offset && c < offset + (1 shl coeffBits))) { "DST 概率表错误" }
                    coeff[j] = c
                }
            }
        }
    }

    private fun buildFilters() {
        for (i in 0 until fsets.elements) {
            val len = fsets.length[i]
            for (j in 0 until 16) {
                val total = (len - j * 8).coerceIn(0, 8)
                for (k in 0 until 256) {
                    var v = 0
                    for (l in 0 until total) v += (((k shr l) and 1) * 2 - 1) * fsets.coeff[i][j * 8 + l]
                    require(v >= -32768 && v <= 32767) { "DST 滤波器溢出" }
                    filter[i][(j shl 8) or k] = v.toShort()
                }
            }
        }
    }

    private companion object {
        val FSET_PRED = arrayOf(intArrayOf(-8), intArrayOf(-16, 8), intArrayOf(-9, -5, 6))
        val PROB_PRED = arrayOf(intArrayOf(-8), intArrayOf(-16, 8), intArrayOf(-24, 24, -8))
    }
}
