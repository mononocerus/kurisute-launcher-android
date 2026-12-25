package com.kurisute.launcher.patcher

import java.io.ByteArrayOutputStream

data class SerializedObject(
    val pathID: Long,
    val entryMetaOffset: Int,
    val byteStartOffset: Int,
    val byteSizeOffset: Int,
    val byteStart: Long,
    val offset: Int,
    val size: Int,
    val classID: Int
)

data class SerializedFile(
    val version: Long,
    val le: Boolean,
    val actualFileSize: Long,
    val actualDataOffset: Long,
    val objects: List<SerializedObject>
)

/**
 * Unity SerializedFile (including v22 64-bit header/offsets) reader and 8-byte-aligned rebuilder.
 */
object SerializedFileCodec {

    fun parseSerializedFile(buf: ByteArray): SerializedFile {
        var p = 0
        p += 4 // metaSize
        val fileSize = BinaryIO.u32BE(buf, p)
        p += 4
        val version = BinaryIO.u32BE(buf, p)
        p += 4
        val dataOffset = BinaryIO.u32BE(buf, p)
        p += 4
        val endian = BinaryIO.u8(buf, p)
        p += 4

        var actualFileSize = fileSize
        var actualDataOffset = dataOffset
        if (version >= 22L) {
            p += 4 // actualMetaSize
            actualFileSize = BinaryIO.i64BE(buf, p)
            p += 8
            actualDataOffset = BinaryIO.i64BE(buf, p)
            p += 8
            p += 8 // unknown
        }

        val le = endian == 0
        fun u32(o: Int): Long = if (le) BinaryIO.u32LE(buf, o) else BinaryIO.u32BE(buf, o)
        fun i32(o: Int): Int = if (le) BinaryIO.i32LE(buf, o) else BinaryIO.i32BE(buf, o)
        fun i64(o: Int): Long = if (le) BinaryIO.i64LE(buf, o) else BinaryIO.i64BE(buf, o)

        val unityVer = BinaryIO.readCString(buf, p)
        p = unityVer.second
        p += 4 // targetPlatform
        val enableTypeTree = BinaryIO.u8(buf, p++) != 0
        val typeCount = i32(p)
        p += 4
        val types = ArrayList<Int>(typeCount)
        for (i in 0 until typeCount) {
            val classID = i32(p)
            p += 4
            p += 3 // isStripped + scriptTypeIndex
            if (classID == 114) p += 16
            p += 16 // oldTypeHash
            if (enableTypeTree) {
                val nodeCnt = i32(p)
                p += 4
                val strBufSize = i32(p)
                p += 4
                p += nodeCnt * (if (version >= 19L) 32 else 24) + strBufSize
                if (version >= 21L) {
                    val depCnt = i32(p)
                    p += 4
                    p += depCnt * 4
                }
            }
            types.add(classID)
        }

        val objCount = i32(p)
        p += 4
        val objects = ArrayList<SerializedObject>(objCount)
        val dataOffInt = actualDataOffset.toInt()
        for (i in 0 until objCount) {
            p = (p + 3) and 3.inv()
            val entryMetaOffset = p
            val pathID = i64(p)
            p += 8
            val byteStartOffset = p
            val byteStart = if (version >= 22L) i64(p) else u32(p)
            p += if (version >= 22L) 8 else 4
            val byteSizeOffset = p
            val byteSize = u32(p).toInt()
            p += 4
            val typeID = i32(p)
            p += 4
            val cls = if (typeID in types.indices) types[typeID] else -1
            objects.add(
                SerializedObject(
                    pathID = pathID,
                    entryMetaOffset = entryMetaOffset,
                    byteStartOffset = byteStartOffset,
                    byteSizeOffset = byteSizeOffset,
                    byteStart = byteStart,
                    offset = dataOffInt + byteStart.toInt(),
                    size = byteSize,
                    classID = cls
                )
            )
        }

        return SerializedFile(
            version = version,
            le = le,
            actualFileSize = actualFileSize,
            actualDataOffset = actualDataOffset,
            objects = objects
        )
    }

    fun rebuildSerializedFile(
        origBuf: ByteArray,
        sf: SerializedFile,
        replacements: Map<Long, ByteArray>
    ): ByteArray {
        val dataOff = sf.actualDataOffset.toInt()
        val headerAndMeta = origBuf.copyOfRange(0, dataOff)

        var totalPayload = 0
        var estPos = 0
        for (obj in sf.objects) {
            val pad = (8 - (estPos and 7)) and 7
            estPos += pad
            val rep = replacements[obj.pathID]
            estPos += rep?.size ?: obj.size
        }
        totalPayload = estPos

        val out = ByteArrayOutputStream(dataOff + totalPayload)
        // Reserve headerAndMeta space; we overwrite it after patching offsets
        val headerPlaceholder = ByteArray(dataOff)
        out.write(headerPlaceholder)

        var relPos = 0
        val zeroPad = ByteArray(8)
        for (obj in sf.objects) {
            // Unity requires 8-byte alignment between serialized object payloads
            val pad = (8 - (relPos and 7)) and 7
            if (pad > 0) {
                out.write(zeroPad, 0, pad)
                relPos += pad
            }
            val newStart = relPos.toLong()
            val rep = replacements[obj.pathID]
            val newSize = rep?.size ?: obj.size

            if (sf.version >= 22L) {
                if (sf.le) BinaryIO.putI64LE(headerAndMeta, obj.byteStartOffset, newStart)
                else BinaryIO.putI64BE(headerAndMeta, obj.byteStartOffset, newStart)
            } else {
                if (sf.le) BinaryIO.putU32LE(headerAndMeta, obj.byteStartOffset, newStart)
                else BinaryIO.putU32BE(headerAndMeta, obj.byteStartOffset, newStart)
            }

            if (sf.le) BinaryIO.putU32LE(headerAndMeta, obj.byteSizeOffset, newSize.toLong())
            else BinaryIO.putU32BE(headerAndMeta, obj.byteSizeOffset, newSize.toLong())

            if (rep != null) {
                out.write(rep)
            } else {
                out.write(origBuf, obj.offset, obj.size)
            }
            relPos += newSize
        }

        val totalSize = dataOff.toLong() + relPos.toLong()
        if (sf.version >= 22L) {
            BinaryIO.putI64BE(headerAndMeta, 24, totalSize)
        } else {
            BinaryIO.putU32BE(headerAndMeta, 4, totalSize)
        }

        val result = out.toByteArray()
        System.arraycopy(headerAndMeta, 0, result, 0, dataOff)
        return result
    }
}
