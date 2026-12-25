package com.kurisute.launcher.patcher

/**
 * Low-level big-endian / little-endian binary readers and writers on ByteArray.
 * Always masks JVM signed bytes with 0xFF and ints with 0xFFFFFFFFL for unsigned reads.
 */
object BinaryIO {

    fun u8(buf: ByteArray, off: Int): Int = buf[off].toInt() and 0xFF

    fun u16BE(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or
            (buf[off + 1].toInt() and 0xFF)

    fun i16BE(buf: ByteArray, off: Int): Int = u16BE(buf, off).toShort().toInt()

    fun u16LE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8)

    fun i32BE(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

    fun u32BE(buf: ByteArray, off: Int): Long = i32BE(buf, off).toLong() and 0xFFFFFFFFL

    fun i32LE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    fun u32LE(buf: ByteArray, off: Int): Long = i32LE(buf, off).toLong() and 0xFFFFFFFFL

    fun i64BE(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFFL) shl 56) or
            ((buf[off + 1].toLong() and 0xFFL) shl 48) or
            ((buf[off + 2].toLong() and 0xFFL) shl 40) or
            ((buf[off + 3].toLong() and 0xFFL) shl 32) or
            ((buf[off + 4].toLong() and 0xFFL) shl 24) or
            ((buf[off + 5].toLong() and 0xFFL) shl 16) or
            ((buf[off + 6].toLong() and 0xFFL) shl 8) or
            (buf[off + 7].toLong() and 0xFFL)

    fun i64LE(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24) or
            ((buf[off + 4].toLong() and 0xFFL) shl 32) or
            ((buf[off + 5].toLong() and 0xFFL) shl 40) or
            ((buf[off + 6].toLong() and 0xFFL) shl 48) or
            ((buf[off + 7].toLong() and 0xFFL) shl 56)

    fun putU16BE(buf: ByteArray, off: Int, value: Int) {
        buf[off] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 1] = (value and 0xFF).toByte()
    }

    fun putI16BE(buf: ByteArray, off: Int, value: Int) {
        putU16BE(buf, off, value)
    }

    fun putI32BE(buf: ByteArray, off: Int, value: Int) {
        buf[off] = ((value ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 3] = (value and 0xFF).toByte()
    }

    fun putU32BE(buf: ByteArray, off: Int, value: Long) {
        putI32BE(buf, off, value.toInt())
    }

    fun putI32LE(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value and 0xFF).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    fun putU32LE(buf: ByteArray, off: Int, value: Long) {
        putI32LE(buf, off, value.toInt())
    }

    fun putI64BE(buf: ByteArray, off: Int, value: Long) {
        buf[off] = ((value ushr 56) and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 48) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 40) and 0xFFL).toByte()
        buf[off + 3] = ((value ushr 32) and 0xFFL).toByte()
        buf[off + 4] = ((value ushr 24) and 0xFFL).toByte()
        buf[off + 5] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 6] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 7] = (value and 0xFFL).toByte()
    }

    fun putI64LE(buf: ByteArray, off: Int, value: Long) {
        buf[off] = (value and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
        buf[off + 4] = ((value ushr 32) and 0xFFL).toByte()
        buf[off + 5] = ((value ushr 40) and 0xFFL).toByte()
        buf[off + 6] = ((value ushr 48) and 0xFFL).toByte()
        buf[off + 7] = ((value ushr 56) and 0xFFL).toByte()
    }

    /** Reads a null-terminated UTF-8 string starting at [off], returning (string, nextOffset). */
    fun readCString(buf: ByteArray, off: Int): Pair<String, Int> {
        var end = off
        while (end < buf.size && buf[end].toInt() != 0) end++
        val str = String(buf, off, end - off, Charsets.UTF_8)
        return str to (end + 1)
    }

    /** Searches for [needle] inside [haystack] starting at [fromIndex]. Returns index or -1. */
    fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int = 0): Int {
        if (needle.isEmpty()) return fromIndex
        val limit = haystack.size - needle.size
        if (limit < fromIndex) return -1
        val first = needle[0]
        var i = fromIndex.coerceAtLeast(0)
        while (i <= limit) {
            if (haystack[i] == first) {
                var matched = true
                for (j in 1 until needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) return i
            }
            i++
        }
        return -1
    }
}
