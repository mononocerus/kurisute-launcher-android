package com.kurisute.launcher.auto

import com.kurisute.launcher.patcher.UnityFsCodec
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Lossless Protobuf state tracker & local `table` bundle parser backing both:
 *  - Auto-Battle Engine (Beta): activity progress (MsgId=97), tower cleared count (MsgId=3090),
 *    current stageId (MsgId=3039/3053), live stamina & potion bag (MsgId=101/1020/3035/3055).
 *  - Tower Full-Star Formation Advisor: latest `Tower_vN` Boss floor 5-star conditions,
 *    character master metadata (rarity/job/bilingual names), owned character levels & power,
 *    and per-floor 5-star completion bits.
 *
 * Thread-safe: `onProtoPacket` may be invoked from the WebView JavaBridge thread while UI/coroutines read state.
 */
class GameStateTracker {

    data class ProtoField(
        val fn: Int,
        val wt: Int,
        val valLong: Long = 0L,
        val buf: ByteArray? = null
    )

    data class ActivityStage(val id: String, val cleared: Boolean)

    data class ActivityTier(
        val total: Int,
        val cleared: Int,
        val unlocked: Int,
        val nextIdx: Int,
        val nextStage: ActivityStage?,
        val allCleared: Boolean,
        val stages: List<ActivityStage>
    )

    data class ActivityProgress(
        val actCode: String,
        val easy: ActivityTier,
        val normal: ActivityTier,
        val hard: ActivityTier,
        val allCleared: Boolean
    )

    data class PotionBatch(val id: String, val count: Int)

    data class StaminaInventory(
        val known: Boolean,
        val limitedTotal: Int,
        val limitedBatches: List<PotionBatch>,
        val normalSmallCount: Int,
        val currentStamina: Int?
    )

    data class RepeatBattleEstimate(
        val currentStamina: Int?,
        val stageId: String,
        val stageCost: Int?,
        val potionStamina: Int,
        val totalStamina: Int?,
        val estimatedBattles: Int?,
        val remainderStamina: Int?
    )

    data class StageCostMeta(
        val stamina: Int,
        val isBoss: Boolean,
        val tier: Int,
        val num: Int
    )

    data class OwnedCharSnapshot(
        val id: String,
        val level: Int,
        val power: Int
    )

    data class CharMeta(
        val id: String,
        val baseNameZh: String,
        val baseNameJa: String,
        val titleZh: String,
        val titleJa: String,
        val rarity: Int,
        val jobId: Int
    ) {
        val displayNameZh: String get() = if (baseNameZh.isNotEmpty()) "$baseNameZh · $titleZh" else titleZh
        val displayNameJa: String get() = if (baseNameJa.isNotEmpty()) "$baseNameJa・$titleJa" else titleJa
    }

    data class ChallengeCondition(
        val raw: String,
        val type: Int,
        val param: Int,
        val jobIds: List<Int>
    )

    data class BossFloorMeta(
        val floor: Int,
        val stageId: String,
        val conditions: List<ChallengeCondition>
    )

    data class FloorStarProgress(
        val starCount: Int,
        val bits: List<Boolean>?
    )

    data class TowerConditionAdvice(
        val text: String,
        val jobIds: List<Int>,
        val done: Boolean
    )

    data class TowerCharAdvice(
        val id: String,
        val name: String,
        val rarity: Int,
        val jobId: Int,
        val jobName: String,
        val level: Int,
        val power: Int
    )

    data class TowerFloorAdvice(
        val floor: Int,
        val stageId: String,
        val starsEarned: Int,
        val totalStars: Int,
        val hasJobLimit: Boolean,
        val requiredJobNames: List<String>,
        val missingConditions: List<TowerConditionAdvice>,
        val doneConditions: List<TowerConditionAdvice>,
        val recommendedChars: List<TowerCharAdvice>
    )

    data class TowerAdvicePayload(
        val ownedCount: Int,
        val floors: List<TowerFloorAdvice>,
        val tableLoaded: Boolean,
        val towerProgressCaptured: Boolean = false,
        val towerClearedCount: Int? = null
    )

    companion object {
        val JOB_NAMES_ZH = mapOf(
            101 to "骑士",
            102 to "浪人",
            103 to "创造",
            104 to "佣兵",
            105 to "猎人",
            106 to "魔导士",
            107 to "武者",
            108 to "诡计",
            109 to "术法"
        )

        val JOB_NAMES_JA = mapOf(
            101 to "ナイト",
            102 to "ローニン",
            103 to "クリエイター",
            104 to "マーセナリー",
            105 to "ハンター",
            106 to "メイジ",
            107 to "モンク",
            108 to "トリックスター",
            109 to "ソーサラー"
        )

        private val ACT_STAGE_RE = Regex("\u001a[\u0009\u000b]\n\u0007(\\d{7})(\u0010\u0001)?")
        private val ACT_STAGE_FULL_RE = Regex("^(51|52|53|96)\\d{5}$")
        private val ACT_STAGE_ID_RE = Regex("(51|52|53|96)\\d{5}")
        private val ANY_STAGE_ID_RE = Regex("(51|52|53|88|96)\\d{5}")
        private val TOWER_STAGE_ID_RE = Regex("880\\d{4}")
        private val TOWER_STAGE_FULL_RE = Regex("^880\\d{4}$")
        private val TOWER_PROGRESS_RE = Regex(
            "\n\u0007(880\\d{4})(?:\u0010([\u0000-\u0005]))?\u0018\u0001(?:.{0,4}\u0005([\u0000\u0001]{5}))?",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )
        private val STAMINA_ITEM_RE = Regex("^241[12]\\d{4}$")

        // Table bundle parsing regexes
        private val BASE_NAME_PAIR_RE = Regex("([^\u0000]{1,24})\u0000[^\u0000]([^\u0000]{1,24})\u0000\u0006(6\\d{5})\u0000\u0004(6\\d{3})\u0000")
        private val BASE_NAME_1_RE = Regex("([^\u0000]{1,24})\u0000\u0006(6\\d{5})\u0000\u0004(6\\d{3})\u0000")
        private val BASE_NAME_2_RE = Regex(",(60\\d{2})\\d{2}\u0000\u00010\u0000\u00011\u0000+\\S+\u0000[^\u0000]+\u0000([^\u0000]{1,30})\u0000")
        private val BASE_NAME_3_RE = Regex("\u0000\u0004(60\\d{2})\u0000([^\u0000]{1,24})\u0000")
        private val TITLE_RE = Regex("CTitleName(6\\d{5})\u0000{3}[^\u0000]([^\u0000]{1,80})\u0000[^\u0000]([^\u0000]{0,120})\u0000")
        private val ROLE_RE = Regex("CTitleName(6\\d{5})\u0000\u0004(6\\d{3})\u0000\u0001([1-5])\u0000\u0001\\d\u0000\u0002\\d{2}\u0000\u0001([1-9])\u0000")
        private val TOWER_VER_RE = Regex("Tower_v(\\d+)")
        private val TOWER_BOSS_PRIMARY_RE = Regex(
            "\u0007(880\\d{4})\u0000(?:[^\u0000]*\u0000){10,18}\u000fBattle_TOWER_01\u0000\nBosspass01\u0000.([^\u0000]+)",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )
        private val TOWER_BOSS_FALLBACK_RE = Regex(
            "Bosspass01\u0000[^\u0000]+\u0000\u0007(880\\d{4})\u0000[\\s\\S]{1,120}?((?:[1-4],\\d+(?:,\\d+)*;){2,5})"
        )
        private val ONLY_NUM_PUNCT_RE = Regex("^[0-9.,\\-\\s]+$")
        private val CJK_NAME_RE = Regex("^[\\u4e00-\\u9fffA-Za-z·・]{1,12}$")
        private val CJK_ONLY_RE = Regex("^[\\u4e00-\\u9fff]{1,8}$")
        private val STAGE_ROW_MARKER = byteArrayOf(0x00, 0x04, 'E'.code.toByte(), '0'.code.toByte())
        private val ENTER_STAGE_RE = Regex("\u00075[123]\\d{5}")
        private val ACT_STAGE_COST_ID_RE = Regex("^5[123]\\d{5}$")

        fun getJobLabel(jobId: Int, isChinese: Boolean): String {
            return if (isChinese) JOB_NAMES_ZH[jobId] ?: "职业$jobId"
            else JOB_NAMES_JA[jobId] ?: "Job$jobId"
        }

        // ==================== Pure-Kotlin Protobuf Helpers ====================

        fun readVarint(buf: ByteArray, offset: Int): Pair<Long, Int> {
            var result = 0L
            var shift = 0
            var i = offset
            while (i < buf.size) {
                val b = buf[i++].toInt() and 0xFF
                result = result or ((b.toLong() and 0x7FL) shl shift)
                if ((b and 0x80) == 0) return result to i
                shift += 7
                if (shift > 63) break
            }
            return result to i
        }

        fun unpackVarints(buf: ByteArray): List<Long> {
            val out = ArrayList<Long>()
            var i = 0
            while (i < buf.size) {
                val (v, ni) = readVarint(buf, i)
                if (ni <= i) break
                out.add(v)
                i = ni
            }
            return out
        }

        fun decodeProtoFields(buf: ByteArray, start: Int = 0, end: Int = buf.size): List<ProtoField> {
            val fields = ArrayList<ProtoField>()
            var i = start
            while (i < end) {
                val (tag, ni) = readVarint(buf, i)
                if (ni <= i || ni > end) break
                i = ni
                val fn = (tag ushr 3).toInt()
                val wt = (tag and 7L).toInt()
                when (wt) {
                    0 -> {
                        val (v, ni2) = readVarint(buf, i)
                        if (ni2 > end) break
                        i = ni2
                        fields.add(ProtoField(fn = fn, wt = wt, valLong = v))
                    }
                    2 -> {
                        val (lenLong, ni2) = readVarint(buf, i)
                        if (lenLong < 0L || lenLong > (end - ni2).toLong()) break
                        val len = lenLong.toInt()
                        val sub = buf.copyOfRange(ni2, ni2 + len)
                        i = ni2 + len
                        fields.add(ProtoField(fn = fn, wt = wt, buf = sub))
                    }
                    5 -> {
                        if (i + 4 > end) break
                        val v = (buf[i].toLong() and 0xFFL) or
                            ((buf[i + 1].toLong() and 0xFFL) shl 8) or
                            ((buf[i + 2].toLong() and 0xFFL) shl 16) or
                            ((buf[i + 3].toLong() and 0xFFL) shl 24)
                        i += 4
                        fields.add(ProtoField(fn = fn, wt = wt, valLong = v))
                    }
                    1 -> {
                        if (i + 8 > end) break
                        i += 8
                        fields.add(ProtoField(fn = fn, wt = wt, valLong = 0L))
                    }
                    else -> break
                }
            }
            return fields
        }

        private fun isCharIdBuf(buf: ByteArray?): Boolean {
            if (buf == null || buf.size != 6) return false
            if (buf[0] != '6'.code.toByte()) return false
            for (i in 1 until 6) {
                val c = buf[i].toInt() and 0xFF
                if (c < '0'.code || c > '9'.code) return false
            }
            return true
        }

        private fun summarizeTier(list: List<ActivityStage>): ActivityTier {
            val cleared = list.count { it.cleared }
            val firstUncleared = list.indexOfFirst { !it.cleared }
            return ActivityTier(
                total = list.size,
                cleared = cleared,
                unlocked = if (list.isNotEmpty()) minOf(list.size, cleared + 1) else 0,
                nextIdx = firstUncleared,
                nextStage = if (firstUncleared >= 0) list[firstUncleared] else null,
                allCleared = list.isNotEmpty() && firstUncleared < 0,
                stages = list
            )
        }

        private fun isFiveStarBits(buf: ByteArray?): Boolean {
            if (buf == null || buf.size != 5) return false
            for (b in buf) {
                val v = b.toInt() and 0xFF
                if (v != 0 && v != 1) return false
            }
            return true
        }

        private fun findFiveStarBits(fields: List<ProtoField>, depth: Int = 0): List<Boolean>? {
            if (depth > 2) return null
            for (f in fields) {
                if (f.wt == 2 && isFiveStarBits(f.buf)) {
                    return f.buf!!.map { (it.toInt() and 0xFF) == 1 }
                }
            }
            for (f in fields) {
                val sub = f.buf ?: continue
                if (f.wt == 2 && sub.size in 5..32) {
                    val nested = findFiveStarBits(decodeProtoFields(sub), depth + 1)
                    if (nested != null) return nested
                }
            }
            return null
        }

        private fun extractActivityStagesProto(
            bytes: ByteArray,
            depth: Int = 0,
            out: MutableMap<String, Boolean>
        ) {
            if (bytes.size < 9 || depth > 6) return
            val fields = decodeProtoFields(bytes)
            if (fields.isEmpty()) return

            var stageId: String? = null
            var cleared = false
            val subs = ArrayList<ByteArray>()
            for (f in fields) {
                if (f.fn == 1 && f.wt == 2 && f.buf != null && f.buf.size == 7) {
                    val s = String(f.buf, Charsets.ISO_8859_1)
                    if (ACT_STAGE_FULL_RE.matches(s)) stageId = s
                } else if (f.fn == 2 && f.wt == 0 && f.valLong == 1L) {
                    cleared = true
                } else if (f.wt == 2 && f.buf != null && f.buf.size >= 9) {
                    subs.add(f.buf)
                }
            }
            if (stageId != null) {
                out[stageId] = (out[stageId] == true) || cleared
            } else {
                for (sub in subs) extractActivityStagesProto(sub, depth + 1, out)
            }
        }

        private fun extractTowerProgressProto(
            bytes: ByteArray,
            depth: Int = 0,
            idsOut: MutableSet<String>,
            starsOut: MutableMap<String, FloorStarProgress>
        ) {
            if (bytes.size < 9 || depth > 6) return
            val fields = decodeProtoFields(bytes)
            if (fields.isEmpty()) return

            var stageId: String? = null
            var starCount: Int? = null
            val subs = ArrayList<ByteArray>()
            for (f in fields) {
                if (f.fn == 1 && f.wt == 2 && f.buf != null && f.buf.size == 7) {
                    val s = String(f.buf, Charsets.ISO_8859_1)
                    if (TOWER_STAGE_FULL_RE.matches(s)) stageId = s
                } else if (f.fn == 2 && f.wt == 0 && f.valLong in 0L..5L) {
                    starCount = f.valLong.toInt()
                } else if (f.wt == 2 && f.buf != null && f.buf.size >= 9) {
                    subs.add(f.buf)
                }
            }
            if (stageId != null) {
                idsOut.add(stageId)
                val bits = findFiveStarBits(fields)
                if (starCount != null || bits != null) {
                    val prev = starsOut[stageId]
                    val resolvedStars = starCount ?: bits?.count { it } ?: prev?.starCount ?: 0
                    val resolvedBits = bits ?: prev?.bits
                    starsOut[stageId] = FloorStarProgress(starCount = resolvedStars, bits = resolvedBits)
                }
            } else {
                for (sub in subs) extractTowerProgressProto(sub, depth + 1, idsOut, starsOut)
            }
        }

        fun parseActivityMsg97(bytes: ByteArray): ActivityProgress? {
            if (bytes.isEmpty()) return null
            val dedup = LinkedHashMap<String, Boolean>()
            extractActivityStagesProto(bytes, depth = 0, out = dedup)
            if (dedup.isEmpty()) {
                val latin1 = String(bytes, Charsets.ISO_8859_1)
                for (m in ACT_STAGE_RE.findAll(latin1)) {
                    val id = m.groupValues[1]
                    val cleared = m.groupValues[2].isNotEmpty()
                    dedup[id] = (dedup[id] == true) || cleared
                }
            }
            if (dedup.isEmpty()) return null
            val stages = dedup.entries.map { ActivityStage(id = it.key, cleared = it.value) }

            val byAct = LinkedHashMap<String, MutableList<ActivityStage>>()
            for (st in stages) {
                val code = st.id.substring(2, 5)
                byAct.getOrPut(code) { ArrayList() }.add(st)
            }

            var chosen: ActivityProgress? = null
            for (code in byAct.keys.sortedDescending()) {
                val list = byAct[code] ?: emptyList()
                val easy = summarizeTier(list.filter { it.id.startsWith("51") || it.id.startsWith("96") })
                val normal = summarizeTier(list.filter { it.id.startsWith("52") })
                val hard = summarizeTier(list.filter { it.id.startsWith("53") })
                val allCleared =
                    (easy.total == 0 || easy.allCleared) &&
                        (normal.total == 0 || normal.allCleared) &&
                        (hard.total == 0 || hard.allCleared)
                val candidate = ActivityProgress(code, easy, normal, hard, allCleared)
                if (chosen == null) chosen = candidate
                if (!allCleared) {
                    chosen = candidate
                    break
                }
            }
            return chosen
        }

        fun extractCurrentStamina(bytes: ByteArray): Int? {
            val top = decodeProtoFields(bytes)
            for (f in top) {
                if (f.fn == 7 && f.wt == 2 && f.buf != null) {
                    val sub = decodeProtoFields(f.buf)
                    val sf = sub.firstOrNull { it.fn == 7 && it.wt == 0 }
                    if (sf != null) return sf.valLong.toInt()
                    // Protobuf can omit zero-valued stamina in a full player snapshot.
                    if (sub.any { it.fn == 11 && it.wt == 0 && it.valLong > 0 } &&
                        sub.any { it.fn == 8 && it.wt == 0 }) return 0
                }
            }
            return null
        }

        fun extractStaminaBag(
            bytes: ByteArray,
            depth: Int = 0,
            out: MutableMap<String, Int> = LinkedHashMap()
        ): Map<String, Int> {
            if (bytes.size < 10 || depth > 4) return out
            val fields = decodeProtoFields(bytes)
            var itemId: String? = null
            var count = 0
            val subs = ArrayList<ByteArray>()
            for (f in fields) {
                if (f.fn == 1 && f.wt == 2 && f.buf != null && f.buf.size == 8) {
                    val s = String(f.buf, Charsets.ISO_8859_1)
                    if (STAMINA_ITEM_RE.matches(s)) itemId = s
                } else if (f.fn == 2 && f.wt == 0) {
                    count = f.valLong.toInt().coerceAtLeast(0)
                } else if (f.wt == 2 && f.buf != null && f.buf.size >= 10) {
                    subs.add(f.buf)
                }
            }
            if (itemId != null) {
                out[itemId] = count
            } else {
                for (sub in subs) extractStaminaBag(sub, depth + 1, out)
            }
            return out
        }

        fun extractOwnedChars(
            bytes: ByteArray,
            depth: Int = 0,
            out: MutableMap<String, OwnedCharSnapshot> = LinkedHashMap()
        ): Map<String, OwnedCharSnapshot> {
            if (bytes.size < 8 || depth > 5) return out
            val fields = decodeProtoFields(bytes)
            var charId: String? = null
            var level = 1
            var f16: List<Long>? = null
            for (f in fields) {
                if ((f.fn == 1 || f.fn == 2) && f.wt == 2 && isCharIdBuf(f.buf)) {
                    charId = String(f.buf!!, Charsets.ISO_8859_1)
                } else if (f.fn == 10 && f.wt == 2 && f.buf != null) {
                    val lvF = decodeProtoFields(f.buf).firstOrNull { it.fn == 1 && it.wt == 0 }
                    if (lvF != null) level = lvF.valLong.toInt().coerceAtLeast(1)
                } else if (f.fn == 16 && f.wt == 2 && f.buf != null) {
                    f16 = unpackVarints(f.buf)
                }
            }
            if (charId != null && f16 != null && f16.size >= 10) {
                val hp = f16[0] / 10.0
                var attrSum = 0.0
                for (k in 2..9) attrSum += f16[k] / 10.0
                val power = (hp + attrSum * 8.15).roundToInt()
                out[charId] = OwnedCharSnapshot(id = charId, level = level, power = power)
                return out
            }
            for (f in fields) {
                if (f.wt == 2 && f.buf != null && f.buf.size >= 12) {
                    extractOwnedChars(f.buf, depth + 1, out)
                }
            }
            return out
        }

        fun parseTowerProgressMsg3090(bytes: ByteArray): Pair<Int, Map<String, FloorStarProgress>> {
            val distinctIds = HashSet<String>()
            val stars = LinkedHashMap<String, FloorStarProgress>()
            extractTowerProgressProto(bytes, depth = 0, idsOut = distinctIds, starsOut = stars)

            val latin1 = String(bytes, Charsets.ISO_8859_1)
            for (m in TOWER_STAGE_ID_RE.findAll(latin1)) {
                distinctIds.add(m.value)
            }
            for (m in TOWER_PROGRESS_RE.findAll(latin1)) {
                val stageId = m.groupValues[1]
                val starCount = if (m.groupValues[2].isNotEmpty()) m.groupValues[2][0].code else 0
                val rawBits = m.groupValues[3]
                val bits = if (rawBits.length == 5) {
                    rawBits.map { it.code == 1 }
                } else {
                    null
                }
                val prev = stars[stageId]
                if (prev == null || (prev.bits == null && bits != null) || starCount > prev.starCount) {
                    stars[stageId] = FloorStarProgress(
                        starCount = maxOf(starCount, prev?.starCount ?: 0),
                        bits = bits ?: prev?.bits
                    )
                }
            }
            return distinctIds.size to stars
        }

        fun parseChallengeCondition(rawCond: String): ChallengeCondition {
            val parts = rawCond.split(',')
                .mapNotNull { it.trim().toIntOrNull() }
            if (parts.isEmpty()) {
                return ChallengeCondition(raw = rawCond, type = 0, param = 0, jobIds = emptyList())
            }
            val type = parts[0]
            val param = if (parts.size > 1) parts[1] else 0
            val jobIds = if (type == 3) {
                parts.drop(1).filter { it in JOB_NAMES_ZH }
            } else {
                emptyList()
            }
            return ChallengeCondition(raw = rawCond, type = type, param = param, jobIds = jobIds)
        }

        fun formatConditionText(cond: ChallengeCondition, isChinese: Boolean): String {
            return when (cond.type) {
                1 -> if (isChinese) "${cond.param} 回合以内通关" else "${cond.param} ターン以内にクリア"
                2 -> if (cond.param == 0) {
                    if (isChinese) "无人战斗不能的情况下通过" else "誰も戦闘不能にならずにクリア"
                } else {
                    if (isChinese) "战斗不能角色数 ${cond.param} 名以下" else "戦闘不能 ${cond.param} 名以下でクリア"
                }
                3 -> {
                    val names = cond.jobIds.joinToString("・") { getJobLabel(it, isChinese) }
                    if (isChinese) "只编成【$names】的角色通过" else "【$names】のみで編成してクリア"
                }
                4 -> if (cond.param == 0) {
                    if (isChinese) "不使用必杀技通关" else "必殺技を使用せずにクリア"
                } else {
                    if (isChinese) "必杀技使用次数 ${cond.param} 次以下" else "必殺技使用 ${cond.param} 回以下でクリア"
                }
                else -> cond.raw
            }
        }

        internal fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
            val limit = haystack.size - needle.size
            var i = from
            while (i <= limit) {
                var ok = true
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) {
                        ok = false
                        break
                    }
                }
                if (ok) return i
                i++
            }
            return -1
        }

        internal fun readU16BeString(buf: ByteArray, start: Int): Pair<String, Int> {
            if (start + 2 > buf.size) return "" to buf.size
            val len = ((buf[start].toInt() and 0xFF) shl 8) or (buf[start + 1].toInt() and 0xFF)
            val dataStart = start + 2
            if (dataStart + len > buf.size) return "" to buf.size
            return String(buf, dataStart, len, Charsets.UTF_8) to (dataStart + len)
        }

        fun parseStageCostsFromBytes(buf: ByteArray): Map<String, StageCostMeta> {
            val out = HashMap<String, StageCostMeta>()
            var pos = 0
            while (true) {
                val hit = indexOfBytes(buf, STAGE_ROW_MARKER, pos)
                if (hit < 0) break
                if (hit >= 9 && buf[hit - 9].toInt() == 0 && buf[hit - 8].toInt() == 7) {
                    val sid = String(buf, hit - 7, 7, Charsets.ISO_8859_1)
                    if (ACT_STAGE_COST_ID_RE.matches(sid)) {
                        var cur = hit - 9
                        val cols = ArrayList<String>(9)
                        for (c in 0 until 9) {
                            val (v, n) = readU16BeString(buf, cur)
                            cols.add(v)
                            cur = n
                        }
                        val stamina = cols.getOrNull(5)?.toIntOrNull()
                        if (stamina != null && stamina in 0..200) {
                            val fallbackNum = sid.substring(5).toIntOrNull()?.plus(1) ?: 1
                            out[sid] = StageCostMeta(
                                stamina = stamina,
                                isBoss = cols.getOrNull(4) == "2",
                                tier = cols.getOrNull(7)?.toIntOrNull() ?: (sid[1] - '0'),
                                num = cols.getOrNull(8)?.toIntOrNull() ?: fallbackNum
                            )
                        }
                    }
                }
                pos = hit + 4
            }
            return out
        }
    }

    // ==================== Live Mutable State ====================

    private val bagLock = Any()
    private val staminaBag = HashMap<String, Int>()
    @Volatile var staminaBagKnown: Boolean = false
        private set
    @Volatile var currentStamina: Int? = null
        private set

    @Volatile var activityProgress: ActivityProgress? = null
        private set
    @Volatile var towerClearedCount: Int? = null
        private set
    @Volatile var currentStageId: String = ""
        private set

    private val ownedChars = ConcurrentHashMap<String, OwnedCharSnapshot>()
    private val floorStars = ConcurrentHashMap<String, FloorStarProgress>()
    private val capturedMsgIds = ConcurrentHashMap.newKeySet<Int>()

    @Volatile private var charsMeta: Map<String, CharMeta> = emptyMap()
    @Volatile private var bossFloors: Map<Int, BossFloorMeta> = emptyMap()
    @Volatile private var stageCosts: Map<String, StageCostMeta> = emptyMap()
    @Volatile private var lastLoadedTableKey: String = ""

    internal val gacha = GachaCatalog()
    internal val quests = QuestTracker()
    @Volatile internal var onQuestsChanged: (() -> Unit)? = null

    fun getCapturedMsgIds(): List<Int> = capturedMsgIds.sorted()

    fun onProtoPacket(msgId: Int, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        capturedMsgIds.add(msgId)
        if (msgId == 101 || msgId == 1024 || msgId == 1025 || msgId == 1026 || msgId == 1068) {
            if (runCatching { quests.onProtoPacket(msgId, bytes) }.getOrDefault(false)) onQuestsChanged?.invoke()
        }
        gacha.observe(msgId, bytes)
        when (msgId) {
            97, 2202 -> {
                parseActivityMsg97(bytes)?.let { activityProgress = it }
            }
            3075, 3090 -> {
                val (cleared, stars) = parseTowerProgressMsg3090(bytes)
                if (towerClearedCount == null || cleared > 0 || stars.isNotEmpty()) {
                    towerClearedCount = cleared
                }
                for ((k, v) in stars) floorStars[k] = v
            }
            3031, 3033, 3039, 3053 -> {
                val latin1 = String(bytes, Charsets.ISO_8859_1)
                val hit = when (msgId) {
                    3053 -> ANY_STAGE_ID_RE.find(latin1)
                    3039 -> ACT_STAGE_ID_RE.find(latin1)
                    else -> ENTER_STAGE_RE.find(latin1)
                }
                if (hit != null) currentStageId = hit.value.takeLast(7)
            }
            101, 1020, 3035, 3055 -> {
                if (msgId != 1020) {
                    extractCurrentStamina(bytes)?.let { currentStamina = it }
                }
                if (msgId == 101 || msgId == 1020) {
                    val bag = extractStaminaBag(bytes)
                    synchronized(bagLock) {
                        if (msgId == 101) {
                            staminaBag.clear()
                            currentStageId = ""
                            staminaBagKnown = bag.isNotEmpty()
                        }
                        // 1020 may contain just the changed stack. Ignore duplicate notifications.
                        val consumed = msgId == 1020 && bag.any { (id, count) ->
                            (id.startsWith("2412") || id == "24110001") &&
                                (staminaBag[id] ?: 0) > count
                        }
                        staminaBag.putAll(bag)
                        if (bag.isNotEmpty()) staminaBagKnown = true
                        if (consumed) currentStamina = extractCurrentStamina(bytes)
                            ?: currentStamina?.let { minOf(999, it + 30) }
                    }
                }
                if (msgId != 1020) {
                    val snaps = extractOwnedChars(bytes)
                    for ((id, info) in snaps) {
                        val prev = ownedChars[id]
                        ownedChars[id] = OwnedCharSnapshot(
                            id = id,
                            level = if (info.level > 0) info.level else (prev?.level ?: 1),
                            power = if (info.power > 0) info.power else (prev?.power ?: 0)
                        )
                    }
                }
            }
        }
    }

    fun getStaminaInventory(): StaminaInventory {
        val limitedBatches = ArrayList<PotionBatch>()
        var limitedTotal = 0
        var normalSmall = 0
        val known: Boolean
        val cur: Int?
        synchronized(bagLock) {
            known = staminaBagKnown
            cur = currentStamina
            for ((id, cnt) in staminaBag) {
                if (cnt <= 0) continue
                if (id.startsWith("2412")) {
                    limitedBatches.add(PotionBatch(id, cnt))
                    limitedTotal += cnt
                } else if (id == "24110001") {
                    normalSmall = cnt
                }
            }
        }
        limitedBatches.sortBy { it.id }
        return StaminaInventory(
            known = known,
            limitedTotal = limitedTotal,
            limitedBatches = limitedBatches,
            normalSmallCount = normalSmall,
            currentStamina = cur
        )
    }

    fun getStageCostMeta(stageId: String): StageCostMeta? = stageCosts[stageId]

    fun estimateRepeatBattles(maxLimitedPots: Int, maxNormalPots: Int): RepeatBattleEstimate {
        val potStamina = (maxLimitedPots.coerceAtLeast(0) + maxNormalPots.coerceAtLeast(0)) * 30
        val cur = currentStamina
        val sid = currentStageId
        val cost = if (sid.isNotEmpty()) getStageCostMeta(sid)?.stamina else null
        val total = cur?.let { it + potStamina }
        val est = if (total != null && cost != null && cost > 0) total / cost else null
        val rem = if (total != null && cost != null && cost > 0) total % cost else null
        return RepeatBattleEstimate(
            currentStamina = cur,
            stageId = sid,
            stageCost = cost,
            potionStamina = potStamina,
            totalStamina = total,
            estimatedBattles = est,
            remainderStamina = rem
        )
    }

    fun getOwnedCharCount(): Int = ownedChars.size

    fun isTableLoaded(): Boolean = bossFloors.isNotEmpty() && charsMeta.isNotEmpty()

    /**
     * Reads cached `table` bundle from `patched-bundles/` (prefers uncompressed patched `*-table-sc-*.bundle`,
     * falls back to decompressing `raw-table-*.bundle` via UnityFsCodec so JP mode also works).
     */
    @Synchronized
    fun loadTableMetadata(patchedBundlesDir: File, force: Boolean = false): Boolean {
        if (!patchedBundlesDir.exists() || !patchedBundlesDir.isDirectory) return false
        val files = patchedBundlesDir.listFiles() ?: return false
        val scTable = files
            .filter { it.name.contains("-table-sc-") && it.name.endsWith(".bundle") && it.length() > 0L }
            .maxByOrNull { it.lastModified() }
        val target = scTable ?: files
            .filter { it.name.startsWith("raw-table-") && it.name.endsWith(".bundle") && it.length() > 0L }
            .maxByOrNull { it.lastModified() }
            ?: return false

        val key = "${target.name}:${target.length()}:${target.lastModified()}"
        if (!force && key == lastLoadedTableKey && isTableLoaded()) return true

        return try {
            val fileBytes = target.readBytes()
            val payloadBytes = if (target.name.startsWith("raw-table-")) {
                val bundle = UnityFsCodec.readUnityFS(fileBytes)
                val out = ByteArrayOutputStream()
                for (n in bundle.nodes) out.write(n.bytes)
                out.toByteArray()
            } else {
                fileBytes
            }

            val rawUtf8 = String(payloadBytes, Charsets.UTF_8)
            val parsedChars = parseCharsMeta(rawUtf8)
            val parsedFloors = parseTowerBossFloors(rawUtf8)
            val parsedCosts = parseStageCostsFromBytes(payloadBytes)

            if (parsedChars.isNotEmpty()) charsMeta = parsedChars
            if (parsedFloors.isNotEmpty()) bossFloors = parsedFloors
            if (parsedCosts.isNotEmpty()) stageCosts = parsedCosts
            gacha.banners = runCatching { gacha.parse(payloadBytes, parsedChars) }.getOrDefault(emptyList())
            if (runCatching { quests.loadTableMetadata(payloadBytes) }.getOrDefault(false)) onQuestsChanged?.invoke()
            lastLoadedTableKey = key
            parsedFloors.isNotEmpty() || parsedChars.isNotEmpty() || parsedCosts.isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    private fun parseCharsMeta(raw: String): Map<String, CharMeta> {
        val baseZh = HashMap<String, String>()
        val baseJa = HashMap<String, String>()

        fun cleanName(s: String): String {
            var nm = s.trimStart { it.code < 0x20 }.trim()
            if (nm == "锻之助之助") nm = "锻之助"
            return nm
        }

        for (m in BASE_NAME_PAIR_RE.findAll(raw)) {
            val jaNm = cleanName(m.groupValues[1])
            val zhNm = cleanName(m.groupValues[2])
            val code = m.groupValues[4]
            if (zhNm.isNotEmpty() && !ONLY_NUM_PUNCT_RE.matches(zhNm) && code !in baseZh) {
                baseZh[code] = zhNm
            }
            if (jaNm.isNotEmpty() && !ONLY_NUM_PUNCT_RE.matches(jaNm) && !jaNm.endsWith("_1") && code !in baseJa) {
                baseJa[code] = jaNm
            }
        }
        for (m in BASE_NAME_1_RE.findAll(raw)) {
            val nm = cleanName(m.groupValues[1])
            val code = m.groupValues[3]
            if (nm.isNotEmpty() && !ONLY_NUM_PUNCT_RE.matches(nm) && code !in baseZh) {
                baseZh[code] = nm
            }
        }
        for (m in BASE_NAME_2_RE.findAll(raw)) {
            val nm = cleanName(m.groupValues[2])
            val code = m.groupValues[1]
            if (nm.isNotEmpty() && CJK_NAME_RE.matches(nm) && code !in baseZh) {
                baseZh[code] = nm
            }
        }
        for (m in BASE_NAME_3_RE.findAll(raw)) {
            val nm = cleanName(m.groupValues[2])
            val code = m.groupValues[1]
            if (nm.isNotEmpty() && CJK_ONLY_RE.matches(nm) && code !in baseZh) {
                baseZh[code] = nm
            }
        }

        val titlesZh = HashMap<String, String>()
        val titlesJa = HashMap<String, String>()
        for (m in TITLE_RE.findAll(raw)) {
            val id = m.groupValues[1]
            val zh = m.groupValues[2].trim()
            val ja = m.groupValues[3].trim()
            if (zh.isNotEmpty() && id !in titlesZh) titlesZh[id] = zh
            if (ja.isNotEmpty() && id !in titlesJa) titlesJa[id] = ja
        }

        val meta = HashMap<String, CharMeta>()
        for (m in ROLE_RE.findAll(raw)) {
            val id = m.groupValues[1]
            val baseCode = m.groupValues[2]
            val rarity = m.groupValues[3].toIntOrNull() ?: 1
            val jobId = 100 + (m.groupValues[4].toIntOrNull() ?: 1)
            val tZh = titlesZh[id] ?: id
            val tJa = titlesJa[id] ?: tZh
            val bZh = baseZh[baseCode].orEmpty()
            val bJa = baseJa[baseCode] ?: bZh
            meta[id] = CharMeta(
                id = id,
                baseNameZh = bZh,
                baseNameJa = bJa,
                titleZh = tZh,
                titleJa = tJa,
                rarity = rarity,
                jobId = jobId
            )
        }
        return meta
    }

    private fun parseTowerBossFloors(raw: String): Map<Int, BossFloorMeta> {
        var maxVer = -1
        var maxIdx = -1
        for (m in TOWER_VER_RE.findAll(raw)) {
            val v = m.groupValues[1].toIntOrNull() ?: continue
            if (v >= maxVer) {
                maxVer = v
                maxIdx = m.range.first
            }
        }
        val sub = if (maxIdx >= 0) raw.substring(maxIdx) else raw

        val floors = LinkedHashMap<Int, BossFloorMeta>()
        for (m in TOWER_BOSS_PRIMARY_RE.findAll(sub)) {
            val stageId = m.groupValues[1]
            val floor = (stageId.substring(5).toIntOrNull() ?: continue) + 1
            if (floor !in 1..50 || floor in floors) continue
            val conds = m.groupValues[2].split(';').filter { it.isNotBlank() }.map { parseChallengeCondition(it) }
            if (conds.isNotEmpty()) {
                floors[floor] = BossFloorMeta(floor = floor, stageId = stageId, conditions = conds)
            }
        }
        if (floors.isEmpty()) {
            for (m in TOWER_BOSS_FALLBACK_RE.findAll(sub)) {
                val stageId = m.groupValues[1]
                val floor = (stageId.substring(5).toIntOrNull() ?: continue) + 1
                if (floor !in 1..50 || floor in floors) continue
                val conds = m.groupValues[2].split(';').filter { it.isNotBlank() }.map { parseChallengeCondition(it) }
                if (conds.isNotEmpty()) {
                    floors[floor] = BossFloorMeta(floor = floor, stageId = stageId, conditions = conds)
                }
            }
        }
        return floors
    }

    fun buildTowerAdvice(isChinese: Boolean): TowerAdvicePayload {
        val ownedList = ArrayList<TowerCharAdvice>()
        val metaSnap = charsMeta
        for ((id, own) in ownedChars) {
            val meta = metaSnap[id] ?: continue
            ownedList.add(
                TowerCharAdvice(
                    id = id,
                    name = if (isChinese) meta.displayNameZh else meta.displayNameJa,
                    rarity = meta.rarity,
                    jobId = meta.jobId,
                    jobName = getJobLabel(meta.jobId, isChinese),
                    level = own.level,
                    power = own.power
                )
            )
        }
        ownedList.sortByDescending { it.power }

        val floorAdviceList = ArrayList<TowerFloorAdvice>()
        for (f in bossFloors.values.sortedBy { it.floor }) {
            val prog = floorStars[f.stageId]
            val bits = prog?.bits
            val starsEarned = prog?.starCount ?: 0
            val totalStars = f.conditions.size
            if (prog != null && totalStars > 0 && starsEarned >= totalStars) continue

            val conds = f.conditions.mapIndexed { idx, c ->
                TowerConditionAdvice(
                    text = formatConditionText(c, isChinese),
                    jobIds = c.jobIds,
                    done = bits?.getOrNull(idx) ?: false
                )
            }
            val missing = conds.filter { !it.done }
            val done = conds.filter { it.done }
            val jobCond = missing.firstOrNull { it.jobIds.isNotEmpty() }
                ?: conds.firstOrNull { it.jobIds.isNotEmpty() }
            val reqJobIds = jobCond?.jobIds ?: emptyList()

            val recommended = if (reqJobIds.isNotEmpty()) {
                ownedList.filter { it.jobId in reqJobIds }
            } else {
                ownedList.take(12)
            }

            floorAdviceList.add(
                TowerFloorAdvice(
                    floor = f.floor,
                    stageId = f.stageId,
                    starsEarned = starsEarned,
                    totalStars = totalStars,
                    hasJobLimit = reqJobIds.isNotEmpty(),
                    requiredJobNames = reqJobIds.map { getJobLabel(it, isChinese) },
                    missingConditions = missing,
                    doneConditions = done,
                    recommendedChars = recommended
                )
            )
        }

        return TowerAdvicePayload(
            ownedCount = ownedList.size,
            floors = floorAdviceList,
            tableLoaded = isTableLoaded(),
            towerProgressCaptured = towerClearedCount != null || floorStars.isNotEmpty(),
            towerClearedCount = towerClearedCount
        )
    }
}
