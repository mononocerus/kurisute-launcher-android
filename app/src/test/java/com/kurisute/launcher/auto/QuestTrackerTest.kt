package com.kurisute.launcher.auto

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestTrackerTest {
    @Test fun bridgePacketsRefreshOnlyTheOwningAccount() {
        val script = com.kurisute.launcher.GameScriptBuilder.buildCombinedInjectSource(60, 0, false, false)
        val ids = listOf(1024, 1025, 1026, 1068)
        val tracker = GameStateTracker()
        var changes = 0
        tracker.onQuestsChanged = { changes++ }
        assertTrue(tracker.quests.loadTableMetadata(fixture()))
        for ((i, id) in ids.withIndex()) {
            assertTrue(script.substringAfter("var WATCH_IDS = {").substringBefore("};").contains("$id: 1"))
            val packet = task("10001001", i.coerceAtMost(2), if (i == 3) 2 else 0)
            tracker.onProtoPacket(id, packet)
            tracker.onProtoPacket(id, packet)
        }
        assertEquals(4, changes)
        assertTrue(tracker.quests.snapshot(true).items.isEmpty())
        assertTrue(tracker.quests.snapshot(true).synced)
        assertFalse(GameStateTracker().quests.snapshot(true).synced)
    }

    private val longDescription = "完成活动任务".repeat(20)

    private fun fixture(): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        fun cells(vararg values: String) {
            for (s in values) {
                val raw = s.toByteArray()
                out.writeShort(raw.size)
                out.write(raw)
            }
        }
        cells("Quest_10001001_Desc", "", longDescription, "デイリー任務", "")
        cells("Item_21010001_Name", "", "布丁", "プリン", "")
        cells("21010002", "21010001", "Item_21010001_Name", "Item_21010001_Desc")
        cells("ID", "PreQuest", "Description", "Requirement", "Note", "Note3", "Note2",
            "Type", "Activity", "Part", "RequirementParameter", "RequirementNumber", "AwardItemId", "AwardNumber", "")
        repeat(15) { cells("string") }
        fun quest(id: String, type: String, pre: String = "") {
            cells(id, pre, "Quest_" + id + "_Desc", "1", "说明", "説明", "", type,
                "1", "", "", "2", "21010002,21010001", "2;3", "")
        }
        quest("10001001", "1")
        quest("10001002", "1", "10001001")
        quest("20001001", "2")
        quest("30001001", "3")
        quest("40001001", "4")
        quest("50001001", "5")
        return bytes.toByteArray()
    }

    private fun task(id: String, cur: Int, state: Int = 0): ByteArray {
        val data = byteArrayOf(10, 8) + id.toByteArray() + byteArrayOf(24, cur.toByte(), 32, 2, 40, state.toByte())
        return byteArrayOf(10, data.size.toByte()) + data
    }

    @Test fun snapshotSortsAndLocalizesWhileFilteringLockedAndIrrelevantTasks() {
        val q = QuestTracker()
        val body = task("10001001", 1) + task("30001001", 2) + task("10001002", 0) +
            task("20001001", 1) + task("40001001", 2) + task("50001001", 0)
        val packet = byteArrayOf(8, -128, 8, -126, 64, body.size.toByte()) + body
        assertTrue(q.onProtoPacket(1024, packet))
        assertFalse(q.snapshot(true).tableReady)
        assertTrue(q.loadTableMetadata(fixture()))
        val snapshot = q.snapshot(true)
        assertTrue(snapshot.synced)
        assertTrue(snapshot.tableReady)
        assertEquals(listOf("event", "daily", "weekly"), snapshot.items.map { it.cat })
        assertTrue(snapshot.items.first().claimable)
        assertEquals(longDescription, snapshot.items[1].desc)
        assertEquals("デイリー任務", q.snapshot(false).items[1].desc)
        assertEquals(listOf("布丁", "布丁"), snapshot.items[1].rewards.map { it.name })
        assertEquals(listOf("2", "3"), snapshot.items[1].rewards.map { it.count })
        assertEquals("プリン", q.snapshot(false).items[1].rewards.first().name)
        assertFalse(q.onProtoPacket(1024, packet))
    }

    @Test fun incrementalUpdatesUnlockChainsAndReplaceOnlyOnFullSync() {
        val q = QuestTracker()
        assertTrue(q.loadTableMetadata(fixture()))
        q.onProtoPacket(1024, task("10001001", 0) + task("10001002", 0))
        assertTrue(q.onProtoPacket(1025, task("10001001", 1, 1)))
        assertTrue(q.snapshot(true).items.single().claimable)
        assertTrue(q.onProtoPacket(1026, task("10001001", 2, 2)))
        assertEquals("10001002", q.snapshot(true).items.single().id)
        assertTrue(q.onProtoPacket(1068, task("30001001", 0)))
        assertEquals(2, q.snapshot(true).items.size)
        assertFalse(q.onProtoPacket(1024, byteArrayOf(10, 127)))
        assertFalse(q.onProtoPacket(3035, task("10001002", 2)))
        assertFalse(q.loadTableMetadata(byteArrayOf(10, 127)))
        assertEquals(2, q.snapshot(true).items.size)
        assertTrue(q.onProtoPacket(1024, task("20001001", 2, 2)))
        assertTrue(q.snapshot(true).synced)
        assertTrue(q.snapshot(true).items.isEmpty())
        assertTrue(q.onProtoPacket(101, byteArrayOf()))
        assertFalse(q.snapshot(true).synced)
        assertTrue(q.snapshot(true).tableReady)
    }
}
