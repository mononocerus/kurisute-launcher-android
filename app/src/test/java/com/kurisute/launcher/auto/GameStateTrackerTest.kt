package com.kurisute.launcher.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

class GameStateTrackerTest {

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
    }

    private fun fieldVarint(out: ByteArrayOutputStream, fn: Int, value: Long) {
        writeVarint(out, ((fn.toLong() shl 3) or 0L))
        writeVarint(out, value)
    }

    private fun fieldBytes(out: ByteArrayOutputStream, fn: Int, payload: ByteArray) {
        writeVarint(out, ((fn.toLong() shl 3) or 2L))
        writeVarint(out, payload.size.toLong())
        out.write(payload)
    }

    private fun buildBytes(block: (ByteArrayOutputStream) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        block(out)
        return out.toByteArray()
    }

    @Test
    fun repeatAfterRefillUsesRemainingStaminaEvenWithNoBudget() {
        val policy = AutoBattleRunner.StaminaPolicy(true, 0, 4, usedNormal = 4)
        val stage = "5300618"
        for (left in listOf(96, 72, 48, 24)) {
            assertEquals(AutoBattleRunner.RepeatDecision.RETRY, policy.afterRetryTimeout(stage, left, 24, 1))
            assertEquals(AutoBattleRunner.RepeatDecision.PAUSE, policy.afterRetryTimeout(stage, left, 24, 3))
        }
        assertEquals(AutoBattleRunner.RepeatDecision.FINISH, policy.afterRetryTimeout(stage, 7, 24, 1))
        assertEquals(AutoBattleRunner.RepeatDecision.PAUSE, policy.afterRetryTimeout(stage, null, 24, 3))
        assertEquals(AutoBattleRunner.RepeatDecision.PAUSE, policy.afterRetryTimeout(stage, 7, null, 3))
        policy.usedNormal = 3
        assertEquals(AutoBattleRunner.RepeatDecision.REFILL, policy.afterRetryTimeout(stage, 7, 24, 1))
    }

    @Test
    fun gachaBalancesAndActivePoolResetOnLogin() {
        val tracker = GameStateTracker()
        tracker.onProtoPacket(101, buildBytes { out ->
            fieldBytes(out, 7, buildBytes { fieldVarint(it, 6, 900) })
            fieldBytes(out, 101, buildBytes { fieldVarint(it, 1, 600) })
        })
        assertEquals(Wallet(900, 600, 300), tracker.gacha.wallet)
        tracker.onProtoPacket(1046, buildBytes { fieldBytes(it, 2, "20012".toByteArray()) })
        assertEquals(setOf("20012"), tracker.gacha.active)
        tracker.onProtoPacket(3035, buildBytes { out ->
            fieldBytes(out, 7, buildBytes { fieldVarint(it, 6, 910) })
        })
        assertEquals(Wallet(910, 610, 300), tracker.gacha.wallet)
        tracker.onProtoPacket(101, byteArrayOf(8, 101))
        assertNull(tracker.gacha.wallet)
        assertTrue(tracker.gacha.active.isEmpty())
    }

    @Test
    fun gachaTableAndOfflineSimulation() {
        val bytes = ByteArrayOutputStream()
        fun row(vararg values: String) {
            for (v in values) {
                val b = v.toByteArray()
                bytes.write(b.size ushr 8)
                bytes.write(b.size and 255)
                bytes.write(b)
            }
        }
        row("10001", "20001", "", "", "28130001", "100", "", "", "", "", "", "", "1", "", "")
        row("10002", "20001", "", "", "28130001", "1500", "", "", "", "", "", "", "10", "", "")
        row("GachaProb")
        row("20001", "", "title", "", "", "", "", "", "4;17;79", "notes", "",
            "2026/10/11/14/0/00", "", "2026/10/31/17/0/00", "", "", "", "600131,600231,600331,600431", "3,3,1,1")
        row("title", "", "招募", "ガチャ")
        row("notes", "", "90天后进入常驻", "")
        val catalog = GachaCatalog()
        catalog.banners = catalog.parse(bytes.toByteArray(), emptyMap())
        val banner = catalog.banners.single()
        assertTrue(banner.paid && banner.joinsStandard)
        assertEquals("招募", banner.zh)
        assertEquals(2, banner.ups.size)
        assertEquals(0.015, banner.ups.first().rate, 1e-9)
        assertTrue(catalog.available(0).isEmpty())
        catalog.active = setOf(banner.id)
        assertEquals(banner, catalog.available(0).single())
        assertEquals(1.0, banner.both(.01, .01, 300, true), 1e-9)
        assertEquals(.875, banner.chance(.5, 3), 1e-9)
        assertEquals(3.0, banner.expectedBoth(.5, .5), 1e-9)
        val wallet = Wallet(30000, 7500, 22500)
        val sim = PullSimulator(banner, wallet, kotlin.random.Random(7))
        assertEquals(150, sim.draw(150).size)
        assertEquals(0L, sim.balance)
        assertTrue(sim.draw(1).isEmpty())
        assertEquals(150, sim.pulls)
        assertEquals(22500L, wallet.paid)
    }

    @Test
    fun repeatBattle_onlyRefillsShortActivityStagesWithinBudget() {
        val policy = AutoBattleRunner.StaminaPolicy(true, 2, 1)
        assertTrue(policy.shouldRefill("5300618", 0, 15))
        assertTrue(policy.shouldRefill("5100600", 14, 15))
        assertFalse(policy.shouldRefill("5300618", 15, 15))
        assertFalse(policy.shouldRefill("8800104", 0, 15))
        assertFalse(policy.shouldRefill("5300618", null, 15))
        assertEquals(3, policy.batchSize(0))
        assertEquals(1, policy.batchSize(965))
        assertEquals(0, policy.batchSize(966))
        policy.usedLimited = 2
        assertEquals(1, policy.batchSize(0))
        policy.usedNormal = 1
        assertFalse(policy.shouldRefill("5300618", 0, 15))
        assertEquals(0, policy.batchSize(0))
    }

    @Test
    fun repeatBattle_zeroStaminaAndDuplicateBagPacket() {
        fun bag(n: Long) = buildBytes { out ->
            fieldBytes(out, 20, buildBytes {
                fieldBytes(it, 1, "24110001".toByteArray())
                fieldVarint(it, 2, n)
            })
        }
        val tracker = GameStateTracker()
        tracker.onProtoPacket(101, bag(2))
        tracker.onProtoPacket(3033, buildBytes { fieldBytes(it, 2, "5300618".toByteArray()) })
        assertEquals("5300618", tracker.currentStageId)
        tracker.onProtoPacket(3035, buildBytes { out ->
            fieldBytes(out, 7, buildBytes {
                fieldVarint(it, 8, 5)
                fieldVarint(it, 11, 100)
            })
        })
        assertEquals(0, tracker.currentStamina)
        repeat(2) { tracker.onProtoPacket(1020, bag(1)) }
        assertEquals(30, tracker.currentStamina)
        assertEquals(1, tracker.getStaminaInventory().normalSmallCount)
        tracker.onProtoPacket(1020, bag(0))
        assertEquals(60, tracker.currentStamina)
        assertEquals(0, tracker.getStaminaInventory().normalSmallCount)
    }

    @Test
    fun readVarintAndUnpackVarints_decodesCorrectly() {
        val packed = buildBytes {
            writeVarint(it, 0)
            writeVarint(it, 127)
            writeVarint(it, 128)
            writeVarint(it, 150)
            writeVarint(it, 3090)
            writeVarint(it, 123456)
        }
        assertEquals(listOf(0L, 127L, 128L, 150L, 3090L, 123456L), GameStateTracker.unpackVarints(packed))
    }

    @Test
    fun parseActivityMsg97_identifiesTiersAndClearedFlags() {
        val raw = buildBytes {
            // Easy: 1 cleared, 1 uncleared
            it.write("\u001a\u000b\n\u00075100600\u0010\u0001".toByteArray(Charsets.ISO_8859_1))
            it.write("\u001a\u0009\n\u00075100601".toByteArray(Charsets.ISO_8859_1))
            // Normal: 1 cleared
            it.write("\u001a\u000b\n\u00075200600\u0010\u0001".toByteArray(Charsets.ISO_8859_1))
            // Hard: 1 uncleared
            it.write("\u001a\u0009\n\u00075300618".toByteArray(Charsets.ISO_8859_1))
        }
        val prog = GameStateTracker.parseActivityMsg97(raw)
        assertNotNull(prog)
        prog!!
        assertEquals("006", prog.actCode)
        assertFalse(prog.allCleared)
        assertEquals(2, prog.easy.total)
        assertEquals(1, prog.easy.cleared)
        assertEquals(2, prog.easy.unlocked)
        assertEquals("5100601", prog.easy.nextStage?.id)
        assertTrue(prog.normal.allCleared)
        assertEquals(1, prog.hard.total)
        assertEquals(0, prog.hard.cleared)
    }

    @Test
    fun extractStaminaBagAndCurrentStamina_works() {
        val lim1 = buildBytes {
            fieldBytes(it, 1, "24120002".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 5)
        }
        val lim2 = buildBytes {
            fieldBytes(it, 1, "24120001".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 3)
        }
        val norm = buildBytes {
            fieldBytes(it, 1, "24110001".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 12)
        }
        val stamSub = buildBytes {
            fieldVarint(it, 7, 88)
        }
        val packet = buildBytes {
            fieldBytes(it, 7, stamSub)
            fieldBytes(it, 20, lim1)
            fieldBytes(it, 20, lim2)
            fieldBytes(it, 20, norm)
        }

        val tracker = GameStateTracker()
        tracker.onProtoPacket(101, packet)
        val inv = tracker.getStaminaInventory()
        assertTrue(inv.known)
        assertEquals(88, inv.currentStamina)
        assertEquals(8, inv.limitedTotal)
        assertEquals(listOf("24120001", "24120002"), inv.limitedBatches.map { it.id })
        assertEquals(12, inv.normalSmallCount)

        // MsgId=1020 updates bag & adds +30 stamina (capped at 999)
        val lim2Updated = buildBytes {
            fieldBytes(it, 1, "24120001".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 2)
        }
        val packet1020 = buildBytes { fieldBytes(it, 20, lim2Updated) }
        tracker.onProtoPacket(1020, packet1020)
        val invAfter = tracker.getStaminaInventory()
        assertEquals(118, invAfter.currentStamina)
        assertEquals(7, invAfter.limitedTotal)
    }

    @Test
    fun extractOwnedChars_computesPowerMatchingFormula() {
        val f10 = buildBytes { fieldVarint(it, 1, 60) }
        val f16 = buildBytes {
            // [0]=HP(x10)=10000 -> 1000.0; [1]=unused; [2..9]=1000 each -> 800.0 sum
            writeVarint(it, 10000)
            writeVarint(it, 0)
            repeat(8) { _ -> writeVarint(it, 1000) }
        }
        val charBlock = buildBytes {
            fieldBytes(it, 1, "600101".toByteArray(Charsets.ISO_8859_1))
            fieldBytes(it, 10, f10)
            fieldBytes(it, 16, f16)
        }
        val chars = GameStateTracker.extractOwnedChars(charBlock)
        val ch = chars["600101"]
        assertNotNull(ch)
        ch!!
        assertEquals(60, ch.level)
        assertEquals((1000.0 + 800.0 * 8.15).roundToInt(), ch.power)
    }

    @Test
    fun parseTowerProgressMsg3090_extractsClearedAndBossBits() {
        val raw = buildBytes {
            // Non-boss floor 1 (8800100)
            it.write("\n\u00078800100\u0018\u0001".toByteArray(Charsets.ISO_8859_1))
            // Boss floor 10 (8800109), 4 stars, bits [1,1,1,1,0]
            it.write("\n\u00078800109\u0010\u0004\u0018\u0001\u0092\u0003\u0005\u0001\u0001\u0001\u0001\u0000".toByteArray(Charsets.ISO_8859_1))
        }
        val (cleared, stars) = GameStateTracker.parseTowerProgressMsg3090(raw)
        assertEquals(2, cleared)
        assertNull(stars["8800100"]?.bits)
        val boss = stars["8800109"]
        assertNotNull(boss)
        boss!!
        assertEquals(4, boss.starCount)
        assertEquals(listOf(true, true, true, true, false), boss.bits)
    }

    @Test
    fun parseChallengeCondition_formatsJobAndTurnConditions() {
        val c1 = GameStateTracker.parseChallengeCondition("1,10")
        assertEquals("10 回合以内通关", GameStateTracker.formatConditionText(c1, true))

        val c2 = GameStateTracker.parseChallengeCondition("2,0")
        assertEquals("无人战斗不能的情况下通过", GameStateTracker.formatConditionText(c2, true))

        val c3 = GameStateTracker.parseChallengeCondition("3,101,105")
        assertEquals(listOf(101, 105), c3.jobIds)
        assertEquals("只编成【骑士・猎人】的角色通过", GameStateTracker.formatConditionText(c3, true))

        val c4 = GameStateTracker.parseChallengeCondition("4,0")
        assertEquals("不使用必杀技通关", GameStateTracker.formatConditionText(c4, true))
    }

    @Test
    fun parseActivityMsg97_structuralDecodeHandlesExtraFieldsAndDedup() {
        val easyCleared = buildBytes {
            fieldBytes(it, 1, "5100600".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 1)
            fieldVarint(it, 3, 999) // extra field pushes sub-message > 11 bytes
            fieldBytes(it, 4, "extra".toByteArray(Charsets.ISO_8859_1))
        }
        val easyDuplicateUncleared = buildBytes {
            fieldBytes(it, 1, "5100600".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 5, 42)
        }
        val hardUncleared = buildBytes {
            fieldBytes(it, 1, "5300619".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 3, 1234)
        }
        val msg97 = buildBytes {
            fieldBytes(it, 3, easyCleared)
            fieldBytes(it, 3, easyDuplicateUncleared)
            fieldBytes(it, 3, hardUncleared)
        }

        val prog = GameStateTracker.parseActivityMsg97(msg97)
        assertNotNull(prog)
        prog!!
        assertEquals("006", prog.actCode)
        assertEquals(1, prog.easy.total)
        assertEquals(1, prog.easy.cleared)
        assertTrue(prog.easy.allCleared)
        assertEquals(1, prog.hard.total)
        assertEquals(0, prog.hard.cleared)
        assertEquals("5300619", prog.hard.nextStage?.id)
    }

    @Test
    fun parseTowerProgressMsg3090_structuralDecodeHandles88002xxAndNestedBits() {
        val normalFloor = buildBytes {
            fieldBytes(it, 1, "8800100".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 3, 1)
        }
        val nestedBitsWrap = buildBytes {
            fieldBytes(it, 1, byteArrayOf(1, 0, 1, 1, 0))
        }
        val bossV2Floor = buildBytes {
            fieldBytes(it, 1, "8800204".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 3)
            fieldVarint(it, 3, 1)
            fieldBytes(it, 50, nestedBitsWrap)
        }
        val msg3090 = buildBytes {
            fieldBytes(it, 1, normalFloor)
            fieldBytes(it, 1, bossV2Floor)
        }

        val tracker = GameStateTracker()
        tracker.onProtoPacket(3090, msg3090)
        assertEquals(listOf(3090), tracker.getCapturedMsgIds())
        assertEquals(2, tracker.towerClearedCount)

        val (_, stars) = GameStateTracker.parseTowerProgressMsg3090(msg3090)
        val boss = stars["8800204"]
        assertNotNull(boss)
        boss!!
        assertEquals(3, boss.starCount)
        assertEquals(listOf(true, false, true, true, false), boss.bits)
    }

    @Test
    fun onProtoPacket_handlesRealMsgIds2202And3075() {
        val actCleared = buildBytes {
            fieldBytes(it, 1, "5100600".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 1)
        }
        val actUncleared = buildBytes {
            fieldBytes(it, 1, "5200601".toByteArray(Charsets.ISO_8859_1))
        }
        val msg2202 = buildBytes {
            fieldBytes(it, 3, actCleared)
            fieldBytes(it, 3, actUncleared)
        }

        val towerFloor = buildBytes {
            fieldBytes(it, 1, "8800104".toByteArray(Charsets.ISO_8859_1))
            fieldVarint(it, 2, 4)
            fieldBytes(it, 50, byteArrayOf(1, 1, 1, 1, 0))
        }
        val msg3075 = buildBytes {
            fieldBytes(it, 1, towerFloor)
        }

        val tracker = GameStateTracker()
        tracker.onProtoPacket(2202, msg2202)
        tracker.onProtoPacket(3075, msg3075)

        assertEquals(listOf(2202, 3075), tracker.getCapturedMsgIds())
        val act = tracker.activityProgress
        assertNotNull(act)
        assertEquals("006", act!!.actCode)
        assertEquals(1, act.easy.cleared)
        assertEquals(1, act.normal.total)
        assertEquals(0, act.normal.cleared)

        assertEquals(1, tracker.towerClearedCount)
        assertTrue(tracker.buildTowerAdvice(true).towerProgressCaptured)
    }

    @Test
    fun estimateRepeatBattles_computesExactCountAndRemainder() {
        val stamSub = buildBytes { fieldVarint(it, 7, 50) }
        val msg101 = buildBytes { fieldBytes(it, 7, stamSub) }
        val tracker = GameStateTracker()
        tracker.onProtoPacket(101, msg101)

        // With 2 limited + 1 normal potions (+90), total stamina = 140
        val noCost = tracker.estimateRepeatBattles(maxLimitedPots = 2, maxNormalPots = 1)
        assertEquals(50, noCost.currentStamina)
        assertEquals(90, noCost.potionStamina)
        assertEquals(140, noCost.totalStamina)
        assertNull(noCost.stageCost)
        assertNull(noCost.estimatedBattles)

        // Inject parsed stageCosts via reflection-free table row helper using existing parseStageCostsFromBytes check
        // Verify pure math helper with currentStamina=140 total when stageCost is known by loading a synthetic table
        val tableDir = java.nio.file.Files.createTempDirectory("kurisute-test-table").toFile()
        try {
            val row = ByteArrayOutputStream()
            fun writeU16Str(s: String) {
                val b = s.toByteArray(Charsets.UTF_8)
                row.write((b.size ushr 8) and 0xFF)
                row.write(b.size and 0xFF)
                row.write(b)
            }
            listOf("5300618", "E006", "name", "0", "1", "15", "0", "3", "19").forEach { writeU16Str(it) }
            java.io.File(tableDir, "abc-table-sc-v2.bundle").writeBytes(row.toByteArray())
            assertTrue(tracker.loadTableMetadata(tableDir, force = true))
            val msg3039 = buildBytes { fieldBytes(it, 1, "5300618".toByteArray(Charsets.ISO_8859_1)) }
            tracker.onProtoPacket(3039, msg3039)

            val est = tracker.estimateRepeatBattles(maxLimitedPots = 2, maxNormalPots = 1)
            assertEquals(15, est.stageCost)
            assertEquals(140, est.totalStamina)
            assertEquals(9, est.estimatedBattles)
            assertEquals(5, est.remainderStamina)
        } finally {
            tableDir.deleteRecursively()
        }
    }
}
