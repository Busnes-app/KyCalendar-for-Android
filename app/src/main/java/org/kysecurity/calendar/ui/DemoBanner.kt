package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.view.EventDraft
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.TaskDraft
import java.time.LocalDate
import java.time.ZoneId

/** Try demo's header: says nothing leaves the phone, and offers the way out. */
@Composable
fun DemoBanner(onExit: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.brand_name), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.demo_mode_device),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onExit, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.demo_exit))
        }
    }
}

/**
 * Try demo's calendar and its event and task editors. The calendar's saved state (view and date)
 * lives in a [rememberSaveableStateHolder] while an editor covers it, so Cancel or Back returns to
 * the view and day the person was browsing.
 */
@Composable
fun DemoCalendarHost(occurrences: List<Occurrence>, today: LocalDate, zone: ZoneId, onExit: () -> Unit) {
    val holder = rememberSaveableStateHolder()
    var editing by rememberSaveable(stateSaver = EventDraftSaver.nullable()) { mutableStateOf<EventDraft?>(null) }
    var editingTask by rememberSaveable(stateSaver = TaskDraftSaver.nullable()) { mutableStateOf<TaskDraft?>(null) }
    val draft = editing
    val task = editingTask
    if (draft != null) {
        EventEditorScreen(draft, canSave = false, onSave = {}, onCancel = { editing = null })
    } else if (task != null) {
        TaskEditorScreen(task, canSave = false, onSave = {}, onCancel = { editingTask = null })
    } else {
        holder.SaveableStateProvider("calendar") {
            CalendarScreen(
                occurrences, today, zone,
                header = { DemoBanner(onExit = onExit) },
                onNewEvent = { day -> editing = newDraft(day, zone) },
                onNewTask = { day -> editingTask = newTaskDraft(day, zone) },
            )
        }
    }
}
