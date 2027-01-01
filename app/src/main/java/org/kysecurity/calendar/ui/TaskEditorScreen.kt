package org.kysecurity.calendar.ui

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.view.TaskDraft
import org.kysecurity.calendar.core.view.TaskPriority
import org.kysecurity.calendar.core.view.TaskProblem
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Which picker the task editor has open, if any. */
private enum class TaskPicker { DUE_DATE, DUE_TIME }

/** The task editor for a new task (design §1.1), as Try demo shows it. Like the event editor, it says why it can't save. */
@Composable
fun TaskEditorScreen(initial: TaskDraft, canSave: Boolean, onSave: (TaskDraft) -> Unit, onCancel: () -> Unit) {
    var draft by rememberSaveable(stateSaver = TaskDraftSaver) { mutableStateOf(initial) }
    TaskEditorForm(
        draft, onDraft = { draft = it }, problems = draft.problems(), heading = stringResource(R.string.task_editor_new),
        saveReason = if (canSave) null else stringResource(R.string.editor_demo_saves_nothing),
        onSave = { onSave(draft) }, onCancel = onCancel,
    )
}

/**
 * Title, done, due date with an optional time, priority and notes. It keeps nothing itself: every change goes to
 * [onDraft]. The Go core builds the task from the draft's fields. The rest is as in [EventEditorForm].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskEditorForm(
    draft: TaskDraft,
    onDraft: (TaskDraft) -> Unit,
    problems: Set<TaskProblem>,
    heading: String,
    saveReason: String?,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    enabled: Boolean = true,
    top: @Composable () -> Unit = {},
) {
    var picker by rememberSaveable { mutableStateOf<TaskPicker?>(null) }
    val locale = LocalConfiguration.current.locales[0]
    val use24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val dateFormat = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    val timeFormat = remember(locale, use24Hour) { DateTimeFormatter.ofPattern(if (use24Hour) "HH:mm" else "h:mm a", locale) }
    BackHandler { if (enabled) onCancel() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onCancel, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.editor_cancel)) }
                Text(heading, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Button(
                    onClick = onSave,
                    enabled = enabled && saveReason == null && problems.isEmpty(),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("task-save"),
                ) { Text(stringResource(R.string.editor_save)) }
            }
            if (saveReason != null) {
                Text(
                    saveReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp).testTag("task-save-reason"),
                )
            }
            HorizontalDivider()
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                top()
                OutlinedTextField(
                    value = draft.title, onValueChange = { onDraft(draft.copy(title = it)) }, enabled = enabled,
                    label = { Text(stringResource(R.string.editor_title)) }, singleLine = true,
                    isError = TaskProblem.TITLE_TOO_LONG in problems,
                    modifier = Modifier.fillMaxWidth().testTag("task-title"),
                )
                // The whole row is the checkbox, so TalkBack reads "Done, checkbox, checked" (§10).
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = draft.done, enabled = enabled, role = Role.Checkbox, onValueChange = { onDraft(draft.copy(done = it)) })
                        .testTag("task-done"),
                ) {
                    Checkbox(checked = draft.done, onCheckedChange = null, enabled = enabled)
                    Text(stringResource(R.string.task_done), modifier = Modifier.padding(start = 12.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.task_due), modifier = Modifier.weight(1f))
                    val date = draft.dueDate?.format(dateFormat) ?: stringResource(R.string.task_no_due_date)
                    OutlinedButton(
                        onClick = { picker = TaskPicker.DUE_DATE }, enabled = enabled,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("task-due-date").semantics { stateDescription = date },
                    ) { Text(date) }
                    if (draft.dueDate != null) {
                        val time = draft.dueTime?.format(timeFormat) ?: stringResource(R.string.task_add_time)
                        OutlinedButton(
                            onClick = { picker = TaskPicker.DUE_TIME }, enabled = enabled,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("task-due-time").semantics { stateDescription = time },
                        ) { Text(time) }
                    }
                }
                if (draft.dueDate != null) {
                    TextButton(
                        onClick = { onDraft(draft.copy(dueDate = null, dueTime = null)) }, enabled = enabled,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("task-clear-due"),
                    ) { Text(stringResource(R.string.task_clear_due)) }
                }
                if (TaskProblem.REPEAT_NEEDS_DATE in problems) {
                    Text(
                        stringResource(R.string.task_repeat_needs_date), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("task-error-date"),
                    )
                }
                Text(stringResource(R.string.task_priority), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TaskPriority.entries.forEach { p ->
                        FilterChip(
                            selected = draft.priority == p,
                            onClick = { onDraft(draft.copy(priority = p)) }, enabled = enabled,
                            label = { Text(stringResource(priorityLabel(p))) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("priority-${p.name}"),
                        )
                    }
                }
                OutlinedTextField(
                    value = draft.notes, onValueChange = { onDraft(draft.copy(notes = it)) }, enabled = enabled,
                    label = { Text(stringResource(R.string.editor_notes)) }, minLines = 3,
                    isError = TaskProblem.NOTES_TOO_LONG in problems,
                    modifier = Modifier.fillMaxWidth().testTag("task-notes"),
                )
                if (TaskProblem.CONTROL_CHARACTERS in problems) {
                    Text(stringResource(R.string.editor_control_characters), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    when (picker) {
        TaskPicker.DUE_DATE -> {
            val state = rememberDatePickerState(
                initialSelectedDateMillis = (draft.dueDate ?: LocalDate.now(draft.zone)).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            )
            DatePickerDialog(
                onDismissRequest = { picker = null },
                confirmButton = {
                    TextButton(onClick = {
                        state.selectedDateMillis?.let { ms -> onDraft(draft.copy(dueDate = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate())) }
                        picker = null
                    }) { Text(stringResource(R.string.editor_ok)) }
                },
                dismissButton = { TextButton(onClick = { picker = null }) { Text(stringResource(R.string.editor_cancel)) } },
            ) { DatePicker(state = state) }
        }
        TaskPicker.DUE_TIME -> {
            val t = draft.dueTime ?: LocalTime.of(17, 0)
            val state = rememberTimePickerState(t.hour, t.minute, use24Hour)
            AlertDialog(
                onDismissRequest = { picker = null },
                confirmButton = {
                    TextButton(onClick = {
                        onDraft(draft.copy(dueTime = LocalTime.of(state.hour, state.minute)))
                        picker = null
                    }) { Text(stringResource(R.string.editor_ok)) }
                },
                dismissButton = { TextButton(onClick = { picker = null }) { Text(stringResource(R.string.editor_cancel)) } },
                text = { TimePicker(state = state) },
            )
        }
        null -> Unit
    }
}

private fun priorityLabel(p: TaskPriority) = when (p) {
    TaskPriority.NONE -> R.string.priority_none
    TaskPriority.HIGH -> R.string.priority_high
    TaskPriority.MEDIUM -> R.string.priority_medium
    TaskPriority.LOW -> R.string.priority_low
}

/** A new task, due on [day] with no time, in [zone]. */
fun newTaskDraft(day: LocalDate, zone: ZoneId): TaskDraft = TaskDraft(dueDate = day, zone = zone)

/** Saves a [TaskDraft] as plain values in the saved-instance state. */
val TaskDraftSaver: Saver<TaskDraft, Any> = listSaver(
    save = { d ->
        listOf(d.title, d.notes, d.dueDate?.toString() ?: "", d.dueTime?.toString() ?: "", d.zone.id, d.done, d.priority.name, d.parent ?: "")
    },
    restore = { v ->
        TaskDraft(
            title = v[0] as String, notes = v[1] as String,
            dueDate = (v[2] as String).takeIf { it.isNotEmpty() }?.let(LocalDate::parse),
            dueTime = (v[3] as String).takeIf { it.isNotEmpty() }?.let(LocalTime::parse),
            zone = ZoneId.of(v[4] as String), done = v[5] as Boolean,
            priority = TaskPriority.valueOf(v[6] as String),
            parent = (v[7] as String).takeIf { it.isNotEmpty() },
        )
    },
)
