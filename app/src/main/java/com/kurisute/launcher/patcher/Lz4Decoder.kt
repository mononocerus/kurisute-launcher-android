package com.kurisute.launcher.patcher

/**
 * Pure Kotlin LZ4 raw block decoder used by UnityFS header/blocks.
 * Uses byte-by-byte copy for match expansion to correctly handle overlapping RLE copies.
 */
object Lz4Decoder {

    fun decodeBlock(src: ByteArray, srcOff: Int, srcLen: Int, outSize: Int): ByteArray {
        val dst = ByteArray(outSize)
        var sp = srcOff
        val srcEnd = srcOff + srcLen
        var dp = 0

        while (sp < srcEnd) {
            val token = src[sp++].toInt() and 0xFF
            var litLen = token ushr 4
            if (litLen == 15) {
                var b: Int
                do {
                    if (sp >= srcEnd) throw IllegalArgumentException("Truncated LZ4 literal length")
                    b = src[sp++].toInt() and 0xFF
                    litLen += b
                } while (b == 255)
            }
            if (litLen > 0) {
                if (sp + litLen > srcEnd || dp + litLen > outSize) {
                    throw IllegalArgumentException("LZ4 literal overflow: litLen=$litLen sp=$sp dp=$dp")
                }
                System.arraycopy(src, sp, dst, dp, litLen)
                sp += litLen
                dp += litLen
            }
            if (sp >= srcEnd) break

            if (sp + 2 > srcEnd) throw IllegalArgumentException("Truncated LZ4 match offset")
            val offset = (src[sp].toInt() and 0xFF) or ((src[sp + 1].toInt() and 0xFF) shl 8)
            sp += 2
            if (offset <= 0 || offset > dp) {
                throw IllegalArgumentException("Invalid LZ4 match offset=$offset at dp=$dp")
            }

            var matchLen = (token and 0x0F) + 4
            if ((token and 0x0F) == 15) {
                var b: Int
                do {
                    if (sp >= srcEnd) throw IllegalArgumentException("Truncated LZ4 match length")
                    b = src[sp++].toInt() and 0xFF
                    matchLen += b
                } while (b == 255)
            }
            if (dp + matchLen > outSize) {
                throw IllegalArgumentException("LZ4 match overflow: matchLen=$matchLen dp=$dp outSize=$outSize")
            }

            // CRITICAL: byte-by-byte loop preserves overlapping RLE matches (matchLen > offset)
            var mp = dp - offset
            for (i in 0 until matchLen) {
                dst[dp++] = dst[mp++]
            }
        }
        return dst
    }
}
