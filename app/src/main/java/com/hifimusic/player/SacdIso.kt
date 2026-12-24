package com.hifimusic.player

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 按绝对偏移读取 ISO；读满 length 字节，否则抛异常。 */
fun interface RandomReader { fun read(position: Long, buffer: ByteArray, length: Int) }

data class SacdTrack(val number: Int, val startFrame: Int, val frameCount: Int)
data class SacdDisc(val tracks: List<SacdTrack>, val areaStart: Long, val areaEnd: Long)

private const val SECTOR = 2048
private const val FRAME_PER_CHANNEL = 4704          // DSD64：每秒 75 帧
private const val FRAME_BYTES = FRAME_PER_CHANNEL * 2
private const val SILENCE: Byte = 0x69

private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 255
private fun u16(b: ByteArray, o: Int) = (u8(b, o) shl 8) or u8(b, o + 1)
private fun u32(b: ByteArray, o: Int) = (u16(b, o).toLong() shl 16) or u16(b, o + 2).toLong()
private fun msf(b: ByteArray, o: Int) = (u8(b, o) * 60 + u8(b, o + 1)) * 75 + u8(b, o + 2)
private fun tag(b: ByteArray, o: Int) = String(b, o, 8, Charsets.US_ASCII)

/** 解析 SACD ISO 的双声道区域。 */
fun parseSacd(reader: RandomReader): SacdDisc {
    val master = ByteArray(SECTOR)
    reader.read(510L * SECTOR, master, SECTOR)
    if (tag(master, 0) != "SACDMTOC") throw IOException("不是 2048 字节扇区的 SACD ISO（暂不支持 CD / DVD-Audio 镜像）")
    val tocStart = u32(master, 0x40)
    val tocSectors = u16(master, 0x54)
    if (tocStart == 0L || tocSectors !in 1..96) throw IOException("这张 SACD 没有可读取的双声道区域")
    val toc = ByteArray(tocSectors * SECTOR)
    reader.read(tocStart * SECTOR, toc, toc.size)
    if (tag(toc, 0) != "TWOCHTOC") throw IOException("双声道目录损坏")
    if (u8(toc, 0x20) != 2) throw IOException("仅支持双声道")
    val count = u8(toc, 0x45)
    val times = (1 until tocSectors).map { it * SECTOR }.firstOrNull { tag(toc, it) == "SACDTRL2" }
        ?: throw IOException("未找到曲目时间表")
    val tracks = (0 until count).map {
        SacdTrack(it + 1, msf(toc, times + 8 + it * 4), msf(toc, times + 8 + 255 * 4 + it * 4))
    }
    return SacdDisc(tracks, u32(toc, 0x48), u32(toc, 0x4C))
}

private class RawFrame(val code: Int, val data: ByteArray, val dst: Boolean)

/** 从指定帧号开始顺序取出 DSD 帧（左右声道按字节交错，高位在前）。DST 帧多线程解压。 */
private class FrameReader(private val disc: SacdDisc, private val reader: RandomReader, firstFrame: Int) : java.io.Closeable {
    private val sector = ByteArray(SECTOR)
    private var lsn = seek(firstFrame)
    private var wanted = firstFrame
    private val current = ByteArray(32768)
    private var filled = 0
    private var currentCode = -1
    private var currentDst = false
    private val raw = ArrayDeque<RawFrame>()
    private val threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)
    private val pool = Executors.newFixedThreadPool(threads)
    private val decoders = object : ThreadLocal<DstDecoder>() { override fun initialValue() = DstDecoder() }
    private val pending = ArrayDeque<Future<ByteArray>>()

    /** 按扇区头里的时间码二分查找，返回目标帧之前的扇区。 */
    private fun seek(target: Int): Long {
        var low = disc.areaStart
        var high = disc.areaEnd
        while (low < high) {
            val mid = (low + high + 1) / 2
            var at = mid
            var code = -1
            while (at <= high && code < 0) {
                reader.read(at * SECTOR, sector, SECTOR)
                if ((u8(sector, 0) shr 2) and 7 > 0) code = msf(sector, 1 + (u8(sector, 0) shr 5) * 2) else at++
            }
            if (code >= 0 && code < target) low = at else high = mid - 1
        }
        return low
    }

    private fun finishFrame() {
        if (currentCode >= 0 && filled > 0) raw.addLast(RawFrame(currentCode, current.copyOf(filled), currentDst))
        currentCode = -1; filled = 0
    }

    private fun readSector() {
        reader.read(lsn * SECTOR, sector, SECTOR)
        lsn++
        val head = u8(sector, 0)
        val dst = head and 1 != 0
        val packets = head shr 5
        var timeAt = 1 + packets * 2
        var data = timeAt + ((head shr 2) and 7) * (if (dst) 4 else 3)
        for (i in 0 until packets) {
            val info = u16(sector, 1 + i * 2)
            val length = info and 0x7FF
            if (data + length > SECTOR) throw IOException("SACD 音频扇区损坏")
            if ((info shr 11) and 7 == 2) {            // 2 = 音频数据
                if (info and 0x8000 != 0) {            // 新的一帧，上一帧结束
                    finishFrame()
                    currentCode = msf(sector, timeAt); timeAt += if (dst) 4 else 3; currentDst = dst
                }
                if (currentCode >= 0 && filled + length <= current.size) {
                    System.arraycopy(sector, data, current, filled, length)
                    filled += length
                    if (!currentDst && filled >= FRAME_BYTES) finishFrame()
                }
            }
            data += length
        }
        if (lsn > disc.areaEnd) finishFrame()
    }

    private fun silence() = ByteArray(FRAME_BYTES) { SILENCE }

    /** 取下一帧的解码任务；缺失或损坏的帧用静音代替，保证总长度不变。 */
    private fun schedule(): Future<ByteArray> {
        while (true) {
            while (raw.isEmpty() && lsn <= disc.areaEnd) readSector()
            val head = raw.firstOrNull()
            if (head != null && head.code < wanted) { raw.removeFirst(); continue }
            val frame = if (head != null && head.code == wanted) raw.removeFirst() else null
            wanted++
            return pool.submit(Callable {
                when {
                    frame == null -> silence()
                    !frame.dst -> if (frame.data.size >= FRAME_BYTES) frame.data else silence()
                    else -> try {
                        ByteArray(FRAME_BYTES).also { decoders.get()!!.decode(frame.data, frame.data.size, it) }
                    } catch (_: RuntimeException) { silence() }
                }
            })
        }
    }

    fun next(): ByteArray {
        while (pending.size < threads * 2) pending.addLast(schedule())
        return pending.removeFirst().get()
    }

    override fun close() { pool.shutdownNow() }
}

/** 把一首曲目虚拟成 DSF 文件，支持任意字节范围读取，不需要临时文件。 */
class DsfStream(private val disc: SacdDisc, private val track: SacdTrack) {
    private val perChannel = track.frameCount.toLong() * FRAME_PER_CHANNEL
    private val groups = (perChannel + 4095) / 4096
    val size = 92 + groups * 8192

    private fun header(): ByteArray {
        val b = java.nio.ByteBuffer.allocate(92).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("DSD ".toByteArray()).putLong(28).putLong(size).putLong(0)
        b.put("fmt ".toByteArray()).putLong(52).putInt(1).putInt(0).putInt(2).putInt(2)
            .putInt(2822400).putInt(1).putLong(perChannel * 8).putInt(4096).putInt(0)
        b.put("data".toByteArray()).putLong(12 + groups * 8192)
        return b.array()
    }

    /** 写出 [start, end]（含两端）范围的字节。 */
    fun write(reader: RandomReader, start: Long, end: Long, out: OutputStream) {
        var pos = start
        if (pos < 92) {
            val n = (minOf(end + 1, 92L) - pos).toInt()
            out.write(header(), pos.toInt(), n); pos += n
        }
        if (pos > end) return
        var group = (pos - 92) / 8192
        var channelByte = group * 4096
        val firstFrame = (channelByte / FRAME_PER_CHANNEL).toInt()
        val frames = FrameReader(disc, reader, track.startFrame + firstFrame)
        var frame = frames.next()
        var frameIndex = firstFrame
        var offset = (channelByte % FRAME_PER_CHANNEL).toInt()
        val block = ByteArray(8192)
        frames.use {
        while (pos <= end) {
            for (i in 0 until 4096) {
                var left = SILENCE; var right = SILENCE
                if (channelByte < perChannel) {
                    if (offset == FRAME_PER_CHANNEL) { frame = frames.next(); frameIndex++; offset = 0 }
                    left = frame[offset * 2]; right = frame[offset * 2 + 1]; offset++
                }
                block[i] = REVERSED[left.toInt() and 255]          // DSF 要求低位在前
                block[4096 + i] = REVERSED[right.toInt() and 255]
                channelByte++
            }
            val from = (pos - 92 - group * 8192).toInt()
            val n = minOf((8192 - from).toLong(), end - pos + 1).toInt()
            out.write(block, from, n)
            pos += n; group++
        }
        }
        out.flush()
    }

    private companion object {
        val REVERSED = ByteArray(256) { (Integer.reverse(it) ushr 24).toByte() }
    }
}
