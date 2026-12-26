package com.kurisute.launcher.auto

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Offline ML Kit Latin text recognizer used strictly on the tiny 3-slot stage label strip
 * (`rx=0.435, ry=0.215, rw=0.180, rh=0.500`) during Repeat Battle mid-stage re-location.
 * Zero network dependency, ~10-25ms per crop on Android devices.
 */
class StageSlotOcr {

    data class SlotInfo(
        val slotIdx: Int,
        var text: String = "",
        var stageNum: Int? = null,
        var isBoss: Boolean = false
    )

    companion object {
        private val STAGE_NUM_RE = Regex("([123])\\s*[-–—ー一−‐‑·・.]\\s*(\\d{1,2})")
        private val BOSS_RE = Regex("\\bboss\\b", RegexOption.IGNORE_CASE)
    }

    @Volatile
    private var closed = false

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognizeSlots(bitmap: Bitmap): List<SlotInfo> {
        val slots = listOf(SlotInfo(0), SlotInfo(1), SlotInfo(2))
        if (closed || bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) {
            return slots
        }
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    val h = bitmap.height.toFloat().coerceAtLeast(1f)
                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val box = line.boundingBox ?: continue
                            val cyRatio = box.exactCenterY() / h
                            val idx = when {
                                cyRatio < 0.33f -> 0
                                cyRatio < 0.66f -> 1
                                else -> 2
                            }
                            val txt = line.text.trim()
                            if (txt.isEmpty()) continue
                            slots[idx].text = (slots[idx].text + " " + txt).trim()
                            STAGE_NUM_RE.find(txt)?.groupValues?.getOrNull(2)?.toIntOrNull()?.let { num ->
                                slots[idx].stageNum = num
                            }
                            if (BOSS_RE.containsMatchIn(txt)) {
                                slots[idx].isBoss = true
                            }
                        }
                    }
                    if (cont.isActive) cont.resume(slots)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(slots)
                }
                .addOnCanceledListener {
                    if (cont.isActive) cont.resume(slots)
                }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try {
            recognizer.close()
        } catch (_: Throwable) {
        }
    }
}
