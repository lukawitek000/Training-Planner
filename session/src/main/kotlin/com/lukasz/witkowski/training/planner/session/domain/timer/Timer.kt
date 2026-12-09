package com.lukasz.witkowski.training.planner.session.domain.timer

import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.PersistedTimerAnchor
import com.lukasz.witkowski.training.planner.session.domain.session.snapshot.TimerAnchorStatus
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class Timer(
    initialState: TimerState,
    private val allowOverflow: Boolean = false,
    private val tickDelayInMillis: Duration = TICK_DELAY,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    timerDispatcher: CoroutineDispatcher = Dispatchers.Default
) : AutoCloseable {
    private val coroutineScope: CoroutineScope =
        CoroutineScope(timerDispatcher + CoroutineName("Timer"))
    private var timerJob: Job? = null
    private var initialTime: Duration =
        when (initialState) {
            is TimerState.Ready -> initialState.duration
            is TimerState.Running -> initialState.remaining
            is TimerState.OverflowRunning,
            is TimerState.Finished,
            is TimerState.NotSet -> Duration.ZERO
        }

    internal fun restoreFinished(initialDuration: Duration) {
        initialTime = initialDuration
    }
    private var startedElapsedMillis: Long? = null
    private var startedWallClockMillis: Long? = null

    val state: StateFlow<TimerState>
        field = MutableStateFlow<TimerState>(initialState)

    fun start() {
        state.value.let {
            check(it is TimerState.Ready) {
                "Cannot start the Timer it is already running"
            }
            start(it.duration)
        }
    }

    fun changeTime(duration: Duration) {
        timerJob?.cancel()
        initialTime = duration
        startedElapsedMillis = null
        startedWallClockMillis = null
        state.value = TimerState.Ready(duration)
    }

    fun reset() {
        timerJob?.cancel()
        startedElapsedMillis = null
        startedWallClockMillis = null
        state.value = TimerState.Ready(initialTime)
    }

    internal fun clear() {
        timerJob?.cancel()
        initialTime = Duration.ZERO
        startedElapsedMillis = null
        startedWallClockMillis = null
        state.value = TimerState.NotSet
    }

    override fun close() {
        coroutineScope.cancel()
    }

    internal fun exportAnchor(): PersistedTimerAnchor = when (val current = state.value) {
        is TimerState.NotSet ->
            PersistedTimerAnchor(
                status = TimerAnchorStatus.NOT_SET,
                initialDuration = Duration.ZERO
            )
        is TimerState.Ready ->
            PersistedTimerAnchor(
                status = TimerAnchorStatus.READY,
                initialDuration = current.duration
            )
        is TimerState.Running,
        is TimerState.OverflowRunning ->
            PersistedTimerAnchor(
                status = TimerAnchorStatus.RUNNING,
                initialDuration = initialTime,
                startedElapsedMillis = startedElapsedMillis,
                startedWallClockMillis = startedWallClockMillis
            )
        is TimerState.Finished ->
            PersistedTimerAnchor(
                status = TimerAnchorStatus.FINISHED,
                initialDuration = initialTime
            )
    }

    internal fun resumeRunning(initTime: Duration, alreadyElapsedMillis: Long) {
        timerJob?.cancel()
        initialTime = initTime
        val nowElapsed = timeProvider.elapsedTimeMillis()
        val nowWallClock = timeProvider.currentInstant().toEpochMilliseconds()
        val startTimestampMillis = nowElapsed - alreadyElapsedMillis
        startedElapsedMillis = startTimestampMillis
        startedWallClockMillis = nowWallClock - alreadyElapsedMillis
        val initialRemaining = initTime - alreadyElapsedMillis.milliseconds
        state.value = computeRunningState(initialRemaining)
        launchTickLoop(initTime, startTimestampMillis)
    }

    private fun start(initTime: Duration) {
        initialTime = initTime
        val startTimestampMillis = timeProvider.elapsedTimeMillis()
        startedElapsedMillis = startTimestampMillis
        startedWallClockMillis = timeProvider.currentInstant().toEpochMilliseconds()
        state.update { TimerState.Running(initTime) }
        launchTickLoop(initTime, startTimestampMillis)
    }

    private fun launchTickLoop(initTime: Duration, startTimestampMillis: Long) {
        timerJob =
            coroutineScope.launch {
                while (
                    isActive &&
                    (
                        state.value is TimerState.Running ||
                            state.value is TimerState.OverflowRunning
                        )
                ) {
                    delay(tickDelayInMillis)
                    if (!isActive) break
                    val elapsed =
                        (timeProvider.elapsedTimeMillis() - startTimestampMillis).milliseconds
                    val remaining = initTime - elapsed
                    state.update { current ->
                        if (
                            current is TimerState.Running ||
                            current is TimerState.OverflowRunning
                        ) {
                            computeRunningState(remaining)
                        } else {
                            current
                        }
                    }
                }
            }
    }

    private fun computeRunningState(remaining: Duration): TimerState = if (remaining.isNegative()) {
        if (allowOverflow) {
            TimerState.OverflowRunning(remaining)
        } else {
            TimerState.Finished
        }
    } else if (remaining == Duration.ZERO && !allowOverflow) {
        TimerState.Finished
    } else {
        TimerState.Running(remaining)
    }

    private companion object {
        val TICK_DELAY = 100.milliseconds
    }
}
