package org.kysecurity.calendar.ui

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.view.DraftProblem
import org.kysecurity.calendar.core.view.EditScope
import org.kysecurity.calendar.core.view.EventDraft
import org.kysecurity.calendar.core.view.RepeatPreset
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.WeekFields

/** Which picker is open, if any. */
private enum class Picker { START_DATE, START_TIME, END_DATE, END_TIME, ZONE }

/**
 * The event editor for a new event (design §1.1), as Try demo shows it. [canSave] is false until this phone
 * can seal and sign, and the form says so.
 */
@Composable
fun EventEditorScreen(initial: EventDraft, canSave: Boolean, onSave: (EventDraft) -> Unit, onCancel: () -> Unit) {
    // Saved across configuration changes (rotation, font scale, locale), so nothing typed is lost.
    var draft by rememberSaveable(stateSaver = EventDraftSaver) { mutableStateOf(initial) }
    EventEditorForm(
        draft, onDraft = { draft = it }, heading = stringResource(R.string.editor_new_event),
        saveReason = if (canSave) null else stringResource(R.string.editor_save_after_setup),
        onSave = { onSave(draft) }, onCancel = onCancel,
    )
}

/**
 * Title, all-day, start and end, time zone, repeat presets, location and notes. It keeps nothing itself: every
 * change goes to [onDraft]. The Go core builds the event from the draft's fields.
 *
 * [stored] is the event being edited, null for a new one, and [scope] which of its dates the edit is about; one
 * date has no repeat of its own. [enabled] is false while a save has no clear answer. [saveReason] says why Save is
 * off. [top] stands above the fields.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EventEditorForm(
    draft: EventDraft,
    onDraft: (EventDraft) -> Unit,
    heading: String,
    saveReason: String?,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    stored: EventDraft? = null,
    scope: EditScope = EditScope.ALL,
    enabled: Boolean = true,
    top: @Composable () -> Unit = {},
) {
    var picker by rememberSaveable { mutableStateOf<Picker?>(null) }
    val locale = LocalConfiguration.current.locales[0]
    val use24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val dateFormat = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    val timeFormat = remember(locale, use24Hour) { DateTimeFormatter.ofPattern(if (use24Hour) "HH:mm" else "h:mm a", locale) }
    // One set by a calendar with other limits blocks nothing while it stays as it is.
    val problems = if (draft == stored) emptySet() else draft.problems()
    // System Back leaves the editor the way Cancel does, instead of finishing the activity.
    BackHandler { if (enabled) onCancel() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onCancel, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.editor_cancel)) }
                Text(heading, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Button(
                    onClick = onSave,
                    enabled = enabled && saveReason == null && problems.isEmpty(),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("editor-save"),
                ) { Text(stringResource(R.string.editor_save)) }
            }
            if (saveReason != null) {
                Text(
                    saveReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp).testTag("editor-save-reason"),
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
                    isError = DraftProblem.TITLE_TOO_LONG in problems,
                    modifier = Modifier.fillMaxWidth().testTag("editor-title"),
                )
                // The whole row is the switch, so TalkBack reads "All day, switch, on" (§10).
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = draft.allDay, enabled = enabled, role = Role.Switch, onValueChange = { onDraft(draft.copy(allDay = it)) })
                        .testTag("editor-all-day"),
                ) {
                    Text(stringResource(R.string.editor_all_day), modifier = Modifier.weight(1f))
                    Switch(checked = draft.allDay, onCheckedChange = null, enabled = enabled)
                }
                WhenRow(
                    stringResource(R.string.editor_starts), draft.startDate.format(dateFormat),
                    if (draft.allDay) null else draft.startTime.format(timeFormat),
                    { picker = Picker.START_DATE }, { picker = Picker.START_TIME }, "editor-start", enabled,
                )
                WhenRow(
                    stringResource(R.string.editor_ends), draft.endDate.format(dateFormat),
                    if (draft.allDay) null else draft.endTime.format(timeFormat),
                    { picker = Picker.END_DATE }, { picker = Picker.END_TIME }, "editor-end", enabled,
                )
                if (DraftProblem.ENDS_BEFORE_START in problems) {
                    Text(
                        stringResource(R.string.editor_ends_before_start),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("editor-error-order"),
                    )
                }
                if (!draft.allDay) {
                    OutlinedButton(
                        onClick = { picker = Picker.ZONE }, enabled = enabled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("editor-zone"),
                    ) { Text(stringResource(R.string.editor_zone, draft.zone.id)) }
                }
                if (scope == EditScope.ALL) RepeatFields(draft, onDraft, stored, enabled)
                OutlinedTextField(
                    value = draft.location, onValueChange = { onDraft(draft.copy(location = it)) }, enabled = enabled,
                    label = { Text(stringResource(R.string.editor_location)) }, singleLine = true,
                    isError = DraftProblem.LOCATION_TOO_LONG in problems,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.notes, onValueChange = { onDraft(draft.copy(notes = it)) }, enabled = enabled,
                    label = { Text(stringResource(R.string.editor_notes)) }, minLines = 3,
                    isError = DraftProblem.NOTES_TOO_LONG in problems,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (DraftProblem.CONTROL_CHARACTERS in problems) {
                    Text(stringResource(R.string.editor_control_characters), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    when (picker) {
        Picker.START_DATE, Picker.END_DATE -> {
            val start = picker == Picker.START_DATE
            val state = rememberDatePickerState(initialSelectedDateMillis = (if (start) draft.startDate else draft.endDate).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            DatePickerDialog(
                onDismissRequest = { picker = null },
                confirmButton = {
                    TextButton(onClick = {
                        state.selectedDateMillis?.let { ms ->
                            val d = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                            // Moving the start keeps the length; the end never moves on its own.
                            onDraft(if (start) draft.withStartDate(d) else draft.copy(endDate = d))
                        }
                        picker = null
                    }) { Text(stringResource(R.string.editor_ok)) }
                },
                dismissButton = { TextButton(onClick = { picker = null }) { Text(stringResource(R.string.editor_cancel)) } },
            ) { DatePicker(state = state) }
        }
        Picker.START_TIME, Picker.END_TIME -> {
            val start = picker == Picker.START_TIME
            val t = if (start) draft.startTime else draft.endTime
            val state = rememberTimePickerState(t.hour, t.minute, use24Hour)
            AlertDialog(
                onDismissRequest = { picker = null },
                confirmButton = {
                    TextButton(onClick = {
                        val chosen = LocalTime.of(state.hour, state.minute)
                        onDraft(if (start) draft.withStartTime(chosen) else draft.copy(endTime = chosen))
                        picker = null
                    }) { Text(stringResource(R.string.editor_ok)) }
                },
                dismissButton = { TextButton(onClick = { picker = null }) { Text(stringResource(R.string.editor_cancel)) } },
                text = { TimePicker(state = state) },
            )
        }
        Picker.ZONE -> ZonePicker(draft.zone, onPick = { onDraft(draft.copy(zone = it)); picker = null }, onDismiss = { picker = null })
        null -> Unit
    }
}

/** Keeps the event's length when its start date moves. */
internal fun EventDraft.withStartDate(d: LocalDate): EventDraft {
    val days = java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate)
    // The one weekday of a weekly event is the day it starts on, and goes with it.
    val moved = if (weekdays == setOf(startDate.dayOfWeek)) setOf(d.dayOfWeek) else weekdays
    return copy(startDate = d, endDate = d.plusDays(days), weekdays = moved)
}

/** Keeps the event's length when its start time moves, carrying into the next day if needed. */
internal fun EventDraft.withStartTime(t: LocalTime): EventDraft {
    val length = java.time.Duration.between(startDate.atTime(startTime), endDate.atTime(endTime))
    val end = startDate.atTime(t).plus(length)
    return copy(startTime = t, endDate = end.toLocalDate(), endTime = end.toLocalTime())
}

/** The presets, and the weekdays of a weekly event. A rule that no preset says stays, and nothing is offered in its place. */
@Composable
private fun RepeatFields(draft: EventDraft, onDraft: (EventDraft) -> Unit, stored: EventDraft?, enabled: Boolean) {
    Text(stringResource(R.string.editor_repeat), style = MaterialTheme.typography.labelLarge)
    if (draft.repeat == RepeatPreset.CUSTOM) {
        Text(stringResource(R.string.editor_repeat_kept), style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("repeat-kept"))
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (RepeatPreset.entries - RepeatPreset.CUSTOM).forEach { p ->
            FilterChip(
                selected = draft.repeat == p,
                onClick = {
                    val days = if (p == RepeatPreset.WEEKLY && draft.weekdays.isEmpty()) setOf(draft.startDate.dayOfWeek) else draft.weekdays
                    onDraft(draft.copy(repeat = p, weekdays = if (p == draft.repeat) draft.weekdays else days))
                },
                enabled = enabled,
                label = { Text(stringResource(repeatLabel(p))) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("repeat-${p.name}"),
            )
        }
    }
    if (draft.repeat == RepeatPreset.WEEKLY) {
        val locale = LocalConfiguration.current.locales[0]
        val first = WeekFields.of(locale).firstDayOfWeek
        val fixed = draft.fixedDay(stored)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            (0L until 7L).map { first.plus(it) }.forEach { d ->
                val on = d in draft.weekdays || d == fixed
                FilterChip(
                    selected = on,
                    onClick = { onDraft(draft.copy(weekdays = if (on) draft.weekdays - d else draft.weekdays + d)) },
                    // An event always repeats on the day it starts.
                    enabled = enabled && d != fixed,
                    label = { Text(d.getDisplayName(TextStyle.SHORT, locale)) },
                    modifier = Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = d.getDisplayName(TextStyle.FULL, locale) }
                        .testTag("weekday-${d.name}"),
                )
            }
        }
    }
}

private fun repeatLabel(p: RepeatPreset) = when (p) {
    RepeatPreset.NONE -> R.string.repeat_none
    RepeatPreset.DAILY -> R.string.repeat_daily
    RepeatPreset.WEEKLY -> R.string.repeat_weekly
    RepeatPreset.MONTHLY -> R.string.repeat_monthly
    RepeatPreset.YEARLY -> R.string.repeat_yearly
    RepeatPreset.CUSTOM -> R.string.editor_repeat_kept
}

@Composable
private fun WhenRow(label: String, date: String, time: String?, onDate: () -> Unit, onTime: () -> Unit, tag: String, enabled: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, modifier = Modifier.weight(1f))
        OutlinedButton(
            onClick = onDate, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp).testTag("$tag-date").semantics { stateDescription = date },
        ) { Text(date) }
        if (time != null) {
            OutlinedButton(
                onClick = onTime, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp).testTag("$tag-time").semantics { stateDescription = time },
            ) { Text(time) }
        }
    }
}

/** Every zone the platform knows, filtered as the person types. */
@Composable
private fun ZonePicker(current: ZoneId, onPick: (ZoneId) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val all = remember { ZoneId.getAvailableZoneIds().filter { '/' in it && !it.startsWith("Etc/") }.sorted() + "UTC" }
    val shown = all.filter { it.contains(query.trim().replace(' ', '_'), ignoreCase = true) }.take(200)
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.editor_cancel)) } },
        title = { Text(stringResource(R.string.editor_zone, current.id)) },
        text = {
            Column {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    label = { Text(stringResource(R.string.editor_zone_search)) },
                    modifier = Modifier.fillMaxWidth().testTag("zone-search"),
                )
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(shown, key = { it }) { id ->
                        TextButton(
                            onClick = { onPick(ZoneId.of(id)) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("zone-$id"),
                        ) { Text(id.replace('_', ' '), modifier = Modifier.fillMaxWidth()) }
                    }
                }
            }
        },
    )
}

/** A new draft for [day]: the next whole hour today, otherwise 09:00, one hour long, in [zone]. */
fun newDraft(day: LocalDate, zone: ZoneId, now: java.time.ZonedDateTime = java.time.ZonedDateTime.now(zone)): EventDraft {
    val start = if (day == now.toLocalDate() && now.hour < 23) LocalTime.of(now.hour + 1, 0) else LocalTime.of(9, 0)
    val end = day.atTime(start).plusHours(1)
    return EventDraft(startDate = day, startTime = start, endDate = end.toLocalDate(), endTime = end.toLocalTime(), zone = zone)
}

/** Saves an [EventDraft] as plain values in the saved-instance state. */
val EventDraftSaver: Saver<EventDraft, Any> = listSaver(
    save = { d ->
        listOf(
            d.title, d.location, d.notes, d.allDay, d.startDate.toString(), d.startTime.toString(),
            d.endDate.toString(), d.endTime.toString(), d.zone.id, d.repeat.name, d.weekdays.map { it.name },
        )
    },
    restore = { v ->
        EventDraft(
            title = v[0] as String, location = v[1] as String, notes = v[2] as String, allDay = v[3] as Boolean,
            startDate = LocalDate.parse(v[4] as String), startTime = LocalTime.parse(v[5] as String),
            endDate = LocalDate.parse(v[6] as String), endTime = LocalTime.parse(v[7] as String),
            zone = ZoneId.of(v[8] as String), repeat = RepeatPreset.valueOf(v[9] as String),
            weekdays = (v[10] as List<*>).map { java.time.DayOfWeek.valueOf(it as String) }.toSet(),
        )
    },
)

/** A [Saver] for a nullable value: null saves as nothing. */
fun <T : Any> Saver<T, Any>.nullable(): Saver<T?, Any> = Saver(
    save = { v -> v?.let { with(this) { save(it) } } },
    restore = { restore(it) },
)
