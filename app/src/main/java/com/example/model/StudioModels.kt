package com.example.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class RegionType(val labelId: String) {
    GAUSSIAN_BLUR("Blur Halus"),
    MOSAIC_PIXELATION("Mosaik / Pikselasi"),
    MOTION_BLUR("Blur Gerak"),
    COMPRESSION_BLOCK("Blok Kompresi");

    companion object {
        fun fromApi(raw: String): RegionType = when (raw.uppercase()) {
            "MOSAIC_PIXELATION", "MOSAIC", "PIXELATION" -> MOSAIC_PIXELATION
            "MOTION_BLUR" -> MOTION_BLUR
            "COMPRESSION_BLOCK", "LOW_RES_PATCH" -> COMPRESSION_BLOCK
            else -> GAUSSIAN_BLUR
        }
    }
}

enum class RestorationPreset(val label: String) {
    DE_MOSAIC("De-Mosaic"),
    DE_BLUR("De-Blur"),
    ADAPTIVE("Adaptif"),
    CUSTOM("Kustom");

    fun defaultParams(): RestorationParams = when (this) {
        DE_MOSAIC -> RestorationParams(
            preset = this,
            sharpness = 55,
            deblock = 82,
            denoise = 52,
            contrast = 38,
            featherRadius = 35
        )
        DE_BLUR -> RestorationParams(
            preset = this,
            sharpness = 85,
            deblock = 28,
            denoise = 40,
            contrast = 45,
            featherRadius = 30
        )
        ADAPTIVE -> RestorationParams(
            preset = this,
            sharpness = 68,
            deblock = 58,
            denoise = 48,
            contrast = 42,
            featherRadius = 32
        )
        CUSTOM -> RestorationParams(preset = this)
    }

    companion object {
        fun fromName(raw: String): RestorationPreset =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ADAPTIVE
    }
}

enum class ViewportMode {
    SPLIT,
    BEFORE,
    AFTER,
    DETECT
}

data class DetectedRegion(
    val id: String = UUID.randomUUID().toString(),
    val left: Int,   // Normalized 0..1000
    val top: Int,    // Normalized 0..1000
    val right: Int,  // Normalized 0..1000
    val bottom: Int, // Normalized 0..1000
    val type: RegionType,
    val confidence: Int, // 0..100
    val label: String,
    val severity: String,
    val enabled: Boolean = true
) {
    val widthNorm: Float get() = ((right - left).coerceAtLeast(10)) / 1000f
    val heightNorm: Float get() = ((bottom - top).coerceAtLeast(10)) / 1000f
}

data class RestorationParams(
    val preset: RestorationPreset = RestorationPreset.ADAPTIVE,
    val sharpness: Int = 68,
    val deblock: Int = 58,
    val denoise: Int = 48,
    val contrast: Int = 42,
    val featherRadius: Int = 32,
    val applyFullFrame: Boolean = false
)

data class VideoMetadata(
    val uriString: String,
    val displayName: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long
) {
    val resolutionLabel: String get() = "${width}×${height}"
}

data class SharpnessMetrics(
    val beforeScore: Float = 0f,
    val afterScore: Float = 0f,
    val activeRegionCount: Int = 0
) {
    val improvementPercent: Float
        get() = if (beforeScore > 0.01f) {
            ((afterScore - beforeScore) / beforeScore) * 100f
        } else 0f
}

data class AiDetectionResult(
    val summary: String,
    val regions: List<DetectedRegion>,
    val recommendedParams: RestorationParams
)

sealed interface AiDetectionState {
    data object Idle : AiDetectionState
    data object Analyzing : AiDetectionState
    data class Success(val summary: String, val regionCount: Int) : AiDetectionState
    data class Error(val message: String) : AiDetectionState
}

sealed interface ExportState {
    data object Idle : ExportState
    data class Processing(val progress: Float, val statusLabel: String) : ExportState
    data class Success(
        val outputUriString: String,
        val displayName: String,
        val isVideo: Boolean
    ) : ExportState
    data class Error(val message: String) : ExportState
}

enum class BatchItemStatus(val label: String) {
    QUEUED("Antre"),
    ANALYZING("Memindai AI"),
    READY("Siap"),
    SAVED("Tersimpan"),
    EXPORTING("Mengekspor"),
    EXPORTED("Terekspor"),
    ERROR("Gagal")
}

data class BatchVideoItem(
    val id: String = UUID.randomUUID().toString(),
    val metadata: VideoMetadata,
    val framePositionMs: Long = 0L,
    val status: BatchItemStatus = BatchItemStatus.QUEUED,
    val regions: List<DetectedRegion> = emptyList(),
    val params: RestorationParams = RestorationParams(),
    val aiSummary: String = "",
    val sharpnessBefore: Float = 0f,
    val sharpnessAfter: Float = 0f,
    val savedProjectId: Long? = null,
    val exportedUri: String? = null,
    val exportedIsVideo: Boolean = false,
    val errorMessage: String? = null,
    val beforeSnapshotPath: String? = null,
    val afterSnapshotPath: String? = null
)

data class BatchProgressState(
    val isRunning: Boolean = false,
    val label: String = "",
    val completed: Int = 0,
    val total: Int = 0
)

object RegionJsonCodec {
    fun encode(regions: List<DetectedRegion>): String {
        val array = JSONArray()
        for (region in regions) {
            val obj = JSONObject().apply {
                put("id", region.id)
                put("left", region.left)
                put("top", region.top)
                put("right", region.right)
                put("bottom", region.bottom)
                put("type", region.type.name)
                put("confidence", region.confidence)
                put("label", region.label)
                put("severity", region.severity)
                put("enabled", region.enabled)
            }
            array.put(obj)
        }
        return array.toString()
    }

    fun decode(jsonString: String): List<DetectedRegion> {
        if (jsonString.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(jsonString)
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                DetectedRegion(
                    id = obj.optString("id", UUID.randomUUID().toString()),
                    left = obj.optInt("left", 150).coerceIn(0, 990),
                    top = obj.optInt("top", 150).coerceIn(0, 990),
                    right = obj.optInt("right", 850).coerceIn(10, 1000),
                    bottom = obj.optInt("bottom", 850).coerceIn(10, 1000),
                    type = RegionType.fromApi(obj.optString("type", "GAUSSIAN_BLUR")),
                    confidence = obj.optInt("confidence", 80).coerceIn(0, 100),
                    label = obj.optString("label", "Area Buram"),
                    severity = obj.optString("severity", "Sedang"),
                    enabled = obj.optBoolean("enabled", true)
                )
            }
        }.getOrDefault(emptyList())
    }
}

fun formatTimecode(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    val tenths = ((ms % 1000L) / 100L).coerceIn(0L, 9L)
    return "%02d:%02d.%d".format(minutes, seconds, tenths)
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "—"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) "%.1f MB".format(mb) else "${(bytes / 1024L).coerceAtLeast(1L)} KB"
}
