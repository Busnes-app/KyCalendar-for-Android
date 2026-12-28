package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.remind.ReminderChoices
import org.kysecurity.calendar.core.remind.Reminders
import org.kysecurity.calendar.core.view.EventId

/** The reminders as the screen shows and changes them. */
class ReminderControls(
    /** Null while they aren't known: nothing about them is asked. */
    val choices: ReminderChoices?,
    val problem: Reminders.Problem?,
    /** Android lets the app show notifications. */
    val allowed: Boolean,
    /** Android lets it ring at the minute. */
    val exact: Boolean,
    /** The answer to the explaining screen the first time. */
    val onAnswer: (on: Boolean) -> Unit,
    val onLead: (Int?) -> Unit,
    val onEvent: (EventId, Int?) -> Unit,
    val onFollowDefault: (EventId) -> Unit,
    /** Android's own question. Only ever asked after the explaining screen. */
    val onAskAndroid: () -> Unit,
    val onOpenSettings: () -> Unit,
)

/** Says what reminders do before Android asks whether the app may show them. */
@Composable
fun ReminderExplanation(onContinue: () -> Unit, onNotNow: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize().testTag("reminder-explanation"), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
            Text(stringResource(R.string.reminder_explain_title), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            for (text in listOf(R.string.reminder_explain_what, R.string.reminder_explain_private, R.string.reminder_explain_next)) {
                Text(
                    stringResource(text), style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.reminder_continue)) }
            OutlinedButton(onClick = onNotNow, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.reminder_not_now)) }
        }
    }
}

/** On the account page: the choice for every event. */
@Composable
internal fun ReminderSetting(controls: ReminderControls, choices: ReminderChoices, onLead: (Int?) -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.reminder_channel), style = MaterialTheme.typography.titleMedium)
        Picker(
            "reminder-setting", leadText(choices.lead.takeIf { choices.answered }),
            (listOf<Int?>(null) + ReminderChoices.LEADS).map { leadText(it) to { onLead(it) } },
        )
        ReminderNote(R.string.reminder_setting_note)
        if (choices.on && !controls.allowed) {
            ReminderNote(R.string.reminder_blocked)
            TextButton(onClick = controls.onOpenSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.action_settings)) }
        } else if (choices.on && !controls.exact) {
            ReminderNote(R.string.reminder_inexact)
        }
    }
}

/** In an event's details: its own choice, for the whole series of a repeating one. */
@Composable
internal fun EventReminder(event: EventId, allDay: Boolean, controls: ReminderControls, choices: ReminderChoices, onLead: (Int?) -> Unit) {
    val leads = if (allDay) listOf(ReminderChoices.LEADS.first()) else ReminderChoices.LEADS
    @Composable
    fun text(lead: Int?) = if (allDay && lead != null) stringResource(R.string.reminder_lead_all_day) else leadText(lead)
    val default = stringResource(R.string.reminder_as_set, text(choices.lead.takeIf { choices.answered }))
    Column {
        Text(stringResource(R.string.reminder_label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Picker(
            "event-reminder", if (event in choices.events) text(choices.events[event]) else default,
            listOf(default to { controls.onFollowDefault(event) }) + (listOf<Int?>(null) + leads).map { text(it) to { onLead(it) } },
        )
        if (choices.on && !controls.allowed) Text(stringResource(R.string.reminder_blocked), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Picker(tag: String, current: String, options: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp).testTag(tag)) { Text(current) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, (text, pick) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        open = false
                        pick()
                    },
                    modifier = Modifier.testTag("$tag-$i"),
                )
            }
        }
    }
}

@Composable
private fun leadText(lead: Int?): String = when (lead) {
    null -> stringResource(R.string.reminder_off)
    0 -> stringResource(R.string.reminder_at_start)
    60 -> stringResource(R.string.reminder_hour)
    else -> pluralStringResource(R.plurals.reminder_minutes, lead, lead)
}

@Composable
private fun ReminderNote(text: Int) = Text(
    stringResource(text), style = MaterialTheme.typography.bodyMedium,
    textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
)
