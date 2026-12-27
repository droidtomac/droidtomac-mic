package com.droidtomac.mic.service

import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.nativebridge.SenderBridge
import com.droidtomac.mic.prefs.TrustedMacRepository
import java.util.concurrent.atomic.AtomicBoolean

sealed class PairingOutcome {
    data class Approved(
        val macIdHex: String,
        val authTokenHex: String,
    ) : PairingOutcome()

    data object CancelledByUser : PairingOutcome()

    data class Failed(
        val error: StreamingError,
        val staleTokenRemoved: Boolean = false,
    ) : PairingOutcome()
}

interface PairingProgressListener {
    fun onPinRequired(remainingAttempts: Int)
    fun onPinInvalid(remainingAttempts: Int)
}

/**
 * Pure, JVM-testable 4-digit PIN & trusted-token pairing handshake runner.
 *
 * Strictly executes BEFORE opening `AudioRecord` or starting `ZeroGcAudioCaptureLoop`
 * so 0 bytes of audio are captured or transmitted until `PAIR_STATUS_APPROVED (2)`.
 */
class PairingHandshakeRunner(
    private val sender: SenderBridge,
    private val trustedMacs: TrustedMacRepository,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val sleepFn: (Long) -> Unit = Thread::sleep,
) {

    fun execute(
        host: String,
        port: Int,
        label: String,
        macIdHex: String?,
        deviceName: String,
        sampleRate: Int = NativeContract.DEFAULT_SAMPLE_RATE,
        isCancelled: () -> Boolean,
        awaitingPinSubmitResult: AtomicBoolean,
        listener: PairingProgressListener,
    ): PairingOutcome {
        val clientIdHex = trustedMacs.getOrCreateClientIdHex()
        val savedTokenHex = trustedMacs.getTokenFor(macIdHex, host)

        val startCode = sender.startPairing(
            host = host,
            port = port,
            sampleRate = sampleRate,
            clientIdHex = clientIdHex,
            deviceName = deviceName,
            savedTokenHex = savedTokenHex,
        )
        if (startCode != 0) {
            return if (isCancelled()) {
                PairingOutcome.CancelledByUser
            } else {
                PairingOutcome.Failed(StreamingError.ConnectFailed(startCode))
            }
        }

        // Pre-allocated once outside the poll loop per docs/JNI_CONTRACT.md.
        val outStrings = Array(NativeContract.PAIR_POLL_STRINGS_LEN) { "" }
        var lastStatus = -1
        var lastRemainingAttempts = -1

        while (!isCancelled()) {
            val status = sender.pollPairing(outStrings)
            if (isCancelled()) {
                return PairingOutcome.CancelledByUser
            }

            when (status) {
                NativeContract.PAIR_STATUS_WAITING -> {
                    lastStatus = status
                }

                NativeContract.PAIR_STATUS_PIN_REQUIRED -> {
                    val remaining = outStrings[0].toIntOrNull() ?: DEFAULT_PIN_ATTEMPTS
                    if (lastStatus != NativeContract.PAIR_STATUS_PIN_REQUIRED) {
                        listener.onPinRequired(remaining)
                    }
                    lastStatus = status
                    lastRemainingAttempts = remaining
                }

                NativeContract.PAIR_STATUS_PIN_INVALID -> {
                    val remaining = outStrings[0].toIntOrNull() ?: 0
                    val submittedFreshAttempt = awaitingPinSubmitResult.getAndSet(false)
                    if (submittedFreshAttempt ||
                        lastStatus != NativeContract.PAIR_STATUS_PIN_INVALID ||
                        remaining != lastRemainingAttempts
                    ) {
                        listener.onPinInvalid(remaining)
                    }
                    lastStatus = status
                    lastRemainingAttempts = remaining
                }

                NativeContract.PAIR_STATUS_APPROVED -> {
                    awaitingPinSubmitResult.set(false)
                    val approvedMacId = outStrings[0]
                    val approvedToken = outStrings[1]
                    val displayName = label.trim().ifEmpty { host }
                    trustedMacs.saveTrustedMac(
                        macIdHex = approvedMacId,
                        authTokenHex = approvedToken,
                        displayName = displayName,
                        host = host,
                    )
                    return PairingOutcome.Approved(
                        macIdHex = approvedMacId,
                        authTokenHex = approvedToken,
                    )
                }

                NativeContract.PAIR_STATUS_REJECTED_CANCELLED -> {
                    return PairingOutcome.Failed(StreamingError.PairingCancelled)
                }

                NativeContract.PAIR_STATUS_REJECTED_TOO_MANY_ATTEMPTS -> {
                    return PairingOutcome.Failed(StreamingError.PairingTooManyAttempts)
                }

                NativeContract.PAIR_STATUS_TIMED_OUT -> {
                    return PairingOutcome.Failed(StreamingError.PairingTimedOut)
                }

                NativeContract.PAIR_STATUS_REVOKED,
                NativeContract.ERR_REVOKED,
                -> {
                    trustedMacs.removeTrustedMacMatching(macIdHex, host)
                    return PairingOutcome.Failed(
                        error = StreamingError.PairingRevoked,
                        staleTokenRemoved = true,
                    )
                }

                NativeContract.PAIR_STATUS_PEER_DISCONNECTED,
                NativeContract.ERR_PEER_DISCONNECTED,
                -> {
                    return PairingOutcome.Failed(StreamingError.MacDisconnected)
                }

                else -> {
                    return PairingOutcome.Failed(StreamingError.ConnectFailed(status))
                }
            }

            try {
                sleepFn(pollIntervalMs)
            } catch (_: InterruptedException) {
                if (isCancelled()) {
                    return PairingOutcome.CancelledByUser
                }
                Thread.currentThread().interrupt()
                return PairingOutcome.CancelledByUser
            }
        }

        return PairingOutcome.CancelledByUser
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 80L
        const val DEFAULT_PIN_ATTEMPTS = 5
    }
}
