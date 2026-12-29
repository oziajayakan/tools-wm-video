package com.example.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.example.model.DetectedRegion
import com.example.model.RestorationParams
import com.example.model.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object VideoRestorationEngine {

    private const val PREVIEW_MAX_EDGE = 960
    private const val EXPORT_MAX_EDGE = 720
    private const val EXPORT_FPS = 12
    private const val EXPORT_MAX_DURATION_MS = 12_000L

    suspend fun extractMetadata(context: Context, uri: Uri): VideoMetadata =
        withContext(Dispatchers.IO) {
            val displayName = queryDisplayName(context, uri) ?: "video_${System.currentTimeMillis()}.mp4"
            val fileSize = queryFileSize(context, uri)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                val rawWidth = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                val rawHeight = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                val rotation = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                val width = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
                val height = if (rotation == 90 || rotation == 270) rawWidth else rawHeight
                VideoMetadata(
                    uriString = uri.toString(),
                    displayName = displayName,
                    durationMs = durationMs,
                    width = width.coerceAtLeast(1),
                    height = height.coerceAtLeast(1),
                    fileSizeBytes = fileSize
                )
            } finally {
                runCatching { retriever.release() }
            }
        }

    suspend fun extractFrame(
        context: Context,
        uri: Uri,
        positionMs: Long,
        maxEdge: Int = PREVIEW_MAX_EDGE
    ): Bitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val timeUs = (positionMs.coerceAtLeast(0L)) * 1000L
            val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.frameAtTime
                ?: return@withContext null
            scaleDown(raw, maxEdge)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Real multi-pass optical restoration operating strictly inside enabled regions
     * (or full frame when [params.applyFullFrame] is enabled):
     * 1. Edge-aware smoothing / de-mosaic to soften pixelation blocks and compression ringing.
     * 2. Adaptive luminance unsharp mask (de-blur) to reinforce crisp edge contrast.
     * 3. Local S-curve micro-contrast lift with feathered alpha mask blending.
     */
    suspend fun restoreFrame(
        source: Bitmap,
        regions: List<DetectedRegion>,
        params: RestorationParams
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = source.width
        val h = source.height
        val total = w * h
        val srcPixels = IntArray(total)
        source.getPixels(srcPixels, 0, w, 0, 0, w, h)

        val activeRegions = regions.filter { it.enabled }
        val useFullFrame = params.applyFullFrame || activeRegions.isEmpty()
        if (!params.applyFullFrame && activeRegions.isEmpty()) {
            return@withContext source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val sharpStrength = (params.sharpness / 100f) * 2.15f
        val deblockStrength = (params.deblock / 100f) * 0.85f
        val denoiseThreshold = 8 + (params.denoise * 0.42f)
        val contrastAmount = (params.contrast / 100f) * 0.42f
        val featherPx = max(6f, (params.featherRadius / 100f) * min(w, h) * 0.12f)

        // Precompute RGB channels once for fast multi-pass access
        val rSrc = FloatArray(total)
        val gSrc = FloatArray(total)
        val bSrc = FloatArray(total)
        val luma = FloatArray(total)
        for (i in 0 until total) {
            val px = srcPixels[i]
            val r = ((px ushr 16) and 0xFF).toFloat()
            val g = ((px ushr 8) and 0xFF).toFloat()
            val b = (px and 0xFF).toFloat()
            rSrc[i] = r
            gSrc[i] = g
            bSrc[i] = b
            luma[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }

        // Convert normalized regions to pixel bounds
        val pixelBoxes = if (useFullFrame) {
            listOf(IntArray(4) { i -> if (i < 2) 0 else if (i == 2) w - 1 else h - 1 })
        } else {
            activeRegions.map { reg ->
                val l = ((reg.left / 1000f) * w).roundToInt().coerceIn(0, w - 1)
                val t = ((reg.top / 1000f) * h).roundToInt().coerceIn(0, h - 1)
                val r = ((reg.right / 1000f) * w).roundToInt().coerceIn(l + 1, w - 1)
                val b = ((reg.bottom / 1000f) * h).roundToInt().coerceIn(t + 1, h - 1)
                intArrayOf(l, t, r, b)
            }
        }

        val outPixels = srcPixels.clone()

        // Determine bounding union for fast pixel scanning
        val scanLeft = if (useFullFrame) 1 else (pixelBoxes.minOf { it[0] } - 1).coerceAtLeast(1)
        val scanTop = if (useFullFrame) 1 else (pixelBoxes.minOf { it[1] } - 1).coerceAtLeast(1)
        val scanRight = if (useFullFrame) w - 2 else (pixelBoxes.maxOf { it[2] } + 1).coerceAtMost(w - 2)
        val scanBottom = if (useFullFrame) h - 2 else (pixelBoxes.maxOf { it[3] } + 1).coerceAtMost(h - 2)

        val smoothRadius = if (params.deblock >= 60) 2 else 1

        for (y in scanTop..scanBottom) {
            if (y % 64 == 0) currentCoroutineContext().ensureActive()
            val rowOffset = y * w
            for (x in scanLeft..scanRight) {
                val maskAlpha = if (useFullFrame) {
                    1f
                } else {
                    computeFeatheredMask(x, y, pixelBoxes, featherPx)
                }
                if (maskAlpha <= 0.005f) continue

                val idx = rowOffset + x
                val cR = rSrc[idx]
                val cG = gSrc[idx]
                val cB = bSrc[idx]
                val cY = luma[idx]

                // Pass 1: Edge-preserving de-mosaic / denoise blend
                var sumR = cR
                var sumG = cG
                var sumB = cB
                var sumW = 1f

                if (deblockStrength > 0.01f) {
                    val yStart = (y - smoothRadius).coerceAtLeast(0)
                    val yEnd = (y + smoothRadius).coerceAtMost(h - 1)
                    val xStart = (x - smoothRadius).coerceAtLeast(0)
                    val xEnd = (x + smoothRadius).coerceAtMost(w - 1)
                    var ny = yStart
                    while (ny <= yEnd) {
                        val nRow = ny * w
                        var nx = xStart
                        while (nx <= xEnd) {
                            if (nx != x || ny != y) {
                                val nIdx = nRow + nx
                                val diff = abs(luma[nIdx] - cY)
                                if (diff < denoiseThreshold * 1.8f) {
                                    val wRange = 1f - (diff / (denoiseThreshold * 1.8f))
                                    sumR += rSrc[nIdx] * wRange
                                    sumG += gSrc[nIdx] * wRange
                                    sumB += bSrc[nIdx] * wRange
                                    sumW += wRange
                                }
                            }
                            nx += smoothRadius
                        }
                        ny += smoothRadius
                    }
                }

                val smoothR = cR + ((sumR / sumW) - cR) * deblockStrength
                val smoothG = cG + ((sumG / sumW) - cG) * deblockStrength
                val smoothB = cB + ((sumB / sumW) - cB) * deblockStrength

                // Pass 2: Luminance unsharp mask (5-tap Laplacian high-pass detail)
                val lap = 0.25f * (luma[idx - 1] + luma[idx + 1] + luma[idx - w] + luma[idx + w])
                val detail = cY - lap
                // Suppress amplifying tiny sensor noise while emphasizing real edges
                val detailBoost = if (abs(detail) > 2.0f) detail * sharpStrength else 0f

                var pR = smoothR + detailBoost
                var pG = smoothG + detailBoost
                var pB = smoothB + detailBoost

                // Pass 3: Adaptive micro-contrast around mid-gray
                if (contrastAmount > 0.01f) {
                    val factor = 1f + contrastAmount
                    pR = (pR - 128f) * factor + 128f
                    pG = (pG - 128f) * factor + 128f
                    pB = (pB - 128f) * factor + 128f
                }

                // Composite with feathered mask
                val outR = (cR + (pR - cR) * maskAlpha).roundToInt().coerceIn(0, 255)
                val outG = (cG + (pG - cG) * maskAlpha).roundToInt().coerceIn(0, 255)
                val outB = (cB + (pB - cB) * maskAlpha).roundToInt().coerceIn(0, 255)
                val alpha = srcPixels[idx] ushr 24
                outPixels[idx] = (alpha shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }

        Bitmap.createBitmap(outPixels, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Computes real Laplacian variance edge sharpness metric (higher = crisper edges).
     */
    suspend fun computeSharpnessScore(
        bitmap: Bitmap,
        regions: List<DetectedRegion>,
        applyFullFrame: Boolean
    ): Float = withContext(Dispatchers.Default) {
        val w = bitmap.width
        val h = bitmap.height
        val active = regions.filter { it.enabled }
        val left: Int
        val top: Int
        val right: Int
        val bottom: Int
        if (applyFullFrame || active.isEmpty()) {
            left = 1; top = 1; right = w - 2; bottom = h - 2
        } else {
            left = (active.minOf { it.left } / 1000f * w).roundToInt().coerceIn(1, w - 2)
            top = (active.minOf { it.top } / 1000f * h).roundToInt().coerceIn(1, h - 2)
            right = (active.maxOf { it.right } / 1000f * w).roundToInt().coerceIn(left + 1, w - 2)
            bottom = (active.maxOf { it.bottom } / 1000f * h).roundToInt().coerceIn(top + 1, h - 2)
        }

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        val step = max(1, min(right - left, bottom - top) / 90)
        var y = top
        while (y < bottom) {
            val row = y * w
            var x = left
            while (x < right) {
                val c = lumaOf(pixels[row + x])
                val l = lumaOf(pixels[row + x - 1])
                val r = lumaOf(pixels[row + x + 1])
                val u = lumaOf(pixels[row - w + x])
                val d = lumaOf(pixels[row + w + x])
                val lap = (4f * c) - l - r - u - d
                sum += lap
                sumSq += lap * lap
                count++
                x += step
            }
            y += step
        }
        if (count == 0) return@withContext 0f
        val mean = sum / count
        val variance = (sumSq / count) - (mean * mean)
        sqrt(variance.coerceAtLeast(0.0)).toFloat()
    }

    suspend fun exportPngToGallery(
        context: Context,
        bitmap: Bitmap,
        baseName: String
    ): Pair<Uri, String> = withContext(Dispatchers.IO) {
        val cleanName = sanitizeName(baseName)
        val displayName = "${cleanName}_jernih.png"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/JernihStudio")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Tidak dapat membuat file PNG di galeri.")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IllegalStateException("Gagal menulis data gambar PNG.")
                }
            } ?: throw IllegalStateException("Stream output galeri tidak tersedia.")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri to displayName
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /**
     * Encodes a restored MP4 clip using MediaCodec (H.264/AVC) + MediaMuxer
     * and publishes it into MediaStore.Video.Media with zero storage permissions.
     */
    suspend fun exportRestoredVideoToGallery(
        context: Context,
        sourceUri: Uri,
        metadata: VideoMetadata,
        regions: List<DetectedRegion>,
        params: RestorationParams,
        baseName: String,
        onProgress: (Float, String) -> Unit
    ): Pair<Uri, String> = withContext(Dispatchers.IO) {
        val tempFile = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")
        val retriever = MediaMetadataRetriever()
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            onProgress(0.05f, "Menyiapkan encoder video…")
            retriever.setDataSource(context, sourceUri)
            val clipDurationMs = metadata.durationMs.coerceIn(1_000L, EXPORT_MAX_DURATION_MS)
            val totalFrames = ((clipDurationMs / 1000f) * EXPORT_FPS).roundToInt().coerceIn(8, 144)

            val firstRaw = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: throw IllegalStateException("Tidak dapat membaca frame awal dari video.")
            val scaledFirst = scaleDown(firstRaw, EXPORT_MAX_EDGE)
            // H.264 requires even dimensions
            val encWidth = (scaledFirst.width / 2) * 2
            val encHeight = (scaledFirst.height / 2) * 2

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encWidth, encHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, max(1_800_000, encWidth * encHeight * 4))
                setInteger(MediaFormat.KEY_FRAME_RATE, EXPORT_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            val bufferInfo = MediaCodec.BufferInfo()
            val frameDurationUs = 1_000_000L / EXPORT_FPS

            for (frameIdx in 0 until totalFrames) {
                currentCoroutineContext().ensureActive()
                val progress = 0.08f + (frameIdx.toFloat() / totalFrames.toFloat()) * 0.80f
                onProgress(progress, "Memproses frame ${frameIdx + 1} / $totalFrames")

                val timeUs = (frameIdx.toFloat() / totalFrames.toFloat() * clipDurationMs * 1000f).toLong()
                val rawFrame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: scaledFirst
                val prepared = Bitmap.createScaledBitmap(rawFrame, encWidth, encHeight, true)
                val restored = restoreFrame(prepared, regions, params)

                val inputIndex = encoder.dequeueInputBuffer(15_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inputIndex)
                    if (inputBuffer != null) {
                        inputBuffer.clear()
                        val yuvBytes = bitmapToNV12(restored, encWidth, encHeight)
                        val copyLen = min(yuvBytes.size, inputBuffer.remaining())
                        inputBuffer.put(yuvBytes, 0, copyLen)
                        val ptsUs = frameIdx * frameDurationUs
                        encoder.queueInputBuffer(inputIndex, 0, copyLen, ptsUs, 0)
                    }
                }
                trackIndex = drainEncoder(encoder, muxer, bufferInfo, trackIndex, endOfStream = false) {
                    muxerStarted = true
                }
            }

            // Signal end of stream
            val eosIndex = encoder.dequeueInputBuffer(15_000L)
            if (eosIndex >= 0) {
                encoder.queueInputBuffer(
                    eosIndex, 0, 0, totalFrames * frameDurationUs,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainEncoder(encoder, muxer, bufferInfo, trackIndex, endOfStream = true) {
                muxerStarted = true
            }

            onProgress(0.92f, "Menyimpan klip ke galeri…")
            encoder.stop()
            encoder.release()
            encoder = null
            if (muxerStarted) {
                muxer.stop()
            }
            muxer.release()
            muxer = null

            val cleanName = sanitizeName(baseName)
            val displayName = "${cleanName}_jernih.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/JernihStudio")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val outputUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Tidak dapat menyimpan video ke galeri.")

            FileInputStream(tempFile).use { input ->
                resolver.openOutputStream(outputUri)?.use { output ->
                    input.copyTo(output)
                } ?: throw IllegalStateException("Gagal membuka stream galeri video.")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(outputUri, values, null, null)
            }

            onProgress(1f, "Ekspor selesai")
            outputUri to displayName
        } finally {
            runCatching { retriever.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { tempFile.delete() }
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        currentTrackIndex: Int,
        endOfStream: Boolean,
        onStarted: () -> Unit
    ): Int {
        var trackIdx = currentTrackIndex
        var attempts = 0
        while (attempts < 40) {
            val status = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 20_000L else 5_000L)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    attempts++
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (trackIdx < 0) {
                        trackIdx = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        onStarted()
                    }
                }
                status >= 0 -> {
                    val encodedData: ByteBuffer? = encoder.getOutputBuffer(status)
                    if (encodedData != null && bufferInfo.size > 0 && trackIdx >= 0) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIdx, encodedData, bufferInfo)
                        }
                    }
                    encoder.releaseOutputBuffer(status, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
        return trackIdx
    }

    private fun bitmapToNV12(bitmap: Bitmap, width: Int, height: Int): ByteArray {
        val argb = IntArray(width * height)
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        val ySize = width * height
        val yuv = ByteArray(ySize + (ySize / 2))
        var yIndex = 0
        var uvIndex = ySize
        for (j in 0 until height) {
            for (i in 0 until width) {
                val color = argb[j * width + i]
                val r = (color ushr 16) and 0xFF
                val g = (color ushr 8) and 0xFF
                val b = color and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yuv[yIndex++] = y.coerceIn(0, 255).toByte()
                if (j % 2 == 0 && i % 2 == 0 && uvIndex + 1 < yuv.size) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    yuv[uvIndex++] = u.coerceIn(0, 255).toByte()
                    yuv[uvIndex++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
        return yuv
    }

    private fun computeFeatheredMask(
        x: Int,
        y: Int,
        boxes: List<IntArray>,
        featherPx: Float
    ): Float {
        var best = 0f
        for (box in boxes) {
            val l = box[0]; val t = box[1]; val r = box[2]; val b = box[3]
            if (x < l || x > r || y < t || y > b) continue
            val dx = min(x - l, r - x).toFloat()
            val dy = min(y - t, b - y).toFloat()
            val dEdge = min(dx, dy)
            val m = (dEdge / featherPx).coerceIn(0f, 1f)
            if (m > best) best = m
        }
        return best
    }

    private fun lumaOf(pixel: Int): Float {
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    private fun scaleDown(source: Bitmap, maxEdge: Int): Bitmap {
        val maxSide = max(source.width, source.height)
        if (maxSide <= maxEdge) return source
        val scale = maxEdge.toFloat() / maxSide.toFloat()
        val w = (source.width * scale).roundToInt().coerceAtLeast(2)
        val h = (source.height * scale).roundToInt().coerceAtLeast(2)
        return Bitmap.createScaledBitmap(source, w, h, true)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()

    private fun queryFileSize(context: Context, uri: Uri): Long =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else 0L
                } ?: 0L
        }.getOrDefault(0L)

    private fun sanitizeName(name: String): String =
        name.substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9_-]+"), "_")
            .trim('_')
            .take(32)
            .ifBlank { "video" }
}
