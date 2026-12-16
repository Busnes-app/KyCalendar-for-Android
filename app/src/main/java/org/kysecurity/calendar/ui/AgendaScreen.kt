package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.DemoCalendar
import org.kysecurity.calendar.core.DemoEvent
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The offline demo: a seven-day agenda of sample events. The calendar views arrive with A-5. */
@Composable
fun AgendaScreen(onExitDemo: () -> Unit) {
    val today = remember { LocalDate.now() }
    val days = remember(today) { DemoCalendar.agenda(DemoCalendar.events(today), today) }
    val dayFormat = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL) }
    val timeFormat = remember { DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT) }
    val allDay = stringResource(R.string.agenda_all_day)
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.agenda_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(R.string.demo_mode_device),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onExitDemo, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.demo_exit))
                }
            }
            HorizontalDivider()
            LazyColumn(Modifier.fillMaxSize()) {
                days.forEach { day ->
                    item(key = day.date.toString()) {
                        Text(
                            day.date.format(dayFormat),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                        )
                    }
                    items(day.events, key = { "${day.date}/${it.title}" }) { event ->
                        val time = eventTime(event, allDay) { it.format(timeFormat) }
                        val label = "${event.title}, ${day.date.format(dayFormat)}, $time, ${event.calendar}"
                        // One focusable row with a full spoken label (design §10).
                        Column(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .clearAndSetSemantics { contentDescription = label },
                        ) {
                            Text(event.title, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "$time · ${event.calendar}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun eventTime(event: DemoEvent, allDay: String, format: (java.time.LocalTime) -> String): String =
    if (event.allDay) allDay else "${format(event.start!!)} – ${format(event.end!!)}"
