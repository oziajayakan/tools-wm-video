package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.model.AiDetectionResult
import com.example.model.DetectedRegion
import com.example.model.RegionType
import com.example.model.RestorationParams
import com.example.model.RestorationPreset
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

private const val TAG = "BlurDetectionService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val MAX_ANALYSIS_EDGE = 1024

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

class BlurDetectionService {

    private val regionSchema = Schema.obj(
        properties = mapOf(
            "left" to Schema.integer(description = "Koordinat X kiri ternormalisasi 0 sampai 1000"),
            "top" to Schema.integer(description = "Koordinat Y atas ternormalisasi 0 sampai 1000"),
            "right" to Schema.integer(description = "Koordinat X kanan ternormalisasi 0 sampai 1000"),
            "bottom" to Schema.integer(description = "Koordinat Y bawah ternormalisasi 0 sampai 1000"),
            "type" to Schema.enumeration(
                values = listOf("GAUSSIAN_BLUR", "MOSAIC_PIXELATION", "MOTION_BLUR", "COMPRESSION_BLOCK"),
                description = "Jenis gangguan visual dominan pada area tersebut"
            ),
            "confidence" to Schema.integer(description = "Tingkat keyakinan 0 sampai 100"),
            "label" to Schema.string(description = "Label singkat bahasa Indonesia, maksimal 4 kata"),
            "severity" to Schema.enumeration(
                values = listOf("Ringan", "Sedang", "Berat"),
                description = "Tingkat keparahan gangguan visual"
            )
        )
    )

    private val detectionSchema = Schema.obj(
        properties = mapOf(
            "summary" to Schema.string(
                description = "Ringkasan analisis frame singkat dalam bahasa Indonesia (1-2 kalimat)"
            ),
            "recommendedPreset" to Schema.enumeration(
                values = listOf("DE_MOSAIC", "DE_BLUR", "ADAPTIVE"),
                description = "Preset restorasi terbaik untuk frame ini"
            ),
            "sharpness" to Schema.integer(description = "Rekomendasi ketajaman 0 sampai 100"),
            "deblock" to Schema.integer(description = "Rekomendasi penghalusan blok/mosaik 0 sampai 100"),
            "denoise" to Schema.integer(description = "Rekomendasi pengurangan noise 0 sampai 100"),
            "contrast" to Schema.integer(description = "Rekomendasi kontras lokal 0 sampai 100"),
            "regions" to Schema.array(
                items = regionSchema,
                description = "Daftar area buram, mosaik, pikselasi, atau blok kompresi yang terdeteksi (maksimal 6 area paling signifikan)"
            )
        )
    )

    private val systemPrompt = content {
        text(
            """
            Anda adalah sistem analisis kualitas visual untuk studio restorasi video.
            Periksa frame video yang diberikan untuk mendeteksi area yang mengalami:
            1. Blur Gaussian / sensor buram halus (GAUSSIAN_BLUR)
            2. Mosaik atau pikselasi kotak-kotak (MOSAIC_PIXELATION)
            3. Blur gerak (MOTION_BLUR)
            4. Blok kompresi / area beresolusi rendah (COMPRESSION_BLOCK)

            Aturan penting:
            - Berikan koordinat bounding box ternormalisasi pada skala 0 hingga 1000 (left < right, top < bottom).
            - Jika keseluruhan gambar tajam atau tidak ada area sensor/blur yang mencolok, pilih hingga 1-2 area paling lembut (confidence lebih rendah) atau kembalikan array regions kosong dan jelaskan dalam summary.
            - Semua teks summary dan label WAJIB dalam bahasa Indonesia yang ringkas dan profesional.
            - Berikan rekomendasi nilai filter restorasi yang seimbang dan realistis.
            """.trimIndent()
        )
    }

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = detectionSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private fun createModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = buildConfig(level),
            systemInstruction = systemPrompt
        )

    private val primaryModel by lazy {
        // gemini-4-hydrogen requires ThinkingLevel.LOW (rejects MINIMAL with HTTP 400)
        createModel("gemini-4-hydrogen", ThinkingLevel.LOW)
    }

    private val fallbackModel by lazy {
        createModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient failure; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }

    suspend fun detectBlurRegions(frame: Bitmap): AiDetectionResult {
        val scaledFrame = downscaleForAnalysis(frame)
        val prompt = content {
            image(scaledFrame)
            text(
                "Analisis frame video ini dan deteksi semua area blur, mosaik/pikselasi, blur gerak, atau blok kompresi beserta parameter restorasi optimalnya."
            )
        }

        val jsonText = runWithFallback { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }

        if (jsonText.isBlank()) {
            throw IllegalStateException("Model AI mengembalikan respons kosong.")
        }

        val root = JSONObject(jsonText)
        val summary = root.optString("summary", "Pemindaian frame selesai.")
        val preset = RestorationPreset.fromName(root.optString("recommendedPreset", "ADAPTIVE"))
        val regionsArray = root.optJSONArray("regions")
        val regions = buildList {
            if (regionsArray != null) {
                for (i in 0 until regionsArray.length()) {
                    val obj = regionsArray.getJSONObject(i)
                    val left = obj.optInt("left", 150).coerceIn(0, 960)
                    val top = obj.optInt("top", 150).coerceIn(0, 960)
                    val right = obj.optInt("right", left + 250).coerceIn(left + 30, 1000)
                    val bottom = obj.optInt("bottom", top + 250).coerceIn(top + 30, 1000)
                    add(
                        DetectedRegion(
                            left = left,
                            top = top,
                            right = right,
                            bottom = bottom,
                            type = RegionType.fromApi(obj.optString("type", "GAUSSIAN_BLUR")),
                            confidence = obj.optInt("confidence", 75).coerceIn(0, 100),
                            label = obj.optString("label", "Area Buram").take(36),
                            severity = obj.optString("severity", "Sedang"),
                            enabled = true
                        )
                    )
                }
            }
        }

        val recommendedParams = RestorationParams(
            preset = preset,
            sharpness = root.optInt("sharpness", 68).coerceIn(0, 100),
            deblock = root.optInt("deblock", 58).coerceIn(0, 100),
            denoise = root.optInt("denoise", 48).coerceIn(0, 100),
            contrast = root.optInt("contrast", 42).coerceIn(0, 100),
            featherRadius = 32,
            applyFullFrame = regions.isEmpty()
        )

        return AiDetectionResult(
            summary = summary,
            regions = regions,
            recommendedParams = recommendedParams
        )
    }

    private fun downscaleForAnalysis(source: Bitmap): Bitmap {
        val maxSide = max(source.width, source.height)
        if (maxSide <= MAX_ANALYSIS_EDGE) return source
        val scale = MAX_ANALYSIS_EDGE.toFloat() / maxSide.toFloat()
        val w = (source.width * scale).roundToInt().coerceAtLeast(1)
        val h = (source.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, w, h, true)
    }
}
