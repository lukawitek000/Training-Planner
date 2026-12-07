package com.lukasz.witkowski.training.planner.session.infrastructure.notification

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.lukasz.witkowski.training.planner.session.R
import com.lukasz.witkowski.training.planner.session.presentation.formatRemainingTime
import com.lukasz.witkowski.training.planner.shared.R as SharedR
import com.lukasz.witkowski.training.planner.shared.utils.Weight
import com.lukasz.witkowski.training.planner.shared.utils.WeightUnit
import com.lukasz.witkowski.training.planner.shared.utils.formatUpToTwoDecimals
import java.util.EnumMap
import kotlin.time.Duration.Companion.seconds

class TrainingSessionNotificationBuilder(
    private val context: Context,
    private val contentIntentProvider: SessionNotificationContentIntentProvider? = null
) {
    private val actionPendingIntents =
        EnumMap<TrainingNotificationAction, PendingIntent>(TrainingNotificationAction::class.java)
    fun build(uiState: TrainingNotificationUiState): Notification =
        buildFromContent(mapToContent(uiState))

    fun buildRestFinishedAlert(nextExerciseName: String): Notification = buildFromContent(
        NotificationContent(
            channelId = TrainingNotificationChannelManager.ALERTS_CHANNEL_ID,
            title = context.getString(R.string.notification_rest_finished_title),
            text = context.getString(
                R.string.notification_rest_finished_text,
                nextExerciseName
            ),
            subText = context.getString(R.string.notification_subtext_rest),
            chronometer = null,
            progress = null,
            actions = emptyList(),
            ongoing = false,
            autoCancel = true,
            onlyAlertOnce = false
        )
    )

    fun buildHoldTargetReachedAlert(exerciseName: String): Notification = buildFromContent(
        NotificationContent(
            channelId = TrainingNotificationChannelManager.ALERTS_CHANNEL_ID,
            title = context.getString(R.string.notification_hold_target_reached_title),
            text = context.getString(
                R.string.notification_hold_target_reached_text,
                exerciseName
            ),
            subText = context.getString(R.string.notification_subtext_overtime),
            chronometer = null,
            progress = null,
            actions = emptyList(),
            ongoing = false,
            autoCancel = true,
            onlyAlertOnce = false,
            accentColor = OVERTIME_ACCENT_COLOR
        )
    )

    private fun buildFromContent(content: NotificationContent): Notification =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            buildPlatformNotification(content)
        } else {
            buildCompatNotification(content)
        }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildPlatformNotification(content: NotificationContent): Notification {
        val builder =
            Notification.Builder(context, content.channelId)
                .setSmallIcon(R.drawable.ic_workout_notification)
                .setContentTitle(content.title)
                .setContentText(content.text)
                .setCategory(Notification.CATEGORY_WORKOUT)
                .setOngoing(content.ongoing)
                .setAutoCancel(content.autoCancel)
                .setOnlyAlertOnce(content.onlyAlertOnce)

        if (content.ongoing) {
            builder.setRequestPromotedOngoing(true)
        }
        content.shortCriticalText?.let(builder::setShortCriticalText)

        content.accentColor?.let(builder::setColor)

        if (content.chronometer != null) {
            builder
                .setUsesChronometer(true)
                .setChronometerCountDown(content.chronometer.countDown)
                .setWhen(content.chronometer.baseTimeEpochMillis)
                .setShowWhen(true)
        } else {
            builder
                .setUsesChronometer(false)
                .setShowWhen(false)
        }

        content.subText?.let(builder::setSubText)
        contentIntentProvider?.provideContentIntent()?.let(builder::setContentIntent)
        content.progress?.let { progress ->
            buildProgressStyle(
                progress,
                content.highlightActiveSegmentColor
            )?.let(builder::setStyle)
        }
        content.actions.forEach { actionItem ->
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, actionItem.iconRes),
                    actionItem.label,
                    createActionPendingIntent(actionItem.action)
                ).build()
            )
        }
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildProgressStyle(
        progress: NotificationProgress,
        highlightActiveSegmentColor: Int?
    ): Notification.ProgressStyle? {
        val spec = computeProgressStyleSpec(progress, highlightActiveSegmentColor) ?: return null
        val segments =
            spec.segments.map { (length, color) ->
                Notification.ProgressStyle.Segment(length).setColor(color)
            }
        val points =
            spec.points.map { position ->
                Notification.ProgressStyle.Point(position).setColor(MILESTONE_POINT_COLOR)
            }
        return Notification.ProgressStyle()
            .setProgress(spec.progress)
            .setProgressSegments(segments)
            .setProgressPoints(points)
    }

    internal data class ProgressStyleSpec(
        val progress: Int,
        val segments: List<Pair<Int, Int>>,
        val points: List<Int>
    )

    internal fun computeProgressStyleSpec(
        progress: NotificationProgress,
        highlightActiveSegmentColor: Int?
    ): ProgressStyleSpec? = when (progress) {
        is NotificationProgress.WorkoutSegments -> {
            val validCounts = progress.exerciseSetCounts.filter { it > 0 }
            if (validCounts.isEmpty()) {
                null
            } else {
                val totalSets = validCounts.sum()
                val activeSegmentIndex =
                    findActiveSegmentIndex(
                        exerciseSetCounts = validCounts,
                        completedSets = progress.completedSets
                    )
                val segments =
                    validCounts.mapIndexed { index, setCount ->
                        val color =
                            if (index == activeSegmentIndex &&
                                highlightActiveSegmentColor != null
                            ) {
                                highlightActiveSegmentColor
                            } else {
                                WORKOUT_SEGMENT_COLORS[index % WORKOUT_SEGMENT_COLORS.size]
                            }
                        setCount to color
                    }
                val points = buildExerciseBoundaryPointPositions(validCounts, totalSets)
                ProgressStyleSpec(
                    progress = progress.completedSets.coerceIn(0, totalSets),
                    segments = segments,
                    points = points
                )
            }
        }

        is NotificationProgress.RestCountdown -> {
            val total = progress.totalSeconds.coerceAtLeast(1)
            ProgressStyleSpec(
                progress = progress.elapsedSeconds.coerceIn(0, total),
                segments = listOf(total to REST_SEGMENT_COLOR),
                points = emptyList()
            )
        }

        is NotificationProgress.Completed ->
            ProgressStyleSpec(
                progress = 1,
                segments = listOf(1 to COMPLETED_SEGMENT_COLOR),
                points = emptyList()
            )
    }

    private fun findActiveSegmentIndex(exerciseSetCounts: List<Int>, completedSets: Int): Int {
        var cumulative = 0
        exerciseSetCounts.forEachIndexed { index, count ->
            cumulative += count
            if (completedSets < cumulative) return index
        }
        return exerciseSetCounts.lastIndex
    }

    private fun buildExerciseBoundaryPointPositions(
        exerciseSetCounts: List<Int>,
        totalSets: Int
    ): List<Int> {
        var cumulative = 0
        return buildList {
            exerciseSetCounts.dropLast(1).forEach { setCount ->
                cumulative += setCount
                if (cumulative in 1 until totalSets) {
                    add(cumulative)
                }
            }
        }
    }

    private fun buildCompatNotification(content: NotificationContent): Notification {
        val builder =
            NotificationCompat.Builder(context, content.channelId)
                .setSmallIcon(R.drawable.ic_workout_notification)
                .setContentTitle(content.title)
                .setContentText(content.text)
                .setCategory(NotificationCompat.CATEGORY_WORKOUT)
                .setOngoing(content.ongoing)
                .setAutoCancel(content.autoCancel)
                .setOnlyAlertOnce(content.onlyAlertOnce)
                .setPriority(
                    if (content.channelId == TrainingNotificationChannelManager.ALERTS_CHANNEL_ID) {
                        NotificationCompat.PRIORITY_DEFAULT
                    } else {
                        NotificationCompat.PRIORITY_LOW
                    }
                )

        content.accentColor?.let(builder::setColor)

        if (content.chronometer != null) {
            builder
                .setUsesChronometer(true)
                .setChronometerCountDown(content.chronometer.countDown)
                .setWhen(content.chronometer.baseTimeEpochMillis)
                .setShowWhen(true)
        } else {
            builder
                .setUsesChronometer(false)
                .setShowWhen(false)
        }

        content.subText?.let(builder::setSubText)
        contentIntentProvider?.provideContentIntent()?.let(builder::setContentIntent)
        when (val progress = content.progress) {
            is NotificationProgress.WorkoutSegments -> {
                if (progress.totalSets > 0) {
                    builder.setProgress(
                        progress.totalSets,
                        progress.completedSets.coerceIn(0, progress.totalSets),
                        false
                    )
                }
            }
            is NotificationProgress.RestCountdown -> {
                val total = progress.totalSeconds.coerceAtLeast(1)
                builder.setProgress(
                    total,
                    progress.elapsedSeconds.coerceIn(0, total),
                    false
                )
            }
            is NotificationProgress.Completed -> builder.setProgress(100, 100, false)
            null -> Unit
        }
        content.actions.forEach { actionItem ->
            builder.addAction(
                actionItem.iconRes,
                actionItem.label,
                createActionPendingIntent(actionItem.action)
            )
        }
        return builder.build()
    }

    private fun mapToContent(uiState: TrainingNotificationUiState): NotificationContent =
        when (uiState) {
            is TrainingNotificationUiState.Idle ->
                NotificationContent(
                    channelId = TrainingNotificationChannelManager.CHANNEL_ID,
                    title = context.getString(R.string.notification_session_idle_title),
                    text = context.getString(R.string.notification_session_idle_text),
                    subText = context.getString(R.string.notification_subtext_active_session),
                    chronometer = null,
                    progress = null,
                    actions = emptyList(),
                    ongoing = true,
                    onlyAlertOnce = true
                )

            is TrainingNotificationUiState.ActiveExercise -> {
                val isOvertime = uiState.timer is NotificationTimer.Overflow
                NotificationContent(
                    channelId = TrainingNotificationChannelManager.CHANNEL_ID,
                    title = uiState.exerciseName,
                    text = formatActiveExerciseText(uiState),
                    subText =
                    context.getString(
                        if (isOvertime) {
                            R.string.notification_subtext_overtime
                        } else {
                            R.string.notification_subtext_active_session
                        }
                    ),
                    chronometer = mapChronometer(uiState.timer),
                    progress = uiState.progress,
                    actions = buildActiveExerciseActions(uiState.timer),
                    ongoing = true,
                    onlyAlertOnce = true,
                    accentColor = if (isOvertime) OVERTIME_ACCENT_COLOR else null,
                    highlightActiveSegmentColor = if (isOvertime) OVERTIME_ACCENT_COLOR else null,
                    shortCriticalText =
                    when {
                        isOvertime ->
                            context.getString(R.string.notification_subtext_overtime)
                        uiState.timer is NotificationTimer.None && uiState.totalSets > 0 ->
                            context.getString(
                                R.string.session_set_progress_format,
                                uiState.currentSet,
                                uiState.totalSets
                            )
                        else -> null
                    }
                )
            }

            is TrainingNotificationUiState.Rest ->
                NotificationContent(
                    channelId = TrainingNotificationChannelManager.CHANNEL_ID,
                    title = context.getString(R.string.notification_rest_title),
                    text = formatRestText(uiState),
                    subText = context.getString(R.string.notification_subtext_rest),
                    chronometer = mapChronometer(uiState.timer),
                    progress = uiState.progress,
                    actions =
                    listOf(
                        ActionItem(
                            action = TrainingNotificationAction.SKIP_REST,
                            iconRes = R.drawable.ic_skip,
                            label = context.getString(R.string.notification_action_skip_rest)
                        )
                    ),
                    ongoing = true,
                    onlyAlertOnce = true
                )

            is TrainingNotificationUiState.Summary ->
                NotificationContent(
                    channelId = TrainingNotificationChannelManager.ALERTS_CHANNEL_ID,
                    title = context.getString(R.string.notification_summary_title),
                    text = context.getString(R.string.notification_summary_text),
                    subText = null,
                    chronometer = null,
                    progress = uiState.progress,
                    actions = emptyList(),
                    ongoing = false,
                    autoCancel = true,
                    onlyAlertOnce = false
                )
        }

    private fun mapChronometer(timer: NotificationTimer): ChronometerConfig? = when (timer) {
        is NotificationTimer.Running ->
            ChronometerConfig(
                baseTimeEpochMillis = timer.endTimeEpochMillis,
                countDown = true
            )
        is NotificationTimer.Overflow ->
            ChronometerConfig(
                baseTimeEpochMillis = timer.startTimeEpochMillis,
                countDown = true
            )
        is NotificationTimer.None,
        is NotificationTimer.Ready,
        is NotificationTimer.Finished -> null
    }

    private fun formatActiveExerciseText(
        uiState: TrainingNotificationUiState.ActiveExercise
    ): String {
        val parts =
            buildList {
                if (uiState.totalSets > 0) {
                    add(
                        context.getString(
                            R.string.session_set_progress_format,
                            uiState.currentSet,
                            uiState.totalSets
                        )
                    )
                }
                val holdSeconds = uiState.holdSeconds
                if (holdSeconds != null && holdSeconds > 0L) {
                    add(
                        context.getString(
                            R.string.session_target_hold_format,
                            formatRemainingTime(holdSeconds.seconds)
                        )
                    )
                } else if (uiState.reps > 0) {
                    add(
                        context.getString(
                            R.string.session_target_reps_format,
                            uiState.reps
                        )
                    )
                }
                uiState.weight?.takeIf { it.isPositive }?.let { weight ->
                    add(formatWeight(weight, uiState.weightUnit))
                }
            }
        return parts.joinToString(separator = SEGMENT_SEPARATOR)
    }

    private fun formatWeight(weight: Weight, unit: WeightUnit): String {
        val formattedValue = weight.toDouble(unit).formatUpToTwoDecimals()
        val formatRes =
            when (unit) {
                WeightUnit.KG -> SharedR.string.weight_kg_format
                WeightUnit.LBS -> SharedR.string.weight_lbs_format
            }
        return context.getString(formatRes, formattedValue)
    }

    private fun buildActiveExerciseActions(timer: NotificationTimer): List<ActionItem> {
        val timerAction =
            when (timer) {
                is NotificationTimer.Ready ->
                    ActionItem(
                        action = TrainingNotificationAction.START_TIMER,
                        iconRes = R.drawable.ic_play,
                        label = context.getString(R.string.notification_action_start_timer)
                    )
                is NotificationTimer.Running,
                is NotificationTimer.Overflow,
                is NotificationTimer.Finished ->
                    ActionItem(
                        action = TrainingNotificationAction.RESET_TIMER,
                        iconRes = R.drawable.ic_reset,
                        label = context.getString(R.string.notification_action_reset_timer)
                    )
                is NotificationTimer.None -> null
            }
        return buildList {
            timerAction?.let(::add)
            add(
                ActionItem(
                    action = TrainingNotificationAction.COMPLETE,
                    iconRes = R.drawable.ic_complete,
                    label = context.getString(R.string.notification_action_complete)
                )
            )
            add(
                ActionItem(
                    action = TrainingNotificationAction.SKIP_EXERCISE,
                    iconRes = R.drawable.ic_skip,
                    label = context.getString(R.string.notification_action_skip)
                )
            )
        }
    }

    private fun formatRestText(uiState: TrainingNotificationUiState.Rest): String {
        val nextSet = uiState.nextSet
        val nextTotalSets = uiState.nextTotalSets
        return if (nextSet != null && nextTotalSets != null && nextTotalSets > 0) {
            val setLabel =
                context.getString(
                    R.string.session_set_progress_format,
                    nextSet,
                    nextTotalSets
                )
            context.getString(
                R.string.notification_rest_up_next_with_set,
                uiState.nextExerciseName,
                setLabel
            )
        } else {
            context.getString(
                R.string.notification_rest_up_next,
                uiState.nextExerciseName
            )
        }
    }

    private fun createActionPendingIntent(action: TrainingNotificationAction): PendingIntent =
        synchronized(actionPendingIntents) {
            actionPendingIntents.getOrPut(action) {
                val intent =
                    Intent(context, TrainingNotificationActionReceiver::class.java).apply {
                        this.action = action.intentAction
                    }
                PendingIntent.getBroadcast(
                    context,
                    action.requestCode,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            }
        }

    private data class NotificationContent(
        val channelId: String,
        val title: String,
        val text: String,
        val subText: String?,
        val chronometer: ChronometerConfig?,
        val progress: NotificationProgress?,
        val actions: List<ActionItem>,
        val ongoing: Boolean,
        val autoCancel: Boolean = false,
        val onlyAlertOnce: Boolean = true,
        val accentColor: Int? = null,
        val highlightActiveSegmentColor: Int? = null,
        val shortCriticalText: String? = null
    )

    private data class ChronometerConfig(val baseTimeEpochMillis: Long, val countDown: Boolean)

    private data class ActionItem(
        val action: TrainingNotificationAction,
        @DrawableRes val iconRes: Int,
        val label: String
    )

    private companion object {
        const val SEGMENT_SEPARATOR = " • "
        val WORKOUT_SEGMENT_COLORS =
            intArrayOf(
                Color.rgb(69, 220, 21),
                Color.rgb(255, 167, 38),
                Color.rgb(66, 165, 245)
            )
        val REST_SEGMENT_COLOR = Color.rgb(38, 166, 154)
        val COMPLETED_SEGMENT_COLOR = Color.rgb(69, 220, 21)
        val OVERTIME_ACCENT_COLOR = Color.rgb(211, 47, 47)
        val MILESTONE_POINT_COLOR = Color.WHITE
    }
}
