package top.ntutn.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidInstallRecoveryTest {
    @Test fun installedVersionRecoversSuccessWhenProcessWasReplacedBeforeCallback() {
        for (recorded in AndroidInstallSessionState.entries) {
            assertEquals(AndroidInstallSessionState.Succeeded, reconcileInstallState(recorded, 7, 7, false))
            assertEquals(AndroidInstallSessionState.Succeeded, reconcileInstallState(recorded, 8, 7, false))
        }
    }

    @Test fun missingOrAbandonedSessionMustNotLookLikeSuccessfulDispatch() {
        for (recorded in listOf(AndroidInstallSessionState.Installing, AndroidInstallSessionState.UserActionRequired, AndroidInstallSessionState.Confirming)) {
            assertEquals(AndroidInstallSessionState.Failed, reconcileInstallState(recorded, 6, 7, false))
        }
    }

    @Test fun liveSessionRetainsPendingConfirmationAndFailure() {
        for (recorded in AndroidInstallSessionState.entries) {
            assertEquals(recorded, reconcileInstallState(recorded, 6, 7, true))
        }
    }

    @Test fun successCallbackSurvivesSessionRemovalAndStalePackageInfo() {
        assertEquals(AndroidInstallSessionState.Succeeded, reconcileInstallState(AndroidInstallSessionState.Succeeded, 6, 7, false))
    }

    @Test fun unknownOrMissingPersistedStateFallsBackToFailure() {
        assertEquals(AndroidInstallSessionState.Failed, parseInstallState(null))
        assertEquals(AndroidInstallSessionState.Failed, parseInstallState("FutureState"))
        for (state in AndroidInstallSessionState.entries) assertEquals(state, parseInstallState(state.name))
    }

    @Test fun interruptedPreparationFailsButCurrentPreparationStaysPending() {
        assertEquals(AndroidInstallSessionState.Failed, reconcileInstallState(
            AndroidInstallSessionState.Installing, 6, 7, true, sessionSealed = false,
        ))
        assertEquals(AndroidInstallSessionState.Installing, reconcileInstallState(
            AndroidInstallSessionState.Installing, 6, 7, true, sessionSealed = false, preparing = true,
        ))
    }

    @Test fun corruptTargetVersionDoesNotInventSuccess() {
        assertEquals(AndroidInstallSessionState.Failed, reconcileInstallState(
            AndroidInstallSessionState.Failed, 6, 0, false,
        ))
    }

    @Test fun acknowledgedTerminalResultSurvivesRecreation() {
        for (state in listOf(AndroidInstallSessionState.Succeeded, AndroidInstallSessionState.Failed)) {
            assertTrue(isInstallStatusAcknowledged(state, state.name))
            assertFalse(isInstallStatusAcknowledged(state, null))
        }
    }

    @Test fun dismissingFailureDoesNotHideLaterRecoveredSuccess() {
        assertFalse(isInstallStatusAcknowledged(AndroidInstallSessionState.Succeeded, "Failed"))
        for (state in listOf(AndroidInstallSessionState.Installing, AndroidInstallSessionState.UserActionRequired, AndroidInstallSessionState.Confirming)) {
            assertFalse(isInstallStatusAcknowledged(state, state.name))
        }
    }

    @Test fun staleDialogCannotAcknowledgeNewSessionOrNewState() {
        val shown = AndroidInstallSessionStatus(10, 7, AndroidInstallSessionState.Failed, null)
        assertTrue(canAcknowledgeInstallStatus(shown, shown))
        assertFalse(canAcknowledgeInstallStatus(shown.copy(sessionId = 11), shown))
        assertFalse(canAcknowledgeInstallStatus(shown.copy(versionCode = 8), shown))
        assertFalse(canAcknowledgeInstallStatus(shown.copy(state = AndroidInstallSessionState.Succeeded), shown))
        val pending = shown.copy(state = AndroidInstallSessionState.Installing)
        assertFalse(canAcknowledgeInstallStatus(pending, pending))
    }

    @Test fun latePendingCallbackCannotResurrectCancelledOrSuccessfulSession() {
        assertFalse(shouldAcceptInstallCallback(AndroidInstallSessionState.Failed, AndroidInstallSessionState.UserActionRequired))
        for (incoming in AndroidInstallSessionState.entries) {
            assertFalse(shouldAcceptInstallCallback(AndroidInstallSessionState.Succeeded, incoming))
        }
        assertTrue(shouldAcceptInstallCallback(AndroidInstallSessionState.Failed, AndroidInstallSessionState.Succeeded))
        assertTrue(shouldAcceptInstallCallback(AndroidInstallSessionState.Installing, AndroidInstallSessionState.UserActionRequired))
    }

    @Test fun onlyPendingStatesNeedPlatformPolling() {
        for (state in AndroidInstallSessionState.entries) {
            assertEquals(state == AndroidInstallSessionState.Failed || state == AndroidInstallSessionState.Succeeded, state.isTerminal())
        }
    }
}
