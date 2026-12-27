package com.droidtomac.mic.service

import com.droidtomac.mic.model.ConnectionState
import com.droidtomac.mic.model.PinError
import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.model.StreamingSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared in-process state store keeping [DroidToMacService], Notification controls,
 * and [com.droidtomac.mic.ui.MainActivity] in sync.
 */
object DroidToMacStateRepository {
    private val _state = MutableStateFlow(StreamingSnapshot())
    val state: StateFlow<StreamingSnapshot> = _state.asStateFlow()

    fun setPairingRequesting(
        host: String,
        port: Int,
        label: String,
        macIdHex: String?,
        muted: Boolean,
        sessionStartedAtMs: Long = System.currentTimeMillis(),
    ) {
        _state.value = StreamingSnapshot(
            connectionState = ConnectionState.PAIRING_REQUESTING,
            targetHost = host,
            targetPort = port,
            targetLabel = label,
            targetMacIdHex = macIdHex,
            isMuted = muted,
            rms = 0f,
            peak = 0f,
            packetsSent = 0L,
            sendErrors = 0L,
            sessionStartedAtMs = sessionStartedAtMs,
            error = null,
            pendingPinMacName = "",
            pinError = null,
            pinRemainingAttempts = 0,
            isPinSubmitting = false,
            pinInvalidNonce = 0,
        )
    }

    fun setPairingPinRequired(
        macName: String,
        remainingAttempts: Int,
    ) {
        _state.update { current ->
            current.copy(
                connectionState = ConnectionState.PAIRING_PIN_REQUIRED,
                pendingPinMacName = macName,
                pinError = null,
                pinRemainingAttempts = remainingAttempts,
                isPinSubmitting = false,
                error = null,
            )
        }
    }

    fun setPinSubmitting(submitting: Boolean) {
        _state.update { current ->
            if (current.connectionState != ConnectionState.PAIRING_PIN_REQUIRED) {
                current
            } else {
                current.copy(
                    isPinSubmitting = submitting,
                    pinError = if (submitting) null else current.pinError,
                )
            }
        }
    }

    fun setPinInvalid(remainingAttempts: Int) {
        _state.update { current ->
            current.copy(
                connectionState = ConnectionState.PAIRING_PIN_REQUIRED,
                pinError = PinError.INVALID_CODE,
                pinRemainingAttempts = remainingAttempts,
                isPinSubmitting = false,
                pinInvalidNonce = current.pinInvalidNonce + 1,
            )
        }
    }

    fun setConnecting(
        host: String,
        port: Int,
        label: String,
        muted: Boolean,
        macIdHex: String? = null,
        sessionStartedAtMs: Long = System.currentTimeMillis(),
    ) {
        _state.update { current ->
            StreamingSnapshot(
                connectionState = ConnectionState.CONNECTING,
                targetHost = host,
                targetPort = port,
                targetLabel = label,
                targetMacIdHex = macIdHex ?: current.targetMacIdHex,
                isMuted = muted,
                rms = 0f,
                peak = 0f,
                packetsSent = 0L,
                sendErrors = 0L,
                sessionStartedAtMs = if (current.sessionStartedAtMs > 0L) {
                    current.sessionStartedAtMs
                } else {
                    sessionStartedAtMs
                },
                error = null,
                pendingPinMacName = "",
                pinError = null,
                pinRemainingAttempts = 0,
                isPinSubmitting = false,
                pinInvalidNonce = 0,
            )
        }
    }

    fun setConnected(
        host: String,
        port: Int,
        label: String,
        muted: Boolean,
        macIdHex: String? = null,
    ) {
        _state.update { current ->
            current.copy(
                connectionState = ConnectionState.CONNECTED,
                targetHost = host,
                targetPort = port,
                targetLabel = label,
                targetMacIdHex = macIdHex ?: current.targetMacIdHex,
                isMuted = muted,
                sessionStartedAtMs = if (current.sessionStartedAtMs > 0L) {
                    current.sessionStartedAtMs
                } else {
                    System.currentTimeMillis()
                },
                error = null,
                pendingPinMacName = "",
                pinError = null,
                pinRemainingAttempts = 0,
                isPinSubmitting = false,
                pinInvalidNonce = 0,
            )
        }
    }

    fun setReconnecting() {
        _state.update { current ->
            if (current.connectionState != ConnectionState.CONNECTED) {
                current
            } else {
                current.copy(
                    connectionState = ConnectionState.RECONNECTING,
                    rms = 0f,
                    peak = 0f,
                )
            }
        }
    }

    fun setReconnected() {
        _state.update { current ->
            if (current.connectionState != ConnectionState.RECONNECTING) {
                current
            } else {
                current.copy(
                    connectionState = ConnectionState.CONNECTED,
                    error = null,
                )
            }
        }
    }

    fun setMuted(muted: Boolean) {
        _state.update { current ->
            current.copy(
                isMuted = muted,
                rms = if (muted) 0f else current.rms,
                peak = if (muted) 0f else current.peak,
            )
        }
    }

    fun updateTelemetry(
        rms: Float,
        peak: Float,
        packetsSent: Long,
        sendErrors: Long,
    ) {
        _state.update { current ->
            if (current.connectionState != ConnectionState.CONNECTED) {
                current
            } else {
                current.copy(
                    rms = if (current.isMuted) 0f else rms,
                    peak = if (current.isMuted) 0f else peak,
                    packetsSent = packetsSent,
                    sendErrors = sendErrors,
                )
            }
        }
    }

    fun setError(error: StreamingError) {
        _state.update { current ->
            current.copy(
                connectionState = ConnectionState.ERROR,
                rms = 0f,
                peak = 0f,
                error = error,
                pendingPinMacName = "",
                pinError = null,
                pinRemainingAttempts = 0,
                isPinSubmitting = false,
                pinInvalidNonce = 0,
            )
        }
    }

    fun setDisconnected(error: StreamingError? = null) {
        _state.update { current ->
            StreamingSnapshot(
                connectionState = if (error != null) ConnectionState.ERROR else ConnectionState.DISCONNECTED,
                targetHost = current.targetHost,
                targetPort = current.targetPort,
                targetLabel = current.targetLabel,
                targetMacIdHex = current.targetMacIdHex,
                isMuted = false,
                rms = 0f,
                peak = 0f,
                packetsSent = 0L,
                sendErrors = 0L,
                error = error,
                pendingPinMacName = "",
                pinError = null,
                pinRemainingAttempts = 0,
                isPinSubmitting = false,
                pinInvalidNonce = 0,
            )
        }
    }
}
