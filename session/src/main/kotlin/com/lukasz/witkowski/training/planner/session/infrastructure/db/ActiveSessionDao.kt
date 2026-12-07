package com.lukasz.witkowski.training.planner.session.infrastructure.db

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert

@Dao
internal interface ActiveSessionDao {
    @Upsert
    suspend fun upsert(entity: ActiveSessionEntity)

    @Query("SELECT * FROM active_session WHERE id = ${ActiveSessionEntity.SINGLETON_ID} LIMIT 1")
    suspend fun get(): ActiveSessionEntity?

    @Query("DELETE FROM active_session")
    suspend fun clear()
}
