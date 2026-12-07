package com.lukasz.witkowski.training.planner.navigation

import androidx.navigation3.runtime.NavBackStack
import com.lukasz.witkowski.training.planner.exercise.domain.ExerciseId
import com.lukasz.witkowski.training.planner.training.domain.TrainingPlanId
import timber.log.Timber

class TrainingPlannerNavigator(
    val backStack: NavBackStack<TrainingPlannerNavKey>
) {
    fun current() = backStack.last()

    fun goBack() {
        backStack.removeLastOrNull()
    }

    fun userProfile() {
        backStack.add(UserProfile)
    }

    fun authentication() {
        backStack.add(Authentication)
    }

    fun exerciseList() {
        backStack.clear()
        backStack.add(ExercisesList)
    }

    fun isExerciseList() = backStack.lastOrNull() == ExercisesList

    fun exerciseDetails(exerciseId: ExerciseId) {
        backStack.add(ExerciseDetails(exerciseId))
    }

    fun exerciseCreate() {
        backStack.add(CreateExercise)
    }

    fun exerciseCreated(exerciseId: ExerciseId) {
        backStack.removeLastOrNull()
        backStack.add(ExerciseDetails(exerciseId))
    }

    fun exerciseEdit(exerciseId: ExerciseId) {
        backStack.add(EditExercise(exerciseId))
    }

    fun showDeleteExerciseDialog(exerciseId: ExerciseId) {
        backStack.add(DeleteExercise(exerciseId))
    }

    fun exerciseDeleted() {
        backStack.clear()
        backStack.add(ExercisesList)
    }

    fun trainingPlansList() {
        backStack.clear()
        backStack.add(TrainingPlansList)
    }

    fun isTrainingPlansList() = backStack.lastOrNull() == TrainingPlansList

    fun trainingCreate() {
        backStack.add(CreateTrainingPlan)
    }

    fun trainingPlanEdit(id: TrainingPlanId) {
        backStack.add(EditTrainingPlan(id))
    }

    fun trainingPlanDetails(id: TrainingPlanId) {
        backStack.add(TrainingPlanDetails(id))
    }

    fun showDeleteTrainingPlanDialog(id: TrainingPlanId) {
        backStack.add(DeleteTrainingPlan(id))
    }

    fun trainingPlanDeleted() {
        backStack.clear()
        backStack.add(TrainingPlansList)
    }

    fun trainingSession(id: TrainingPlanId) {
        val target = TrainingSession(id)
        if (backStack.lastOrNull() == target) return
        backStack.add(target)
    }

    fun openActiveTrainingSession(id: TrainingPlanId) {
        val target = TrainingSession(id)
        if (backStack.lastOrNull() == target) return
        val existingSessionIndex = backStack.indexOfLast { it == target }
        if (existingSessionIndex >= 0) {
            while (backStack.size > existingSessionIndex + 1) {
                backStack.removeLastOrNull()
            }
            return
        }
        val details = TrainingPlanDetails(id)
        val existingDetailsIndex = backStack.indexOfLast { it == details }
        if (existingDetailsIndex >= 0) {
            while (backStack.size > existingDetailsIndex + 1) {
                backStack.removeLastOrNull()
            }
            backStack.add(target)
            return
        }
        backStack.clear()
        backStack.add(TrainingPlansList)
        backStack.add(details)
        backStack.add(target)
    }

    fun configureTrainingExercise(id: ExerciseId) {
        backStack.add(TrainingExerciseConfiguration(id))
    }

    fun addTrainingExercises() {
        backStack.add(AddTrainingExercise)
    }

    fun returnToCreateTrainingPlan() {
        while (backStack.last() !is CreateTrainingPlan && backStack.last() !is EditTrainingPlan) {
            backStack.removeLastOrNull() ?: run {
                Timber.e("Unknown back stack state $backStack")
                return
            }
        }
    }

    fun isOnMainScreen(): Boolean = isTrainingPlansList() || isExerciseList()
}
