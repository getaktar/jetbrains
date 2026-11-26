package com.getaktar.jetbrains.core

import java.util.zip.CRC32

/**
 * Removing where a photo was taken before it leaves the computer, the
 * default of every Aktar app ("Remove location"). Done on the bytes, without
 * re-encoding, so quality, orientation and the rest of the metadata stay:
 *
 * - JPEG: the GPS directory of the EXIF block is emptied and its values
 *   zeroed, and XMP blocks that carry GPS fields are dropped.
 * - PNG: an `eXIf` chunk is handled the same way as JPEG's EXIF block.
 *
 * Anything else is returned unchanged.
 */
object Exif {
    data class StripResult(
        val data: ByteArray,
        /** Location data was found and removed. */
        val removed: Boolean,
    )

    private const val GPS_IFD_TAG = 0x8825
    private val TYPE_SIZES = mapOf(1 to 1, 2 to 1, 3 to 2, 4 to 4, 5 to 8, 6 to 1, 7 to 1, 8 to 2, 9 to 4, 10 to 8, 11 to 4, 12 to 8)
    private val XMP_GPS = Regex("GPS(Latitude|Longitude|Altitude)")

    fun stripLocation(input: ByteArray): StripResult {
        if (input.size > 3 && u8(input, 0) == 0xff && u8(input, 1) == 0xd8) return stripJPEG(input)
        if (input.size > 8 && u8(input, 0) == 0x89 && u8(input, 1) == 0x50 && u8(input, 2) == 0x4e && u8(input, 3) == 0x47) return stripPNG(input)
        return StripResult(input, false)
    }

    private fun u8(bytes: ByteArray, at: Int) = bytes[at].toInt() and 0xff

    private fun ascii(bytes: ByteArray, start: Int, length: Int): String {
        val end = minOf(bytes.size, start + maxOf(0, length))
        if (start >= end) return ""
        return String(bytes, start, end - start, Charsets.ISO_8859_1)
    }

    private fun stripJPEG(input: ByteArray): StripResult {
        val bytes = input.copyOf()
        val keep = ArrayList<Pair<Int, Int>>()
        var removed = false
        var offset = 2
        var copiedFrom = 0
        while (offset + 4 <= bytes.size && u8(bytes, offset) == 0xff) {
            val marker = u8(bytes, offset + 1)
            // Start of scan: the image data follows, no more metadata.
            if (marker == 0xda || marker == 0xd9) break
            // Fill bytes and markers without a length.
            if (marker == 0xff) {
                offset += 1
                continue
            }
            if (marker in 0xd0..0xd7) {
                offset += 2
                continue
            }
            val length = (u8(bytes, offset + 2) shl 8) or u8(bytes, offset + 3)
            val segmentEnd = offset + 2 + length
            if (length < 2 || segmentEnd > bytes.size) break
            if (marker == 0xe1) {
                val body = offset + 4
                if (ascii(bytes, body, 6) == "Exif\u0000\u0000") {
                    removed = clearGPS(bytes, body + 6, segmentEnd) || removed
                } else if (ascii(bytes, body, 29).startsWith("http://ns.adobe.com/xap/1.0/") && XMP_GPS.containsMatchIn(ascii(bytes, body, length - 2))) {
                    // An XMP packet with a location: dropped whole, it's descriptive metadata only.
                    keep.add(copiedFrom to offset)
                    copiedFrom = segmentEnd
                    removed = true
                }
            }
            offset = segmentEnd
        }
        if (!removed) return StripResult(input, false)
        keep.add(copiedFrom to bytes.size)
        val total = keep.sumOf { it.second - it.first }
        val output = ByteArray(total)
        var position = 0
        for ((from, to) in keep) {
            System.arraycopy(bytes, from, output, position, to - from)
            position += to - from
        }
        return StripResult(output, true)
    }

    private fun stripPNG(input: ByteArray): StripResult {
        val bytes = input.copyOf()
        var removed = false
        var offset = 8L
        while (offset + 12 <= bytes.size) {
            val o = offset.toInt()
            val length = readU32(bytes, o, little = false)
            val type = ascii(bytes, o + 4, 4)
            val dataStart = offset + 8
            if (dataStart + length + 4 > bytes.size) break
            val ds = dataStart.toInt()
            val dataEnd = (dataStart + length).toInt()
            if (type == "eXIf" && clearGPS(bytes, ds, dataEnd)) {
                val crc = CRC32()
                crc.update(bytes, o + 4, dataEnd - (o + 4))
                writeU32BigEndian(bytes, dataEnd, crc.value)
                removed = true
            }
            if (type == "IEND") break
            offset = dataStart + length + 4
        }
        return if (removed) StripResult(bytes, true) else StripResult(input, false)
    }

    private fun readU16(bytes: ByteArray, at: Int, little: Boolean): Int =
        if (little) u8(bytes, at) or (u8(bytes, at + 1) shl 8) else (u8(bytes, at) shl 8) or u8(bytes, at + 1)

    private fun readU32(bytes: ByteArray, at: Int, little: Boolean): Long {
        val b0 = u8(bytes, at).toLong()
        val b1 = u8(bytes, at + 1).toLong()
        val b2 = u8(bytes, at + 2).toLong()
        val b3 = u8(bytes, at + 3).toLong()
        return if (little) b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24) else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    private fun writeU32BigEndian(bytes: ByteArray, at: Int, value: Long) {
        bytes[at] = (value shr 24).toByte()
        bytes[at + 1] = (value shr 16).toByte()
        bytes[at + 2] = (value shr 8).toByte()
        bytes[at + 3] = value.toByte()
    }

    /**
     * Empties the GPS directory of the TIFF structure in `bytes[start, end)`:
     * its out-of-line values and entries are zeroed and its entry count set to
     * 0, so readers see a GPS directory with nothing in it. Returns whether
     * there was anything to remove.
     */
    private fun clearGPS(bytes: ByteArray, start: Int, end: Int): Boolean {
        if (end - start < 8) return false
        val order = ascii(bytes, start, 2)
        if (order != "II" && order != "MM") return false
        val little = order == "II"
        fun inRange(at: Long, size: Long) = at >= start && at + size <= end
        fun u16(at: Long) = readU16(bytes, at.toInt(), little)
        fun u32(at: Long) = readU32(bytes, at.toInt(), little)

        val ifd0 = start + u32(start + 4L)
        if (!inRange(ifd0, 2)) return false
        val count0 = u16(ifd0)
        var gpsIFD = -1L
        for (i in 0 until count0) {
            val entry = ifd0 + 2 + i * 12L
            if (!inRange(entry, 12)) return false
            if (u16(entry) == GPS_IFD_TAG) gpsIFD = start + u32(entry + 8)
        }
        if (gpsIFD < 0 || !inRange(gpsIFD, 2)) return false
        val count = u16(gpsIFD)
        if (count == 0) return false
        for (i in 0 until count) {
            val entry = gpsIFD + 2 + i * 12L
            if (!inRange(entry, 12)) break
            val size = (TYPE_SIZES[u16(entry + 2)] ?: 1).toLong() * u32(entry + 4)
            if (size > 4) {
                val valueAt = start + u32(entry + 8)
                if (inRange(valueAt, size)) bytes.fill(0, valueAt.toInt(), (valueAt + size).toInt())
            }
            bytes.fill(0, entry.toInt(), entry.toInt() + 12)
        }
        val g = gpsIFD.toInt()
        bytes[g] = 0
        bytes[g + 1] = 0
        return true
    }
}
