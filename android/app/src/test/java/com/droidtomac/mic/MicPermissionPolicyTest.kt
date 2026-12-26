package com.droidtomac.mic

import com.droidtomac.mic.ui.MicPermissionPolicy
import com.droidtomac.mic.ui.MicPermissionTapAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicPermissionPolicyTest {

    @Test
    fun firstLaunchAutoPromptsWhenPermissionMissingAndNotPromptedYet() {
        assertTrue(
            MicPermissionPolicy.shouldAutoPromptOnLaunch(
                hasMicPermission = false,
                hasAutoPromptedThisSession = false,
                recordedPermanentlyDenied = false,
                shouldShowRationale = false,
            ),
        )
    }

    @Test
    fun autoPromptDoesNotRepeatWithinSameActivitySession() {
        assertFalse(
            MicPermissionPolicy.shouldAutoPromptOnLaunch(
                hasMicPermission = false,
                hasAutoPromptedThisSession = true,
                recordedPermanentlyDenied = false,
                shouldShowRationale = true,
            ),
        )
    }

    @Test
    fun autoPromptSkipsWhenPermissionAlreadyGrantedOrPermanentlyDenied() {
        assertFalse(
            MicPermissionPolicy.shouldAutoPromptOnLaunch(
                hasMicPermission = true,
                hasAutoPromptedThisSession = false,
                recordedPermanentlyDenied = false,
                shouldShowRationale = false,
            ),
        )
        assertFalse(
            MicPermissionPolicy.shouldAutoPromptOnLaunch(
                hasMicPermission = false,
                hasAutoPromptedThisSession = false,
                recordedPermanentlyDenied = true,
                shouldShowRationale = false,
            ),
        )
    }

    @Test
    fun startMicTapConnectsImmediatelyWhenPermissionGranted() {
        assertEquals(
            MicPermissionTapAction.CONNECT_NOW,
            MicPermissionPolicy.decideStartMicTapAction(
                hasMicPermission = true,
                recordedPermanentlyDenied = true,
                shouldShowRationale = false,
            ),
        )
    }

    @Test
    fun startMicTapRequestsSystemDialogWhenMissingAndNotPermanentlyDenied() {
        assertEquals(
            MicPermissionTapAction.REQUEST_SYSTEM_DIALOG,
            MicPermissionPolicy.decideStartMicTapAction(
                hasMicPermission = false,
                recordedPermanentlyDenied = false,
                shouldShowRationale = false,
            ),
        )
        assertEquals(
            MicPermissionTapAction.REQUEST_SYSTEM_DIALOG,
            MicPermissionPolicy.decideStartMicTapAction(
                hasMicPermission = false,
                recordedPermanentlyDenied = true,
                shouldShowRationale = true,
            ),
        )
    }

    @Test
    fun startMicTapOpensAppSettingsWhenPermanentlyDenied() {
        assertEquals(
            MicPermissionTapAction.OPEN_APP_SETTINGS,
            MicPermissionPolicy.decideStartMicTapAction(
                hasMicPermission = false,
                recordedPermanentlyDenied = true,
                shouldShowRationale = false,
            ),
        )
    }

    @Test
    fun grantAfterStartMicTapConnectsImmediatelyAndClearsPermanentDenial() {
        val outcome = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = true,
            connectAfterGrant = true,
            rationaleBeforeRequest = true,
            rationaleAfterRequest = false,
            elapsedMs = 900L,
            previouslyPermanentlyDenied = true,
        )
        assertTrue(outcome.shouldConnectNow)
        assertFalse(outcome.shouldOpenSettings)
        assertFalse(outcome.shouldShowPermissionError)
        assertFalse(outcome.permanentlyDenied)
    }

    @Test
    fun grantDuringLaunchAutoPromptDoesNotAutoConnect() {
        val outcome = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = true,
            connectAfterGrant = false,
            rationaleBeforeRequest = false,
            rationaleAfterRequest = false,
            elapsedMs = 700L,
            previouslyPermanentlyDenied = false,
        )
        assertFalse(outcome.shouldConnectNow)
        assertFalse(outcome.shouldOpenSettings)
        assertFalse(outcome.shouldShowPermissionError)
        assertFalse(outcome.permanentlyDenied)
    }

    @Test
    fun firstDenialKeepsScreenCleanAndNotPermanentlyDenied() {
        val outcome = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = false,
            connectAfterGrant = true,
            rationaleBeforeRequest = false,
            rationaleAfterRequest = true,
            elapsedMs = 1_200L,
            previouslyPermanentlyDenied = false,
        )
        assertFalse(outcome.shouldConnectNow)
        assertFalse(outcome.shouldOpenSettings)
        assertFalse(outcome.shouldShowPermissionError)
        assertFalse(outcome.permanentlyDenied)
    }

    @Test
    fun secondDenialMarksPermanentlyDeniedAndShowsErrorOnlyWhenConnecting() {
        val fromLaunch = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = false,
            connectAfterGrant = false,
            rationaleBeforeRequest = true,
            rationaleAfterRequest = false,
            elapsedMs = 1_100L,
            previouslyPermanentlyDenied = false,
        )
        assertTrue(fromLaunch.permanentlyDenied)
        assertFalse(fromLaunch.shouldOpenSettings)
        assertFalse(fromLaunch.shouldShowPermissionError)

        val fromStartTap = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = false,
            connectAfterGrant = true,
            rationaleBeforeRequest = true,
            rationaleAfterRequest = false,
            elapsedMs = 1_100L,
            previouslyPermanentlyDenied = false,
        )
        assertTrue(fromStartTap.permanentlyDenied)
        assertFalse(fromStartTap.shouldOpenSettings)
        assertTrue(fromStartTap.shouldShowPermissionError)
    }

    @Test
    fun silentOsBlockOnStartMicTapImmediatelyOpensAppSettings() {
        val outcome = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = false,
            connectAfterGrant = true,
            rationaleBeforeRequest = false,
            rationaleAfterRequest = false,
            elapsedMs = 45L,
            previouslyPermanentlyDenied = false,
        )
        assertFalse(outcome.shouldConnectNow)
        assertTrue(outcome.permanentlyDenied)
        assertTrue(outcome.shouldOpenSettings)
        assertTrue(outcome.shouldShowPermissionError)
    }

    @Test
    fun slowBackDismissalOnFirstPromptDoesNotFalselyMarkPermanentlyDenied() {
        val outcome = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = false,
            connectAfterGrant = false,
            rationaleBeforeRequest = false,
            rationaleAfterRequest = false,
            elapsedMs = 900L,
            previouslyPermanentlyDenied = false,
        )
        assertFalse(outcome.permanentlyDenied)
        assertFalse(outcome.shouldOpenSettings)
        assertFalse(outcome.shouldShowPermissionError)
    }
}
