package com.lukasz.witkowski.training.planner.session.di

import com.lukasz.witkowski.training.planner.session.application.ActiveSessionRepository
import com.lukasz.witkowski.training.planner.session.application.BackgroundSessionExecutor
import com.lukasz.witkowski.training.planner.session.application.TrainingSessionService
import com.lukasz.witkowski.training.planner.session.domain.SessionCompletedListener
import com.lukasz.witkowski.training.planner.session.domain.session.StraightSetsPolicy
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.CompositeStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.session.statisticsrecorder.SessionStatisticsRecorder
import com.lukasz.witkowski.training.planner.session.domain.timer.TimerFactory
import com.lukasz.witkowski.training.planner.session.infrastructure.db.ActiveSessionDatabase
import com.lukasz.witkowski.training.planner.session.infrastructure.db.RoomActiveSessionRepository
import com.lukasz.witkowski.training.planner.session.presentation.TrainingSessionViewModel
import com.lukasz.witkowski.training.planner.shared.di.CoroutineDispatcherQualifiers
import com.lukasz.witkowski.training.planner.shared.di.dispatchersModule
import com.lukasz.witkowski.training.planner.shared.di.timeModule
import com.lukasz.witkowski.training.planner.shared.time.TimeProvider
import org.koin.android.ext.koin.androidApplication
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module

val sessionModule =
    module {
        includes(dispatchersModule, timeModule)

        single<SessionStatisticsRecorder> { CompositeStatisticsRecorder() }
        single { ActiveSessionDatabase.getInstance(androidApplication()) }
        single { get<ActiveSessionDatabase>().activeSessionDao() }
        single<ActiveSessionRepository> {
            RoomActiveSessionRepository(
                activeSessionDao = get(),
                timeProvider = get()
            )
        }
        single<BackgroundSessionExecutor> {
            object : BackgroundSessionExecutor {
                override fun startExecution() = Unit

                override fun stopExecution() = Unit
            }
        }
        single {
            val timeProvider = get<TimeProvider>()
            val backgroundDispatcher =
                get<kotlinx.coroutines.CoroutineDispatcher>(
                    named(CoroutineDispatcherQualifiers.DEFAULT)
                )
            val ioDispatcher =
                get<kotlinx.coroutines.CoroutineDispatcher>(
                    named(CoroutineDispatcherQualifiers.IO)
                )
            val sessionCompletedListener =
                getOrNull<SessionCompletedListener>() ?: SessionCompletedListener.NoOp

            TrainingSessionService(
                sessionCompletedListener = sessionCompletedListener,
                timeProvider = timeProvider,
                timerFactory =
                TimerFactory(
                    timeProvider = timeProvider,
                    timerDispatcher = backgroundDispatcher
                ),
                trainingSetsStrategy = StraightSetsPolicy(),
                backgroundDispatcher = backgroundDispatcher,
                ioDispatcher = ioDispatcher.limitedParallelism(1),
                sessionStatisticsRecorder = get(),
                backgroundSessionExecutor = get(),
                activeSessionRepository = get()
            )
        }

        viewModel { params ->
            TrainingSessionViewModel(
                trainingPlanService = get(),
                trainingSessionService = get(),
                exerciseService = get(),
                trainingPlanId = params.get()
            )
        }
    }
