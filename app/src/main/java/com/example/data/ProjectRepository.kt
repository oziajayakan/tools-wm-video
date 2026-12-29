package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.data.local.RestorationProjectDao
import com.example.data.local.RestorationProjectEntity
import com.example.model.DetectedRegion
import com.example.model.RegionJsonCodec
import com.example.model.RestorationParams
import com.example.model.SharpnessMetrics
import com.example.model.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class ProjectRepository(
    private val context: Context,
    private val dao: RestorationProjectDao
) {
    private val snapshotsDir: File
        get() = File(context.filesDir, "snapshots").apply { if (!exists()) mkdirs() }

    val allProjects: Flow<List<RestorationProjectEntity>> = dao.observeAll()

    suspend fun getProjectById(id: Long): RestorationProjectEntity? =
        withContext(Dispatchers.IO) { dao.getById(id) }

    suspend fun saveProject(
        existingId: Long?,
        title: String,
        metadata: VideoMetadata,
        framePositionMs: Long,
        regions: List<DetectedRegion>,
        params: RestorationParams,
        aiSummary: String,
        beforeBitmap: Bitmap,
        afterBitmap: Bitmap,
        metrics: SharpnessMetrics,
        existingBeforePath: String? = null,
        existingAfterPath: String? = null,
        exportedUri: String? = null,
        exportedIsVideo: Boolean = false
    ): Long = withContext(Dispatchers.IO) {
        val beforePath = if (!existingBeforePath.isNullOrBlank()) {
            existingBeforePath
        } else {
            File(snapshotsDir, "before_${UUID.randomUUID()}.png").absolutePath
        }
        val afterPath = if (!existingAfterPath.isNullOrBlank()) {
            existingAfterPath
        } else {
            File(snapshotsDir, "after_${UUID.randomUUID()}.png").absolutePath
        }

        writeBitmapPng(beforeBitmap, beforePath)
        writeBitmapPng(afterBitmap, afterPath)

        val now = System.currentTimeMillis()
        val entity = RestorationProjectEntity(
            id = existingId ?: 0L,
            title = title.ifBlank { "Proyek Video" },
            sourceUri = metadata.uriString,
            durationMs = metadata.durationMs,
            width = metadata.width,
            height = metadata.height,
            fileSizeBytes = metadata.fileSizeBytes,
            framePositionMs = framePositionMs,
            regionsJson = RegionJsonCodec.encode(regions),
            presetName = params.preset.name,
            sharpness = params.sharpness,
            deblock = params.deblock,
            denoise = params.denoise,
            contrast = params.contrast,
            featherRadius = params.featherRadius,
            applyFullFrame = params.applyFullFrame,
            aiSummary = aiSummary,
            beforeSnapshotPath = beforePath,
            afterSnapshotPath = afterPath,
            sharpnessBefore = metrics.beforeScore,
            sharpnessAfter = metrics.afterScore,
            exportedUri = exportedUri,
            exportedIsVideo = exportedIsVideo,
            createdAt = existingId?.let { dao.getById(it)?.createdAt } ?: now,
            updatedAt = now
        )
        if (existingId != null && existingId > 0L) {
            dao.update(entity)
            existingId
        } else {
            dao.insert(entity)
        }
    }

    suspend fun markExported(projectId: Long, uriString: String, isVideo: Boolean) =
        withContext(Dispatchers.IO) {
            dao.markExported(projectId, uriString, isVideo)
        }

    suspend fun deleteProject(project: RestorationProjectEntity) =
        withContext(Dispatchers.IO) {
            dao.deleteById(project.id)
            runCatching { File(project.beforeSnapshotPath).delete() }
            runCatching { File(project.afterSnapshotPath).delete() }
        }

    suspend fun loadBitmap(path: String): Bitmap? = withContext(Dispatchers.IO) {
        if (path.isBlank()) return@withContext null
        val file = File(path)
        if (!file.exists()) return@withContext null
        BitmapFactory.decodeFile(file.absolutePath)
    }

    private fun writeBitmapPng(bitmap: Bitmap, path: String) {
        val target = File(path)
        target.parentFile?.mkdirs()
        FileOutputStream(target).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
        }
    }
}
