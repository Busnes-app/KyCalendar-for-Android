package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R

/**
 * The signed-in account: every notice about its calendars in full, its safety number while they are
 * open, its [reminders] and Sign out. [onDeleteAccount] opens the page where the account is deleted; null when there is none.
 */
@Composable
fun AccountScreen(
    notices: List<String> = emptyList(),
    safetyNumber: String? = null,
    reminders: @Composable () -> Unit = {},
    onBack: () -> Unit = {},
    onDeleteAccount: (() -> Unit)? = null,
    onSignOut: () -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
            Text(stringResource(R.string.signed_in_title), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            (notices + stringResource(R.string.signed_in_body)).forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (safetyNumber != null) {
                Text(stringResource(R.string.safety_number), style = MaterialTheme.typography.titleMedium)
                Text(
                    safetyNumber,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("safety-number"),
                )
                Note(R.string.safety_number_note)
            }
            reminders()
            Button(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.action_back))
            }
            OutlinedButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.action_sign_out))
            }
            Note(R.string.sign_out_note)
            if (onDeleteAccount != null) {
                OutlinedButton(onClick = onDeleteAccount, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.delete_account))
                }
                Note(R.string.delete_account_note)
            }
        }
    }
}

@Composable
private fun Note(text: Int) = Text(
    stringResource(text),
    style = MaterialTheme.typography.bodyMedium,
    textAlign = TextAlign.Center,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)
