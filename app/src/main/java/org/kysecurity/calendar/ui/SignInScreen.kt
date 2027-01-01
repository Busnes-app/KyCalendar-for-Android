package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy

/**
 * The signed-out screen. The sign-in button shows only where [onSignIn] is given: every Krotri
 * build ([SignInConfig.hosted]). A Ky build says that sign-in comes later. [revoked] says
 * why the person is signed out, and [untold] that the server may still accept the ended sign-in.
 * [onRemoveAll] is given while calendars are left that no sign-in owns; it runs only once the person has
 * confirmed. Try demo always works offline.
 */
@Composable
fun SignInScreen(
    onTryDemo: () -> Unit,
    onOpenUrl: (String) -> Unit,
    revoked: Boolean = false,
    untold: Boolean = false,
    onRemoveAll: (() -> Unit)? = null,
    onSignIn: (() -> Unit)? = null,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            ) {
                Text(stringResource(R.string.brand_name), style = MaterialTheme.typography.headlineMedium)
                Text(
                    stringResource(R.string.signin_tagline),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.heightIn(min = 8.dp))
                if (revoked) {
                    Text(
                        stringResource(R.string.signin_revoked),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (untold) {
                    Text(
                        stringResource(if (onRemoveAll == null) R.string.signin_untold else R.string.signin_untold_kept, stringResource(R.string.account_brand_name)),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                }
                if (onSignIn != null) {
                    Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.signin_with_account, stringResource(R.string.account_brand_name)))
                    }
                } else {
                    Text(
                        stringResource(R.string.signin_not_ready),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = onTryDemo, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.signin_try_demo))
                }
                if (onRemoveAll != null) Leftovers(onRemoveAll)
            }
            LegalFooter(onOpenUrl)
        }
    }
}

@Composable
private fun Leftovers(onRemoveAll: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    Text(
        stringResource(R.string.signin_leftovers),
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center,
    )
    TextButton(onClick = { asking = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(R.string.remove_all), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.error)
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.remove_all_title)) },
            text = { Text(stringResource(R.string.remove_all_body)) },
            confirmButton = {
                TextButton(onClick = { asking = false; onRemoveAll() }) { Text(stringResource(R.string.remove_all_confirm)) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

/** Pure sign-in rules, tested on the JVM. */
object SignInConfig {
    /** A build with a compiled-in origin is hosted: it offers sign-in there, and no server address entry. */
    fun hosted(origin: String): Boolean = origin.isNotEmpty()

    /** The host a sign-in may return to; empty, so no return is accepted, in a build without hosted sign-in. */
    fun callbackHost(origin: String, staging: Boolean): String =
        if (hosted(origin)) KeyringOriginPolicy.callbackHost(staging).orEmpty() else ""
}
