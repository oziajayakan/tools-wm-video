package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface RestorationProjectDao {
    @Query("SELECT * FROM restoration_projects ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<RestorationProjectEntity>>

    @Query("SELECT * FROM restoration_projects WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): RestorationProjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(project: RestorationProjectEntity): Long

    @Update
    suspend fun update(project: RestorationProjectEntity)

    @Query("UPDATE restoration_projects SET exportedUri = :uri, exportedIsVideo = :isVideo, updatedAt = :updatedAt WHERE id = :id")
    suspend fun markExported(id: Long, uri: String, isVideo: Boolean, updatedAt: Long = System.currentTimeMillis())

    @Query("DELETE FROM restoration_projects WHERE id = :id")
    suspend fun deleteById(id: Long)
}
