package com.kurisute.launcher.patcher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PatcherCodecTest {

    @Test
    fun lz4Decode_handlesLiteralsAndOverlappingRleMatch() {
        // Literal "ABC" (len=3), then offset=1, matchLen = 6 + 4 = 10 -> repeats 'C' 10 times
        // Token = (3 << 4) | 6 = 0x36
        val compressed = byteArrayOf(
            0x36,
            'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(),
            0x01, 0x00 // offset = 1 (LE)
        )
        val decoded = Lz4Decoder.decodeBlock(compressed, 0, compressed.size, 13)
        assertEquals("ABCCCCCCCCCCC", String(decoded, Charsets.ISO_8859_1))
    }

    @Test
    fun unityFs_roundTripMultiNodeUncompressed() {
        val node1 = UnityFsNode("CAB-alpha", 0x04L, "hello-unity-1".toByteArray(Charsets.UTF_8))
        val node2 = UnityFsNode("level0", 0x00L, ByteArray(140_000) { (it % 251).toByte() })
        val orig = UnityFsBundle(
            prefix = ByteArray(0),
            version = 8L,
            unityVer = "5.x.x",
            genVer = "2022.3.10f1",
            flags = 0x240L,
            nodes = listOf(node1, node2)
        )

        val bytes = UnityFsCodec.writeUnityFSBytes(orig)
        val readBack = UnityFsCodec.readUnityFS(bytes)
        assertEquals(8L, readBack.version)
        assertEquals("2022.3.10f1", readBack.genVer)
        assertEquals(2, readBack.nodes.size)
        assertEquals("CAB-alpha", readBack.nodes[0].name)
        assertArrayEquals(node1.bytes, readBack.nodes[0].bytes)
        assertEquals("level0", readBack.nodes[1].name)
        assertArrayEquals(node2.bytes, readBack.nodes[1].bytes)
    }

    @Test
    fun parseManifestHashes_extractsAllThreeTargetBundles() {
        val out = ByteArrayOutputStream()
        val entries = listOf(
            "defaultpackage_assets_localresources_scene.bundle" to "0123456789abcdef0123456789abcdef",
            "defaultpackage_assets_localresources_table.bundle" to "fedcba9876543210fedcba9876543210",
            "defaultpackage_assets_localresources_font.bundle" to "aaaaaaaaaaaaaaaabbbbbbbbbbbbbbbb"
        )
        for ((name, hash) in entries) {
            out.write(name.toByteArray(Charsets.ISO_8859_1))
            out.write(byteArrayOf(0, 0, 0, 0)) // +4 padding
            out.write(byteArrayOf(32, 0)) // uint16LE == 32
            out.write(hash.toByteArray(Charsets.ISO_8859_1))
        }
        val parsed = BundlePatchers.parseManifestHashes(out.toByteArray())
        assertEquals(3, parsed.size)
        assertEquals("0123456789abcdef0123456789abcdef", parsed["scene"])
        assertEquals("fedcba9876543210fedcba9876543210", parsed["table"])
        assertEquals("aaaaaaaaaaaaaaaabbbbbbbbbbbbbbbb", parsed["font"])
    }

    @Test
    fun patchSceneBundle_switchesLanguageTypeToSimplifiedChinese() {
        // Construct fake level0 payload containing GameConfig signature around offset 32
        val levelBytes = ByteArray(64)
        BinaryIO.putU32LE(levelBytes, 24, 1L)     // server <= 3
        BinaryIO.putU32LE(levelBytes, 28, 0L)     // resource <= 2
        BinaryIO.putU32LE(levelBytes, 32, 10001L) // magic
        BinaryIO.putU32LE(levelBytes, 36, 1L)     // lang = JP (1)
        BinaryIO.putU32LE(levelBytes, 40, 0L)     // payment <= 1
        BinaryIO.putU32LE(levelBytes, 44, 0L)     // variant <= 1
        BinaryIO.putU32LE(levelBytes, 48, 1L)     // ssl <= 1

        val raw = UnityFsCodec.writeUnityFSBytes(
            UnityFsBundle(
                prefix = ByteArray(0),
                version = 8L,
                unityVer = "5.x.x",
                genVer = "2022.3.10f1",
                flags = 0x240L,
                nodes = listOf(UnityFsNode("level0", 0L, levelBytes))
            )
        )

        val patched = BundlePatchers.patchSceneBundle(raw, langEnumValue = 0)
        assertEquals(0L, BinaryIO.u32LE(patched.nodes[0].bytes, 36))
    }

    private fun buildSyntheticSerializedFileV22(objects: List<Pair<Int, ByteArray>>): ByteArray {
        val meta = ByteArrayOutputStream()
        // Reserve 48-byte v22 header
        meta.write(ByteArray(48))
        // unityVer CString
        meta.write("2022.3.10f1\u0000".toByteArray(Charsets.UTF_8))
        // targetPlatform (4 bytes) + enableTypeTree = 0 (1 byte)
        meta.write(ByteArray(5))
        // typeCount = objects.size (LE)
        val tmp4 = ByteArray(4)
        BinaryIO.putI32LE(tmp4, 0, objects.size)
        meta.write(tmp4)
        for ((classId, _) in objects) {
            BinaryIO.putI32LE(tmp4, 0, classId)
            meta.write(tmp4)
            meta.write(ByteArray(3)) // isStripped + scriptTypeIndex
            if (classId == 114) meta.write(ByteArray(16))
            meta.write(ByteArray(16)) // oldTypeHash
        }
        // objCount (LE)
        BinaryIO.putI32LE(tmp4, 0, objects.size)
        meta.write(tmp4)

        val payloads = ByteArrayOutputStream()
        val tmp8 = ByteArray(8)
        for ((idx, pair) in objects.withIndex()) {
            // 4-byte align object entry
            while ((meta.size() and 3) != 0) meta.write(0)
            // 8-byte align payload
            while ((payloads.size() and 7) != 0) payloads.write(0)
            val byteStart = payloads.size().toLong()
            val data = pair.second
            payloads.write(data)

            BinaryIO.putI64LE(tmp8, 0, (idx + 1).toLong()) // pathID
            meta.write(tmp8)
            BinaryIO.putI64LE(tmp8, 0, byteStart) // byteStart (v22 64-bit)
            meta.write(tmp8)
            BinaryIO.putU32LE(tmp4, 0, data.size.toLong()) // byteSize
            meta.write(tmp4)
            BinaryIO.putI32LE(tmp4, 0, idx) // typeID
            meta.write(tmp4)
        }

        // Align dataOffset to 8 bytes
        while ((meta.size() and 7) != 0) meta.write(0)
        val dataOffset = meta.size()
        val totalSize = dataOffset + payloads.size()
        val result = ByteArray(totalSize)
        val metaBytes = meta.toByteArray()
        val payBytes = payloads.toByteArray()
        System.arraycopy(metaBytes, 0, result, 0, metaBytes.size)
        System.arraycopy(payBytes, 0, result, dataOffset, payBytes.size)

        // Header: version = 22 at offset 8, endian = 0 (LE) at offset 16
        BinaryIO.putU32BE(result, 8, 22L)
        result[16] = 0
        BinaryIO.putI64BE(result, 24, totalSize.toLong())
        BinaryIO.putI64BE(result, 32, dataOffset.toLong())
        return result
    }

    private fun buildSyntheticFontObject(name: String, sfntLen: Int, fillByte: Byte): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val nameBlockLen = (4 + nameBytes.size + 3) and 3.inv()
        val headerPad = maxOf(68, nameBlockLen + 4) // ensures findEmbeddedSfntOffset (>= 64) locates SFNT
        val alignedSfnt = (sfntLen + 3) and 3.inv()
        val obj = ByteArray(headerPad + alignedSfnt + 8)
        BinaryIO.putU32LE(obj, 0, nameBytes.size.toLong())
        System.arraycopy(nameBytes, 0, obj, 4, nameBytes.size)
        // Length prefix right before SFNT
        BinaryIO.putU32LE(obj, headerPad - 4, sfntLen.toLong())
        // TrueType SFNT header: 0x00010000, numTables = 6
        BinaryIO.putU32BE(obj, headerPad, 0x00010000L)
        BinaryIO.putU16BE(obj, headerPad + 4, 6)
        // Put "cmap" as first table record tag
        val cmap = "cmap".toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(cmap, 0, obj, headerPad + 12, 4)
        // Fill body bytes so donor vs target are distinguishable
        for (i in (headerPad + 12 + 6 * 16) until (headerPad + sfntLen)) {
            obj[i] = fillByte
        }
        return obj
    }

    @Test
    fun serializedFileAndFontPatch_replacesTargetFontWith8ByteAlignment() {
        val donorFont = buildSyntheticFontObject("TIEJILITI", 2048, 0x2A)
        val targetFont = buildSyntheticFontObject("FOT-Skip Std B", 1500, 0x11)
        val sfBytes = buildSyntheticSerializedFileV22(listOf(128 to donorFont, 128 to targetFont))
        val rawBundle = UnityFsCodec.writeUnityFSBytes(
            UnityFsBundle(
                prefix = ByteArray(0),
                version = 8L,
                unityVer = "5.x.x",
                genVer = "2022.3.10f1",
                flags = 0x240L,
                nodes = listOf(UnityFsNode("CAB-font", 0L, sfBytes))
            )
        )

        val patched = BundlePatchers.patchFontBundle(rawBundle)
        val outBuf = patched.nodes[0].bytes
        val sf = SerializedFileCodec.parseSerializedFile(outBuf)
        assertEquals(2, sf.objects.size)
        for (obj in sf.objects) {
            assertEquals("Object payload must be 8-byte aligned", 0L, obj.byteStart and 7L)
        }
        // Verify target font now contains donor marker byte 0x2A
        val targetObj = sf.objects[1]
        val targetSlice = outBuf.copyOfRange(targetObj.offset, targetObj.offset + targetObj.size)
        assertTrue(targetSlice.contains(0x2A.toByte()))
    }

    @Test
    fun patchTableBundle_fillsMissingAndKanaRowsAndFallsBackToJp() {
        val rows = mutableListOf(
            arrayOf("ID", "CN", "JP"),
            arrayOf("string", "string", "string"),
            arrayOf("ID", "CN", "JP"),
            arrayOf("desc", "desc", "desc"),
            arrayOf("K1", "", "テスト1"),
            arrayOf("K2", "残留かな", "テスト2"),
            arrayOf("K3", "", "未収録JP"),
            arrayOf("K4", "正常中文", "正常JP")
        )
        val tableData = BundlePatchers.serializeGameTable(BundlePatchers.GameTable(rows.size.toLong(), 3, rows))
        val nameBytes = "Language".toByteArray(Charsets.UTF_8)
        val nameBlockLen = (4 + nameBytes.size + 3) and 3.inv()
        val padLen = (4 - (tableData.size and 3)) and 3
        val textAsset = ByteArray(nameBlockLen + 4 + tableData.size + padLen)
        BinaryIO.putU32LE(textAsset, 0, nameBytes.size.toLong())
        System.arraycopy(nameBytes, 0, textAsset, 4, nameBytes.size)
        BinaryIO.putU32LE(textAsset, nameBlockLen, tableData.size.toLong())
        System.arraycopy(tableData, 0, textAsset, nameBlockLen + 4, tableData.size)

        val sfBytes = buildSyntheticSerializedFileV22(listOf(49 to textAsset))
        val rawBundle = UnityFsCodec.writeUnityFSBytes(
            UnityFsBundle(
                prefix = ByteArray(0),
                version = 8L,
                unityVer = "5.x.x",
                genVer = "2022.3.10f1",
                flags = 0x240L,
                nodes = listOf(UnityFsNode("CAB-table", 0L, sfBytes))
            )
        )

        val dict = mapOf("K1" to "补全一", "K2" to "补全二")
        val patched = BundlePatchers.patchTableBundle(rawBundle, dict)
        val outBuf = patched.nodes[0].bytes
        val sf = SerializedFileCodec.parseSerializedFile(outBuf)
        val obj = sf.objects[0]
        val newLen = BinaryIO.u32LE(outBuf, obj.offset + nameBlockLen).toInt()
        val parsedTable = BundlePatchers.parseGameTable(outBuf, obj.offset + nameBlockLen + 4, newLen)

        assertEquals("补全一", parsedTable.rows[4][1])
        assertEquals("补全二", parsedTable.rows[5][1])
        assertEquals("未収録JP", parsedTable.rows[6][1])
        assertEquals("正常中文", parsedTable.rows[7][1])
    }

    @Test
    fun patchTableBundle_appliesOverridesAndEnrichesSkillDescriptions() {
        val rows = mutableListOf(
            arrayOf("ID", "CN", "JP"),
            arrayOf("string", "string", "string"),
            arrayOf("ID", "CN", "JP"),
            arrayOf("desc", "desc", "desc"),
            arrayOf("Eq_ArmorType_1", "重装1", "重装"),
            arrayOf("Skill_10062112_Desc", "错误旧文本", "【中距離】敵に刺突属性物理ダメージ（威力：大）。"),
            arrayOf("Skill_99999999_Desc", "对选定的敌人造成斩属性物理伤害。", "【中距離】敵に斬属性物理ダメージ（威力：大）。"),
            arrayOf("Skill_99999998_Desc", "【远距离】对敌方造成复合伤害。", "【遠距離】敵に複合ダメージ（合計威力：超特大）。")
        )
        val tableData = BundlePatchers.serializeGameTable(BundlePatchers.GameTable(rows.size.toLong(), 3, rows))
        val nameBytes = "Language".toByteArray(Charsets.UTF_8)
        val nameBlockLen = (4 + nameBytes.size + 3) and 3.inv()
        val padLen = (4 - (tableData.size and 3)) and 3
        val textAsset = ByteArray(nameBlockLen + 4 + tableData.size + padLen)
        BinaryIO.putU32LE(textAsset, 0, nameBytes.size.toLong())
        System.arraycopy(nameBytes, 0, textAsset, 4, nameBytes.size)
        BinaryIO.putU32LE(textAsset, nameBlockLen, tableData.size.toLong())
        System.arraycopy(tableData, 0, textAsset, nameBlockLen + 4, tableData.size)

        val sfBytes = buildSyntheticSerializedFileV22(listOf(49 to textAsset))
        val rawBundle = UnityFsCodec.writeUnityFSBytes(
            UnityFsBundle(
                prefix = ByteArray(0),
                version = 8L,
                unityVer = "5.x.x",
                genVer = "2022.3.10f1",
                flags = 0x240L,
                nodes = listOf(UnityFsNode("CAB-table", 0L, sfBytes))
            )
        )

        val patched = BundlePatchers.patchTableBundle(rawBundle, emptyMap(), BundlePatchers.DEFAULT_ZH_CN_OVERRIDES)
        val outBuf = patched.nodes[0].bytes
        val sf = SerializedFileCodec.parseSerializedFile(outBuf)
        val obj = sf.objects[0]
        val newLen = BinaryIO.u32LE(outBuf, obj.offset + nameBlockLen).toInt()
        val parsedTable = BundlePatchers.parseGameTable(outBuf, obj.offset + nameBlockLen + 4, newLen)

        assertEquals("重装", parsedTable.rows[4][1])
        assertEquals("【中距离】对选定的敌人造成刺突属性物理伤害（威力：大）。", parsedTable.rows[5][1])
        assertEquals("【中距离】对选定的敌人造成斩属性物理伤害（威力：大）。", parsedTable.rows[6][1])
        assertEquals("【远距离】对敌方造成复合伤害（合计威力：超特大）。", parsedTable.rows[7][1])
    }

    @Test
    fun hotUpdate_compareSemVerHandlesVersionsCorrectly() {
        assertTrue(HotUpdateManager.compareSemVer("v1.1.0", "1.0.0") > 0)
        assertTrue(HotUpdateManager.compareSemVer("v1.10.0", "v1.2.0") > 0)
        assertEquals(0, HotUpdateManager.compareSemVer("v1.1.0", "1.1.0"))
        assertTrue(HotUpdateManager.compareSemVer("1.0.0", "1.0.1") < 0)
    }
}
