package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.BuildConfig
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy
import org.kysecurity.calendar.core.keyring.KeyringUiState

/**
 * Full-screen fail-closed lock gate for a hosted keyring sign-in that isn't ready (Wave 3,
 * copied from KyMessages-for-Android). It renders no calendar content; it offers only sign-in
 * again, Settings and Sign out. Calendar caches no keyring subkey (Android design §3.2), so
 * there is no device-lock unlock path here.
 */
@Composable
fun KeyringLockScreen(
    accountLabel: String,
    origin: String,
    unverifiedBuild: Boolean,
    keyringState: KeyringUiState,
    onReauthenticate: (fresh: Boolean) -> Unit,
    onPickBrowser: (AllowedBrowser) -> Unit,
    onOpenInstallUrl: (String) -> Unit,
    onOpenAppLinkSettings: (String) -> Unit,
    onOpenSettings: (() -> Unit)?,
    onSignOut: () -> Unit,
    /** False while no account is on this device: leaving the sign-in is then a cancel. */
    signedIn: Boolean = true,
    /** The progress shown is that of a sign-out. */
    signingOut: Boolean = false,
) {
    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("keyring_lock_screen"),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Card(
                modifier = Modifier
                    .widthIn(max = 440.dp)
                    .fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(40.dp),
                    )

                    if (accountLabel.isNotBlank()) {
                        Text(
                            text = accountLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }

                    if (keyringState.inProgress) {
                        Text(
                            text = stringResource(if (signingOut) R.string.signing_out_title else R.string.keyring_unlocking_title),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                        )
                        CircularProgressIndicator(modifier = Modifier.padding(vertical = 8.dp))
                        Text(
                            text = stringResource(if (signingOut) R.string.signing_out_body else R.string.keyring_unlocking_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    } else {
                        val hostLabel = KeyringOriginPolicy.hostOf(origin).orEmpty()
                            .ifBlank { KeyringOriginPolicy.hostOf(BuildConfig.HOSTED_ORIGIN).orEmpty() }

                        when {
                            unverifiedBuild || keyringState is KeyringUiState.UnverifiedBuild -> {
                                val host = (keyringState as? KeyringUiState.UnverifiedBuild)?.host
                                    ?.ifBlank { hostLabel } ?: hostLabel
                                Text(
                                    text = stringResource(R.string.keyring_unverified_build_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.keyring_unverified_build_body,
                                        host,
                                        BuildConfig.BRAND_NAME,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }

                            keyringState is KeyringUiState.LinkHandlingDisabled -> {
                                Text(
                                    text = stringResource(R.string.keyring_link_handling_disabled_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.keyring_link_handling_disabled_body,
                                        keyringState.host,
                                        BuildConfig.BRAND_NAME,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Button(
                                    onClick = { onOpenAppLinkSettings(keyringState.packageName) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.keyring_open_link_settings))
                                }
                                OutlinedButton(
                                    onClick = { onReauthenticate(keyringState.fresh) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.keyring_try_again))
                                }
                            }

                            keyringState is KeyringUiState.NoCallback -> {
                                Text(
                                    text = stringResource(R.string.keyring_no_callback_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = stringResource(R.string.keyring_no_callback_body),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Button(
                                    onClick = { onReauthenticate(keyringState.fresh) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.keyring_try_again))
                                }
                            }

                            keyringState is KeyringUiState.BrowserPicker -> {
                                Text(
                                    text = stringResource(R.string.keyring_browser_picker_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = stringResource(R.string.keyring_browser_picker_body),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                keyringState.browsers.forEach { browser ->
                                    Button(
                                        onClick = { onPickBrowser(browser) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(browser.displayName)
                                    }
                                }
                            }

                            keyringState is KeyringUiState.BrowserInstallRequired -> {
                                Text(
                                    text = stringResource(R.string.keyring_browser_install_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = stringResource(R.string.keyring_browser_install_body),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                keyringState.candidates.forEach { candidate ->
                                    OutlinedButton(
                                        onClick = { onOpenInstallUrl(candidate.installUrl) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.keyring_browser_install_action, candidate.displayName))
                                    }
                                }
                                Button(
                                    onClick = { onReauthenticate(keyringState.fresh) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.keyring_try_again))
                                }
                            }

                            keyringState is KeyringUiState.Locked -> {
                                Text(
                                    text = stringResource(R.string.keyring_locked_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = keyringState.reason,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                if (keyringState.allowRetry) {
                                    Button(
                                        onClick = { onReauthenticate(false) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.keyring_unlock_button, BuildConfig.ACCOUNT_BRAND_NAME))
                                    }
                                }
                            }

                            else -> {
                                Text(
                                    text = stringResource(R.string.keyring_locked_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                )
                                Button(
                                    onClick = { onReauthenticate(false) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.keyring_unlock_button, BuildConfig.ACCOUNT_BRAND_NAME))
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (onOpenSettings != null) OutlinedButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(stringResource(R.string.action_settings))
                        }
                        OutlinedButton(
                            onClick = onSignOut,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Logout,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(stringResource(if (signedIn) R.string.action_sign_out else R.string.editor_cancel))
                        }
                    }
                    if (signedIn) {
                        Text(
                            stringResource(R.string.sign_out_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
