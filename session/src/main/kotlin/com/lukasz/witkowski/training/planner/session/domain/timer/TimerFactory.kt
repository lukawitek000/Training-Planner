package com.lukasz.witkowski.training.planner.session.domain.timer

import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedTimerAnchor
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.TimerAnchorStatus
import com.lukasz.witkowski.training.planner.session.domain.time.computeSafeElapsedMillis
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

class TimerFactory(
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    private val tickDelay: Duration = DEFAULT_TICK_DELAY,
    private val timerDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    fun create(initialState: TimerState, allowOverflow: Boolean = false): Timer = Timer(
        initialState = initialState,
        allowOverflow = allowOverflow,
        tickDelayInMillis = tickDelay,
        timeProvider = timeProvider,
        timerDispatcher = timerDispatcher
    )

    internal fun restore(anchor: PersistedTimerAnchor, allowOverflow: Boolean = false): Timer =
        when (anchor.status) {
            TimerAnchorStatus.NOT_SET -> create(TimerState.NotSet, allowOverflow)
            TimerAnchorStatus.READY -> create(
                TimerState.Ready(anchor.initialDuration),
                allowOverflow
            )
            TimerAnchorStatus.FINISHED -> create(TimerState.Finished, allowOverflow).apply {
                restoreFinished(anchor.initialDuration)
            }
            TimerAnchorStatus.RUNNING -> {
                val nowElapsed = timeProvider.elapsedTimeMillis()
                val nowWallClock = timeProvider.currentInstant().toEpochMilliseconds()
                val elapsedMillis =
                    computeSafeElapsedMillis(
                        startElapsedMillis = anchor.startedElapsedMillis,
                        startWallClockMillis = anchor.startedWallClockMillis,
                        nowElapsedMillis = nowElapsed,
                        nowWallClockMillis = nowWallClock
                    )
                val remaining = anchor.initialDuration - elapsedMillis.milliseconds
                if (!allowOverflow && remaining <= Duration.ZERO) {
                    create(TimerState.Finished, allowOverflow = false).apply {
                        restoreFinished(anchor.initialDuration)
                    }
                } else {
                    create(TimerState.Ready(anchor.initialDuration), allowOverflow).apply {
                        resumeRunning(
                            initTime = anchor.initialDuration,
                            alreadyElapsedMillis = elapsedMillis
                        )
                    }
                }
            }
        }

    private companion object {
        val DEFAULT_TICK_DELAY = 100.milliseconds
    }
}
