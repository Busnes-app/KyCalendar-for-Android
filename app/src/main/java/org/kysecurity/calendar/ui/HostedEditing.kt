package org.kysecurity.calendar.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.edit.Edit
import org.kysecurity.calendar.core.edit.EditSession
import org.kysecurity.calendar.core.edit.Problem
import org.kysecurity.calendar.core.edit.Step
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EditScope
import org.kysecurity.calendar.core.view.EventDraft
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.RepeatPreset
import org.kysecurity.calendar.core.view.StoredEntry
import org.kysecurity.calendar.core.view.StoredEvent
import org.kysecurity.calendar.core.view.StoredTask
import org.kysecurity.calendar.core.view.TaskDraft
import org.kysecurity.calendar.core.view.TaskExtra
import org.kysecurity.calendar.core.view.TaskItem

/** What changing the signed-in account's entries needs. The properties are read while composing. */
internal interface Editing {
    /** The calendars a new entry can go in; the first one is offered. */
    val places: List<Place>

    /** This sign-in has no key to sign changes with; a new one brings it. */
    val signInAgain: Boolean

    /** Every task of the calendars that open; null until they were read. */
    val tasks: List<TaskItem>?

    /** Why nothing in [calendar] can be changed now; null when it can. */
    fun lock(calendar: String): EditLock?

    /** The entry as it is stored here; null when it isn't there any more. */
    suspend fun entry(id: EventId): OpenedEntry?

    /** A version the server gave, opened. */
    suspend fun open(served: ServerObject): OpenedEntry

    /** To change [base], or for a new [component] in [calendar]. */
    fun session(calendar: String, base: ServerObject?, component: String = base!!.component): EditSession

    /** What is being changed. One at a time: another one can't [begin] before it is at its [end]. */
    val work: Work?
    fun begin(work: Work): Boolean

    /** Keeps its text on this phone, sealed. Blocks. False when it couldn't. */
    fun keep(work: Work): Boolean
    fun keepSoon(work: Work)

    /** Whether the last [keep] could. */
    val keeping: Boolean

    /** Saved or given up: [work] goes once its text is off this phone. A text given up stays, [Work.stuck], when that fails. */
    fun end(work: Work)

    /** The server may have something newer than the lists here. */
    fun refresh()
}

data class Place(val id: String, val name: String)

/** [entry] is null when it can't be read. */
class OpenedEntry(val served: ServerObject, val entry: StoredEntry?) {
    val lock: EditLock? get() = if (entry == null) EditLock.UNREADABLE else entry.lock
}

/**
 * One thing being changed, for [account]. It outlasts a locked screen, and as [WorkDraft] also the app.
 * [lost]: the version it began from doesn't open any more. [restored]: from an earlier run of the app.
 */
internal sealed class Work(val account: String, session: EditSession, place: String, val lost: Boolean = false, protected val restored: Boolean = false) {
    /** There is text that isn't saved. */
    abstract val changed: Boolean

    /** What saving does; null when there is nothing to save. */
    abstract fun edit(): Edit?

    /** Changes with everything [WorkDraft] keeps of the text. */
    abstract val text: Any

    var session by mutableStateOf(session)
        private set
    var place by mutableStateOf(place)
        private set

    /** From the tap that sends it until that is over. */
    var sending by mutableStateOf(false)
        private set

    /** Given up or saved: from then until its text is off this phone. */
    var ending by mutableStateOf(false)
        private set

    /** Its text couldn't be taken off this phone, so it is still here. */
    var stuck by mutableStateOf(false)
        private set

    /** Whether it can be changed, as of now and not as of what is on screen: what is sent is what was there at the tap. */
    val open get() = !sending && !ending && session.step.value is Step.Editing

    /** Does [change] to the text, unless it is being sent. */
    fun type(change: () -> Unit) { if (open) change() }

    /** On the main thread, at the tap. False when an earlier one is still under way; else [sent] has to follow. */
    fun send(): Boolean {
        if (sending || ending) return false
        sending = true
        return true
    }
    fun sent() { sending = false }

    fun leave() {
        ending = true
        stuck = false
    }
    fun stay() {
        ending = false
        stuck = true
    }

    /** To another calendar, for an entry that was never sent. */
    fun move(to: String, by: EditSession) {
        place = to
        session = by
    }
}

internal class EventWork(
    account: String, session: EditSession, place: String, val entry: StoredEvent?, val recurrenceId: String,
    val time: Occurrence.When?, val viewer: ZoneId, new: EventDraft?, lost: Boolean = false, restored: Boolean = false,
) : Work(account, session, place, lost, restored) {
    val scopes = entry?.scopes(recurrenceId) ?: listOf(EditScope.ALL)
    var scope by mutableStateOf(scopes.first())
        private set
    var stored by mutableStateOf(from(scope))
        private set
    var draft by mutableStateOf(stored ?: new!!)
    private val begun = draft
    override val changed get() = restored || draft != (stored ?: begun)
    override val text get() = Triple(draft, scope, place)

    private fun from(scope: EditScope) = entry?.draft(scope, recurrenceId, entry.time(scope, recurrenceId) ?: time!!, viewer)

    fun about(next: EditScope) {
        val now = from(next) ?: return
        draft = draft.rescope(stored!!, now)
        stored = now
        scope = next
    }

    override fun edit() = Edit.Write(draft.toFields(stored), if (entry == null) null else scope, if (scope == EditScope.THIS) recurrenceId else "")
}

internal class TaskWork(account: String, session: EditSession, place: String, val task: StoredTask?, initial: TaskDraft,
    lost: Boolean = false, restored: Boolean = false,
) : Work(account, session, place, lost, restored) {
    val stored = if (task == null) null else initial
    private val begun = initial
    var draft by mutableStateOf(initial)
    override val changed get() = restored || draft != begun
    override val text get() = draft to place

    /** Null when there is nothing to save. */
    override fun edit(): Edit.Write? = (if (stored == null) draft.toFields() else draft.toPatch(stored))?.let { Edit.Write(it) }

    /** This text over [theirs]; null when it says the same. */
    fun over(theirs: StoredTask): Edit.Write? = draft.toPatch(theirs.draft(draft.zone))?.let { Edit.Write(it) }
}

/** A deletion or a tick, without an editor. */
internal class QuickWork(account: String, session: EditSession, place: String, val edit: Edit) : Work(account, session, place) {
    override val changed get() = false
    override val text get() = Unit
    override fun edit() = edit
}

/** While typing, the text is kept at most this long after a change. */
private const val KEEP_EVERY_MS = 1_000L

/** After these the lists here, or the keys, are behind the server. */
private val BEHIND = setOf(Problem.KEYS_CHANGED, Problem.CALENDAR_GONE, Problem.READ_ONLY)

/** Shows [work] until it is saved or left ([onDone]). Its texts stay in [work] meanwhile. */
@Composable
internal fun WorkHost(work: Work, editing: Editing, onSignIn: () -> Unit) {
    val onDone = { editing.end(work) }
    val io = rememberCoroutineScope()
    val step by work.session.step.collectAsState()
    var theirs by remember(work) { mutableStateOf<OpenedEntry?>(null) }
    var leaving by remember(work) { mutableStateOf(false) }
    // Kept before the first request, so that no text goes with an app that ends meanwhile. Looking something up
    // goes on without; nothing is sent unless the session's own keep succeeds.
    // The text can't change from the tap on, and each caller takes it at the tap.
    fun run(what: EditSession.() -> Unit) {
        if (!work.send()) return
        io.launch(Dispatchers.IO) { editing.keep(work); work.session.what() }.invokeOnCompletion { work.sent() }
    }
    SideEffect { work.session.keep = { editing.keep(work) } }

    LaunchedEffect(work, work.session) {
        var begun = false
        snapshotFlow { work.text }.combine(work.session.step) { _, at -> at }.conflate().collect { at ->
            // While it works, the session keeps it itself.
            if (at == Step.Working || at == Step.Saved || !begun && !work.changed && at == Step.Editing()) return@collect
            begun = true
            withContext(Dispatchers.IO) { editing.keep(work) }
            delay(KEEP_EVERY_MS)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { if (work.changed) editing.keepSoon(work) }

    LaunchedEffect(work, step) {
        val now = step
        theirs = if (now is Step.Conflict) editing.open(now.theirs) else null
        if (now == Step.Saved) {
            editing.refresh()
            onDone()
        } else if (now is Step.Editing && now.problem in BEHIND) {
            editing.refresh()
        }
    }
    val edit = work.edit()
    val changed = work.changed
    val leave = { if (changed) leaving = true else onDone() }
    val save = {
        if (work.open) {
            val now = work.edit()
            // An unchanged entry isn't written again.
            val same = work is EventWork && work.entry != null && !work.changed && work.session.step.value == Step.Editing()
            if (now == null || same) onDone() else run { save(now) }
        }
    }
    val typing = step is Step.Editing && !work.sending && !work.ending
    val context = LocalContext.current
    val text = (work as? EventWork)?.draft?.let { copyText(it.title, it.location, it.notes) }
        ?: (work as? TaskWork)?.draft?.let { copyText(it.title, it.notes) }
    val onCopy = text?.let { { copy(context, it) } }
    val lock = if (work.lost) EditLock.UNREADABLE else editing.lock(work.place)
    val top: @Composable () -> Unit = {
        StepText(step)
        if (!editing.keeping) {
            Text(stringResource(R.string.problem_not_kept), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("editor-not-kept"))
        }
        if (work.stuck) {
            Text(stringResource(R.string.problem_not_discarded), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("editor-not-discarded"))
        }
        if (lock == EditLock.SIGN_IN || (step as? Step.Editing)?.problem == Problem.SESSION) {
            DialogButton(R.string.action_sign_in_again, "editor-sign-in", onClick = onSignIn)
        }
        if (onCopy != null && (lock != null || (step as? Step.Editing)?.problem != null)) DialogButton(R.string.editor_copy, "editor-copy", onClick = onCopy)
    }
    val move = { to: String -> work.type { work.move(to, editing.session(to, null, if (work is TaskWork) WorkDraft.TASK else WorkDraft.EVENT)) } }

    when (work) {
        is EventWork -> EventEditorForm(
            work.draft, onDraft = { work.type { work.draft = it } },
            heading = stringResource(if (work.entry == null) R.string.editor_new_event else R.string.editor_edit_event),
            saveReason = lock?.let { stringResource(lockText(it)) },
            onSave = save, onCancel = leave, stored = work.stored, scope = work.scope, enabled = typing,
            top = {
                top()
                if (work.entry == null) Places(editing, work.place, typing && canMove(step)) { move(it) }
                if (work.scopes.size > 1) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        work.scopes.forEach { s ->
                            FilterChip(
                                selected = work.scope == s, onClick = { work.type { work.about(s) } }, enabled = typing,
                                label = { Text(stringResource(if (s == EditScope.THIS) R.string.editor_scope_this else R.string.editor_scope_all)) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("scope-${s.name}"),
                            )
                        }
                    }
                }
                val stored = work.stored
                if (work.scope == EditScope.ALL && stored != null && stored.repeat != RepeatPreset.NONE && !work.draft.sameSeries(stored)) {
                    Text(
                        stringResource(R.string.editor_move_all), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("editor-move-all"),
                    )
                }
            },
        )
        is TaskWork -> TaskEditorForm(
            work.draft, onDraft = { work.type { work.draft = it } },
            problems = work.task?.problems(work.draft) ?: work.draft.problems(),
            heading = stringResource(if (work.task == null) R.string.task_editor_new else R.string.editor_edit_task),
            saveReason = lock?.let { stringResource(lockText(it)) },
            onSave = save, onCancel = leave, enabled = typing,
            top = {
                top()
                if (work.task == null) Places(editing, work.place, typing && canMove(step)) { move(it) }
                work.task?.let { TaskNotes(it) }
            },
        )
        is QuickWork -> Unit
    }

    StepDialogs(
        step, theirs,
        quick = work is QuickWork,
        deleting = edit == Edit.Delete || edit is Edit.DropOccurrence,
        canSave = lock == null,
        onCheck = { io.launch(Dispatchers.IO) { work.session.check() } },
        onSaveOver = {
            val other = theirs?.entry
            val over = if (work is TaskWork && other is StoredTask) work.over(other) else work.edit()
            if (over == null) onDone() else run { saveOver(over) }
        },
        onSaveAsNew = {
            val new = when (work) {
                is EventWork -> work.draft.asNew().toFields()
                is TaskWork -> work.draft.toFields()
                is QuickWork -> null
            }
            new?.let { run { saveAsNew(Edit.Write(it)) } }
        },
        onCopy = onCopy,
        onLeave = {
            if (step !is Step.Editing) editing.refresh()
            // Nobody knows yet whether the text was saved, so it isn't given up unasked.
            if (step == Step.Unknown && work !is QuickWork) leaving = true else onDone()
        },
    )
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text(stringResource(R.string.editor_discard_title)) },
            text = { Text(stringResource(R.string.editor_discard_body)) },
            confirmButton = { DialogButton(R.string.editor_discard, "discard") { leaving = false; onDone() } },
            dismissButton = { DialogButton(R.string.editor_stay, "stay") { leaving = false } },
        )
    }
}

/** After a try that may still arrive, the entry stays where it was sent. */
private fun canMove(step: Step) = step is Step.Editing && step.problem != Problem.NOT_SAVED

@Composable
private fun StepText(step: Step) {
    val problem = (step as? Step.Editing)?.problem
    val text = if (problem != null) problemText(problem) else if (step == Step.Working) R.string.editor_working else return
    Text(
        stringResource(text), color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("editor-step").semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** Nothing to choose with a single calendar. */
@Composable
private fun Places(editing: Editing, chosen: String, enabled: Boolean, onPick: (String) -> Unit) {
    if (editing.places.size < 2) return
    Text(stringResource(R.string.editor_calendar), style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        editing.places.forEach { p ->
            FilterChip(
                selected = p.id == chosen, onClick = { if (p.id != chosen) onPick(p.id) }, enabled = enabled, label = { Text(p.name) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("place-${p.id}"),
            )
        }
    }
}

/** What the form doesn't show, by name: an edit keeps it. */
@Composable
private fun TaskNotes(task: StoredTask) {
    if (task.extras.isEmpty()) return
    val names = task.extras.map { stringResource(extraText(it)) }.joinToString(", ")
    Text(stringResource(R.string.task_kept, names), style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("task-kept"))
    if (task.repeats) Text(stringResource(R.string.task_repeat_done), style = MaterialTheme.typography.bodySmall)
}

/**
 * What the person decides when a save or deletion didn't simply work. Nothing is chosen for them: these close only
 * by a button. [quick]: there is no editor behind that says it, and no text to keep.
 */
@Composable
internal fun StepDialogs(
    step: Step, theirs: OpenedEntry?, quick: Boolean, deleting: Boolean, canSave: Boolean,
    onCheck: () -> Unit, onSaveOver: () -> Unit, onSaveAsNew: () -> Unit, onCopy: (() -> Unit)?, onLeave: () -> Unit,
) {
    val copy: @Composable () -> Unit = { onCopy?.let { DialogButton(R.string.editor_copy, "step-copy", onClick = it) } }
    when (step) {
        is Step.Conflict -> StepDialog(
            R.string.conflict_title,
            body = {
                if (!quick) Text(stringResource(R.string.conflict_body))
                val lock = theirs?.lock
                theirs?.entry?.let { EntrySummary(it) }
                if (lock != null) Text(stringResource(if (theirs.entry == null) R.string.conflict_unreadable else lockText(lock)), color = MaterialTheme.colorScheme.error)
            },
        ) {
            copy()
            DialogButton(if (deleting) R.string.conflict_keep else R.string.conflict_theirs, "conflict-theirs", onClick = onLeave)
            DialogButton(
                if (deleting) R.string.conflict_delete else R.string.conflict_mine, "conflict-mine",
                enabled = canSave && theirs != null && theirs.lock == null, onClick = onSaveOver,
            )
        }
        Step.Deleted, Step.CannotTell -> if (quick) {
            StepDialog(R.string.deleted_title) { DialogButton(R.string.editor_ok, "step-ok", onClick = onLeave) }
        } else {
            StepDialog(
                if (step == Step.Deleted) R.string.deleted_title else R.string.cannot_tell_title,
                body = { if (step == Step.CannotTell) Text(stringResource(R.string.cannot_tell_body)) },
            ) {
                copy()
                DialogButton(if (step == Step.Deleted) R.string.deleted_leave else R.string.cannot_tell_leave, "deleted-leave", onClick = onLeave)
                DialogButton(R.string.deleted_new, "deleted-new", enabled = canSave, onClick = onSaveAsNew)
            }
        }
        Step.Unknown -> StepDialog(if (deleting) R.string.unknown_delete else R.string.unknown_save) {
            copy()
            DialogButton(R.string.event_close, "unknown-close", onClick = onLeave)
            DialogButton(R.string.unknown_check, "unknown-check", onClick = onCheck)
        }
        Step.Working -> if (quick && deleting) StepDialog(R.string.entry_deleting) {}
        is Step.Editing -> if (quick && step.problem != null) {
            StepDialog(problemText(step.problem)) { DialogButton(R.string.editor_ok, "step-ok", onClick = onLeave) }
        }
        Step.Saved -> Unit
    }
}

@Composable
private fun StepDialog(title: Int, body: @Composable () -> Unit = {}, buttons: @Composable () -> Unit) = AlertDialog(
    onDismissRequest = {},
    title = { Text(stringResource(title), style = MaterialTheme.typography.titleMedium) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { body() } },
    confirmButton = { FlowRow(horizontalArrangement = Arrangement.End) { buttons() } },
    modifier = Modifier.testTag("step-dialog"),
)

@Composable
internal fun DialogButton(text: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) =
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag(tag)) { Text(stringResource(text)) }

/** Another version in plain text, to compare with one's own. */
@Composable
private fun EntrySummary(entry: StoredEntry) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    Column(Modifier.testTag("theirs"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (entry) {
            is StoredEvent -> {
                Text(entry.title.ifBlank { stringResource(R.string.tasks_untitled) }, style = MaterialTheme.typography.titleSmall)
                entry.time(EditScope.ALL, "")?.let { Text(whenText(context, it, zone)) }
                if (entry.location.isNotBlank()) Text(entry.location)
                if (entry.notes.isNotBlank()) Text(entry.notes)
            }
            is StoredTask -> {
                Text(entry.title.ifBlank { stringResource(R.string.tasks_untitled) }, style = MaterialTheme.typography.titleSmall)
                entry.due?.let { Text(stringResource(R.string.task_due_on, dueText(context, it, zone))) }
                if (entry.done) Text(stringResource(R.string.task_done))
                if (entry.notes.isNotBlank()) Text(entry.notes)
            }
        }
    }
}

/** Asked once before anything is deleted: about one date or about all, where there is a choice. */
@Composable
internal fun DeleteDialog(entry: StoredEntry, recurrenceId: String, onDelete: (Edit) -> Unit, onKeep: () -> Unit) {
    val scopes = (entry as? StoredEvent)?.scopes(recurrenceId)
    val one = Edit.DropOccurrence(recurrenceId)
    val question = when {
        scopes == null -> R.string.entry_delete_task
        scopes.size > 1 -> R.string.entry_delete_event
        scopes.single() == EditScope.THIS -> R.string.entry_delete_occurrence
        entry.repeats -> R.string.entry_delete_series
        else -> R.string.entry_delete_event
    }
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(question)) },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.editor_cancel, "delete-keep", onClick = onKeep)
                if (scopes != null && scopes.size > 1) {
                    DialogButton(R.string.editor_scope_this, "delete-this") { onDelete(one) }
                    DialogButton(R.string.editor_scope_all, "delete-all") { onDelete(Edit.Delete) }
                } else {
                    DialogButton(R.string.entry_delete, "delete-yes") { onDelete(if (scopes?.single() == EditScope.THIS) one else Edit.Delete) }
                }
            }
        },
        modifier = Modifier.testTag("delete-dialog"),
    )
}

/** Edit and Delete, or why not. [onEdit] and [onDelete] get the entry as it is stored here. */
@Composable
internal fun EntryActions(
    editing: Editing, id: EventId, recurrenceId: String,
    onEdit: (OpenedEntry, StoredEntry) -> Unit, onDelete: (OpenedEntry, Edit) -> Unit,
) {
    var opened by remember(id) { mutableStateOf<OpenedEntry?>(null) }
    var asking by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id) { opened = editing.entry(id) }
    val it = opened ?: return
    val lock = editing.lock(id.calendar) ?: it.lock
    val entry = it.entry
    if (lock != null || entry == null) {
        Text(stringResource(lockText(lock ?: EditLock.UNREADABLE)), style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("entry-lock"))
        return
    }
    FlowRow {
        DialogButton(R.string.entry_edit, "entry-edit") { onEdit(it, entry) }
        DialogButton(R.string.entry_delete, "entry-delete") { asking = true }
    }
    if (asking) DeleteDialog(entry, recurrenceId, onDelete = { edit -> asking = false; onDelete(it, edit) }, onKeep = { asking = false })
}

/** The task list with what its rows do; [onWork] takes over what is to be changed. */
@Composable
internal fun HostedTasks(editing: Editing, account: String, today: LocalDate, zone: ZoneId, busy: Boolean, onWork: (Work) -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<EventId?>(null) }
    BackHandler(onBack = onBack)
    val now = remember(editing.tasks) { Instant.now() }
    TaskListScreen(
        editing.tasks, now, zone,
        canTick = { !busy && editing.lock(it.id.calendar) == null && it.task.lock == null },
        onTick = { item ->
            scope.launch {
                val opened = editing.entry(item.id) ?: return@launch
                val task = opened.entry as? StoredTask ?: return@launch
                // As the person saw it: a list that was behind changes nothing back.
                if (task.done != item.task.done) return@launch
                val draft = task.draft(zone)
                val patch = draft.copy(done = !draft.done).toPatch(draft) ?: return@launch
                onWork(QuickWork(account, editing.session(item.id.calendar, opened.served), item.id.calendar, Edit.Write(patch)))
            }
        },
        onOpen = { selected = it.id },
        onNew = {
            editing.places.firstOrNull()?.let { onWork(TaskWork(account, editing.session(it.id, null, WorkDraft.TASK), it.id, null, newTaskDraft(today, zone))) }
        },
        onBack = onBack,
    )
    val item = editing.tasks?.firstOrNull { it.id == selected } ?: return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = { selected = null },
        title = { Text(item.task.title.ifBlank { stringResource(R.string.tasks_untitled) }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item.task.due?.let { Text(stringResource(R.string.task_due_on, dueText(context, it, zone))) }
                Text(stringResource(R.string.event_calendar, item.calendar))
                if (item.task.notes.isNotBlank()) Text(item.task.notes)
                EntryActions(editing, item.id, "", onEdit = { opened, entry ->
                    val task = entry as StoredTask
                    selected = null
                    onWork(TaskWork(account, editing.session(item.id.calendar, opened.served), item.id.calendar, task, task.draft(zone)))
                }, onDelete = { opened, edit ->
                    selected = null
                    onWork(QuickWork(account, editing.session(item.id.calendar, opened.served), item.id.calendar, edit))
                })
            }
        },
        confirmButton = { DialogButton(R.string.event_close, "task-close") { selected = null } },
        modifier = Modifier.testTag("task-details"),
    )
}

private fun copyText(vararg parts: String) = parts.filter { it.isNotBlank() }.joinToString("\n\n")

private fun copy(context: Context, text: String) {
    val clip = ClipData.newPlainText("", text)
    // Without a preview of it on screen.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

internal fun lockText(lock: EditLock): Int = when (lock) {
    EditLock.GONE -> R.string.lock_gone
    EditLock.SHARED -> R.string.lock_shared
    EditLock.SUBSCRIBED -> R.string.lock_subscribed
    EditLock.GUESTS -> R.string.lock_guests
    EditLock.BOOKED -> R.string.lock_booked
    EditLock.ROOM -> R.string.lock_room
    EditLock.NOT_ALL_YOURS -> R.string.lock_not_all_yours
    EditLock.UNREADABLE -> R.string.lock_unreadable
    EditLock.KEY_DUE -> R.string.lock_key_due
    EditLock.SIGN_IN -> R.string.lock_sign_in
}

private fun problemText(problem: Problem): Int = when (problem) {
    Problem.OFFLINE -> R.string.problem_offline
    Problem.NOT_SAVED -> R.string.problem_not_saved
    Problem.KEYS_CHANGED -> R.string.problem_keys_changed
    Problem.CALENDAR_GONE -> R.string.problem_calendar_gone
    Problem.READ_ONLY -> R.string.problem_read_only
    Problem.GUESTS -> R.string.problem_guests
    Problem.TOO_BIG -> R.string.problem_too_big
    Problem.TOO_MANY -> R.string.problem_too_many
    Problem.SESSION -> R.string.problem_session
    Problem.REFUSED -> R.string.problem_refused
    Problem.NOT_SEALED -> R.string.problem_not_sealed
    Problem.NOT_KEPT -> R.string.problem_not_kept
}

private fun extraText(extra: TaskExtra): Int = when (extra) {
    TaskExtra.IN_PROGRESS -> R.string.task_extra_in_progress
    TaskExtra.CANCELLED -> R.string.task_extra_cancelled
    TaskExtra.START -> R.string.task_extra_start
    TaskExtra.LENGTH -> R.string.task_extra_length
    TaskExtra.TAGS -> R.string.task_extra_tags
    TaskExtra.REPEAT -> R.string.task_extra_repeat
    TaskExtra.REMINDERS -> R.string.task_extra_reminders
    TaskExtra.SUBTASK -> R.string.task_extra_subtask
}
