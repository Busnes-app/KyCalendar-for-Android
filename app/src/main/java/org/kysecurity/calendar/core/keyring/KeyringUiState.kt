package org.kysecurity.calendar.core.keyring

/**
 * UI-observable state for the Wave 3 native Android keyring handoff and unlock lifecycle.
 */
sealed class KeyringUiState {
    data object Idle : KeyringUiState()

    data object Starting : KeyringUiState()

    data class BrowserPicker(
        val origin: String,
        val authorizeUrl: String,
        val browsers: List<AllowedBrowser>,
    ) : KeyringUiState()

    /** No allow-listed browser is installed; [origin] and [fresh] let the user retry after installing one. */
    data class BrowserInstallRequired(
        val candidates: List<InstallCandidate>,
        val origin: String,
        val fresh: Boolean = false,
    ) : KeyringUiState()

    /** [fresh] is the requested freshness, kept so the retry after fixing the setting asks for it again. */
    data class LinkHandlingDisabled(
        val origin: String,
        val host: String,
        val packageName: String,
        val fresh: Boolean = false,
    ) : KeyringUiState()

    data class UnverifiedBuild(
        val origin: String,
        val host: String,
    ) : KeyringUiState()

    data class AwaitingBrowser(
        val origin: String,
        val authorizeUrl: String,
        val browserPackage: String,
        val fresh: Boolean,
    ) : KeyringUiState()

    /**
     * Shown when the user returns to the app from Custom Tabs without a matching callback arriving
     * (spec §2.3 step 6: "no callback, Try again"). Pending X-Wing seed has already been wiped.
     */
    data class NoCallback(
        val origin: String,
        val fresh: Boolean,
    ) : KeyringUiState()

    data object Exchanging : KeyringUiState()

    /** Using the one-time subkey and verifying the account's keys (Calendar caches no subkey). */
    data object Unlocking : KeyringUiState()

    data class Ready(
        val restoredSessions: Int = 0,
    ) : KeyringUiState()

    /**
     * Triggered when `PUT /api/v1/keys/master` returns `403 reauthentication_required` (`e2eeFresh`)
     * on the first keyring provisioning attempt; callers re-run `/native/start` ONCE with `fresh=true`.
     */
    data class StepUpRequired(
        val origin: String,
    ) : KeyringUiState()

    /**
     * Fail-closed locked state: never regenerates an existing account key and never prompts for a
     * per-app passphrase on hosted keyring sessions.
     */
    data class Locked(
        val reason: String,
        val origin: String? = null,
        val host: String? = null,
        val isUnverifiedBuild: Boolean = false,
        val allowRetry: Boolean = true,
        val errorCode: String? = null,
    ) : KeyringUiState()

    /** States with work under way: the lock screen shows progress and offers no sign-in action. */
    val inProgress: Boolean
        get() = this is Starting || this is AwaitingBrowser || this is Exchanging || this is Unlocking
}
