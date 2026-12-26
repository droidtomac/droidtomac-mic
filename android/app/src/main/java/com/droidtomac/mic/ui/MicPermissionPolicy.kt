package com.droidtomac.mic.ui

enum class MicPermissionTapAction {
    CONNECT_NOW,
    REQUEST_SYSTEM_DIALOG,
    OPEN_APP_SETTINGS,
}

data class MicPermissionResultOutcome(
    val shouldConnectNow: Boolean,
    val shouldOpenSettings: Boolean,
    val shouldShowPermissionError: Boolean,
    val permanentlyDenied: Boolean,
)

/**
 * Pure decision policy for native Android runtime microphone permission prompts:
 * - Auto-prompt once per Activity session when RECORD_AUDIO is missing and not permanently denied.
 * - On Start Mic tap without RECORD_AUDIO, launch the native system modal directly (or open
 *   Android App Settings if permanently denied so the user can toggle Microphone in one tap).
 * - When granted from a Start Mic tap, immediately proceed to connect without requiring a second tap.
 */
object MicPermissionPolicy {
    const val INSTANT_OS_BLOCK_THRESHOLD_MS = 250L

    fun isPermanentlyDenied(
        hasMicPermission: Boolean,
        recordedPermanentlyDenied: Boolean,
        shouldShowRationale: Boolean,
    ): Boolean {
        if (hasMicPermission) return false
        return recordedPermanentlyDenied && !shouldShowRationale
    }

    fun shouldAutoPromptOnLaunch(
        hasMicPermission: Boolean,
        hasAutoPromptedThisSession: Boolean,
        recordedPermanentlyDenied: Boolean,
        shouldShowRationale: Boolean,
    ): Boolean {
        if (hasMicPermission || hasAutoPromptedThisSession) return false
        return !isPermanentlyDenied(
            hasMicPermission = false,
            recordedPermanentlyDenied = recordedPermanentlyDenied,
            shouldShowRationale = shouldShowRationale,
        )
    }

    fun decideStartMicTapAction(
        hasMicPermission: Boolean,
        recordedPermanentlyDenied: Boolean,
        shouldShowRationale: Boolean,
    ): MicPermissionTapAction {
        if (hasMicPermission) return MicPermissionTapAction.CONNECT_NOW
        return if (
            isPermanentlyDenied(
                hasMicPermission = false,
                recordedPermanentlyDenied = recordedPermanentlyDenied,
                shouldShowRationale = shouldShowRationale,
            )
        ) {
            MicPermissionTapAction.OPEN_APP_SETTINGS
        } else {
            MicPermissionTapAction.REQUEST_SYSTEM_DIALOG
        }
    }

    fun evaluateMicPermissionResult(
        granted: Boolean,
        connectAfterGrant: Boolean,
        rationaleBeforeRequest: Boolean,
        rationaleAfterRequest: Boolean,
        elapsedMs: Long,
        previouslyPermanentlyDenied: Boolean,
    ): MicPermissionResultOutcome {
        if (granted) {
            return MicPermissionResultOutcome(
                shouldConnectNow = connectAfterGrant,
                shouldOpenSettings = false,
                shouldShowPermissionError = false,
                permanentlyDenied = false,
            )
        }

        // Transitioning rationale=true -> rationale=false on denial means the user just crossed
        // the Android permanent-denial threshold (2nd denial on Android 11+ or "Don't ask again").
        val transitionedToPermanentDenial = rationaleBeforeRequest && !rationaleAfterRequest

        // Returning denied with rationale=false both before and after within a few milliseconds
        // indicates the OS silently blocked the dialog without showing it to the user.
        val blockedSilentlyByOs =
            !rationaleBeforeRequest &&
                !rationaleAfterRequest &&
                elapsedMs < INSTANT_OS_BLOCK_THRESHOLD_MS

        val nowPermanentlyDenied = when {
            rationaleAfterRequest -> false
            transitionedToPermanentDenial || blockedSilentlyByOs -> true
            else -> previouslyPermanentlyDenied
        }

        return MicPermissionResultOutcome(
            shouldConnectNow = false,
            shouldOpenSettings = connectAfterGrant && blockedSilentlyByOs,
            shouldShowPermissionError = connectAfterGrant && nowPermanentlyDenied,
            permanentlyDenied = nowPermanentlyDenied,
        )
    }
}
