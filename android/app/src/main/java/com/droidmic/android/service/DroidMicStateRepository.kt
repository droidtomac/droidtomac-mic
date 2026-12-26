package com.droidmic.android.service

import com.droidmic.android.model.ConnectionState
import com.droidmic.android.model.StreamingError
import com.droidmic.android.model.StreamingSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared in-process state store keeping [DroidMicService], Notification controls,
 * and [com.droidmic.android.ui.MainActivity] in sync.
 */
object DroidMicStateRepository {
    private val _state = MutableStateFlow(StreamingSnapshot())
    val state: StateFlow<StreamingSnapshot> = _state.asStateFlow()

    fun setConnecting(
        host: String,
        port: Int,
        label: String,
        muted: Boolean,
        sessionStartedAtMs: Long = System.currentTimeMillis(),
    ) {
        _state.value = StreamingSnapshot(
            connectionState = ConnectionState.CONNECTING,
            targetHost = host,
            targetPort = port,
            targetLabel = label,
            isMuted = muted,
            rms = 0f,
            peak = 0f,
            packetsSent = 0L,
            sendErrors = 0L,
            sessionStartedAtMs = sessionStartedAtMs,
            error = null,
        )
    }

    fun setConnected(host: String, port: Int, label: String, muted: Boolean) {
        _state.update { current ->
            current.copy(
                connectionState = ConnectionState.CONNECTED,
                targetHost = host,
                targetPort = port,
                targetLabel = label,
                isMuted = muted,
                sessionStartedAtMs = if (current.sessionStartedAtMs > 0L) {
                    current.sessionStartedAtMs
                } else {
                    System.currentTimeMillis()
                },
                error = null,
            )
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
                isMuted = false,
                rms = 0f,
                peak = 0f,
                packetsSent = 0L,
                sendErrors = 0L,
                error = error,
            )
        }
    }
}
