package com.lukasz.witkowski.training.planner.session.infrastructure.db

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey

@Entity(tableName = "active_session")
internal data class ActiveSessionEntity(
    @PrimaryKey
    val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "training_plan_id")
    val trainingPlanId: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "updated_at_epoch_millis")
    val updatedAtEpochMillis: Long
) {
    companion object {
        const val SINGLETON_ID = 0
    }
}
