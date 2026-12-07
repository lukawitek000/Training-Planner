package com.lukasz.witkowski.training.planner.session.infrastructure.db

import com.lukasz.witkowski.training.planner.session.application.ActiveSessionRepository
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import timber.log.Timber

internal class RoomActiveSessionRepository(
    private val activeSessionDao: ActiveSessionDao,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    private val json: Json = defaultJson
) : ActiveSessionRepository {
    override suspend fun save(snapshot: ActiveSessionSnapshot) {
        val payload = json.encodeToString(snapshot.toDto())
        activeSessionDao.upsert(
            ActiveSessionEntity(
                trainingPlanId = snapshot.trainingPlanId.toString(),
                payloadJson = payload,
                updatedAtEpochMillis = snapshot.updatedAtEpochMillis
            )
        )
    }

    override suspend fun load(): ActiveSessionSnapshot? {
        val entity = activeSessionDao.get() ?: return null
        val nowMillis = timeProvider.currentInstant().toEpochMilliseconds()
        if (nowMillis - entity.updatedAtEpochMillis > STALE_SESSION_TTL.inWholeMilliseconds) {
            Timber.i("Active session snapshot is stale, clearing")
            activeSessionDao.clear()
            return null
        }
        return try {
            val dto = json.decodeFromString<ActiveSessionSnapshotDto>(entity.payloadJson)
            if (dto.version != ActiveSessionSnapshot.CURRENT_VERSION) {
                Timber.w("Unsupported active session snapshot version %d, clearing", dto.version)
                activeSessionDao.clear()
                null
            } else {
                dto.toDomain()
            }
        } catch (e: SerializationException) {
            Timber.w(e, "Failed to decode active session snapshot, clearing")
            activeSessionDao.clear()
            null
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Invalid active session snapshot payload, clearing")
            activeSessionDao.clear()
            null
        }
    }

    override suspend fun clear() {
        activeSessionDao.clear()
    }

    companion object {
        val STALE_SESSION_TTL = 24.hours
        val defaultJson =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
    }
}
