package com.ledgerx.data.dao

import androidx.room.*
import com.ledgerx.data.entities.RecordTrashEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface RecordTrashDao {
    @Query("SELECT * FROM record_trash ORDER BY trashedAt DESC") fun observe(): Flow<List<RecordTrashEntity>>
    @Query("SELECT * FROM record_trash ORDER BY trashedAt DESC") suspend fun all(): List<RecordTrashEntity>
    @Upsert suspend fun put(rows: List<RecordTrashEntity>)
    @Query("DELETE FROM record_trash") suspend fun clear()
    @Query("DELETE FROM record_trash WHERE deleteAfter <= :now") suspend fun deleteExpired(now: Long)
}
