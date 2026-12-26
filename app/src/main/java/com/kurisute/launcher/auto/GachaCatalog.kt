package com.kurisute.launcher.auto

import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.pow
import kotlin.random.Random

internal data class Wallet(val total: Long, val free: Long, val paid: Long)
internal data class Featured(val id: String, val zh: String, val ja: String, val job: Int?, val rarity: Int, val rate: Double)

internal data class Banner(
    val id: String, val zh: String, val ja: String, val start: Long?, val end: Long?,
    val joinsStandard: Boolean, val paid: Boolean, val ticket: Boolean,
    val one: Int, val ten: Int, val three: Double, val two: Double, val ups: List<Featured>
) {
    val permanent get() = start == null && end == null
    fun budget(wallet: Wallet?): Long = when {
        ticket || wallet == null -> 0L
        paid -> wallet.paid
        else -> wallet.total
    }
    fun pulls(balance: Long) = balance / ten * 10 + balance % ten / one
    fun chance(rate: Double, n: Long) = 1.0 - (1.0 - rate).pow(n.toDouble())
    fun both(a: Double, b: Double, n: Int, exchange: Boolean): Double = when {
        exchange && n >= 300 -> 1.0
        exchange && n >= 150 -> chance(a + b, n.toLong())
        else -> (chance(a, n.toLong()) + chance(b, n.toLong()) - chance(a + b, n.toLong())).coerceIn(0.0, 1.0)
    }
    fun expectedBoth(a: Double, b: Double) = (0 until 300).sumOf { 1.0 - both(a, b, it, true) }
}

// Isolated from the game. Only a local balance and random rolls can change.
internal class PullSimulator(val banner: Banner, wallet: Wallet?, private val random: Random = Random.Default) {
    var balance = banner.budget(wallet)
    var spent = 0L
    var pulls = 0
    var threes = 0
    val hits = mutableMapOf<String, Int>()
    fun draw(count: Int): List<String> {
        require(count == 1 || count == 10 || count == 150)
        val cost = if (count == 1) banner.one.toLong() else banner.ten.toLong() * (count / 10)
        if (balance < cost) return emptyList()
        balance -= cost
        spent += cost
        return List(count) {
            pulls++
            val roll = random.nextDouble()
            val rarity = when {
                roll < banner.three -> 3
                roll < banner.three + banner.two || pulls % 10 == 0 -> 2
                else -> 1
            }
            if (rarity == 3) threes++
            var position = if (rarity == 3) roll else roll - banner.three
            val hit = banner.ups.firstOrNull {
                if (it.rarity != rarity) false else {
                    position -= it.rate
                    position < 0
                }
            }
            if (hit != null) hits[hit.id] = (hits[hit.id] ?: 0) + 1
            hit?.id ?: "★$rarity"
        }
    }
}

internal class GachaCatalog {
    @Volatile var banners = emptyList<Banner>()
    @Volatile var wallet: Wallet? = null
    @Volatile var active = emptySet<String>()

    fun observe(id: Int, bytes: ByteArray) {
        if (id == 1046) {
            active = Regex("\u0005(20[0-9]{3})").findAll(String(bytes, Charsets.ISO_8859_1))
                .map { it.groupValues[1] }.toSet()
            return
        }
        if (id != 101 && id != 3035 && id != 3055) return
        if (id == 101) {
            active = emptySet()
            wallet = null
        }
        val fields = GameStateTracker.decodeProtoFields(bytes)
        fun amount(parent: Int, child: Int): Long? {
            val data = fields.firstOrNull { it.fn == parent && it.wt == 2 }?.buf ?: return null
            return GameStateTracker.decodeProtoFields(data).firstOrNull { it.fn == child && it.wt == 0 }?.valLong
        }
        val total = amount(7, 6)?.coerceAtLeast(0L) ?: return
        val free = (amount(101, 1) ?: (total - (wallet?.paid ?: 0L))).coerceIn(0L, total)
        wallet = Wallet(total, free, total - free)
    }

    fun available(now: Long): List<Banner> {
        val live = active
        return banners.filter {
            it.permanent || it.id in live || (live.isEmpty() &&
                (it.start ?: 0L) <= now && (it.end ?: Long.MAX_VALUE) >= now)
        }.sortedWith(compareBy<Banner> { it.permanent }.thenBy { if (it.permanent) it.id.toInt() else -it.id.toInt() })
    }

    private fun date(value: String): Long? {
        if (value.isBlank()) return null
        val p = value.trim().split(Regex("[-/: ]+")).map { it.toInt() }
        return LocalDateTime.of(p[0], p[1], p[2], p.getOrElse(3) { 0 }, p.getOrElse(4) { 0 }, p.getOrElse(5) { 0 })
            .toInstant(ZoneOffset.ofHours(9)).toEpochMilli()
    }

    fun parse(bytes: ByteArray, chars: Map<String, GameStateTracker.CharMeta>): List<Banner> {
        fun find(s: String, from: Int = 0) = GameStateTracker.indexOfBytes(bytes, s.toByteArray(), from)
        val bannerReferences = mutableSetOf<Int>()
        fun rows(start: Int, count: Int) = sequence {
            var off = start
            while (off >= 0 && off + 7 <= bytes.size) {
                val row = List(count) { col ->
                    if (count == 19 && (col == 2 || col == 9)) bannerReferences.add(off)
                    val (text, next) = GameStateTracker.readU16BeString(bytes, off)
                    off = next
                    text
                }
                if (row.first().length != 5 || row.first().toIntOrNull() == null) break
                yield(row)
            }
        }
        val translations = mutableMapOf<String, Pair<String, String>>()
        fun language(key: String) = translations.getOrPut(key) {
            val n = key.toByteArray().size
            if (n !in 1..127) return@getOrPut "" to ""
            // A key also occurs in the banner itself, often followed by empty columns.
            val prefix = "\u0000" + n.toChar() + key + "\u0000\u0000"
            var pos = find(prefix)
            while (pos >= 0) {
                val (zh, next) = GameStateTracker.readU16BeString(bytes, pos + n + 4)
                if (pos !in bannerReferences && zh.isNotBlank()) {
                    val ja = GameStateTracker.readU16BeString(bytes, next).first
                    return@getOrPut zh.trim() to ja.ifBlank { zh }.trim()
                }
                pos = find(prefix, pos + 2)
            }
            "" to ""
        }
        val costs = rows(find("\u0000\u000510001\u0000\u000520001"), 15).groupBy { it[1] }
        val marker = find("GachaProb")
        if (marker < 0) return emptyList()
        // Collect all title and note offsets first. An empty column followed by a
        // date in Gacha has the same byte prefix as a Language translation.
        val records = rows(find("\u0000\u000520001", marker), 19).toList()
        return records.mapNotNull { row ->
            val id = row[0]
            val options = costs[id] ?: return@mapNotNull null
            val paid = options.any { it[4] == "28130001" }
            val ticket = options.any { it[4].startsWith("2821") }
            fun price(n: Int) = options.firstOrNull { it[12].toIntOrNull() == n }?.get(5)?.toIntOrNull()
            val one = price(1) ?: options.first()[5].toIntOrNull() ?: return@mapNotNull null
            val ten = price(10) ?: one * 10
            if (one <= 0 || ten <= 0) return@mapNotNull null
            val rates = row[8].split(';', ',').mapNotNull { it.toDoubleOrNull()?.div(100) }
            if (rates.size != 3 || rates[0] <= 0 || rates.any { it !in 0.0..1.0 } || kotlin.math.abs(rates.sum() - 1.0) > 0.001) return@mapNotNull null
            val ids = row[17].split(',').map { it.trim() }
            val weights = row[18].split(',').map { it.toDoubleOrNull() ?: 0.0 }
            val ups = ids.zip(weights).groupBy { (cid, _) ->
                chars[cid]?.rarity ?: cid.getOrNull(4)?.digitToIntOrNull() ?: 1
            }.flatMap { (rarity, pool) ->
                if (rarity != 3 && rarity != 2) return@flatMap emptyList()
                val sum = pool.sumOf { it.second }
                val base = pool.minOf { it.second }
                pool.filter { it.second > base * 1.15 && sum > 0 }.map { (cid, weight) ->
                    val char = chars[cid]
                    Featured(cid, char?.displayNameZh ?: cid, char?.displayNameJa ?: cid,
                        char?.jobId, rarity, rates[3 - rarity] * weight / sum)
                }
            }.sortedByDescending { it.rarity }
            val title = language(row[2])
            val note = language(row[9])
            val later = Regex("90\\s*[天日].{0,20}(常驻|永久|常設)").containsMatchIn(note.first + note.second)
            try {
                Banner(id, title.first.ifBlank { options.first()[2].ifBlank { id } }, title.second.ifBlank { title.first },
                    date(row[11]), date(row[13]), later, paid, ticket, one, ten, rates[0], rates[1], ups)
            } catch (_: RuntimeException) { null }
        }
    }
}
