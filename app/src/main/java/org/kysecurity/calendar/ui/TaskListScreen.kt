package org.kysecurity.calendar.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.StoredTask
import org.kysecurity.calendar.core.view.TaskItem
import org.kysecurity.calendar.core.view.TaskList
import java.time.Instant
import java.time.ZoneId

/**
 * The tasks still to do and, when asked for, the done ones. [tasks] is null until they were read. A task that
 * [canTick] says no to keeps its box, which does nothing.
 */
@Composable
internal fun TaskListScreen(
    tasks: List<TaskItem>?,
    now: Instant,
    zone: ZoneId,
    canTick: (TaskItem) -> Boolean,
    onTick: (TaskItem) -> Unit,
    onOpen: (TaskItem) -> Unit,
    onNew: () -> Unit,
    onBack: () -> Unit,
) {
    var showDone by rememberSaveable { mutableStateOf(false) }
    val open = remember(tasks) { TaskList.open(tasks.orEmpty()) }
    val done = remember(tasks) { TaskList.done(tasks.orEmpty()) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("tasks-back")) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.tasks_back))
                }
                Text(stringResource(R.string.tasks_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
                IconButton(onClick = onNew, modifier = Modifier.testTag("tasks-new")) { Icon(Icons.Filled.Add, stringResource(R.string.task_editor_new)) }
            }
            HorizontalDivider()
            LazyColumn(Modifier.fillMaxSize().testTag("tasks")) {
                if (open.isEmpty()) {
                    item { Text(stringResource(if (tasks == null) R.string.calendars_opening else R.string.tasks_empty), Modifier.padding(16.dp)) }
                }
                items(open, key = { "${it.id.calendar}/${it.id.name}" }) { TaskRow(it, now, zone, canTick(it), onTick, onOpen) }
                if (done.isNotEmpty()) {
                    item {
                        TextButton(onClick = { showDone = !showDone }, modifier = Modifier.heightIn(min = 48.dp).testTag("tasks-show-done")) {
                            Text(stringResource(R.string.tasks_done, done.size))
                        }
                    }
                }
                if (showDone) items(done, key = { "${it.id.calendar}/${it.id.name}" }) { TaskRow(it, now, zone, canTick(it), onTick, onOpen) }
            }
        }
    }
}

@Composable
private fun TaskRow(item: TaskItem, now: Instant, zone: ZoneId, canTick: Boolean, onTick: (TaskItem) -> Unit, onOpen: (TaskItem) -> Unit) {
    val context = LocalContext.current
    val task = item.task
    val title = task.title.ifBlank { stringResource(R.string.tasks_untitled) }
    val tick = stringResource(R.string.tasks_mark_done, title)
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked = task.done, onCheckedChange = { onTick(item) }, enabled = canTick,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = tick }.testTag("tick-${item.id.name}"),
        )
        Column(Modifier.weight(1f).heightIn(min = 48.dp).clickable { onOpen(item) }.padding(8.dp).testTag("task-${item.id.name}")) {
            Text(title, textDecoration = if (task.done) TextDecoration.LineThrough else null)
            task.due?.let {
                val late = TaskList.overdue(task, now)
                Text(
                    stringResource(if (late) R.string.task_overdue else R.string.task_due_on, dueText(context, it, zone)),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (late) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(item.calendar, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun dueText(context: Context, due: StoredTask.Due, zone: ZoneId): String = whenText(
    context,
    when (due) {
        is StoredTask.Due.Day -> Occurrence.AllDay(due.date, due.date.plusDays(1))
        is StoredTask.Due.At -> Occurrence.Timed(due.moment, due.moment)
    },
    zone,
)
