package com.kurisute.launcher.auto

/** Session-local quest progress. No inferred completion, automatic claiming or disk persistence. */
internal class QuestTracker {
    data class Reward(val id: String, val name: String, val count: String)
    data class Item(
        val id: String, val cat: String, val catLabel: String, val desc: String,
        val rewards: List<Reward>, val cur: Int, val target: Int, val claimable: Boolean
    )
    data class Snapshot(val synced: Boolean, val tableReady: Boolean, val items: List<Item>)

    private data class Text(val zh: String, val ja: String) {
        fun local(chinese: Boolean) = if (chinese) zh else ja
    }
    private enum class Category(val code: String, val label: Text) {
        DAILY("daily", Text("每日", "デイリー")),
        WEEKLY("weekly", Text("每周", "ウィークリー")),
        EVENT("event", Text("活动", "イベント"))
    }
    private data class Award(val id: String, val name: Text, val count: String)
    private data class Meta(val pre: String, val category: Category, val desc: Text, val rewards: List<Award>)
    private data class Progress(val cur: Int, val target: Int, val state: Int)

    private val progress = mutableMapOf<String, Progress>()
    private var metadata: Map<String, Meta> = emptyMap()
    private var synced = false

    @Synchronized
    fun reset() {
        progress.clear()
        synced = false
    }

    @Synchronized
    fun onProtoPacket(msgId: Int, bytes: ByteArray): Boolean {
        when (msgId) {
            101 -> {
                val changed = synced || progress.isNotEmpty()
                reset()
                return changed
            }
            1024, 1025, 1026, 1068 -> Unit
            else -> return false
        }
        val rows = mutableMapOf<String, Progress>()
        extract(bytes, 0, rows)
        if (rows.isEmpty()) return false
        val full = msgId == 1024
        val changed = if (full) !synced || rows != progress else rows.any { progress[it.key] != it.value }
        if (full) {
            progress.clear()
            synced = true
        }
        progress.putAll(rows)
        return changed
    }

    private fun extract(bytes: ByteArray, depth: Int, rows: MutableMap<String, Progress>) {
        if (depth > 5 || bytes.size < 10) return
        val fields = GameStateTracker.decodeProtoFields(bytes)
        val rawId = fields.firstOrNull { it.fn == 1 && it.buf?.size == 8 }?.buf
        if (rawId != null && rawId.all { it.toInt() in 48..57 }) {
            fun number(fn: Int) = fields.firstOrNull { it.fn == fn && it.wt == 0 }?.valLong ?: 0L
            val cur = number(3)
            val target = number(4)
            val state = number(5)
            if (cur in 0L..Int.MAX_VALUE.toLong() && target in 1L..Int.MAX_VALUE.toLong() && state in 0L..2L) {
                rows[String(rawId, Charsets.US_ASCII)] = Progress(cur.toInt(), target.toInt(), state.toInt())
                return
            }
        }
        for (field in fields) field.buf?.let { extract(it, depth + 1, rows) }
    }

    @Synchronized
    fun snapshot(isChinese: Boolean): Snapshot {
        val items = progress.mapNotNull { (id, p) ->
            val meta = metadata[id] ?: return@mapNotNull null
            if (p.state == 2 || progress[meta.pre]?.let { it.state != 2 } == true) return@mapNotNull null
            Item(
                id, meta.category.code, meta.category.label.local(isChinese), meta.desc.local(isChinese),
                meta.rewards.map { Reward(it.id, it.name.local(isChinese), it.count) },
                p.cur, p.target, p.state == 1 || p.cur >= p.target
            )
        }.sortedWith(compareByDescending<Item> { it.claimable }.thenBy { metadata[it.id]?.category }.thenBy { it.id })
        return Snapshot(synced, metadata.isNotEmpty(), items)
    }

    // Parse off the UI thread. Only swap the finished catalog under the progress lock.
    fun loadTableMetadata(payloadBytes: ByteArray): Boolean {
        val header = "\u0000\u0002ID\u0000\u0008PreQuest\u0000\u000bDescription".toByteArray()
        var offset = GameStateTracker.indexOfBytes(payloadBytes, header, 0)
        if (offset < 0) return false
        fun row(): List<String>? {
            val cells = ArrayList<String>(15)
            repeat(15) {
                if (offset + 2 > payloadBytes.size) return null
                val (text, next) = GameStateTracker.readU16BeString(payloadBytes, offset)
                if (next == payloadBytes.size && text.isEmpty() && offset + 2 != next) return null
                cells.add(text.trim())
                offset = next
            }
            return cells
        }
        val columns = row() ?: return false
        if (columns[7] != "Type" || columns[12] != "AwardItemId" || columns[13] != "AwardNumber") return false
        row() ?: return false // column types

        val labels = mutableMapOf<String, Text>()
        val aliases = mutableMapOf<String, String>()
        fun scan(keyPrefix: String, length: Int) {
            val marker = ("\u0000" + length.toChar() + keyPrefix).toByteArray()
            var pos = 0
            while (true) {
                val start = GameStateTracker.indexOfBytes(payloadBytes, marker, pos)
                if (start < 0) break
                pos = start + marker.size
                val (key, afterKey) = GameStateTracker.readU16BeString(payloadBytes, start)
                if (key.length != length || !key.endsWith(if (keyPrefix == "Quest_") "_Desc" else "_Name")) continue
                val (next, afterEmpty) = GameStateTracker.readU16BeString(payloadBytes, afterKey)
                if (next.isNotEmpty()) {
                    if (keyPrefix == "Item_" && next.startsWith("Item_")) {
                        for (distance in intArrayOf(20, 12)) {
                            if (start < distance) continue
                            val (id, second) = GameStateTracker.readU16BeString(payloadBytes, start - distance)
                            if (id.length == 8 && id.toIntOrNull() != null &&
                                GameStateTracker.readU16BeString(payloadBytes, second).second == start) {
                                aliases[id] = key
                                break
                            }
                        }
                    }
                    continue
                }
                val (zh, afterZh) = GameStateTracker.readU16BeString(payloadBytes, afterEmpty)
                if (zh.isBlank()) continue
                val ja = GameStateTracker.readU16BeString(payloadBytes, afterZh).first
                labels.putIfAbsent(key, Text(zh.trim(), ja.trim().ifBlank { zh.trim() }))
            }
        }
        scan("Quest_", 19)
        scan("Item_", 18)
        val parsed = mutableMapOf<String, Meta>()
        while (offset + 10 <= payloadBytes.size && payloadBytes[offset].toInt() == 0 && payloadBytes[offset + 1].toInt() == 8) {
            val cells = row() ?: return false
            val id = cells[0]
            if (id.length != 8 || id.any { it !in '0'..'9' }) break
            val category = when (cells[7]) {
                "1" -> Category.DAILY
                "2" -> Category.WEEKLY
                "3" -> Category.EVENT
                else -> continue
            }
            val desc = labels[cells[2]] ?: Text(cells[4].ifBlank { "任务 #$id" },
                cells[5].ifBlank { cells[4].ifBlank { "ミッション #$id" } })
            val amounts = cells[13].split(',', ';')
            val rewards = cells[12].split(',', ';').mapIndexedNotNull { index, token ->
                val item = token.trim()
                if (item.isEmpty()) return@mapIndexedNotNull null
                val name = aliases[item]?.let { labels[it] } ?: labels["Item_" + item + "_Name"]
                    ?: Text("道具#$item", "アイテム#$item")
                Award(item, name, amounts.getOrNull(index)?.trim().orEmpty().ifBlank { "1" })
            }
            parsed[id] = Meta(cells[1], category, desc, rewards)
        }
        if (parsed.isEmpty()) return false
        synchronized(this) { metadata = parsed }
        return true
    }
}
