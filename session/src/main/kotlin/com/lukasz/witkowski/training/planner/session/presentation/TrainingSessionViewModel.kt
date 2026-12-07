package com.lukasz.witkowski.training.planner.session.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lukasz.witkowski.training.planner.exercise.application.ExerciseService
import com.lukasz.witkowski.training.planner.image.ImageId
import com.lukasz.witkowski.training.planner.image.ImageReference
import com.lukasz.witkowski.training.planner.session.application.TrainingSessionService
import com.lukasz.witkowski.training.planner.session.domain.models.SessionRpe
import com.lukasz.witkowski.training.planner.session.domain.models.SetEffort
import com.lukasz.witkowski.training.planner.session.domain.session.TrainingSessionState
import com.lukasz.witkowski.training.planner.session.presentation.models.TrainingSessionUiState
import com.lukasz.witkowski.training.planner.shared.utils.Weight
import com.lukasz.witkowski.training.planner.training.application.TrainingPlanService
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber

class TrainingSessionViewModel(
    private val trainingPlanService: TrainingPlanService,
    private val trainingSessionService: TrainingSessionService,
    private val exerciseService: ExerciseService,
    private val trainingPlanId: TrainingPlanId
) : ViewModel() {

    private val thumbnailCache = mutableMapOf<ImageId, ImageReference?>()
    private val _uiEvents = Channel<TrainingSessionUiEvent>(Channel.BUFFERED)
    val uiEvents: Flow<TrainingSessionUiEvent> = _uiEvents.receiveAsFlow()
    private var isClosing = false

    @OptIn(ExperimentalCoroutinesApi::class)
    val trainingSessionState: StateFlow<TrainingSessionUiState> =
        trainingSessionService.trainingSessionState.flatMapLatest { domainState ->
            when (domainState) {
                is TrainingSessionState.IdleState -> flowOf(TrainingSessionUiState.Loading)
                is TrainingSessionState.RestTimeState -> flow {
                    val thumbnailId = domainState.nextExercise.snapshot.imageIds.firstOrNull()
                    val thumbnail = thumbnailId?.let { id ->
                        if (thumbnailCache.containsKey(id)) {
                            thumbnailCache[id]
                        } else {
                            exerciseService.readExerciseThumbnail(id).also {
                                thumbnailCache[id] = it
                            }
                        }
                    }
                    emit(
                        TrainingSessionUiState.RestTime(
                            domainState = domainState,
                            nextExerciseThumbnail = thumbnail
                        )
                    )
                }

                is TrainingSessionState.ExerciseState ->
                    exerciseService.loadImageReferences(
                        domainState.sessionExercise.snapshot.imageIds
                    )
                        .map { referencesResult ->
                            TrainingSessionUiState.Exercise(
                                domainState,
                                referencesResult
                            )
                        }

                is TrainingSessionState.SummaryState ->
                    trainingPlanService.fetchTrainingPlanById(domainState.statistics.trainingPlanId)
                        .map { planResult ->
                            TrainingSessionUiState.Summary(domainState, planResult)
                        }
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = TrainingSessionUiState.Loading
        )

    init {
        fetchTrainingPlan()
    }

    fun onIntent(intent: SessionIntent) {
        when (intent) {
            is SessionIntent.RepsChanged -> {
                trainingSessionService.changeReps(intent.reps)
            }

            is SessionIntent.WeightChanged -> {
                trainingSessionService.changeWeight(intent.weight)
            }

            is SessionIntent.HoldTimeChanged -> {
                trainingSessionService.updateHoldTime(intent.time)
            }

            is SessionIntent.StartTimer -> {
                viewModelScope.launch { trainingSessionService.startTimer() }
            }

            is SessionIntent.ResetTimer -> {
                viewModelScope.launch { trainingSessionService.resetTimer() }
            }

            is SessionIntent.SetAdded -> {
                viewModelScope.launch { trainingSessionService.addExtraSet() }
            }

            is SessionIntent.SetRemoved -> {
                viewModelScope.launch { trainingSessionService.removeExtraSet() }
            }

            is SessionIntent.SetCompleted -> {
                viewModelScope.launch { trainingSessionService.completed() }
            }

            is SessionIntent.SetSkipped -> {
                viewModelScope.launch { trainingSessionService.skip() }
            }

            is SessionIntent.RestSkipped -> {
                viewModelScope.launch { trainingSessionService.skip() }
            }

            is SessionIntent.SetFeedbackSelected -> {
                trainingSessionService.setExerciseSetFeedback(intent.effort)
            }

            is SessionIntent.SessionNotesChanged -> {
                trainingSessionService.updateSessionNotes(intent.notes)
            }

            is SessionIntent.SessionFeedbackSelected -> {
                trainingSessionService.updateSessionFeedback(intent.rpe)
            }

            is SessionIntent.SessionEndEarly -> {
                if (isClosing) return
                isClosing = true
                viewModelScope.launch {
                    trainingSessionService.endEarly()
                    _uiEvents.send(TrainingSessionUiEvent.NavigateBack)
                }
            }

            is SessionIntent.FinishWorkout -> {
                if (isClosing) return
                isClosing = true
                viewModelScope.launch {
                    trainingSessionService.finishWorkout()
                    _uiEvents.send(TrainingSessionUiEvent.NavigateBack)
                }
            }
        }
    }

    private fun fetchTrainingPlan() {
        viewModelScope.launch {
            val restoredPlanId = trainingSessionService.awaitActiveSession()
            if (restoredPlanId == trainingPlanId ||
                (
                    trainingSessionService.activeTrainingPlanId == trainingPlanId &&
                        trainingSessionService.hasActiveSession
                    )
            ) {
                return@launch
            }
            if (trainingSessionService.hasActiveSession) {
                Timber.w(
                    "Active session (%s) already running; ignoring start request for %s",
                    trainingSessionService.activeTrainingPlanId,
                    trainingPlanId
                )
                return@launch
            }
            trainingPlanService.getTrainingPlanById(trainingPlanId)
                .filterNotNull()
                .first()
                .let { trainingPlan ->
                    if (trainingPlan.exercises.isEmpty()) {
                        Timber.w("Cannot start training plan %s with no exercises", trainingPlanId)
                        return@let
                    }
                    trainingSessionService.startTraining(trainingPlan)
                }
        }
    }

    override fun onCleared() {
        // TODO: Foreground Service Lifecycle Management:
        // When the user navigates away or backgrounding occurs, handle binding/unbinding to SessionService
        // and keep ongoing notifications active. Only call stopTraining() if the session was explicitly canceled.
    }
}

sealed interface SessionIntent {
    data class RepsChanged(val reps: Int) : SessionIntent
    data class WeightChanged(val weight: Weight) : SessionIntent
    data class HoldTimeChanged(val time: Duration) : SessionIntent
    data object SetAdded : SessionIntent
    data object SetRemoved : SessionIntent
    data object SetCompleted : SessionIntent
    data object SetSkipped : SessionIntent
    data object StartTimer : SessionIntent
    data object ResetTimer : SessionIntent

    data object RestSkipped : SessionIntent
    data class SetFeedbackSelected(val effort: SetEffort) : SessionIntent

    data class SessionNotesChanged(val notes: String) : SessionIntent
    data class SessionFeedbackSelected(val rpe: SessionRpe) : SessionIntent

    data object SessionEndEarly : SessionIntent
    data object FinishWorkout : SessionIntent
}

sealed interface TrainingSessionUiEvent {
    data object NavigateBack : TrainingSessionUiEvent
}
