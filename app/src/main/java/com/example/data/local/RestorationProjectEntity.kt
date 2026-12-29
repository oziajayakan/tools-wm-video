package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "restoration_projects")
data class RestorationProjectEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val sourceUri: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long,
    val framePositionMs: Long,
    val regionsJson: String,
    val presetName: String,
    val sharpness: Int,
    val deblock: Int,
    val denoise: Int,
    val contrast: Int,
    val featherRadius: Int,
    val applyFullFrame: Boolean,
    val aiSummary: String,
    val beforeSnapshotPath: String,
    val afterSnapshotPath: String,
    val sharpnessBefore: Float,
    val sharpnessAfter: Float,
    val exportedUri: String? = null,
    val exportedIsVideo: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
