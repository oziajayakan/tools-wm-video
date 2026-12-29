package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.BlurDetectionService
import com.example.data.ProjectRepository
import com.example.data.local.AppDatabase
import com.example.data.local.RestorationProjectEntity
import com.example.media.VideoRestorationEngine
import com.example.model.AiDetectionState
import com.example.model.BatchItemStatus
import com.example.model.BatchProgressState
import com.example.model.BatchVideoItem
import com.example.model.DetectedRegion
import com.example.model.ExportState
import com.example.model.RegionJsonCodec
import com.example.model.RegionType
import com.example.model.RestorationParams
import com.example.model.RestorationPreset
import com.example.model.SharpnessMetrics
import com.example.model.VideoMetadata
import com.example.model.ViewportMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

private const val TAG = "StudioViewModel"

data class StudioUiState(
    val batchQueue: List<BatchVideoItem> = emptyList(),
    val activeItemId: String? = null,
    val activeBeforeBitmap: Bitmap? = null,
    val activeAfterBitmap: Bitmap? = null,
    val isLoadingVideo: Boolean = false,
    val isRenderingFilter: Boolean = false,
    val viewportMode: ViewportMode = ViewportMode.SPLIT,
    val splitFraction: Float = 0.5f,
    val selectedRegionId: String? = null,
    val aiState: AiDetectionState = AiDetectionState.Idle,
    val exportState: ExportState = ExportState.Idle,
    val batchProgress: BatchProgressState = BatchProgressState(),
    val historySearchQuery: String = "",
    val historyExportedOnly: Boolean = false,
    val snackMessage: String? = null,
    val showDisclaimerDialog: Boolean = false,
    val showExportSheet: Boolean = false,
    val pendingDeleteProject: RestorationProjectEntity? = null
) {
    val activeItem: BatchVideoItem?
        get() = batchQueue.firstOrNull { it.id == activeItemId } ?: batchQueue.firstOrNull()

    val hasActiveVideo: Boolean
        get() = activeItem != null && activeBeforeBitmap != null

    val activeMetrics: SharpnessMetrics
        get() {
            val item = activeItem ?: return SharpnessMetrics()
            return SharpnessMetrics(
                beforeScore = item.sharpnessBefore,
                afterScore = item.sharpnessAfter,
                activeRegionCount = item.regions.count { it.enabled }
            )
        }
}

class StudioViewModel(application: Application) : AndroidViewModel(application) {

    private val database = AppDatabase.getInstance(application)
    private val repository = ProjectRepository(application, database.projectDao())
    private val blurDetectionService = BlurDetectionService()

    private val frameCache = mutableMapOf<String, Pair<Bitmap, Bitmap?>>()

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    val savedProjects: StateFlow<List<RestorationProjectEntity>> = repository.allProjects
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList()
        )

    private var renderJob: Job? = null
    private var scrubJob: Job? = null
    private var batchJob: Job? = null

    fun onVideosSelected(uris: List<Uri>, append: Boolean = true) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingVideo = true, aiState = AiDetectionState.Idle) }
            try {
                val context = getApplication<Application>()
                val existingUris = if (append) {
                    _uiState.value.batchQueue.map { it.metadata.uriString }.toSet()
                } else emptySet()

                val newItems = mutableListOf<BatchVideoItem>()
                for (uri in uris) {
                    if (uri.toString() in existingUris) continue
                    // Persist read permission if available for reopening later
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    val meta = VideoRestorationEngine.extractMetadata(context, uri)
                    val initialPos = (meta.durationMs / 4L).coerceAtLeast(0L)
                    val frame = VideoRestorationEngine.extractFrame(context, uri, initialPos)
                    val item = BatchVideoItem(
                        metadata = meta,
                        framePositionMs = initialPos,
                        status = BatchItemStatus.QUEUED
                    )
                    if (frame != null) {
                        frameCache[item.id] = frame to frame
                    }
                    newItems.add(item)
                }

                if (newItems.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            isLoadingVideo = false,
                            snackMessage = "Video yang dipilih sudah ada di antrean."
                        )
                    }
                    return@launch
                }

                val updatedQueue = if (append) {
                    _uiState.value.batchQueue + newItems
                } else {
                    if (!append) frameCache.clear()
                    newItems
                }
                val targetItem = if (append && _uiState.value.activeItemId != null) {
                    _uiState.value.activeItem ?: newItems.first()
                } else {
                    newItems.first()
                }

                _uiState.update {
                    it.copy(
                        batchQueue = updatedQueue,
                        activeItemId = targetItem.id,
                        isLoadingVideo = false,
                        snackMessage = if (newItems.size > 1) {
                            "${newItems.size} video ditambahkan ke antrean."
                        } else {
                            "Video siap dipindai: ${newItems.first().metadata.displayName}"
                        }
                    )
                }
                activateItem(targetItem.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load selected videos", e)
                _uiState.update {
                    it.copy(
                        isLoadingVideo = false,
                        snackMessage = "Gagal memuat video: ${e.localizedMessage ?: "Format tidak didukung"}"
                    )
                }
            }
        }
    }

    fun activateItem(itemId: String) {
        val item = _uiState.value.batchQueue.firstOrNull { it.id == itemId } ?: return
        renderJob?.cancel()
        scrubJob?.cancel()

        viewModelScope.launch {
            val cached = frameCache[item.id]
            val beforeBitmap = cached?.first
                ?: item.beforeSnapshotPath?.let { repository.loadBitmap(it) }
                ?: runCatching {
                    VideoRestorationEngine.extractFrame(
                        getApplication(),
                        Uri.parse(item.metadata.uriString),
                        item.framePositionMs
                    )
                }.getOrNull()

            if (beforeBitmap == null) {
                _uiState.update {
                    it.copy(
                        activeItemId = item.id,
                        activeBeforeBitmap = null,
                        activeAfterBitmap = null,
                        snackMessage = "Tidak dapat mengekstrak frame dari video ini."
                    )
                }
                return@launch
            }

            val cachedAfter = cached?.second
                ?: item.afterSnapshotPath?.let { repository.loadBitmap(it) }
                ?: beforeBitmap
            frameCache[item.id] = beforeBitmap to cachedAfter

            val newAiState = when {
                item.status == BatchItemStatus.ERROR && !item.errorMessage.isNullOrBlank() ->
                    AiDetectionState.Error(item.errorMessage)
                item.aiSummary.isNotBlank() ->
                    AiDetectionState.Success(item.aiSummary, item.regions.size)
                else -> AiDetectionState.Idle
            }

            _uiState.update {
                it.copy(
                    activeItemId = item.id,
                    activeBeforeBitmap = beforeBitmap,
                    activeAfterBitmap = cachedAfter,
                    selectedRegionId = item.regions.firstOrNull()?.id,
                    aiState = newAiState
                )
            }
            recomputeActiveFilter(beforeBitmap, item)
        }
    }

    fun removeQueueItem(itemId: String) {
        val currentQueue = _uiState.value.batchQueue
        val wasActive = _uiState.value.activeItemId == itemId
        val remaining = currentQueue.filterNot { it.id == itemId }
        frameCache.remove(itemId)
        val nextActiveId = if (wasActive) {
            remaining.firstOrNull()?.id
        } else {
            _uiState.value.activeItemId
        }
        _uiState.update {
            it.copy(
                batchQueue = remaining,
                activeItemId = nextActiveId,
                activeBeforeBitmap = if (nextActiveId == null) null else it.activeBeforeBitmap,
                activeAfterBitmap = if (nextActiveId == null) null else it.activeAfterBitmap,
                aiState = if (nextActiveId == null) AiDetectionState.Idle else it.aiState
            )
        }
        if (wasActive && nextActiveId != null) {
            activateItem(nextActiveId)
        }
    }

    fun onScrubPosition(newPositionMs: Long) {
        val item = _uiState.value.activeItem ?: return
        val clamped = newPositionMs.coerceIn(0L, item.metadata.durationMs.coerceAtLeast(0L))
        updateQueueItem(item.id) { it.copy(framePositionMs = clamped) }

        scrubJob?.cancel()
        scrubJob = viewModelScope.launch {
            delay(180L)
            val context = getApplication<Application>()
            val frame = runCatching {
                VideoRestorationEngine.extractFrame(
                    context,
                    Uri.parse(item.metadata.uriString),
                    clamped
                )
            }.getOrNull() ?: return@launch

            val updatedItem = _uiState.value.batchQueue.firstOrNull { it.id == item.id } ?: return@launch
            frameCache[item.id] = frame to frame
            _uiState.update {
                it.copy(activeBeforeBitmap = frame)
            }
            recomputeActiveFilter(frame, updatedItem)
        }
    }

    fun runAiDetectionForActive() {
        val item = _uiState.value.activeItem ?: return
        val frame = _uiState.value.activeBeforeBitmap ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(aiState = AiDetectionState.Analyzing) }
            updateQueueItem(item.id) { it.copy(status = BatchItemStatus.ANALYZING, errorMessage = null) }
            try {
                val result = blurDetectionService.detectBlurRegions(frame)
                val updated = item.copy(
                    status = BatchItemStatus.READY,
                    regions = result.regions,
                    params = result.recommendedParams,
                    aiSummary = result.summary,
                    errorMessage = null
                )
                updateQueueItem(item.id) { updated }
                _uiState.update {
                    it.copy(
                        aiState = AiDetectionState.Success(result.summary, result.regions.size),
                        selectedRegionId = result.regions.firstOrNull()?.id,
                        viewportMode = if (result.regions.isNotEmpty()) ViewportMode.DETECT else ViewportMode.SPLIT,
                        snackMessage = if (result.regions.isNotEmpty()) {
                            "AI mendeteksi ${result.regions.size} area buram/pikselasi."
                        } else {
                            "Tidak ada sensor mencolok — mode peningkatan penuh siap."
                        }
                    )
                }
                recomputeActiveFilter(frame, updated)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI detection timed out", e)
                val msg = "Deteksi AI melebihi batas waktu. Periksa koneksi dan coba lagi."
                updateQueueItem(item.id) { it.copy(status = BatchItemStatus.ERROR, errorMessage = msg) }
                _uiState.update { it.copy(aiState = AiDetectionState.Error(msg)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI detection failed", e)
                val msg = e.localizedMessage ?: "Gagal menjalankan deteksi AI."
                updateQueueItem(item.id) { it.copy(status = BatchItemStatus.ERROR, errorMessage = msg) }
                _uiState.update { it.copy(aiState = AiDetectionState.Error(msg)) }
            }
        }
    }

    fun runBatchAiDetection() {
        val queue = _uiState.value.batchQueue
        if (queue.isEmpty() || _uiState.value.batchProgress.isRunning) return

        batchJob?.cancel()
        batchJob = viewModelScope.launch {
            val total = queue.size
            var succeeded = 0
            _uiState.update {
                it.copy(
                    batchProgress = BatchProgressState(
                        isRunning = true,
                        label = "Memindai AI 1 / $total",
                        completed = 0,
                        total = total
                    )
                )
            }
            val context = getApplication<Application>()

            for ((index, queuedItem) in queue.withIndex()) {
                val label = "Memindai ${index + 1}/$total: ${queuedItem.metadata.displayName.take(18)}"
                _uiState.update {
                    it.copy(
                        batchProgress = BatchProgressState(
                            isRunning = true,
                            label = label,
                            completed = index,
                            total = total
                        )
                    )
                }
                updateQueueItem(queuedItem.id) {
                    it.copy(status = BatchItemStatus.ANALYZING, errorMessage = null)
                }

                try {
                    val before = frameCache[queuedItem.id]?.first
                        ?: VideoRestorationEngine.extractFrame(
                            context,
                            Uri.parse(queuedItem.metadata.uriString),
                            queuedItem.framePositionMs
                        )
                        ?: throw IllegalStateException("Frame video tidak dapat dibaca.")

                    val result = blurDetectionService.detectBlurRegions(before)
                    val after = VideoRestorationEngine.restoreFrame(before, result.regions, result.recommendedParams)
                    val beforeScore = VideoRestorationEngine.computeSharpnessScore(
                        before, result.regions, result.recommendedParams.applyFullFrame
                    )
                    val afterScore = VideoRestorationEngine.computeSharpnessScore(
                        after, result.regions, result.recommendedParams.applyFullFrame
                    )

                    frameCache[queuedItem.id] = before to after
                    updateQueueItem(queuedItem.id) {
                        it.copy(
                            status = BatchItemStatus.READY,
                            regions = result.regions,
                            params = result.recommendedParams,
                            aiSummary = result.summary,
                            sharpnessBefore = beforeScore,
                            sharpnessAfter = afterScore,
                            errorMessage = null
                        )
                    }
                    if (_uiState.value.activeItemId == queuedItem.id) {
                        _uiState.update {
                            it.copy(
                                activeBeforeBitmap = before,
                                activeAfterBitmap = after,
                                selectedRegionId = result.regions.firstOrNull()?.id,
                                aiState = AiDetectionState.Success(result.summary, result.regions.size)
                            )
                        }
                    }
                    succeeded++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Batch AI detection failed for ${queuedItem.metadata.displayName}", e)
                    val msg = e.localizedMessage ?: "Gagal memindai video"
                    updateQueueItem(queuedItem.id) {
                        it.copy(status = BatchItemStatus.ERROR, errorMessage = msg)
                    }
                    if (_uiState.value.activeItemId == queuedItem.id) {
                        _uiState.update { it.copy(aiState = AiDetectionState.Error(msg)) }
                    }
                }
            }

            _uiState.update {
                it.copy(
                    batchProgress = BatchProgressState(isRunning = false, completed = total, total = total),
                    snackMessage = "Pemindaian batch selesai: $succeeded dari $total video berhasil."
                )
            }
        }
    }

    fun selectPreset(preset: RestorationPreset) {
        val item = _uiState.value.activeItem ?: return
        val newParams = preset.defaultParams().copy(applyFullFrame = item.params.applyFullFrame)
        val updated = item.copy(params = newParams)
        updateQueueItem(item.id) { updated }
        _uiState.value.activeBeforeBitmap?.let { recomputeActiveFilter(it, updated) }
    }

    fun updateParams(transform: (RestorationParams) -> RestorationParams) {
        val item = _uiState.value.activeItem ?: return
        val updatedParams = transform(item.params).copy(preset = RestorationPreset.CUSTOM)
        val updated = item.copy(params = updatedParams)
        updateQueueItem(item.id) { updated }
        _uiState.value.activeBeforeBitmap?.let { recomputeActiveFilter(it, updated) }
    }

    fun toggleApplyFullFrame(enabled: Boolean) {
        val item = _uiState.value.activeItem ?: return
        val updated = item.copy(params = item.params.copy(applyFullFrame = enabled))
        updateQueueItem(item.id) { updated }
        _uiState.value.activeBeforeBitmap?.let { recomputeActiveFilter(it, updated) }
    }

    fun addManualRegion() {
        val item = _uiState.value.activeItem ?: return
        val count = item.regions.size + 1
        val offset = ((count - 1) * 45) % 240
        val newRegion = DetectedRegion(
            id = UUID.randomUUID().toString(),
            left = (220 + offset).coerceAtMost(600),
            top = (240 + offset).coerceAtMost(600),
            right = (640 + offset).coerceAtMost(940),
            bottom = (640 + offset).coerceAtMost(940),
            type = RegionType.MOSAIC_PIXELATION,
            confidence = 100,
            label = "Area Manual $count",
            severity = "Sedang",
            enabled = true
        )
        val updated = item.copy(
            regions = item.regions + newRegion,
            params = item.params.copy(applyFullFrame = false),
            status = if (item.status == BatchItemStatus.QUEUED) BatchItemStatus.READY else item.status
        )
        updateQueueItem(item.id) { updated }
        _uiState.update {
            it.copy(
                selectedRegionId = newRegion.id,
                viewportMode = ViewportMode.DETECT
            )
        }
        _uiState.value.activeBeforeBitmap?.let { recomputeActiveFilter(it, updated) }
    }

    fun toggleRegionEnabled(regionId: String) {
        val item = _uiState.value.activeItem ?: return
        val updatedRegions = item.regions.map {
            if (it.id == regionId) it.copy(enabled = !it.enabled) else it
        }
        val updated = item.copy(regions = updatedRegions)
        updateQueueItem(item.id) { updated }
        _uiState.value.activeBeforeBitmap?.let { recomputeActiveFilter(it, updated) }
    }

    fun deleteRegion(regionId: String) {
        val item = _uiState.value.activeItem ?: return
        val updatedRegions = item.regions.filterNot { it.id == regionId }
        val updated = item.copy(regions = updatedRegions)
        updateQueueItem(item.id) { updated }
        if (_uiState.value.selectedRegionId == regionId) {
            _uiState.update { it.copy(selectedRegionId = updatedRegions.firstOrNull()?.id) }
        }
        _uiState.value.activeBeforeBitmap?.let { recomputeActiveFilter(it, updated) }
    }

    fun selectRegion(regionId: String?) {
        _uiState.update { it.copy(selectedRegionId = regionId) }
    }

    fun moveActiveRegion(deltaXNorm: Float, deltaYNorm: Float) {
        val item = _uiState.value.activeItem ?: return
        val targetId = _uiState.value.selectedRegionId ?: return
        val updatedRegions = item.regions.map { reg ->
            if (reg.id != targetId) return@map reg
            val w = reg.right - reg.left
            val h = reg.bottom - reg.top
            val newLeft = (reg.left + (deltaXNorm * 1000f).toInt()).coerceIn(0, 1000 - w)
            val newTop = (reg.top + (deltaYNorm * 1000f).toInt()).coerceIn(0, 1000 - h)
            reg.copy(left = newLeft, top = newTop, right = newLeft + w, bottom = newTop + h)
        }
        val updated = item.copy(regions = updatedRegions)
        updateQueueItem(item.id) { updated }
        _uiState.value.activeBeforeBitmap?.let { recomputeActiveFilter(it, updated) }
    }

    fun setViewportMode(mode: ViewportMode) {
        _uiState.update { it.copy(viewportMode = mode) }
    }

    fun setSplitFraction(fraction: Float) {
        _uiState.update { it.copy(splitFraction = fraction.coerceIn(0.05f, 0.95f)) }
    }

    private fun recomputeActiveFilter(before: Bitmap, item: BatchVideoItem) {
        renderJob?.cancel()
        renderJob = viewModelScope.launch {
            _uiState.update { it.copy(isRenderingFilter = true) }
            try {
                val restored = VideoRestorationEngine.restoreFrame(before, item.regions, item.params)
                val beforeScore = VideoRestorationEngine.computeSharpnessScore(
                    before, item.regions, item.params.applyFullFrame
                )
                val afterScore = VideoRestorationEngine.computeSharpnessScore(
                    restored, item.regions, item.params.applyFullFrame
                )
                frameCache[item.id] = before to restored
                updateQueueItem(item.id) {
                    it.copy(sharpnessBefore = beforeScore, sharpnessAfter = afterScore)
                }
                _uiState.update {
                    if (it.activeItemId == item.id) {
                        it.copy(activeAfterBitmap = restored, isRenderingFilter = false)
                    } else {
                        it.copy(isRenderingFilter = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Frame restoration failed", e)
                _uiState.update { it.copy(isRenderingFilter = false) }
            }
        }
    }

    fun saveActiveProject() {
        val item = _uiState.value.activeItem ?: return
        val before = _uiState.value.activeBeforeBitmap ?: return
        val after = _uiState.value.activeAfterBitmap ?: before
        viewModelScope.launch {
            try {
                val id = repository.saveProject(
                    existingId = item.savedProjectId,
                    title = item.metadata.displayName.substringBeforeLast('.'),
                    metadata = item.metadata,
                    framePositionMs = item.framePositionMs,
                    regions = item.regions,
                    params = item.params,
                    aiSummary = item.aiSummary,
                    beforeBitmap = before,
                    afterBitmap = after,
                    metrics = SharpnessMetrics(item.sharpnessBefore, item.sharpnessAfter, item.regions.count { it.enabled }),
                    existingBeforePath = item.beforeSnapshotPath,
                    existingAfterPath = item.afterSnapshotPath,
                    exportedUri = item.exportedUri,
                    exportedIsVideo = item.exportedIsVideo
                )
                val savedEntity = repository.getProjectById(id)
                updateQueueItem(item.id) {
                    it.copy(
                        savedProjectId = id,
                        status = if (it.status == BatchItemStatus.EXPORTED) it.status else BatchItemStatus.SAVED,
                        beforeSnapshotPath = savedEntity?.beforeSnapshotPath ?: it.beforeSnapshotPath,
                        afterSnapshotPath = savedEntity?.afterSnapshotPath ?: it.afterSnapshotPath
                    )
                }
                _uiState.update { it.copy(snackMessage = "Proyek disimpan ke Riwayat lokal.") }
            } catch (e: Exception) {
                Log.e(TAG, "Save project failed", e)
                _uiState.update {
                    it.copy(snackMessage = "Gagal menyimpan proyek: ${e.localizedMessage}")
                }
            }
        }
    }

    fun saveAllProjects() {
        val queue = _uiState.value.batchQueue
        if (queue.isEmpty() || _uiState.value.batchProgress.isRunning) return
        batchJob?.cancel()
        batchJob = viewModelScope.launch {
            val total = queue.size
            val context = getApplication<Application>()
            var savedCount = 0
            for ((index, item) in queue.withIndex()) {
                _uiState.update {
                    it.copy(
                        batchProgress = BatchProgressState(
                            isRunning = true,
                            label = "Menyimpan ${index + 1}/$total…",
                            completed = index,
                            total = total
                        )
                    )
                }
                try {
                    val cached = frameCache[item.id]
                    val before = cached?.first
                        ?: VideoRestorationEngine.extractFrame(
                            context,
                            Uri.parse(item.metadata.uriString),
                            item.framePositionMs
                        ) ?: continue
                    val after = cached?.second
                        ?: VideoRestorationEngine.restoreFrame(before, item.regions, item.params)
                    val bScore = VideoRestorationEngine.computeSharpnessScore(
                        before, item.regions, item.params.applyFullFrame
                    )
                    val aScore = VideoRestorationEngine.computeSharpnessScore(
                        after, item.regions, item.params.applyFullFrame
                    )
                    val id = repository.saveProject(
                        existingId = item.savedProjectId,
                        title = item.metadata.displayName.substringBeforeLast('.'),
                        metadata = item.metadata,
                        framePositionMs = item.framePositionMs,
                        regions = item.regions,
                        params = item.params,
                        aiSummary = item.aiSummary,
                        beforeBitmap = before,
                        afterBitmap = after,
                        metrics = SharpnessMetrics(bScore, aScore, item.regions.count { it.enabled }),
                        existingBeforePath = item.beforeSnapshotPath,
                        existingAfterPath = item.afterSnapshotPath,
                        exportedUri = item.exportedUri,
                        exportedIsVideo = item.exportedIsVideo
                    )
                    val savedEntity = repository.getProjectById(id)
                    updateQueueItem(item.id) {
                        it.copy(
                            savedProjectId = id,
                            sharpnessBefore = bScore,
                            sharpnessAfter = aScore,
                            status = if (it.status == BatchItemStatus.EXPORTED) it.status else BatchItemStatus.SAVED,
                            beforeSnapshotPath = savedEntity?.beforeSnapshotPath,
                            afterSnapshotPath = savedEntity?.afterSnapshotPath
                        )
                    }
                    savedCount++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Batch save failed for ${item.metadata.displayName}", e)
                }
            }
            _uiState.update {
                it.copy(
                    batchProgress = BatchProgressState(isRunning = false, completed = total, total = total),
                    snackMessage = "$savedCount dari $total proyek disimpan secara lokal."
                )
            }
        }
    }

    fun exportActivePng() {
        val item = _uiState.value.activeItem ?: return
        val after = _uiState.value.activeAfterBitmap ?: return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    showExportSheet = false,
                    exportState = ExportState.Processing(0.45f, "Menyimpan snapshot PNG ke galeri…")
                )
            }
            try {
                val (uri, displayName) = VideoRestorationEngine.exportPngToGallery(
                    getApplication(),
                    after,
                    item.metadata.displayName
                )
                item.savedProjectId?.let { repository.markExported(it, uri.toString(), isVideo = false) }
                updateQueueItem(item.id) {
                    it.copy(status = BatchItemStatus.EXPORTED, exportedUri = uri.toString(), exportedIsVideo = false)
                }
                _uiState.update {
                    it.copy(exportState = ExportState.Success(uri.toString(), displayName, isVideo = false))
                }
            } catch (e: Exception) {
                Log.e(TAG, "PNG export failed", e)
                _uiState.update {
                    it.copy(exportState = ExportState.Error(e.localizedMessage ?: "Gagal mengekspor PNG."))
                }
            }
        }
    }

    fun exportActiveVideoMp4() {
        val item = _uiState.value.activeItem ?: return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    showExportSheet = false,
                    exportState = ExportState.Processing(0.02f, "Memulai encoding klip MP4…")
                )
            }
            try {
                val (uri, displayName) = VideoRestorationEngine.exportRestoredVideoToGallery(
                    context = getApplication(),
                    sourceUri = Uri.parse(item.metadata.uriString),
                    metadata = item.metadata,
                    regions = item.regions,
                    params = item.params,
                    baseName = item.metadata.displayName
                ) { progress, label ->
                    _uiState.update {
                        it.copy(exportState = ExportState.Processing(progress, label))
                    }
                }
                item.savedProjectId?.let { repository.markExported(it, uri.toString(), isVideo = true) }
                updateQueueItem(item.id) {
                    it.copy(status = BatchItemStatus.EXPORTED, exportedUri = uri.toString(), exportedIsVideo = true)
                }
                _uiState.update {
                    it.copy(exportState = ExportState.Success(uri.toString(), displayName, isVideo = true))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "MP4 export failed", e)
                _uiState.update {
                    it.copy(exportState = ExportState.Error(e.localizedMessage ?: "Gagal mengekspor video MP4."))
                }
            }
        }
    }

    fun exportAllAsPng() {
        val queue = _uiState.value.batchQueue
        if (queue.isEmpty() || _uiState.value.batchProgress.isRunning) return
        batchJob?.cancel()
        batchJob = viewModelScope.launch {
            _uiState.update { it.copy(showExportSheet = false) }
            val total = queue.size
            val context = getApplication<Application>()
            var exported = 0
            for ((index, item) in queue.withIndex()) {
                _uiState.update {
                    it.copy(
                        batchProgress = BatchProgressState(
                            isRunning = true,
                            label = "Ekspor PNG ${index + 1}/$total…",
                            completed = index,
                            total = total
                        )
                    )
                }
                updateQueueItem(item.id) { it.copy(status = BatchItemStatus.EXPORTING) }
                try {
                    val cached = frameCache[item.id]
                    val before = cached?.first
                        ?: VideoRestorationEngine.extractFrame(
                            context, Uri.parse(item.metadata.uriString), item.framePositionMs
                        ) ?: throw IllegalStateException("Frame gagal dibaca")
                    val after = cached?.second
                        ?: VideoRestorationEngine.restoreFrame(before, item.regions, item.params)
                    val (uri, _) = VideoRestorationEngine.exportPngToGallery(context, after, item.metadata.displayName)
                    item.savedProjectId?.let { repository.markExported(it, uri.toString(), isVideo = false) }
                    updateQueueItem(item.id) {
                        it.copy(
                            status = BatchItemStatus.EXPORTED,
                            exportedUri = uri.toString(),
                            exportedIsVideo = false
                        )
                    }
                    exported++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Batch PNG export failed for ${item.metadata.displayName}", e)
                    updateQueueItem(item.id) {
                        it.copy(status = BatchItemStatus.ERROR, errorMessage = e.localizedMessage)
                    }
                }
            }
            _uiState.update {
                it.copy(
                    batchProgress = BatchProgressState(isRunning = false, completed = total, total = total),
                    snackMessage = "$exported dari $total frame PNG berhasil diekspor ke galeri."
                )
            }
        }
    }

    fun reopenProject(project: RestorationProjectEntity, onReady: () -> Unit) {
        viewModelScope.launch {
            val before = repository.loadBitmap(project.beforeSnapshotPath)
            val after = repository.loadBitmap(project.afterSnapshotPath)
            val regions = RegionJsonCodec.decode(project.regionsJson)
            val params = RestorationParams(
                preset = RestorationPreset.fromName(project.presetName),
                sharpness = project.sharpness,
                deblock = project.deblock,
                denoise = project.denoise,
                contrast = project.contrast,
                featherRadius = project.featherRadius,
                applyFullFrame = project.applyFullFrame
            )
            val meta = VideoMetadata(
                uriString = project.sourceUri,
                displayName = project.title,
                durationMs = project.durationMs,
                width = project.width,
                height = project.height,
                fileSizeBytes = project.fileSizeBytes
            )
            val existing = _uiState.value.batchQueue.firstOrNull { it.savedProjectId == project.id }
            val itemId = existing?.id ?: UUID.randomUUID().toString()
            val item = BatchVideoItem(
                id = itemId,
                metadata = meta,
                framePositionMs = project.framePositionMs,
                status = if (project.exportedUri != null) BatchItemStatus.EXPORTED else BatchItemStatus.SAVED,
                regions = regions,
                params = params,
                aiSummary = project.aiSummary,
                sharpnessBefore = project.sharpnessBefore,
                sharpnessAfter = project.sharpnessAfter,
                savedProjectId = project.id,
                exportedUri = project.exportedUri,
                exportedIsVideo = project.exportedIsVideo,
                beforeSnapshotPath = project.beforeSnapshotPath,
                afterSnapshotPath = project.afterSnapshotPath
            )
            if (before != null) {
                frameCache[itemId] = before to (after ?: before)
            }
            val newQueue = if (existing != null) {
                _uiState.value.batchQueue.map { if (it.id == itemId) item else it }
            } else {
                listOf(item) + _uiState.value.batchQueue
            }
            _uiState.update {
                it.copy(
                    batchQueue = newQueue,
                    activeItemId = itemId,
                    activeBeforeBitmap = before,
                    activeAfterBitmap = after ?: before,
                    selectedRegionId = regions.firstOrNull()?.id,
                    aiState = if (project.aiSummary.isNotBlank()) {
                        AiDetectionState.Success(project.aiSummary, regions.size)
                    } else AiDetectionState.Idle
                )
            }
            onReady()
        }
    }

    fun requestDeleteProject(project: RestorationProjectEntity) {
        _uiState.update { it.copy(pendingDeleteProject = project) }
    }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(pendingDeleteProject = null) }
    }

    fun confirmDeleteProject() {
        val target = _uiState.value.pendingDeleteProject ?: return
        viewModelScope.launch {
            repository.deleteProject(target)
            _uiState.update {
                it.copy(
                    pendingDeleteProject = null,
                    snackMessage = "Proyek \"${target.title}\" telah dihapus."
                )
            }
        }
    }

    fun setHistorySearch(query: String) {
        _uiState.update { it.copy(historySearchQuery = query) }
    }

    fun setHistoryExportedOnly(only: Boolean) {
        _uiState.update { it.copy(historyExportedOnly = only) }
    }

    fun setShowDisclaimer(show: Boolean) {
        _uiState.update { it.copy(showDisclaimerDialog = show) }
    }

    fun setShowExportSheet(show: Boolean) {
        _uiState.update { it.copy(showExportSheet = show) }
    }

    fun dismissExportState() {
        _uiState.update { it.copy(exportState = ExportState.Idle) }
    }

    fun clearSnackMessage() {
        _uiState.update { it.copy(snackMessage = null) }
    }

    private fun updateQueueItem(itemId: String, transform: (BatchVideoItem) -> BatchVideoItem) {
        _uiState.update { state ->
            state.copy(
                batchQueue = state.batchQueue.map { item ->
                    if (item.id == itemId) transform(item) else item
                }
            )
        }
    }
}
