package com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder

import com.lukasz.witkowski.training.planner.session.domain.models.TrainingStatistics
import com.lukasz.witkowski.training.planner.shared.time.SystemTimeProvider
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import java.util.concurrent.atomic.AtomicReference

/**
 * [BasicStatisticsRecorder] records standard session metrics:
 *  * Total training time
 *  * Exercise attempt durations
 *  * Attempt sets, reps, load, hold time, rest time, RPE, and completion status
 *  * Date of the workout session
 *
 * Implemented using a lock-free atomic progressive state reducer ([SessionMetricsAccumulator]).
 */
class BasicStatisticsRecorder internal constructor(
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    initialAccumulator: SessionMetricsAccumulator? = null
) : SessionStatisticsRecorder,
    SessionStatisticsProvider {

    constructor(timeProvider: TimeProvider = SystemTimeProvider()) : this(
        timeProvider = timeProvider,
        initialAccumulator = null
    )

    private val state = AtomicReference<SessionMetricsAccumulator?>(initialAccumulator)

    override fun onEvent(event: SessionEvent) {
        val currentElapsed = timeProvider.elapsedTime()
        val currentInstant = timeProvider.currentInstant()
        state.updateAndGet { current ->
            if (event is SessionEvent.SessionStarted) {
                SessionMetricsAccumulator.start(event, currentElapsed, currentInstant)
            } else {
                current?.reduce(event, currentElapsed, currentInstant)
            }
        }
    }

    override fun getStatistics(): TrainingStatistics {
        val accumulator =
            checkNotNull(state.get()) {
                "Cannot retrieve statistics before SessionStarted event has been recorded."
            }
        return accumulator.toTrainingStatistics(
            currentElapsed = timeProvider.elapsedTime(),
            currentDate = timeProvider.currentInstant()
        )
    }

    internal fun exportSnapshot(): SessionMetricsAccumulator? = state.get()
}
