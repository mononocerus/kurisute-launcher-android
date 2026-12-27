package com.kurisute.launcher.auto

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Beta Auto-Battle Engine for Android WebView (port of PC `auto-runner.js`).
 * - Driven by lossless Protobuf MsgIds + Unity console events.
 * - Uses tiny-rect `PixelCopy.request` sensors (never black on hardware WebGL).
 * - Dispatches centered 16:9 `MotionEvent` taps and smooth drags directly to the WebView.
 * - Supports 3 modes: Activity Push, Tower Push, and Repeat Battle (with batch stamina refill & ML Kit OCR).
 */
class AutoBattleRunner(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val webViewProvider: () -> WebView?,
    private val tracker: GameStateTracker,
    private val ocr: StageSlotOcr,
    private val beforeSample: suspend () -> Unit = {},
    private val onStatusUpdate: (running: Boolean, message: String) -> Unit
) {

    data class NormPt(val rx: Float, val ry: Float)
    data class NormRegion(val rx: Float, val ry: Float, val rw: Float, val rh: Float)

    data class ColorRatios(
        val wood: Float = 0f,
        val red: Float = 0f,
        val parchment: Float = 0f,
        val cream: Float = 0f,
        val gold: Float = 0f,
        val purple: Float = 0f
    )

    data class RunOptions(
        val retryOnDefeat: Boolean = false,
        val maxConsecutiveDefeats: Int = 3,
        val autoUseStamina: Boolean = false,
        val maxLimitedPots: Int = 0,
        val maxNormalPots: Int = 0
    )

    internal class StaminaPolicy(
        val enabled: Boolean,
        val maxLimited: Int,
        val maxNormal: Int,
        var usedLimited: Int = 0,
        var usedNormal: Int = 0
    ) {
        val hasBudget: Boolean
            get() = enabled && (usedLimited < maxLimited || usedNormal < maxNormal)

        fun shouldRefill(stageId: String, current: Int?, cost: Int?): Boolean =
            hasBudget && stageId.matches(Regex("^5[123]\\d{5}$")) &&
                current != null && cost != null && current in 0 until cost

        fun afterRetryTimeout(stageId: String, current: Int?, cost: Int?, attempt: Int): RepeatDecision {
            if (current != null && current >= 0 && cost != null && cost > current) {
                if (!hasBudget) return RepeatDecision.FINISH
                return if (shouldRefill(stageId, current, cost)) RepeatDecision.REFILL else RepeatDecision.PAUSE
            }
            return if (attempt < 3) RepeatDecision.RETRY else RepeatDecision.PAUSE
        }

        fun batchSize(current: Int?): Int {
            if (!hasBudget || current == null || current !in 0..965) return 0
            val remaining = (maxLimited - usedLimited).toLong() + maxNormal - usedNormal
            return minOf(remaining, ((995 - current) / 30).toLong()).toInt()
        }
    }

    internal enum class RepeatDecision { ENTERED, RETRY, REFILL, FINISH, PAUSE }

    private class Waiter(
        val predicate: (String) -> Boolean,
        val deferred: CompletableDeferred<String>
    )

    private class StageResult(
        val outcome: String, // "win" | "lose_retry" | "lose_stop"
        val chained: Boolean,
        val directBattleLoad: Boolean = false
    )

    private class StoppedException(message: String = "STOPPED") : CancellationException(message)

    companion object {
        // Activity difficulty tabs
        private val TAB_EASY = NormPt(0.469f, 0.160f)
        private val TAB_NORMAL = NormPt(0.572f, 0.165f)
        private val TAB_HARD = NormPt(0.694f, 0.160f)

        // Activity 3-slot list (rx=0.510 avoids drop icons & shop)
        private val SLOT_1 = NormPt(0.510f, 0.295f)
        private val SLOT_2 = NormPt(0.510f, 0.455f)
        private val SLOT_3 = NormPt(0.510f, 0.625f)
        private val DRAG_UP_FROM = NormPt(0.510f, 0.680f)
        private val DRAG_UP_TO = NormPt(0.510f, 0.180f)
        private val DRAG_DOWN_FROM = NormPt(0.510f, 0.240f)
        private val DRAG_DOWN_TO = NormPt(0.510f, 0.740f)
        private val STEP_DRAG_UP_FROM = NormPt(0.510f, 0.600f)
        private val STEP_DRAG_UP_TO = NormPt(0.510f, 0.420f)
        private val STEP_DRAG_DOWN_FROM = NormPt(0.510f, 0.340f)
        private val STEP_DRAG_DOWN_TO = NormPt(0.510f, 0.520f)
        private val SELECT_STAMINA_PLUS = NormPt(0.301f, 0.742f)

        // Tower 4-slot list & Start
        private val TOWER_SLOT_1 = NormPt(0.680f, 0.285f)
        private val TOWER_SLOT_2 = NormPt(0.680f, 0.405f)
        private val TOWER_SLOT_3 = NormPt(0.680f, 0.525f)
        private val TOWER_SLOT_4 = NormPt(0.680f, 0.645f)
        private val TOWER_DRAG_UP_FROM = NormPt(0.680f, 0.630f)
        private val TOWER_DRAG_UP_TO = NormPt(0.680f, 0.120f)
        private val TOWER_START_BTN = NormPt(0.819f, 0.784f)

        // Battle prep & confirm
        private val BATTLE_WAX_SEAL = NormPt(0.915f, 0.770f)
        private val BATTLE_CONFIRM_CHECK = NormPt(0.585f, 0.815f)

        // Story play & skip
        private val STORY_PLAY_BTN = NormPt(0.500f, 0.730f)
        private val STORY_SKIP_BTN = NormPt(0.916f, 0.055f)
        private val STORY_SKIP_CONFIRM = NormPt(0.500f, 0.775f)
        private val REWARD_CLOSE = NormPt(0.790f, 0.605f)

        // Settlement WIN / LOSE
        private val RESULT_NEXT = NormPt(0.768f, 0.500f)
        private val RESULT_RETRY = NormPt(0.686f, 0.600f)
        private val RESULT_EXIT = NormPt(0.768f, 0.600f)
        private val LOSE_GIVE_UP = NormPt(0.433f, 0.815f)
        private val LOSE_RETRY = NormPt(0.610f, 0.815f)

        // Stamina modal
        private val STAMINA_SLOTS = listOf(
            NormPt(0.373f, 0.542f),
            NormPt(0.548f, 0.542f),
            NormPt(0.720f, 0.542f)
        )
        private val STAMINA_CONFIRM = NormPt(0.610f, 0.770f)
        private val STAMINA_CLOSE = NormPt(0.780f, 0.143f)
        private val SAFE_DISMISS = NormPt(0.150f, 0.200f)

        // Lightweight local pixel sensor regions
        private val REG_PREP_PLAQUE = NormRegion(0.045f, 0.070f, 0.180f, 0.130f)
        private val REG_PREP_WAX_SEAL = NormRegion(0.865f, 0.680f, 0.100f, 0.160f)
        private val REG_MODAL_PARCHMENT = NormRegion(0.340f, 0.420f, 0.320f, 0.160f)
        private val REG_CONFIRM_RED_BTN = NormRegion(0.550f, 0.785f, 0.070f, 0.060f)
        private val REG_STORY_BROWN_BTN = NormRegion(0.450f, 0.705f, 0.100f, 0.055f)
        private val REG_SKIP_ICON = NormRegion(0.898f, 0.028f, 0.038f, 0.055f)
        private val REG_SKIP_CONFIRM_BTN = NormRegion(0.450f, 0.745f, 0.100f, 0.055f)
        private val REG_WIN_BANNER = NormRegion(0.375f, 0.070f, 0.270f, 0.160f)
        private val REG_RESULT_NEXT_BTN = NormRegion(0.725f, 0.465f, 0.088f, 0.070f)
        private val REG_STAMINA_CLOSE_X = NormRegion(0.755f, 0.115f, 0.052f, 0.068f)
        private val REG_STAMINA_GOLD_RIBBON = NormRegion(0.430f, 0.105f, 0.140f, 0.075f)
        private val REG_STAMINA_TOP_PARCHMENT = NormRegion(0.240f, 0.240f, 0.520f, 0.055f)
        private val REG_STAGE_OCR_STRIP = NormRegion(0.435f, 0.215f, 0.180f, 0.500f)

        // Exact RGB classifiers ported from auto-runner.js
        private fun isWoodBrown(r: Int, g: Int, b: Int): Boolean =
            r in 75..185 && g in 38..125 && b in 8..75 && (r - g) >= 18 && (g - b) >= 15

        private fun isDeepRed(r: Int, g: Int, b: Int): Boolean =
            r in 105..220 && g <= 65 && b <= 65 && r >= g * 2 && r >= b * 2

        private fun isParchment(r: Int, g: Int, b: Int): Boolean =
            r >= 220 && g >= 205 && b >= 175 && r >= b + 12

        private fun isCreamArrow(r: Int, g: Int, b: Int): Boolean =
            r >= 180 && g >= 165 && b >= 120 && abs(r - g) <= 30 && r >= b + 15

        private fun isGoldRibbon(r: Int, g: Int, b: Int): Boolean =
            r >= 195 && g in 135..215 && b <= 95 && (r - b) >= 110

        private fun isLosePurple(r: Int, g: Int, b: Int): Boolean =
            r in 40..135 && g <= 55 && b >= 85 && b >= r + 15 && b >= g * 1.9f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val waiters = CopyOnWriteArrayList<Waiter>()

    @Volatile private var running: Boolean = false
    @Volatile private var runToken: Int = 0
    @Volatile private var runJob: Job? = null
    @Volatile private var stageEnded = false
    @Volatile private var inSettlement: Boolean = false
    @Volatile private var wins: Int = 0
    @Volatile private var defeats: Int = 0
    @Volatile private var consecutiveDefeats: Int = 0
    @Volatile private var statusMessage: String = ""
    @Volatile private var staminaPolicy = StaminaPolicy(enabled = false, maxLimited = 0, maxNormal = 0)

    fun isRunning(): Boolean = running

    fun getStatusMessage(): String = statusMessage

    private fun report(msg: String) {
        statusMessage = msg
        val token = runToken
        mainHandler.post { if (running && token == runToken) onStatusUpdate(true, msg) }
    }

    private fun checkAlive(token: Int) {
        if (!running || token != runToken) throw StoppedException()
    }

    fun onPageLost(reason: String) {
        if (running) stop(reason)
        stageEnded = false
        inSettlement = false
    }

    fun stop(reason: String = "已停止自动战斗") {
        val wasRunning = running
        running = false
        runToken++
        val job = runJob
        runJob = null
        job?.cancel()
        val snapshot = ArrayList(waiters)
        waiters.clear()
        for (w in snapshot) {
            w.deferred.completeExceptionally(StoppedException(reason))
        }
        statusMessage = reason
        if (wasRunning) {
            mainHandler.post { onStatusUpdate(false, reason) }
        }
    }

    // ==================== Event Feeds ====================

    fun onProtoEvent(msgId: Int) {
        when (msgId) {
            97, 2202 -> emitEvent("msg97")
            3075, 3090 -> emitEvent("msg3090")
            3039 -> emitEvent("msg3039")
            3031, 3051 -> emitEvent("stage_prepare")
            3033, 3053 -> {
                inSettlement = false
                stageEnded = false
                emitEvent("stage_entered")
            }
            3035, 3055 -> emitEvent("stage_settled")
        }
    }

    fun onConsoleMessage(message: String) {
        when {
            message.contains("eventId:enter_level_") -> {
                inSettlement = false
                stageEnded = false
                emitEvent("enter_level_")
            }
            message.contains("eventId:stage_start") -> {
                inSettlement = false
                stageEnded = false
                emitEvent("stage_start")
            }
            message.contains("eventId:stage_end") -> {
                stageEnded = true
                emitEvent("stage_end")
            }
            message.contains("eventId:stage_result") -> {
                inSettlement = true
                emitEvent("stage_result")
            }
            message.contains("[ActivitySelect] phase=open") -> {
                inSettlement = false
                emitEvent("activity_select_open")
            }
        }
    }

    private val battleEntries = java.util.concurrent.atomic.AtomicLong()

    private fun emitEvent(name: String) {
        if (isBattleEntry(name)) battleEntries.incrementAndGet()
        if (!running) return
        val iterator = waiters.iterator()
        while (iterator.hasNext()) {
            val w = iterator.next()
            if (w.predicate(name)) {
                waiters.remove(w)
                w.deferred.complete(name)
            }
        }
    }

    private suspend fun waitForEvent(
        token: Int,
        timeoutMs: Long,
        predicate: (String) -> Boolean
    ): String {
        checkAlive(token)
        val deferred = CompletableDeferred<String>()
        val w = Waiter(predicate, deferred)
        waiters.add(w)
        try {
            return withTimeout(timeoutMs) { deferred.await() }
        } finally {
            waiters.remove(w)
        }
    }

    private suspend fun awaitSettlement(token: Int) {
        if (!inSettlement) {
            val waiter = Waiter({ it == "stage_result" }, CompletableDeferred())
            waiters.add(waiter)
            try {
                val start = SystemClock.elapsedRealtime()
                while (!inSettlement) {
                    checkAlive(token)
                    if (kotlinx.coroutines.withTimeoutOrNull(15_000L) { waiter.deferred.await() } != null) break
                    // A lost console signal must never cause another attack or potion tap.
                    val ui = if (stageEnded) detectSettlementOutcomeUi().first else "NOT_SETTLED"
                    if (ui != "NOT_SETTLED") {
                        delay(650L)
                        checkAlive(token)
                        if (detectSettlementOutcomeUi().first == ui) break
                    }
                    val elapsed = (SystemClock.elapsedRealtime() - start) / 1000
                    check(elapsed < 300) { "5 分钟未检测到结算，请检查网络或游戏画面" }
                    if (elapsed >= 60) report("等待结算 ${elapsed}秒 · 胜 $wins · 败 $defeats")
                }
            } finally {
                waiters.remove(waiter)
            }
        }
        stageEnded = false
        inSettlement = false
    }

    private suspend fun repeatUntilEvent(
        token: Int,
        actionFn: suspend () -> Unit,
        predicate: (String) -> Boolean,
        intervalMs: Long = 1400L,
        maxAttempts: Int = 8,
        label: String = "step"
    ): String {
        for (attempt in 1..maxAttempts) {
            checkAlive(token)
            val deferred = CompletableDeferred<String>()
            val w = Waiter(predicate, deferred)
            waiters.add(w)
            try {
                actionFn()
                return withTimeout(intervalMs * minOf(attempt, 3)) { deferred.await() }
            } catch (e: StoppedException) {
                throw e
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                if (!running || token != runToken) throw StoppedException()
                // timeout waiting for this attempt, retry
            } finally {
                waiters.remove(w)
            }
        }
        throw IllegalStateException("操作超时：$label")
    }

    // ==================== 16:9 Canvas Mapping & Touch Dispatch ====================

    private data class CanvasGeometry(
        val localRect: RectF,
        val windowOffsetX: Int,
        val windowOffsetY: Int
    )

    private suspend fun getCanvasGeometry(): CanvasGeometry? = withContext(Dispatchers.Main) {
        val wv = webViewProvider() ?: return@withContext null
        val vw = wv.width.toFloat()
        val vh = wv.height.toFloat()
        if (vw < 100f || vh < 100f) return@withContext null
        val canvasW = minOf(vw, vh * 16f / 9f)
        val canvasH = minOf(vh, vw * 9f / 16f)
        val offsetX = (vw - canvasW) / 2f
        val offsetY = (vh - canvasH) / 2f
        val loc = IntArray(2)
        wv.getLocationInWindow(loc)
        CanvasGeometry(
            localRect = RectF(offsetX, offsetY, offsetX + canvasW, offsetY + canvasH),
            windowOffsetX = loc[0],
            windowOffsetY = loc[1]
        )
    }

    private suspend fun tapNorm(pt: NormPt) {
        val geom = getCanvasGeometry() ?: throw IllegalStateException("WebView 尚未就绪")
        val x = geom.localRect.left + geom.localRect.width() * pt.rx
        val y = geom.localRect.top + geom.localRect.height() * pt.ry
        withContext(Dispatchers.Main) {
            val wv = webViewProvider() ?: return@withContext
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            wv.dispatchTouchEvent(down)
            down.recycle()
        }
        delay(65L)
        withContext(Dispatchers.Main) {
            val wv = webViewProvider() ?: return@withContext
            val upTime = SystemClock.uptimeMillis()
            val up = MotionEvent.obtain(upTime - 65L, upTime, MotionEvent.ACTION_UP, x, y, 0)
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            wv.dispatchTouchEvent(up)
            up.recycle()
        }
    }

    private suspend fun dragNorm(from: NormPt, to: NormPt, steps: Int = 10, durationMs: Long = 260L) {
        val geom = getCanvasGeometry() ?: throw IllegalStateException("WebView 尚未就绪")
        val x1 = geom.localRect.left + geom.localRect.width() * from.rx
        val y1 = geom.localRect.top + geom.localRect.height() * from.ry
        val x2 = geom.localRect.left + geom.localRect.width() * to.rx
        val y2 = geom.localRect.top + geom.localRect.height() * to.ry
        val downTime = SystemClock.uptimeMillis()
        val stepDelay = (durationMs / steps.coerceAtLeast(1)).coerceAtLeast(15L)

        withContext(Dispatchers.Main) {
            val wv = webViewProvider() ?: return@withContext
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            wv.dispatchTouchEvent(down)
            down.recycle()
        }
        for (i in 1..steps) {
            delay(stepDelay)
            val t = i.toFloat() / steps.toFloat()
            val cx = x1 + (x2 - x1) * t
            val cy = y1 + (y2 - y1) * t
            withContext(Dispatchers.Main) {
                val wv = webViewProvider() ?: return@withContext
                val mv = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy, 0)
                mv.source = InputDevice.SOURCE_TOUCHSCREEN
                wv.dispatchTouchEvent(mv)
                mv.recycle()
            }
        }
        delay(20L)
        withContext(Dispatchers.Main) {
            val wv = webViewProvider() ?: return@withContext
            val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, 0)
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            wv.dispatchTouchEvent(up)
            up.recycle()
        }
    }

    // ==================== PixelCopy Tiny-Rect Sensors ====================

    private suspend fun captureRegionBitmap(region: NormRegion, geom: CanvasGeometry, preview: Boolean = false): Bitmap? {
        withContext(Dispatchers.Main) { beforeSample() }
        val window = activity.window ?: return null
        val decor = window.decorView
        val winW = decor.width
        val winH = decor.height
        if (winW < 10 || winH < 10) return null

        val left = (geom.windowOffsetX + geom.localRect.left + geom.localRect.width() * region.rx)
            .roundToInt().coerceIn(0, winW - 4)
        val top = (geom.windowOffsetY + geom.localRect.top + geom.localRect.height() * region.ry)
            .roundToInt().coerceIn(0, winH - 4)
        val rawW = (geom.localRect.width() * region.rw).roundToInt().coerceAtLeast(4)
        val rawH = (geom.localRect.height() * region.rh).roundToInt().coerceAtLeast(4)
        val right = (left + rawW).coerceIn(left + 4, winW)
        val bottom = (top + rawH).coerceIn(top + 4, winH)
        val w = right - left
        val h = bottom - top
        val srcRect = Rect(left, top, right, bottom)
        val bmp = Bitmap.createBitmap(if (preview) minOf(w, 640) else w,
            if (preview) minOf(h, 360) else h, Bitmap.Config.ARGB_8888)

        return suspendCancellableCoroutine { cont ->
            try {
                PixelCopy.request(
                    window,
                    srcRect,
                    bmp,
                    { result ->
                        if (result == PixelCopy.SUCCESS) {
                            if (cont.isActive) cont.resume(bmp) else bmp.recycle()
                        } else {
                            bmp.recycle()
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                    mainHandler
                )
            } catch (_: Throwable) {
                bmp.recycle()
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    // One coherent frame for all probes. OCR still uses the original resolution.
    private suspend fun sampleFrame(geom: CanvasGeometry, vararg regions: NormRegion): List<ColorRatios> {
        val bmp = captureRegionBitmap(NormRegion(0f, 0f, 1f, 1f), geom, preview = true)
            ?: return List(regions.size) { ColorRatios() }
        return try {
            regions.map { region ->
                val left = (bmp.width * region.rx).roundToInt().coerceIn(0, bmp.width - 1)
                val top = (bmp.height * region.ry).roundToInt().coerceIn(0, bmp.height - 1)
                val w = (bmp.width * region.rw).roundToInt().coerceIn(1, bmp.width - left)
                val h = (bmp.height * region.rh).roundToInt().coerceIn(1, bmp.height - top)
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, left, top, w, h)
                classify(pixels)
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun classify(pixels: IntArray): ColorRatios {
        return run {
            var sampled = 0
            var wood = 0
            var red = 0
            var parchment = 0
            var cream = 0
            var gold = 0
            var purple = 0
            var i = 0
            while (i < pixels.size) {
                val c = pixels[i]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                sampled++
                if (isWoodBrown(r, g, b)) wood++
                if (isDeepRed(r, g, b)) red++
                if (isParchment(r, g, b)) parchment++
                if (isCreamArrow(r, g, b)) cream++
                if (isGoldRibbon(r, g, b)) gold++
                if (isLosePurple(r, g, b)) purple++
                i += 2
            }
            if (sampled == 0) ColorRatios() else ColorRatios(
                wood = wood.toFloat() / sampled,
                red = red.toFloat() / sampled,
                parchment = parchment.toFloat() / sampled,
                cream = cream.toFloat() / sampled,
                gold = gold.toFloat() / sampled,
                purple = purple.toFloat() / sampled
            )
        }
    }

    private suspend fun detectSettlementOutcomeUi(): Pair<String, Boolean> {
        val geom = getCanvasGeometry() ?: return "NOT_SETTLED" to false
        val probes = sampleFrame(geom, REG_WIN_BANNER,
            REG_RESULT_NEXT_BTN)
        val banner = probes[0]
        val nextBtn = probes[1]
        val isLose = banner.purple > 0.14f && (banner.cream > 0.18f || banner.parchment > 0.18f)
        val isWin = !isLose &&
            (banner.gold > 0.10f || banner.wood > 0.15f) &&
            (banner.cream > 0.18f || banner.parchment > 0.18f)
        val ui = when {
            isLose -> "LOSE_READY"
            isWin -> "WIN_READY"
            else -> "NOT_SETTLED"
        }
        return ui to (nextBtn.wood > 0.25f)
    }

    private suspend fun detectUiAfterCardClick(): String {
        val geom = getCanvasGeometry() ?: return "LOADING"
        val probes = sampleFrame(geom, REG_PREP_PLAQUE,
            REG_PREP_WAX_SEAL,
            REG_MODAL_PARCHMENT,
            REG_CONFIRM_RED_BTN,
            REG_STORY_BROWN_BTN,
            REG_STAMINA_CLOSE_X,
            REG_STAMINA_GOLD_RIBBON,
            REG_STAMINA_TOP_PARCHMENT)
        val plaque = probes[0]
        val seal = probes[1]
        val modal = probes[2]
        val redBtn = probes[3]
        val storyBtn = probes[4]
        val stamX = probes[5]
        val stamRib = probes[6]
        val stamTop = probes[7]

        if (stamX.red > 0.30f &&
            (stamTop.parchment > 0.15f || modal.parchment > 0.15f || stamRib.parchment > 0.15f || stamRib.cream > 0.15f) &&
            redBtn.red < 0.15f
        ) {
            return "STAMINA_MODAL"
        }
        if (modal.parchment > 0.45f && redBtn.red > 0.30f) return "BATTLE_CONFIRM"
        if (plaque.wood > 0.35f && seal.red > 0.35f && modal.parchment < 0.30f) return "BATTLE_PREP"
        if (modal.parchment > 0.45f && storyBtn.wood > 0.25f && redBtn.red < 0.15f && plaque.wood < 0.30f) {
            return "STORY_CONFIRM"
        }
        return "LOADING"
    }

    private suspend fun detectStorySkipUi(): String {
        val geom = getCanvasGeometry() ?: return "LOADING"
        val probes = sampleFrame(geom, REG_SKIP_ICON,
            REG_MODAL_PARCHMENT,
            REG_SKIP_CONFIRM_BTN)
        val skipIcon = probes[0]
        val modal = probes[1]
        val confirmBtn = probes[2]
        if (modal.parchment > 0.45f && confirmBtn.wood > 0.25f) return "SKIP_CONFIRM"
        if (skipIcon.wood > 0.15f && skipIcon.cream > 0.15f) return "SKIP_BTN"
        return "LOADING"
    }

    private suspend fun waitForVisual(
        token: Int,
        detector: suspend () -> String,
        allowed: Set<String>,
        intervalMs: Long = 450L,
        timeoutMs: Long = 15_000L,
        dismissAfterMs: Long = 0L,
        label: String = "visual"
    ): String {
        val startMs = SystemClock.elapsedRealtime()
        val deadline = startMs + timeoutMs
        var lastDismissAt = 0L
        while (SystemClock.elapsedRealtime() < deadline) {
            checkAlive(token)
            val ui = detector()
            if (ui in allowed) return ui
            val now = SystemClock.elapsedRealtime()
            if (dismissAfterMs > 0L && (now - startMs) >= dismissAfterMs && (now - lastDismissAt) >= 1800L) {
                lastDismissAt = now
                tapNorm(SAFE_DISMISS)
            }
            delay(intervalMs)
        }
        throw IllegalStateException("界面检测超时：$label")
    }

    // ==================== Stamina Refill (999 Cap + No Gems) ====================

    private fun calcDesiredPotsForRepeat() = staminaPolicy.batchSize(tracker.currentStamina)

    private suspend fun handleStaminaModal(token: Int, desiredPots: Int = 1): Int {
        checkAlive(token)
        val sp = staminaPolicy
        if (!sp.enabled) {
            tapNorm(STAMINA_CLOSE)
            delay(700L)
            throw IllegalStateException("体力不足（未开启自动吃药），已停止")
        }

        if (desiredPots <= 0) {
            tapNorm(STAMINA_CLOSE)
            throw IllegalStateException("无可用补药额度，或体力未同步、接近上限")
        }
        val want = desiredPots
        var ateThisVisit = 0
        for (step in 0 until want) {
            checkAlive(token)
            if (step > 0) {
                waitForVisual(token, ::detectUiAfterCardClick, setOf("STAMINA_MODAL"),
                    timeoutMs = 5000L, label = "等待下一瓶补药")
            }
            val inv = tracker.getStaminaInventory()
            val stamina = inv.currentStamina
            if (!inv.known || stamina == null || stamina !in 0..965) {
                if (ateThisVisit > 0) break
                throw IllegalStateException("库存或体力未同步，或接近体力上限，未使用药水")
            }

            var chosenKind: String? = null
            var slotIdx = -1
            if (sp.usedLimited < sp.maxLimited && inv.limitedBatches.isNotEmpty()) {
                chosenKind = "limited"
                slotIdx = 0
            } else if (sp.usedNormal < sp.maxNormal && inv.normalSmallCount > 0) {
                val normalIdx = inv.limitedBatches.size
                if (normalIdx in 0..2) {
                    chosenKind = "normal"
                    slotIdx = normalIdx
                }
            }

            if (chosenKind == null || slotIdx !in 0..2) {
                if (ateThisVisit > 0) break
                tapNorm(STAMINA_CLOSE)
                delay(700L)
                throw IllegalStateException(
                    "体力不足且已达药水上限（限时 ${sp.usedLimited}/${sp.maxLimited}，普通 ${sp.usedNormal}/${sp.maxNormal}）"
                )
            }

            val label = if (chosenKind == "limited") "限时小鱼干" else "普通小鱼干"
            report("自动补药：$label (${ateThisVisit + 1}/$want)")
            tapNorm(STAMINA_SLOTS[slotIdx])
            delay(800L)
            checkAlive(token)
            tapNorm(STAMINA_CONFIRM)
            // Never count a tap as a potion or repeat it while the response is in flight.
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            while (true) {
                delay(150L)
                checkAlive(token)
                val after = tracker.getStaminaInventory()
                val consumed = if (chosenKind == "limited") after.limitedTotal < inv.limitedTotal
                    else after.normalSmallCount < inv.normalSmallCount
                if (consumed) break
                if (SystemClock.elapsedRealtime() >= deadline) {
                    throw IllegalStateException("未收到$label 库存减少确认，已暂停以避免重复用药")
                }
            }
            delay(900L)
            checkAlive(token)

            if (chosenKind == "limited") sp.usedLimited++ else sp.usedNormal++
            ateThisVisit++
        }

        report("补药完成 +${ateThisVisit}（限时 ${sp.usedLimited}/${sp.maxLimited}，普通 ${sp.usedNormal}/${sp.maxNormal}）")
        tapNorm(STAMINA_CLOSE)
        delay(900L)
        return ateThisVisit
    }

    // ==================== Stage Re-Locator (Fast Path + ML Kit OCR) ====================

    private suspend fun readVisibleStageSlots(): List<StageSlotOcr.SlotInfo> {
        val geom = getCanvasGeometry() ?: return emptyList()
        val bmp = captureRegionBitmap(REG_STAGE_OCR_STRIP, geom) ?: return emptyList()
        return try {
            ocr.recognizeSlots(bmp)
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun locateAndClickActivityStage(token: Int, targetStageId: String) {
        val slotPts = listOf(SLOT_1, SLOT_2, SLOT_3)
        val meta = tracker.getStageCostMeta(targetStageId)
        val prog = tracker.activityProgress

        val tierTab = when {
            targetStageId.startsWith("51") -> TAB_EASY
            targetStageId.startsWith("52") -> TAB_NORMAL
            targetStageId.startsWith("53") -> TAB_HARD
            else -> null
        }
        val tier = when {
            targetStageId.startsWith("51") -> prog?.easy
            targetStageId.startsWith("52") -> prog?.normal
            targetStageId.startsWith("53") -> prog?.hard
            else -> null
        }

        if (tierTab != null) {
            tapNorm(tierTab)
            delay(900L)
            checkAlive(token)
        }

        val targetNum = meta?.num ?: (targetStageId.substringOrNull(5)?.toIntOrNull()?.plus(1) ?: 0)
        val isBoss = meta?.isBoss ?: false
        val stages = tier?.stages ?: emptyList()
        val isLastOfTier = stages.isNotEmpty() && stages.last().id == targetStageId

        if (isLastOfTier || targetNum <= 0) {
            report("重返本难度末关…")
            if (stages.size >= 3 || stages.isEmpty()) {
                repeat(6) {
                    dragNorm(DRAG_UP_FROM, DRAG_UP_TO, steps = 10, durationMs = 240L)
                    delay(260L)
                    checkAlive(token)
                }
                delay(800L)
                tapNorm(SLOT_3)
            } else {
                tapNorm(slotPts[(stages.size - 1).coerceIn(0, 2)])
            }
            return
        }

        val totalCount = if (stages.isNotEmpty()) stages.size else 20
        val startFromBottom = targetNum > totalCount / 2
        report("正在 OCR 定位关卡 ${if (isBoss) "Boss" else targetNum}…")
        repeat(6) {
            if (startFromBottom) dragNorm(DRAG_UP_FROM, DRAG_UP_TO, steps = 10, durationMs = 230L)
            else dragNorm(DRAG_DOWN_FROM, DRAG_DOWN_TO, steps = 10, durationMs = 230L)
            delay(240L)
            checkAlive(token)
        }
        delay(750L)

        for (attempt in 0 until 14) {
            checkAlive(token)
            val visible = readVisibleStageSlots()
            if (!isBoss) {
                val hit = visible.firstOrNull { it.stageNum == targetNum }
                if (hit != null) {
                    report("已定位目标关卡（槽位 ${hit.slotIdx + 1}）")
                    tapNorm(slotPts[hit.slotIdx.coerceIn(0, 2)])
                    return
                }
            } else {
                val bossHit = visible.firstOrNull { slot ->
                    if (!slot.isBoss) return@firstOrNull false
                    val prev = visible.getOrNull(slot.slotIdx - 1)
                    val next = visible.getOrNull(slot.slotIdx + 1)
                    prev?.stageNum == targetNum - 1 || next?.stageNum == targetNum + 1
                }
                if (bossHit != null) {
                    report("已定位目标 Boss（槽位 ${bossHit.slotIdx + 1}）")
                    tapNorm(slotPts[bossHit.slotIdx.coerceIn(0, 2)])
                    return
                }
            }

            val nums = visible.mapNotNull { it.stageNum }
            val avg = if (nums.isNotEmpty()) nums.average() else if (startFromBottom) totalCount.toDouble() else 1.0
            if (avg > targetNum) {
                dragNorm(STEP_DRAG_DOWN_FROM, STEP_DRAG_DOWN_TO, steps = 8, durationMs = 220L)
            } else {
                dragNorm(STEP_DRAG_UP_FROM, STEP_DRAG_UP_TO, steps = 8, durationMs = 220L)
            }
            delay(650L)
        }
        throw IllegalStateException("未能在列表中定位原关卡 ($targetStageId)")
    }

    private fun String.substringOrNull(startIndex: Int): String? =
        if (startIndex in 0..length) substring(startIndex) else null

    // ==================== Shared Stage Flow ====================

    private suspend fun clickLoseRetryAndContinue(token: Int): Boolean {
        var directBattleLoad = false
        val watchJob = scope.launch {
            try {
                waitForEvent(token, 10_000L) {
                    it == "msg3039" || it == "stage_entered" || it == "stage_start"
                }
                directBattleLoad = true
            } catch (_: Throwable) {
            }
        }
        try {
            repeat(5) {
                checkAlive(token)
                tapNorm(LOSE_RETRY)
                delay(1500L)
                if (directBattleLoad) return true
                val nextUi = detectUiAfterCardClick()
                if (nextUi == "BATTLE_PREP" || nextUi == "BATTLE_CONFIRM") return false
                val (outcome, _) = detectSettlementOutcomeUi()
                if (outcome != "LOSE_READY") return directBattleLoad
            }
        } finally {
            watchJob.cancel()
        }
        return directBattleLoad
    }

    private suspend fun clickLoseGiveUp(token: Int) {
        repeat(5) {
            checkAlive(token)
            tapNorm(LOSE_GIVE_UP)
            delay(1400L)
            val (outcome, _) = detectSettlementOutcomeUi()
            if (outcome != "LOSE_READY") return
        }
    }

    private suspend fun handleOpenedStage(
        token: Int,
        chainNextFn: (() -> Boolean)?,
        alreadyLoadingBattle: Boolean,
        retryOnDefeat: Boolean,
        maxConsecutiveDefeats: Int
    ): StageResult {
        if (!alreadyLoadingBattle) {
            val firstUi = waitForVisual(
                token = token,
                detector = ::detectUiAfterCardClick,
                allowed = setOf("BATTLE_PREP", "BATTLE_CONFIRM", "STORY_CONFIRM"),
                intervalMs = 450L,
                timeoutMs = 15_000L,
                label = "进关检测"
            )

            if (firstUi == "STORY_CONFIRM") {
                report("剧情关：点击再生…")
                val enteredJob = scope.launch {
                    try {
                        waitForEvent(token, 30_000L) { it == "stage_entered" }
                    } catch (_: Throwable) {
                    }
                }
                val ev = repeatUntilEvent(
                    token = token,
                    actionFn = { tapNorm(STORY_PLAY_BTN) },
                    predicate = { it == "msg3039" || it == "stage_prepare" || it == "stage_entered" },
                    intervalMs = 1300L,
                    maxAttempts = 6,
                    label = "剧情再生"
                )
                if (ev != "stage_entered") {
                    enteredJob.join()
                } else {
                    enteredJob.cancel()
                }

                report("剧情关：等待跳过按钮…")
                waitForVisual(
                    token = token,
                    detector = ::detectStorySkipUi,
                    allowed = setOf("SKIP_BTN", "SKIP_CONFIRM"),
                    intervalMs = 450L,
                    timeoutMs = 20_000L,
                    label = "剧情跳过"
                )

                var alreadyReturned = false
                val earlyJob = scope.launch {
                    try {
                        waitForEvent(token, 20_000L) { it == "activity_select_open" }
                        alreadyReturned = true
                    } catch (_: Throwable) {
                    }
                }
                try {
                    tapNorm(STORY_SKIP_BTN)
                    waitForVisual(
                        token = token,
                        detector = ::detectStorySkipUi,
                        allowed = setOf("SKIP_CONFIRM"),
                        intervalMs = 400L,
                        timeoutMs = 8_000L,
                        label = "跳过确认框"
                    )
                    delay(300L)
                    repeatUntilEvent(
                        token = token,
                        actionFn = { tapNorm(STORY_SKIP_CONFIRM) },
                        predicate = { it == "stage_settled" || it == "activity_select_open" },
                        intervalMs = 1400L,
                        maxAttempts = 5,
                        label = "确认跳过"
                    )
                    delay(1800L)
                    checkAlive(token)
                    if (!alreadyReturned) {
                        repeatUntilEvent(
                            token = token,
                            actionFn = { tapNorm(REWARD_CLOSE) },
                            predicate = { it == "activity_select_open" || it == "msg97" },
                            intervalMs = 1400L,
                            maxAttempts = 8,
                            label = "关闭剧情奖励"
                        )
                        delay(1200L)
                    }
                } finally {
                    earlyJob.cancel()
                }
                return StageResult(outcome = "win", chained = false)
            }

            if (firstUi == "BATTLE_PREP") {
                for (stamTry in 0 until 6) {
                    report("点击出击…")
                    tapNorm(BATTLE_WAX_SEAL)
                    val afterSeal = waitForVisual(
                        token = token,
                        detector = ::detectUiAfterCardClick,
                        allowed = setOf("BATTLE_CONFIRM", "STAMINA_MODAL"),
                        intervalMs = 400L,
                        timeoutMs = 10_000L,
                        label = "出击确认"
                    )
                    if (afterSeal == "STAMINA_MODAL") {
                        handleStaminaModal(token, desiredPots = 1)
                        continue
                    }
                    break
                }
            }

            report("确认出击…")
            repeatUntilEvent(
                token = token,
                actionFn = { tapNorm(BATTLE_CONFIRM_CHECK) },
                predicate = {
                    it == "msg3039" || it == "stage_prepare" || it == "stage_entered" || it == "stage_start"
                },
                intervalMs = 1400L,
                maxAttempts = 6,
                label = "出击红勾"
            )
        }

        report("自动战斗中（胜 $wins · 败 $defeats）…")
        awaitSettlement(token)

        val outcomeUi = waitForVisual(
            token = token,
            detector = { detectSettlementOutcomeUi().first },
            allowed = setOf("WIN_READY", "LOSE_READY"),
            intervalMs = 450L,
            timeoutMs = 18_000L,
            dismissAfterMs = 3500L,
            label = "结算横幅"
        )
        delay(1500L)
        checkAlive(token)

        if (outcomeUi == "LOSE_READY") {
            defeats++
            consecutiveDefeats++
            if (retryOnDefeat && consecutiveDefeats < maxConsecutiveDefeats) {
                report("战败 ($consecutiveDefeats/$maxConsecutiveDefeats)，点击再战…")
                val direct = clickLoseRetryAndContinue(token)
                return StageResult(outcome = "lose_retry", chained = true, directBattleLoad = direct)
            }
            report("战败 ($consecutiveDefeats/$maxConsecutiveDefeats)，点击放弃…")
            clickLoseGiveUp(token)
            return StageResult(outcome = "lose_stop", chained = false)
        }

        wins++
        consecutiveDefeats = 0
        val (_, hasNext) = detectSettlementOutcomeUi()

        if (chainNextFn != null && chainNextFn() && hasNext) {
            report("胜利 #$wins，进入下一关…")
            var directBattleLoad = false
            val watchJob = scope.launch {
                try {
                    waitForEvent(token, 10_000L) {
                        it == "msg3039" || it == "stage_entered" || it == "stage_start"
                    }
                    directBattleLoad = true
                } catch (_: Throwable) {
                }
            }
            var left = false
            try {
                for (attempt in 1..5) {
                    checkAlive(token)
                    tapNorm(RESULT_NEXT)
                    delay(1600L)
                    if (directBattleLoad) {
                        left = true
                        break
                    }
                    val nextUi = detectUiAfterCardClick()
                    if (nextUi == "STAMINA_MODAL") {
                        handleStaminaModal(token, desiredPots = 1)
                        continue
                    }
                    if (nextUi == "BATTLE_PREP" || nextUi == "BATTLE_CONFIRM" || nextUi == "STORY_CONFIRM") {
                        left = true
                        break
                    }
                    val (stillUi, _) = detectSettlementOutcomeUi()
                    if (stillUi != "WIN_READY") {
                        left = true
                        break
                    }
                }
            } finally {
                watchJob.cancel()
            }
            if (!left) throw IllegalStateException("点击下一关超时")
            return StageResult(outcome = "win", chained = true, directBattleLoad = directBattleLoad)
        }

        report("胜利 #$wins，返回选关…")
        repeatUntilEvent(
            token = token,
            actionFn = { tapNorm(RESULT_EXIT) },
            predicate = { it == "activity_select_open" || it == "msg97" },
            intervalMs = 1500L,
            maxAttempts = 6,
            label = "返回选关"
        )
        delay(1200L)
        return StageResult(outcome = "win", chained = false)
    }

    // ==================== Public Beta Modes ====================

    fun startActivityPush(options: RunOptions) {
        if (running) stop("停止当前任务")
        running = true
        val token = ++runToken
        wins = 0
        defeats = 0
        consecutiveDefeats = 0
        staminaPolicy = StaminaPolicy(
            enabled = options.autoUseStamina && (options.maxLimitedPots > 0 || options.maxNormalPots > 0),
            maxLimited = options.maxLimitedPots.coerceAtLeast(0),
            maxNormal = options.maxNormalPots.coerceAtLeast(0)
        )
        report("Beta 活动推关启动中…")

        runJob = scope.launch(Dispatchers.Default) {
            try {
                var chainedTierKey: String? = null
                var chainedRemaining = 0
                var nextAlreadyLoading = false

                while (running && token == runToken) {
                    val prog = tracker.activityProgress
                    if (prog == null) {
                        stop("未捕获到活动进度，请先进入活动选关界面")
                        return@launch
                    }

                    var curKey = chainedTierKey
                    if (curKey == null) {
                        val target: Triple<String, NormPt, GameStateTracker.ActivityTier>? = when {
                            prog.easy.total > 0 && !prog.easy.allCleared -> Triple("easy", TAB_EASY, prog.easy)
                            prog.normal.total > 0 && !prog.normal.allCleared -> Triple("normal", TAB_NORMAL, prog.normal)
                            prog.hard.total > 0 && !prog.hard.allCleared -> Triple("hard", TAB_HARD, prog.hard)
                            else -> null
                        }
                        if (target == null) {
                            stop("活动 E${prog.actCode} 全部难度已通关！")
                            return@launch
                        }
                        curKey = target.first
                        val tabPt = target.second
                        val tier = target.third
                        chainedRemaining = maxOf(0, tier.total - tier.cleared)

                        report("切换活动难度 ${curKey.uppercase()} (${tier.cleared}/${tier.total})…")
                        tapNorm(tabPt)
                        delay(600L)
                        checkAlive(token)

                        val slotPt = when (tier.unlocked) {
                            1 -> SLOT_1
                            2 -> SLOT_2
                            else -> {
                                repeat(4) {
                                    dragNorm(DRAG_UP_FROM, DRAG_UP_TO, steps = 10, durationMs = 260L)
                                    delay(320L)
                                    checkAlive(token)
                                }
                                SLOT_3
                            }
                        }
                        delay(1200L)
                        checkAlive(token)
                        tapNorm(slotPt)
                    }

                    val canChain = curKey == "normal" || curKey == "hard"
                    val alreadyLoading = nextAlreadyLoading
                    nextAlreadyLoading = false

                    val res = handleOpenedStage(
                        token = token,
                        chainNextFn = if (canChain) {
                            {
                                chainedRemaining--
                                chainedRemaining > 0
                            }
                        } else null,
                        alreadyLoadingBattle = alreadyLoading,
                        retryOnDefeat = options.retryOnDefeat,
                        maxConsecutiveDefeats = options.maxConsecutiveDefeats.coerceAtLeast(1)
                    )

                    if (res.outcome == "lose_stop") {
                        stop("战败已停止（连败 $consecutiveDefeats/${options.maxConsecutiveDefeats}）")
                        return@launch
                    }
                    if (res.chained) {
                        chainedTierKey = curKey
                        nextAlreadyLoading = res.directBattleLoad
                    } else {
                        chainedTierKey = null
                        chainedRemaining = 0
                    }
                }
            } catch (_: StoppedException) {
                // handled by stop()
            } catch (e: Throwable) {
                if (token == runToken) stop("活动推关中止：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun startTowerPush(options: RunOptions) {
        if (running) stop("停止当前任务")
        running = true
        val token = ++runToken
        wins = 0
        defeats = 0
        consecutiveDefeats = 0
        staminaPolicy = StaminaPolicy(
            enabled = options.autoUseStamina && (options.maxLimitedPots > 0 || options.maxNormalPots > 0),
            maxLimited = options.maxLimitedPots.coerceAtLeast(0),
            maxNormal = options.maxNormalPots.coerceAtLeast(0)
        )
        report("Beta 爬塔推关启动中…")

        runJob = scope.launch(Dispatchers.Default) {
            try {
                var alreadyInChain = false
                var nextAlreadyLoading = false
                val totalFloors = 50

                while (running && token == runToken) {
                    if (!alreadyInChain) {
                        val cleared = tracker.towerClearedCount
                        if (cleared != null && cleared >= totalFloors) {
                            stop("爬塔全部 $totalFloors 层已通关！")
                            return@launch
                        }
                        val slotPt = when (cleared) {
                            0 -> TOWER_SLOT_1
                            1 -> TOWER_SLOT_2
                            2 -> TOWER_SLOT_3
                            else -> {
                                report("爬塔滑至最新层（已通 ${cleared ?: "?"}/$totalFloors）…")
                                repeat(6) {
                                    dragNorm(TOWER_DRAG_UP_FROM, TOWER_DRAG_UP_TO, steps = 10, durationMs = 220L)
                                    delay(260L)
                                    checkAlive(token)
                                }
                                TOWER_SLOT_4
                            }
                        }
                        delay(1100L)
                        checkAlive(token)
                        tapNorm(slotPt)
                        delay(500L)
                        checkAlive(token)
                        tapNorm(TOWER_START_BTN)
                    }

                    val alreadyLoading = nextAlreadyLoading
                    nextAlreadyLoading = false
                    val res = handleOpenedStage(
                        token = token,
                        chainNextFn = { true },
                        alreadyLoadingBattle = alreadyLoading,
                        retryOnDefeat = options.retryOnDefeat,
                        maxConsecutiveDefeats = options.maxConsecutiveDefeats.coerceAtLeast(1)
                    )

                    if (res.outcome == "lose_stop") {
                        stop("爬塔战败已停止（连败 $consecutiveDefeats/${options.maxConsecutiveDefeats}）")
                        return@launch
                    }
                    if (res.chained) {
                        alreadyInChain = true
                        nextAlreadyLoading = res.directBattleLoad
                    } else {
                        stop("爬塔推关已完成（本次胜 $wins 层）")
                        return@launch
                    }
                }
            } catch (_: StoppedException) {
            } catch (e: Throwable) {
                if (token == runToken) stop("爬塔推关中止：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun formatRepeatStatus(prefix: String): String {
        val remLim = (staminaPolicy.maxLimited - staminaPolicy.usedLimited).coerceAtLeast(0)
        val remNor = (staminaPolicy.maxNormal - staminaPolicy.usedNormal).coerceAtLeast(0)
        val est = tracker.estimateRepeatBattles(remLim, remNor)
        return if (est.estimatedBattles != null) {
            "$prefix 胜 $wins · 约剩 ${est.estimatedBattles} 场（体${est.currentStamina}/耗${est.stageCost}）"
        } else {
            "$prefix 胜 $wins · 限${staminaPolicy.usedLimited}/${staminaPolicy.maxLimited} 普${staminaPolicy.usedNormal}/${staminaPolicy.maxNormal}"
        }
    }

    private fun isBattleEntry(event: String) = event == "stage_entered" || event == "stage_start" ||
        event == "enter_level_" || event == "stage_result"

    private suspend fun retryRepeatStage(token: Int, stageId: String): RepeatDecision {
        val baseline = battleEntries.get()
        val cost = tracker.getStageCostMeta(stageId)?.stamina
        for (attempt in 1..3) {
            checkAlive(token)
            if (battleEntries.get() != baseline || inSettlement) return RepeatDecision.ENTERED
            report(formatRepeatStatus("再来一遍 ($attempt/3)"))
            val waiter = Waiter(::isBattleEntry, CompletableDeferred())
            waiters.add(waiter)
            try {
                if (battleEntries.get() != baseline || inSettlement) return RepeatDecision.ENTERED
                tapNorm(RESULT_RETRY)
                if (kotlinx.coroutines.withTimeoutOrNull(5000L) { waiter.deferred.await() } != null) {
                    return RepeatDecision.ENTERED
                }
                val stillWon = detectSettlementOutcomeUi().first == "WIN_READY"
                checkAlive(token)
                if (waiter.deferred.isCompleted) return RepeatDecision.ENTERED
                if (!stillWon) {
                    // The scene changed. Do not send more clicks during a slow load.
                    return if (kotlinx.coroutines.withTimeoutOrNull(30000L) { waiter.deferred.await() } != null)
                        RepeatDecision.ENTERED else RepeatDecision.PAUSE
                }
                val decision = staminaPolicy.afterRetryTimeout(stageId, tracker.currentStamina, cost, attempt)
                if (decision != RepeatDecision.RETRY) return decision
            } finally {
                waiters.remove(waiter)
            }
        }
        return RepeatDecision.PAUSE
    }

    fun startRepeatBattle(options: RunOptions) {
        if (running) stop("停止当前任务")
        running = true
        val token = ++runToken
        wins = 0
        defeats = 0
        consecutiveDefeats = 0
        val maxLim = options.maxLimitedPots.coerceAtLeast(0)
        val maxNor = options.maxNormalPots.coerceAtLeast(0)
        staminaPolicy = StaminaPolicy(
            enabled = maxLim > 0 || maxNor > 0,
            maxLimited = maxLim,
            maxNormal = maxNor
        )
        report("Beta 重复刷关启动（限$maxLim / 普$maxNor）…")

        runJob = scope.launch(Dispatchers.Default) {
            try {
                // 4-state seamless start: Prep / Confirm / In-Battle / Settlement
                if (!inSettlement) {
                    val initUi = detectUiAfterCardClick()
                    if (initUi == "BATTLE_PREP") {
                        for (stamTry in 0 until 6) {
                            report("重复刷关：点击出击…")
                            tapNorm(BATTLE_WAX_SEAL)
                            val afterSeal = waitForVisual(
                                token = token,
                                detector = ::detectUiAfterCardClick,
                                allowed = setOf("BATTLE_CONFIRM", "STAMINA_MODAL"),
                                intervalMs = 400L,
                                timeoutMs = 10_000L,
                                label = "出击确认"
                            )
                            if (afterSeal == "STAMINA_MODAL") {
                                handleStaminaModal(token, desiredPots = calcDesiredPotsForRepeat())
                                if (stamTry == 5) throw IllegalStateException("补药后仍未进入出击确认")
                                continue
                            }
                            break
                        }
                        repeatUntilEvent(
                            token = token,
                            actionFn = { tapNorm(BATTLE_CONFIRM_CHECK) },
                            predicate = {
                                it == "msg3039" || it == "stage_prepare" || it == "stage_entered" || it == "stage_start"
                            },
                            intervalMs = 1400L,
                            maxAttempts = 6,
                            label = "启动战斗"
                        )
                    } else if (initUi == "BATTLE_CONFIRM") {
                        repeatUntilEvent(
                            token = token,
                            actionFn = { tapNorm(BATTLE_CONFIRM_CHECK) },
                            predicate = {
                                it == "msg3039" || it == "stage_prepare" || it == "stage_entered" || it == "stage_start"
                            },
                            intervalMs = 1400L,
                            maxAttempts = 6,
                            label = "启动战斗"
                        )
                    }
                }

                while (running && token == runToken) {
                    report(formatRepeatStatus("重复刷关"))
                    awaitSettlement(token)

                    val outcomeUi = waitForVisual(
                        token = token,
                        detector = { detectSettlementOutcomeUi().first },
                        allowed = setOf("WIN_READY", "LOSE_READY"),
                        intervalMs = 450L,
                        timeoutMs = 18_000L,
                        dismissAfterMs = 3500L,
                        label = "结算横幅"
                    )
                    delay(1500L)
                    checkAlive(token)

                    if (outcomeUi == "LOSE_READY") {
                        defeats++
                        consecutiveDefeats++
                        if (consecutiveDefeats >= options.maxConsecutiveDefeats.coerceAtLeast(1)) {
                            clickLoseGiveUp(token)
                            stop("连败达上限 ($consecutiveDefeats)，已停止（胜 $wins）")
                            return@launch
                        }
                        report("战败 ($consecutiveDefeats/${options.maxConsecutiveDefeats})，点击再战…")
                        clickLoseRetryAndContinue(token)
                        continue
                    }

                    wins++
                    consecutiveDefeats = 0
                    val repeatStageId = tracker.currentStageId
                    val decision = retryRepeatStage(token, repeatStageId)
                    checkAlive(token)
                    when (decision) {
                        RepeatDecision.ENTERED, RepeatDecision.RETRY -> continue
                        RepeatDecision.FINISH -> {
                            tapNorm(RESULT_EXIT)
                            stop("剩余体力不足一场且无补药额度（胜 $wins 场 · 败 $defeats 场）")
                            return@launch
                        }
                        RepeatDecision.PAUSE -> {
                            stop("未确认再战，已暂停（体力 ${tracker.currentStamina ?: "未知"}，消耗 ${tracker.getStageCostMeta(repeatStageId)?.stamina ?: "未知"}）")
                            return@launch
                        }
                        RepeatDecision.REFILL -> Unit
                    }
                    run {
                        report("体力不足，退回选关补药并重返关卡…")
                        repeatUntilEvent(
                            token = token,
                            actionFn = { tapNorm(RESULT_EXIT) },
                            predicate = { it == "activity_select_open" || it == "msg97" },
                            intervalMs = 1500L,
                            maxAttempts = 6,
                            label = "退回补药"
                        )
                        delay(1100L)
                        checkAlive(token)

                        // The selection event can arrive before the transition finishes on tablets.
                        for (attempt in 1..2) {
                            tapNorm(SELECT_STAMINA_PLUS)
                            try {
                                waitForVisual(token, ::detectUiAfterCardClick, setOf("STAMINA_MODAL"),
                                    timeoutMs = 6000L, label = "打开体力界面")
                                break
                            } catch (e: IllegalStateException) {
                                checkAlive(token)
                                if (attempt == 2) throw e
                            }
                        }
                        handleStaminaModal(token, desiredPots = calcDesiredPotsForRepeat())

                        locateAndClickActivityStage(token, repeatStageId)
                        val afterRe = waitForVisual(
                            token = token,
                            detector = ::detectUiAfterCardClick,
                            allowed = setOf("BATTLE_PREP", "BATTLE_CONFIRM"),
                            intervalMs = 450L,
                            timeoutMs = 12_000L,
                            label = "重返出击界面"
                        )
                        if (afterRe == "BATTLE_PREP") {
                            tapNorm(BATTLE_WAX_SEAL)
                            waitForVisual(
                                token = token,
                                detector = ::detectUiAfterCardClick,
                                allowed = setOf("BATTLE_CONFIRM"),
                                intervalMs = 400L,
                                timeoutMs = 10_000L,
                                label = "重返出击确认"
                            )
                        }
                        repeatUntilEvent(
                            token = token,
                            actionFn = { tapNorm(BATTLE_CONFIRM_CHECK) },
                            predicate = {
                                it == "msg3039" || it == "stage_prepare" || it == "stage_entered" || it == "stage_start"
                            },
                            intervalMs = 1400L,
                            maxAttempts = 6,
                            label = "重返开战"
                        )
                    }
                }
            } catch (_: StoppedException) {
            } catch (e: Throwable) {
                if (token == runToken) stop("重复刷关中止：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}
