package com.kurisute.launcher.patcher

import java.io.ByteArrayOutputStream

/**
 * Bundle-specific binary patchers ported from PC kurisute-launcher:
 * - YooAsset manifest hash parser
 * - scene.bundle: GameConfig.languageType -> 0 (Simplified Chinese)
 * - font.bundle: replace embedded SFNT m_FontData of JP UI fonts with built-in TIEJILITI
 * - table.bundle: patch Language TextAsset CN cells using zh-missing-dict.json + JP fallback
 */
object BundlePatchers {

    val TARGET_BUNDLES: Map<String, String> = linkedMapOf(
        "scene" to "defaultpackage_assets_localresources_scene.bundle",
        "table" to "defaultpackage_assets_localresources_table.bundle",
        "font" to "defaultpackage_assets_localresources_font.bundle"
    )

    private val FALLBACK_TARGET_FONTS: Set<String> = setOf(
        "FOT-Skip Std B",
        "IBMPlexSansJP-Bold",
        "MaruJP",
        "DARUMADROPONE-REGULAR",
        "IBMPlexSans-Bold"
    )

    private val SCENE_NODE_REGEX = Regex("^(?:level\\d+|BuildPlayer-[^./]+)$")
    private val HEX32_REGEX = Regex("^[0-9a-f]{32}$")
    private val HAS_REAL_KANA_REGEX = Regex("[\\u3040-\\u309F\\u30A1-\\u30FA\\u30FC-\\u30FF]")

    private val SKILL_DESC_ID_REGEX = Regex("^Skill_.*_Desc$", RegexOption.IGNORE_CASE)
    private val CN_DIST_TAG_REGEX = Regex("[【\\[](近|中|远|遠)距离[】\\]]")
    private val JP_DIST_TAG_REGEX = Regex("^【(近距離|中距離|遠距離)】")
    private val CN_TIER_REGEX = Regex("[（(](微小|小|中|大|特大|超特大|极大|極大)[）)]")
    private val JP_POWER_TIER_REGEX = Regex("（(合計)?威力[：:](微小|小|中|大|特大|超特大|極大)）")
    private val CN_ATK_OR_DMG_REGEX = Regex("(攻击|伤害)")

    // Default fallback overrides for official dev-draft numbered rows & broken/placeholder CN skill rows
    val DEFAULT_ZH_CN_OVERRIDES: Map<String, String> = mapOf(
        "Eq_ArmorType_1" to "重装",
        "Eq_ArmorType_2" to "轻装",
        "Eq_ArmorType_3" to "法衣",
        "Eq_ArmorType_4" to "盾",
        "Eq_ArmorType_5" to "帽子",
        "Eq_WeaponType_1" to "骑士",
        "Eq_WeaponType_2" to "浪人",
        "Eq_WeaponType_3" to "创造",
        "Eq_WeaponType_4" to "佣兵",
        "Eq_WeaponType_5" to "猎人",
        "Eq_WeaponType_6" to "魔导士",
        "Eq_WeaponType_7" to "武者",
        "Eq_WeaponType_8" to "诡计",
        "Eq_WeaponType_9" to "术法",
        "Skill_10062111_Desc" to "【远距离】对选定的敌人造成终末属性魔法伤害（威力：中），并低概率附加“眩晕”状态（中度，仅限本回合）。",
        "Skill_10062112_Desc" to "【中距离】对选定的敌人造成刺突属性物理伤害（威力：大）。",
        "Skill_10062113_Desc" to "【中距离】对选定的敌人造成刺突属性物理伤害和冰霜属性魔法伤害（合计威力：超特大）。",
        "Skill_10253121_Desc" to "【远距离】对敌方全体造成狂热属性魔法伤害（威力：小），并回复我方全体HP。",
        "Skill_10093121_Desc" to "【远距离】对选定的敌人造成刺突属性物理伤害和冰霜属性魔法伤害（合计威力：超特大）。",
        "Ability_10241131_Desc" to "攻击时，低概率使自身的物理攻击力提升（小）。※效果持续2回合。"
    )

    private fun enrichSkillDescCn(id: String, cn: String, jp: String): String {
        if (!SKILL_DESC_ID_REGEX.matches(id) || cn.isEmpty() || jp.isEmpty()) return cn
        var out = cn

        // 1. Prepend missing distance tag 【近距离】/【中距离】/【远距离】 from JP column
        if (!CN_DIST_TAG_REGEX.containsMatchIn(out)) {
            val dm = JP_DIST_TAG_REGEX.find(jp)
            if (dm != null) {
                val distCn = when (dm.groupValues[1]) {
                    "近距離" -> "近距离"
                    "中距離" -> "中距离"
                    else -> "远距离"
                }
                out = "【$distCn】$out"
            }
        }

        // 2. Sync missing power tier （威力：...） or （合计威力：...） from JP column
        if (!out.contains("威力") && !CN_TIER_REGEX.containsMatchIn(out)) {
            val pm = JP_POWER_TIER_REGEX.find(jp)
            if (pm != null) {
                val prefix = if (pm.groupValues[1].isNotEmpty()) "合计威力：" else "威力："
                val tier = if (pm.groupValues[2] == "極大") "极大" else pm.groupValues[2]
                val tag = "（$prefix$tier）"
                val atkMatch = CN_ATK_OR_DMG_REGEX.find(out)
                out = if (atkMatch != null) {
                    val idx = atkMatch.range.last + 1
                    out.substring(0, idx) + tag + out.substring(idx)
                } else {
                    val dotIdx = out.indexOf('。')
                    if (dotIdx >= 0) {
                        out.substring(0, dotIdx) + tag + out.substring(dotIdx)
                    } else {
                        out + tag
                    }
                }
            }
        }

        return out
    }

    private val CMAP_BYTES = "cmap".toByteArray(Charsets.ISO_8859_1)

    // ============ YooAsset Manifest Parser ============

    fun parseManifestHashes(manifestBuf: ByteArray): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((kind, name) in TARGET_BUNDLES) {
            val marker = name.toByteArray(Charsets.ISO_8859_1)
            val idx = BinaryIO.indexOfBytes(manifestBuf, marker)
            if (idx < 0) continue
            val end = idx + marker.size
            if (end + 38 > manifestBuf.size) continue
            val hashLen = BinaryIO.u16LE(manifestBuf, end + 4)
            if (hashLen != 32) continue
            val hash = String(manifestBuf, end + 6, 32, Charsets.ISO_8859_1)
            if (HEX32_REGEX.matches(hash)) {
                result[kind] = hash
            }
        }
        return result
    }

    // ============ 1. Scene Bundle Patcher ============

    fun patchSceneBundle(rawBuf: ByteArray, langEnumValue: Int = 0): UnityFsBundle {
        val bundle = UnityFsCodec.readUnityFS(rawBuf)
        var patched = 0
        for (node in bundle.nodes) {
            if (!SCENE_NODE_REGEX.matches(node.name)) continue
            val b = node.bytes
            var i = 8
            while (i + 24 <= b.size) {
                if (BinaryIO.u32LE(b, i) == 10001L) {
                    val server = BinaryIO.u32LE(b, i - 8)
                    val resource = BinaryIO.u32LE(b, i - 4)
                    val lang = BinaryIO.u32LE(b, i + 4)
                    val payment = BinaryIO.u32LE(b, i + 8)
                    val variant = BinaryIO.u32LE(b, i + 12)
                    val ssl = BinaryIO.u32LE(b, i + 16)
                    if (server <= 3L && resource <= 2L && lang <= 3L &&
                        payment <= 1L && variant <= 1L && ssl <= 1L
                    ) {
                        BinaryIO.putU32LE(b, i + 4, langEnumValue.toLong())
                        patched++
                    }
                }
                i += 4
            }
        }
        if (patched == 0) {
            throw IllegalStateException("GameConfig.languageType not found in scene.bundle")
        }
        return bundle
    }

    // ============ 2. Font Bundle Patcher ============

    private class FontDataParts(
        val prefixStart: Int,
        val prefixEnd: Int,
        val fontStart: Int,
        val fontLen: Int,
        val tailStart: Int,
        val tailEnd: Int
    )

    private fun findEmbeddedSfntOffset(buf: ByteArray, objStart: Int, objSize: Int): Int {
        var rel = 64
        while (rel + 256 < objSize) {
            val abs = objStart + rel
            val tag = BinaryIO.u32BE(buf, abs)
            if (tag == 0x00010000L || tag == 0x4F54544FL) {
                val nt = BinaryIO.u16BE(buf, abs + 4)
                if (nt in 6..48 && rel + 12 + nt * 16 < objSize) {
                    for (t in 0 until nt) {
                        val rec = abs + 12 + t * 16
                        if (buf[rec] == CMAP_BYTES[0] &&
                            buf[rec + 1] == CMAP_BYTES[1] &&
                            buf[rec + 2] == CMAP_BYTES[2] &&
                            buf[rec + 3] == CMAP_BYTES[3]
                        ) {
                            return rel
                        }
                    }
                }
            }
            rel += 4
        }
        return -1
    }

    private fun extractFontDataParts(buf: ByteArray, objStart: Int, objSize: Int): FontDataParts? {
        val fOff = findEmbeddedSfntOffset(buf, objStart, objSize)
        if (fOff < 4) return null
        val declaredLen = BinaryIO.u32LE(buf, objStart + fOff - 4).toInt()
        if (declaredLen <= 1024 || fOff + declaredLen > objSize) return null
        val alignedEnd = (fOff + declaredLen + 3) and 3.inv()
        if (alignedEnd > objSize) return null
        return FontDataParts(
            prefixStart = objStart,
            prefixEnd = objStart + fOff - 4,
            fontStart = objStart + fOff,
            fontLen = declaredLen,
            tailStart = objStart + alignedEnd,
            tailEnd = objStart + objSize
        )
    }

    fun patchFontBundle(rawBuf: ByteArray): UnityFsBundle {
        val bundle = UnityFsCodec.readUnityFS(rawBuf)
        val node = bundle.nodes[0]
        val buf = node.bytes
        val sf = SerializedFileCodec.parseSerializedFile(buf)

        val fontsByName = HashMap<String, SerializedObject>()
        val fontObjs = ArrayList<Pair<String, SerializedObject>>()
        for (obj in sf.objects) {
            if (obj.classID != 128) continue
            val nLen = BinaryIO.u32LE(buf, obj.offset).toInt()
            if (nLen <= 0 || nLen > 128) continue
            val name = String(buf, obj.offset + 4, nLen, Charsets.UTF_8)
            fontsByName[name] = obj
            fontObjs.add(name to obj)
        }

        // Prefer TIEJILITI (100% 3438/3438 CN + kana + ASCII); fallback to KingnamypeYuanmoSC-Regular
        val donorObj = fontsByName["TIEJILITI"] ?: fontsByName["KingnamypeYuanmoSC-Regular"]
            ?: throw IllegalStateException("Built-in SC donor font not found in font.bundle")

        val donorParts = extractFontDataParts(buf, donorObj.offset, donorObj.size)
            ?: throw IllegalStateException("Failed to parse donor font m_FontData")

        val donorPadLen = (4 - (donorParts.fontLen and 3)) and 3
        val donorLenBuf = ByteArray(4)
        BinaryIO.putU32LE(donorLenBuf, 0, donorParts.fontLen.toLong())
        val zeroPad = ByteArray(donorPadLen)

        val replacements = HashMap<Long, ByteArray>()
        for ((name, obj) in fontObjs) {
            if (obj.pathID == donorObj.pathID) continue
            if (name !in FALLBACK_TARGET_FONTS && name != "KingnamypeYuanmoSC-Regular") continue
            val parts = extractFontDataParts(buf, obj.offset, obj.size) ?: continue
            val prefixLen = parts.prefixEnd - parts.prefixStart
            val tailLen = parts.tailEnd - parts.tailStart
            val out = ByteArray(prefixLen + 4 + donorParts.fontLen + donorPadLen + tailLen)
            var p = 0
            System.arraycopy(buf, parts.prefixStart, out, p, prefixLen)
            p += prefixLen
            System.arraycopy(donorLenBuf, 0, out, p, 4)
            p += 4
            System.arraycopy(buf, donorParts.fontStart, out, p, donorParts.fontLen)
            p += donorParts.fontLen
            if (donorPadLen > 0) {
                System.arraycopy(zeroPad, 0, out, p, donorPadLen)
                p += donorPadLen
            }
            System.arraycopy(buf, parts.tailStart, out, p, tailLen)
            replacements[obj.pathID] = out
        }

        if (replacements.isNotEmpty()) {
            node.bytes = SerializedFileCodec.rebuildSerializedFile(buf, sf, replacements)
        }
        return bundle
    }

    // ============ 3. Table Bundle Patcher ============

    data class GameTable(
        val count: Long,
        val columns: Int,
        val rows: MutableList<Array<String>>
    )

    fun parseGameTable(bytes: ByteArray, start: Int = 0, len: Int = bytes.size - start): GameTable {
        val count = BinaryIO.u32BE(bytes, start)
        val columns = BinaryIO.u32BE(bytes, start + 4).toInt()
        val rows = ArrayList<Array<String>>()
        val end = start + len
        var p = start + 8
        while (p < end) {
            val row = Array(columns) { "" }
            for (c in 0 until columns) {
                val cellLen = BinaryIO.i16BE(bytes, p)
                row[c] = if (cellLen > 0) {
                    String(bytes, p + 2, cellLen, Charsets.UTF_8)
                } else {
                    ""
                }
                p += 2 + cellLen
            }
            rows.add(row)
        }
        return GameTable(count, columns, rows)
    }

    fun serializeGameTable(table: GameTable): ByteArray {
        val out = ByteArrayOutputStream(8 + table.rows.size * table.columns * 8)
        val head = ByteArray(8)
        BinaryIO.putU32BE(head, 0, table.count)
        BinaryIO.putU32BE(head, 4, table.columns.toLong())
        out.write(head)
        val lenBuf = ByteArray(2)
        for (row in table.rows) {
            for (c in 0 until table.columns) {
                val s = row[c]
                if (s.isEmpty()) {
                    BinaryIO.putI16BE(lenBuf, 0, 0)
                    out.write(lenBuf)
                } else {
                    val b = s.toByteArray(Charsets.UTF_8)
                    val writeLen = minOf(b.size, 32767)
                    BinaryIO.putI16BE(lenBuf, 0, writeLen)
                    out.write(lenBuf)
                    out.write(b, 0, writeLen)
                }
            }
        }
        return out.toByteArray()
    }

    fun patchTableBundle(
        rawBuf: ByteArray,
        zhMissingDict: Map<String, String>,
        zhOverrides: Map<String, String> = DEFAULT_ZH_CN_OVERRIDES
    ): UnityFsBundle {
        val bundle = UnityFsCodec.readUnityFS(rawBuf)
        val node = bundle.nodes[0]
        val buf = node.bytes
        val sf = SerializedFileCodec.parseSerializedFile(buf)

        val replacements = HashMap<Long, ByteArray>()
        for (obj in sf.objects) {
            if (obj.classID != 49) continue
            val nLen = BinaryIO.u32LE(buf, obj.offset).toInt()
            if (nLen <= 0 || nLen > 128) continue
            val name = String(buf, obj.offset + 4, nLen, Charsets.UTF_8)
            if (name != "Language") continue

            val nameBlockLen = (4 + nLen + 3) and 3.inv()
            val dataLen = BinaryIO.u32LE(buf, obj.offset + nameBlockLen).toInt()
            val table = parseGameTable(buf, obj.offset + nameBlockLen + 4, dataLen)
            val fieldNames = if (table.rows.size > 2) table.rows[2] else emptyArray()
            val idCol = fieldNames.indexOf("ID")
            val cnCol = fieldNames.indexOf("CN")
            val jpCol = fieldNames.indexOf("JP")
            if (cnCol < 0) continue

            for (r in 4 until table.rows.size) {
                val row = table.rows[r]
                val id = if (idCol >= 0) row[idCol] else ""
                var valStr = row[cnCol]
                val jpVal = if (jpCol >= 0) row[jpCol] else ""
                val overrideVal = if (id.isNotEmpty()) zhOverrides[id] else null
                if (overrideVal != null) {
                    valStr = overrideVal
                } else {
                    if (valStr.isEmpty() || HAS_REAL_KANA_REGEX.containsMatchIn(valStr)) {
                        val patch = if (id.isNotEmpty()) zhMissingDict[id] else null
                        if (patch != null) {
                            valStr = patch
                        } else if (valStr.isEmpty() && jpVal.isNotEmpty()) {
                            valStr = jpVal
                        }
                    }
                    if (id.isNotEmpty() && valStr.isNotEmpty() && jpVal.isNotEmpty()) {
                        valStr = enrichSkillDescCn(id, valStr, jpVal)
                    }
                }
                row[cnCol] = valStr
            }

            val newData = serializeGameTable(table)
            val padLen = (4 - (newData.size and 3)) and 3
            val out = ByteArray(nameBlockLen + 4 + newData.size + padLen)
            System.arraycopy(buf, obj.offset, out, 0, nameBlockLen)
            BinaryIO.putU32LE(out, nameBlockLen, newData.size.toLong())
            System.arraycopy(newData, 0, out, nameBlockLen + 4, newData.size)
            replacements[obj.pathID] = out
            break
        }

        if (replacements.isNotEmpty()) {
            node.bytes = SerializedFileCodec.rebuildSerializedFile(buf, sf, replacements)
        }
        return bundle
    }
}
