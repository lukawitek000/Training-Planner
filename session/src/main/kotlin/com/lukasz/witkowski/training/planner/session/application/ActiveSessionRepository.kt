package com.lukasz.witkowski.training.planner.session.application

import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.ActiveSessionSnapshot

internal interface ActiveSessionRepository {
    suspend fun save(snapshot: ActiveSessionSnapshot)

    suspend fun load(): ActiveSessionSnapshot?

    suspend fun clear()

    object NoOp : ActiveSessionRepository {
        override suspend fun save(snapshot: ActiveSessionSnapshot) = Unit

        override suspend fun load(): ActiveSessionSnapshot? = null

        override suspend fun clear() = Unit
    }
}
