package org.kysecurity.calendar.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.open.CalendarOpener.State
import org.kysecurity.calendar.core.open.Refusal
import org.kysecurity.calendar.core.remind.Reminders
import org.kysecurity.calendar.core.view.EventOrigin
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.StoredEvent
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Formatter
import java.util.Locale

/** The days read around a month: its grid with the weeks at both ends, and an agenda or week begun on any of its days. */
internal fun window(month: YearMonth): Pair<LocalDate, Int> = month.atDay(1).minusDays(7) to 82

/** What was read from one opening. */
private class Read(val from: State.Open, val month: YearMonth, val occurrences: List<Occurrence>?)

/**
 * The signed-in account's own calendars, to read. [state] says how far they are open; while [covered]
 * nothing of them is shown, and the place in them is kept. [behind]: the last sync didn't get everything.
 * [load] reads one window of an opening, off the main thread, or answers null when it can't.
 *
 * Events are in memory only, and shown only while the opening they were read from lasts.
 *
 * [editing] is null while nothing can be changed: then nothing here offers to. What is being changed shows again
 * when the calendars were covered or closed.
 *
 * Whoever turns [reminders] on sees first what they do, and only then Android's question.
 */
@Composable
internal fun HostedCalendar(
    state: State,
    covered: Boolean,
    unopenable: Boolean,
    behind: Boolean,
    today: LocalDate,
    zone: ZoneId,
    reminders: ReminderControls,
    load: suspend (open: State.Open, from: LocalDate, days: Int) -> List<Occurrence>?,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onDeleteAccount: (() -> Unit)?,
    editing: Editing? = null,
) {
    val holder = rememberSaveableStateHolder()
    var account by rememberSaveable { mutableStateOf(false) }
    var month by remember { mutableStateOf<YearMonth?>(null) }
    var read by remember { mutableStateOf<Read?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }

    val io = rememberCoroutineScope()
    fun start(work: QuickWork) { io.launch(Dispatchers.IO) { work.session.save(work.edit) } }
    var tasks by rememberSaveable { mutableStateOf(false) }

    val open = state as? State.Open
    LaunchedEffect(open, month, zone) {
        // Closed: let go of what was read, rather than only hide it.
        if (open == null) read = null
        val at = month
        if (open != null && at != null) {
            val (from, days) = window(at)
            read = Read(open, at, load(open, from, days))
        }
    }
    val current = read?.takeIf { open != null && open.continues(it.from) }
    val shown = current?.occurrences.orEmpty().takeUnless { covered }.orEmpty()
    // Without the account's address nothing can remind, so nothing about it is asked either.
    val choices = reminders.choices?.takeIf { it.address != null }
    val notices = notices(state, covered, unopenable, behind, unreadable = current != null && current.occurrences == null) +
        (if (open != null && !covered && !unopenable) reminderNotices(reminders) else emptyList()) +
        listOfNotNull(if (open != null && !covered && editing?.signInAgain == true) Notice(stringResource(R.string.lock_sign_in), signIn = true) else null)

    // What to do once the explaining screen was agreed to.
    var turningOn by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun turnOn(choose: () -> Unit) = if (reminders.allowed) choose() else turningOn = choose
    // Answered on this visit, whether or not the answer could be saved.
    var answered by remember { mutableStateOf(false) }
    val first = open != null && !covered && choices?.answered == false && !answered
    if (first || turningOn != null) {
        val notNow = {
            if (first) reminders.onAnswer(false)
            answered = true
            turningOn = null
        }
        BackHandler(onBack = notNow)
        ReminderExplanation(
            onContinue = {
                turningOn?.invoke() ?: reminders.onAnswer(true)
                answered = true
                turningOn = null
                if (!reminders.allowed) reminders.onAskAndroid()
            },
            onNotNow = notNow,
        )
        return
    }
    if (account) {
        BackHandler { account = false }
        AccountScreen(
            notices = notices.map { it.text },
            safetyNumber = open?.safetyNumber?.takeUnless { covered },
            reminders = {
                if (choices != null) {
                    ReminderSetting(reminders, choices) { if (it == null) reminders.onLead(null) else turnOn { reminders.onLead(it) } }
                }
            },
            onBack = { account = false },
            onDeleteAccount = onDeleteAccount,
            onSignOut = onSignOut,
        )
        return
    }
    if (editing != null && open != null && !covered) {
        // Never another account's text.
        val work = editing.work?.takeIf { it.account == open.safetyNumber }
        if (work != null) WorkHost(work, editing, onSignIn)
        if (work is EventWork || work is TaskWork) return
        if (tasks) {
            HostedTasks(editing, open.safetyNumber, today, zone, busy = work != null, onWork = { if (editing.begin(it) && it is QuickWork) start(it) }, onBack = { tasks = false })
            return
        }
    }
    fun begin(day: LocalDate, event: Boolean) {
        val place = editing?.places?.firstOrNull() ?: return
        val account = open?.safetyNumber ?: return
        val session = editing.session(place.id, null, if (event) WorkDraft.EVENT else WorkDraft.TASK)
        editing.begin(
            if (event) {
                EventWork(account, session, place.id, null, "", null, zone, newDraft(day, zone))
            } else {
                TaskWork(account, session, place.id, null, newTaskDraft(day, zone))
            },
        )
    }
    val canAdd = editing != null && open != null && !covered && editing.places.isNotEmpty()
    holder.SaveableStateProvider("calendar") {
        CalendarScreen(
            shown, today, zone,
            header = {
                HostedHeader(notices, onAccount = { account = true }, onSignIn = onSignIn, onTasks = if (editing != null && open != null && !covered) ({ tasks = true }) else null)
            },
            onNewEvent = if (canAdd) ({ begin(it, event = true) }) else null,
            onNewTask = if (canAdd) ({ begin(it, event = false) }) else null,
            onAnchor = { month = YearMonth.from(it) },
            emptyText = stringResource(
                if (current?.occurrences != null && current.month == month && !covered) R.string.agenda_empty else R.string.calendars_empty_closed,
            ),
            onOpen = { selected = it.key },
        )
    }
    // Looked up again each time: what is no longer in sight closes its details too.
    shown.firstOrNull { it.key == selected }?.let {
        EventDetailsDialog(
            it, zone,
            reminder = {
                val event = it.event
                if (event != null && choices != null) {
                    EventReminder(event, it.allDay, reminders, choices) { lead ->
                        if (lead == null) reminders.onEvent(event, null) else turnOn { reminders.onEvent(event, lead) }
                    }
                }
            },
            actions = {
                val event = it.event
                if (editing != null && open != null && event != null) {
                    EntryActions(editing, event, it.recurrenceId, onEdit = { opened, entry ->
                        selected = null
                        editing.begin(
                            EventWork(
                                open.safetyNumber, editing.session(event.calendar, opened.served), event.calendar, entry as StoredEvent,
                                it.recurrenceId, it.time, zone, null,
                            ),
                        )
                    }, onDelete = { opened, edit ->
                        selected = null
                        QuickWork(open.safetyNumber, editing.session(event.calendar, opened.served), event.calendar, edit).let { w -> if (editing.begin(w)) start(w) }
                    })
                }
            },
        ) { selected = null }
    }
}

/** Something to tell the person; [signIn]: signing in again mends it. */
private class Notice(val text: String, val signIn: Boolean = false)

/** The most important first; empty when all is well. */
@Composable
private fun notices(state: State, covered: Boolean, unopenable: Boolean, behind: Boolean, unreadable: Boolean): List<Notice> {
    if (covered) return listOf(Notice(stringResource(R.string.calendars_checking)))
    if (unopenable) return listOf(Notice(stringResource(R.string.store_unopenable)))
    return when (state) {
        State.Closed, State.Opening -> listOf(Notice(stringResource(R.string.calendars_opening)))
        State.WaitingForSync -> listOf(Notice(stringResource(R.string.calendars_waiting)))
        State.NoScreenLock -> listOf(Notice(stringResource(R.string.calendars_no_screen_lock)))
        State.PhoneLocked -> listOf(Notice(stringResource(R.string.calendars_phone_locked)))
        State.SignInAgain -> listOf(Notice(stringResource(R.string.calendars_sign_in_again), signIn = true))
        State.AccountChanged -> listOf(Notice(stringResource(R.string.calendars_account_changed, stringResource(R.string.account_changed))))
        State.Failed -> listOf(Notice(stringResource(R.string.calendars_failed)))
        is State.Open -> buildList {
            if (unreadable) add(Notice(stringResource(R.string.calendars_failed)))
            val refused = state.calendars.filter { !it.waiting }.mapNotNull { it.refusal }.toSet()
            if (Refusal.OLDER in refused) add(Notice(stringResource(R.string.calendar_older)))
            if (Refusal.NEW_KEY in refused) add(Notice(stringResource(R.string.calendar_new_key), signIn = true))
            if (Refusal.FAILED in refused || Refusal.ACCOUNT in refused) add(Notice(stringResource(R.string.calendar_failed)))
            if (behind) add(Notice(stringResource(R.string.calendars_behind)))
            if (state.calendars.any { it.waiting }) add(Notice(stringResource(R.string.calendars_waiting)))
            if (Refusal.SHARED in refused) add(Notice(stringResource(R.string.calendar_shared)))
        }
    }
}

@Composable
private fun reminderNotices(reminders: ReminderControls): List<Notice> = buildList {
    when (reminders.problem) {
        Reminders.Problem.UNREADABLE -> add(Notice(stringResource(R.string.reminder_unreadable)))
        Reminders.Problem.UNSAVED -> add(Notice(stringResource(R.string.reminder_unsaved)))
        null -> Unit
    }
    if (reminders.choices != null && reminders.choices.address == null) add(Notice(stringResource(R.string.reminder_no_address), signIn = true))
}

/** The brand, the first notice and the way to the account page, which has them all in full. */
@Composable
private fun HostedHeader(notices: List<Notice>, onAccount: () -> Unit, onSignIn: () -> Unit, onTasks: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.brand_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (onTasks != null) {
                TextButton(onClick = onTasks, modifier = Modifier.heightIn(min = 48.dp).testTag("open-tasks")) { Text(stringResource(R.string.tasks_title)) }
            }
            TextButton(onClick = onAccount, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.action_account)) }
        }
        notices.firstOrNull()?.let {
            Text(
                it.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = NOTICE_LINES,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("notice").semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (notices.any { it.signIn }) {
            TextButton(onClick = onSignIn, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.action_sign_in_again)) }
        }
    }
}

/** Leaves room for the calendar at large text. */
private const val NOTICE_LINES = 5

/** One event, to read; [actions] change it. Its texts are plain text: nothing in them is a link. */
@Composable
private fun EventDetailsDialog(o: Occurrence, zone: ZoneId, reminder: @Composable () -> Unit, actions: @Composable () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val details = o.details
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.event_close)) } },
        title = { Text(o.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (details?.cancelled == true) Text(stringResource(R.string.event_cancelled), color = MaterialTheme.colorScheme.error)
                Text(remember(o.time, zone) { whenText(context, o.time, zone) })
                Text(stringResource(R.string.event_calendar, o.calendar))
                reminder()
                details?.location?.ifBlank { null }?.let { Labelled(R.string.event_location, it) }
                details?.notes?.ifBlank { null }?.let { Labelled(R.string.event_notes, it) }
                details?.origin?.let { originTexts(it) }?.forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                actions()
            }
        },
        modifier = Modifier.testTag("event-details"),
    )
}

@Composable
private fun Labelled(label: Int, text: String) {
    Column {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text)
    }
}

/** The same sentences as on the web. */
@Composable
private fun originTexts(origin: EventOrigin): List<String> = buildList {
    if (origin.booked) {
        val who = origin.email.ifBlank { stringResource(R.string.event_booked_visitor) }
        val name = origin.givenName
        add(if (name == null) stringResource(R.string.event_booked, who) else stringResource(R.string.event_booked_named, who, name))
    }
    if (origin.room) add(stringResource(R.string.event_room))
    if (origin.ended) add(stringResource(R.string.event_ended))
}

/** The platform's date and time range in [zone]; an all-day event's dates are the same everywhere. */
internal fun whenText(context: Context, time: Occurrence.When, zone: ZoneId): String {
    val date = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_YEAR
    val out = Formatter(StringBuilder(), Locale.getDefault())
    fun noon(d: LocalDate) = d.atTime(12, 0).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
    return when (time) {
        is Occurrence.AllDay -> DateUtils.formatDateRange(context, out, noon(time.first), noon(time.endExclusive.minusDays(1)), date, "UTC")
        is Occurrence.Timed -> DateUtils.formatDateRange(context, out, time.start.toEpochMilli(), time.end.toEpochMilli(), date or DateUtils.FORMAT_SHOW_TIME, zone.id)
    }.toString()
}
