package org.kysecurity.calendar.core.keyring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The lock screen shows progress, and no sign-in action, exactly while work is under way. */
class KeyringUiStateTest {
    @Test
    fun inProgressStates() {
        val busy = listOf(
            KeyringUiState.Starting,
            KeyringUiState.AwaitingBrowser("o", "u", "p", fresh = false),
            KeyringUiState.Exchanging,
            KeyringUiState.Unlocking,
        )
        val idle = listOf(
            KeyringUiState.Idle,
            KeyringUiState.NoCallback("o", fresh = false),
            KeyringUiState.Locked("r"),
            KeyringUiState.UnverifiedBuild("o", "h"),
            KeyringUiState.StepUpRequired("o"),
            KeyringUiState.Ready(),
        )
        assertEquals(busy.map { true }, busy.map { it.inProgress })
        assertEquals(idle.map { false }, idle.map { it.inProgress })
    }
}
