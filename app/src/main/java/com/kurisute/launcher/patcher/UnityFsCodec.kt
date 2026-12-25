package com.kurisute.launcher.patcher

import java.io.ByteArrayOutputStream
import java.io.OutputStream

data class UnityFsNode(
    val name: String,
    val flags: Long,
    var bytes: ByteArray
)

data class UnityFsBundle(
    val prefix: ByteArray,
    val version: Long,
    val unityVer: String,
    val genVer: String,
    val flags: Long,
    val nodes: List<UnityFsNode>
)

/**
 * Minimal UnityFS reader (supports uncompressed & LZ4 info/blocks) and
 * streaming uncompressed writer (128 KB chunks, flags = 0x240) compatible with Unity WebGL.
 */
object UnityFsCodec {

    private val UNITY_FS_MAGIC = "UnityFS\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val CHUNK_SIZE = 131072

    private data class BlockInfo(val usize: Long, val csize: Long, val bflags: Int)

    fun readUnityFS(rawBuf: ByteArray): UnityFsBundle {
        val magicOff = BinaryIO.indexOfBytes(rawBuf, UNITY_FS_MAGIC)
        if (magicOff < 0) throw IllegalArgumentException("UnityFS header not found")
        val prefix = rawBuf.copyOfRange(0, magicOff)
        val bufLen = rawBuf.size - magicOff

        var p = magicOff
        val sig = BinaryIO.readCString(rawBuf, p)
        p = sig.second
        val version = BinaryIO.u32BE(rawBuf, p)
        p += 4
        val unityVer = BinaryIO.readCString(rawBuf, p)
        p = unityVer.second
        val genVer = BinaryIO.readCString(rawBuf, p)
        p = genVer.second
        p += 8 // totalSize
        val cInfoSize = BinaryIO.u32BE(rawBuf, p).toInt()
        p += 4
        val uInfoSize = BinaryIO.u32BE(rawBuf, p).toInt()
        p += 4
        val flags = BinaryIO.u32BE(rawBuf, p)
        p += 4

        var relP = p - magicOff
        if (version >= 7L) relP = (relP + 15) and 15.inv()
        p = magicOff + relP

        val compType = (flags and 0x3FL).toInt()
        val infoAtEnd = (flags and 0x80L) != 0L
        val infoRawStart = if (infoAtEnd) (magicOff + bufLen - cInfoSize) else p
        val info: ByteArray = if (compType == 2 || compType == 3) {
            Lz4Decoder.decodeBlock(rawBuf, infoRawStart, cInfoSize, uInfoSize)
        } else {
            rawBuf.copyOfRange(infoRawStart, infoRawStart + cInfoSize)
        }

        var q = 16 // skip 16-byte hash
        val blockCount = BinaryIO.i32BE(info, q)
        q += 4
        val blocks = ArrayList<BlockInfo>(blockCount)
        var totalUncomp = 0L
        for (i in 0 until blockCount) {
            val usize = BinaryIO.u32BE(info, q)
            val csize = BinaryIO.u32BE(info, q + 4)
            val bflags = BinaryIO.u16BE(info, q + 8)
            q += 10
            blocks.add(BlockInfo(usize, csize, bflags))
            totalUncomp += usize
        }

        var dataRelPos = if (infoAtEnd) relP else (relP + cInfoSize)
        if ((flags and 0x200L) != 0L) dataRelPos = (dataRelPos + 15) and 15.inv()
        var dataPos = magicOff + dataRelPos

        if (totalUncomp > Int.MAX_VALUE) {
            throw IllegalStateException("UnityFS uncompressed size too large: $totalUncomp")
        }
        val data = ByteArray(totalUncomp.toInt())
        var dp = 0
        for (b in blocks) {
            val bc = b.bflags and 0x3F
            val csz = b.csize.toInt()
            val usz = b.usize.toInt()
            when (bc) {
                0 -> {
                    System.arraycopy(rawBuf, dataPos, data, dp, csz)
                    dp += csz
                }
                2, 3 -> {
                    val dec = Lz4Decoder.decodeBlock(rawBuf, dataPos, csz, usz)
                    System.arraycopy(dec, 0, data, dp, usz)
                    dp += usz
                }
                else -> throw IllegalStateException("Unsupported UnityFS block compression: $bc")
            }
            dataPos += csz
        }

        val nodeCount = BinaryIO.i32BE(info, q)
        q += 4
        val nodes = ArrayList<UnityFsNode>(nodeCount)
        for (i in 0 until nodeCount) {
            val offset = BinaryIO.i64BE(info, q).toInt()
            q += 8
            val size = BinaryIO.i64BE(info, q).toInt()
            q += 8
            val nflags = BinaryIO.u32BE(info, q)
            q += 4
            val name = BinaryIO.readCString(info, q)
            q = name.second
            val nodeBytes = if (nodeCount == 1 && offset == 0 && size == data.size) {
                // Single full-span node: reuse decompressed buffer directly to avoid duplicating ~30 MB font bundles
                data
            } else {
                data.copyOfRange(offset, offset + size)
            }
            nodes.add(
                UnityFsNode(
                    name = name.first,
                    flags = nflags,
                    bytes = nodeBytes
                )
            )
        }

        return UnityFsBundle(
            prefix = prefix,
            version = version,
            unityVer = unityVer.first,
            genVer = genVer.first,
            flags = flags,
            nodes = nodes
        )
    }

    /**
     * Streams an uncompressed UnityFS bundle directly to [out] without allocating one giant
     * contiguous buffer for all nodes (reduces peak heap usage on large font bundles).
     */
    fun writeUnityFS(bundle: UnityFsBundle, out: OutputStream) {
        data class NodeMeta(val name: String, val flags: Long, val offset: Long, val size: Long)

        var totalDataLen = 0L
        val nodeMeta = ArrayList<NodeMeta>(bundle.nodes.size)
        for (n in bundle.nodes) {
            val sz = n.bytes.size.toLong()
            nodeMeta.add(NodeMeta(n.name, n.flags, totalDataLen, sz))
            totalDataLen += sz
        }

        // Split into 128 KB uncompressed blocks
        val blockCount = maxOf(1, ((totalDataLen + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt())
        val blocksBuf = ByteArray(4 + blockCount * 10)
        BinaryIO.putI32BE(blocksBuf, 0, blockCount)
        var bp = 4
        var rem = totalDataLen
        for (i in 0 until blockCount) {
            val sz = minOf(CHUNK_SIZE.toLong(), rem)
            rem -= sz
            BinaryIO.putU32BE(blocksBuf, bp, sz)
            BinaryIO.putU32BE(blocksBuf, bp + 4, sz)
            BinaryIO.putU16BE(blocksBuf, bp + 8, 0x0040) // uncompressed streamed block
            bp += 10
        }

        val infoStream = ByteArrayOutputStream(16 + blocksBuf.size + nodeMeta.size * 48)
        infoStream.write(ByteArray(16)) // 16-byte hash placeholder
        infoStream.write(blocksBuf)

        val nodeCountBuf = ByteArray(4)
        BinaryIO.putI32BE(nodeCountBuf, 0, nodeMeta.size)
        infoStream.write(nodeCountBuf)

        for (nm in nodeMeta) {
            val nameBytes = (nm.name + "\u0000").toByteArray(Charsets.UTF_8)
            val rec = ByteArray(20 + nameBytes.size)
            BinaryIO.putI64BE(rec, 0, nm.offset)
            BinaryIO.putI64BE(rec, 8, nm.size)
            BinaryIO.putU32BE(rec, 16, nm.flags)
            System.arraycopy(nameBytes, 0, rec, 20, nameBytes.size)
            infoStream.write(rec)
        }
        val infoBuf = infoStream.toByteArray()

        val uvBuf = (bundle.unityVer + "\u0000").toByteArray(Charsets.UTF_8)
        val gvBuf = (bundle.genVer + "\u0000").toByteArray(Charsets.UTF_8)
        val headerRawLen = UNITY_FS_MAGIC.size + 4 + uvBuf.size + gvBuf.size + 8 + 4 + 4 + 4
        val headerPaddedLen = if (bundle.version >= 7L) ((headerRawLen + 15) and 15.inv()) else headerRawLen
        val afterInfo = headerPaddedLen + infoBuf.size
        val dataStart = (afterInfo + 15) and 15.inv()
        val dataPadLen = dataStart - afterInfo
        val totalSize = dataStart.toLong() + totalDataLen

        val header = ByteArray(headerPaddedLen)
        var hp = 0
        System.arraycopy(UNITY_FS_MAGIC, 0, header, hp, UNITY_FS_MAGIC.size)
        hp += UNITY_FS_MAGIC.size
        BinaryIO.putU32BE(header, hp, bundle.version)
        hp += 4
        System.arraycopy(uvBuf, 0, header, hp, uvBuf.size)
        hp += uvBuf.size
        System.arraycopy(gvBuf, 0, header, hp, gvBuf.size)
        hp += gvBuf.size
        BinaryIO.putI64BE(header, hp, totalSize)
        hp += 8
        BinaryIO.putU32BE(header, hp, infoBuf.size.toLong())
        hp += 4
        BinaryIO.putU32BE(header, hp, infoBuf.size.toLong())
        hp += 4
        // 0x40 (kBlocksAndDirectoryInfoCombined) | 0x200 (kBlockInfoNeedPaddingAtStart), no compression
        BinaryIO.putU32BE(header, hp, 0x240L)

        if (bundle.prefix.isNotEmpty()) out.write(bundle.prefix)
        out.write(header)
        out.write(infoBuf)
        if (dataPadLen > 0) out.write(ByteArray(dataPadLen))
        for (n in bundle.nodes) {
            out.write(n.bytes)
        }
    }

    fun writeUnityFSBytes(bundle: UnityFsBundle): ByteArray {
        val baos = ByteArrayOutputStream()
        writeUnityFS(bundle, baos)
        return baos.toByteArray()
    }
}
