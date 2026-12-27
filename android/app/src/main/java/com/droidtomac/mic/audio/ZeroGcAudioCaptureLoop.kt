package com.droidtomac.mic.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.nativebridge.SenderBridge
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Source of mono PCM16 frames read into a caller-owned, pre-allocated [ShortArray].
 */
interface AudioFrameSource : Closeable {
    fun startRecording()
    fun readBlocking(buffer: ShortArray, offset: Int, size: Int): Int
    fun stopAndRelease()
    override fun close() = stopAndRelease()
}

/**
 * Android [AudioRecord] implementation capturing 48 kHz mono PCM16.
 *
 * AudioSource choice:
 * - Prefers [MediaRecorder.AudioSource.VOICE_RECOGNITION] for clean, natural microphone tone
 *   without aggressive VoIP echo-cancellation/AGC pumping or speaker-ducking side effects.
 * - Falls back to [MediaRecorder.AudioSource.MIC] if the device rejects VOICE_RECOGNITION.
 */
class AndroidAudioRecordSource(
    private val sampleRate: Int = NativeContract.DEFAULT_SAMPLE_RATE,
    private val frameSamples: Int = NativeContract.DEFAULT_FRAME_SAMPLES,
) : AudioFrameSource {

    private val audioRecord: AudioRecord = createAudioRecord(sampleRate, frameSamples)

    override fun startRecording() {
        audioRecord.startRecording()
    }

    override fun readBlocking(buffer: ShortArray, offset: Int, size: Int): Int {
        return audioRecord.read(buffer, offset, size, AudioRecord.READ_BLOCKING)
    }

    override fun stopAndRelease() {
        try {
            if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                audioRecord.stop()
            }
        } catch (_: IllegalStateException) {
            // Ignore if already stopped.
        } finally {
            audioRecord.release()
        }
    }

    companion object {
        @SuppressLint("MissingPermission")
        private fun createAudioRecord(sampleRate: Int, frameSamples: Int): AudioRecord {
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBytes = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            require(minBytes > 0) {
                "Device rejected 48 kHz mono PCM16 AudioRecord (minBufferSize=$minBytes)"
            }
            // Buffer at least 4 frames (40 ms) to absorb Wi-Fi/scheduler jitter without over-buffering
            val targetBytes = maxOf(minBytes, frameSamples * 2 * 4)
            val format = AudioFormat.Builder()
                .setEncoding(audioFormat)
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .build()

            val preferredSources = intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )

            var lastError: Throwable? = null
            for (source in preferredSources) {
                try {
                    val record = AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(targetBytes)
                        .build()
                    if (record.state == AudioRecord.STATE_INITIALIZED) {
                        return record
                    }
                    record.release()
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw IllegalStateException("Failed to initialize AudioRecord at $sampleRate Hz", lastError)
        }
    }
}

/**
 * Primitive callback invoked on telemetry ticks (zero boxed DTO allocation per audio frame).
 */
fun interface TelemetryListener {
    fun onStats(connected: Boolean, rms: Float, peak: Float, packetsSent: Long, sendErrors: Long)
}

/**
 * High-priority, zero-GC audio capture & UDP transmit loop.
 *
 * Pre-allocates:
 * - A single `ShortArray(frameSamples)` (default 480 samples = 10 ms @ 48 kHz)
 * - A single `FloatArray(5)` for lock-free `nativeGetStats` polling
 *
 * Both arrays are allocated ONCE outside the loop and reused on every iteration.
 */
class ZeroGcAudioCaptureLoop(
    private val sender: SenderBridge,
    private val audioSource: AudioFrameSource,
    private val frameSamples: Int = NativeContract.DEFAULT_FRAME_SAMPLES,
    private val statsIntervalMs: Long = 33L,
    private val heartbeatIntervalMs: Long = 500L,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val setUrgentThreadPriority: () -> Unit = {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
    },
    private val onStats: TelemetryListener? = null,
    private val onConnectionHealthChanged: ((reconnecting: Boolean) -> Unit)? = null,
    private val onPeerDisconnected: (() -> Unit)? = null,
    private val onRevoked: (() -> Unit)? = null,
    private val onFatalError: ((StreamingError) -> Unit)? = null,
) {
    private val running = AtomicBoolean(false)

    // Pre-allocated ONCE outside the capture loop — reused on every iteration (zero per-frame GC).
    private val pcmBuffer = ShortArray(frameSamples)
    private val statsBuffer = FloatArray(NativeContract.STATS_ARRAY_LEN)

    fun stop() {
        running.set(false)
    }

    /**
     * Runs the capture loop synchronously on the caller's dedicated audio thread until [stop]
     * is called or an unrecoverable error occurs. Always releases [audioSource] before returning.
     */
    fun runLoop() {
        if (!running.compareAndSet(false, true)) return
        setUrgentThreadPriority()

        var lastStatsMs = 0L
        var lastHeartbeatMs = clockMs()
        var consecutiveErrors = 0
        var isReconnecting = false

        try {
            audioSource.startRecording()
            while (running.get()) {
                val readCount = audioSource.readBlocking(pcmBuffer, 0, pcmBuffer.size)
                val nowMs = clockMs()

                if (readCount > 0) {
                    consecutiveErrors = 0
                    val sent = sender.sendPcm16(pcmBuffer, readCount)
                    if (sent == NativeContract.ERR_REVOKED) {
                        notifyRevoked()
                        break
                    } else if (sent == NativeContract.ERR_PEER_DISCONNECTED) {
                        notifyPeerDisconnected()
                        break
                    } else if (sent == NativeContract.ERR_NOT_CONNECTED ||
                        sent == NativeContract.ERR_INVALID_HANDLE
                    ) {
                        break
                    }
                } else if (readCount < 0) {
                    // Negative AudioRecord error code.
                    consecutiveErrors += 1
                    if (consecutiveErrors >= MAX_CONSECUTIVE_READ_ERRORS) {
                        onFatalError?.invoke(StreamingError.AudioCaptureReadError(readCount))
                        break
                    }
                }

                // Periodic zero-GC heartbeat drains control packets (ControlAck, Disconnect,
                // PairApproved, PairRejected) and tracks peer liveness.
                if (nowMs - lastHeartbeatMs >= heartbeatIntervalMs) {
                    val hbResult = sender.sendHeartbeat()
                    lastHeartbeatMs = nowMs
                    if (hbResult == NativeContract.ERR_REVOKED) {
                        notifyRevoked()
                        break
                    } else if (hbResult == NativeContract.ERR_PEER_DISCONNECTED) {
                        notifyPeerDisconnected()
                        break
                    } else if (hbResult == NativeContract.ERR_NOT_CONNECTED ||
                        hbResult == NativeContract.ERR_INVALID_HANDLE
                    ) {
                        break
                    } else if (hbResult == NativeContract.HEARTBEAT_STATUS_RECONNECTING) {
                        if (!isReconnecting) {
                            isReconnecting = true
                            onConnectionHealthChanged?.invoke(true)
                        }
                    } else if (hbResult == NativeContract.HEARTBEAT_STATUS_CONNECTED) {
                        if (isReconnecting) {
                            isReconnecting = false
                            onConnectionHealthChanged?.invoke(false)
                        }
                    }
                }

                if (onStats != null && nowMs - lastStatsMs >= statsIntervalMs) {
                    if (sender.getStats(statsBuffer) == 0) {
                        onStats.onStats(
                            connected = statsBuffer[NativeContract.STAT_CONNECTED] >= 0.5f,
                            rms = statsBuffer[NativeContract.STAT_RMS],
                            peak = statsBuffer[NativeContract.STAT_PEAK],
                            packetsSent = statsBuffer[NativeContract.STAT_PACKETS_SENT].toLong(),
                            sendErrors = statsBuffer[NativeContract.STAT_SEND_ERRORS].toLong(),
                        )
                    }
                    lastStatsMs = nowMs
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                onFatalError?.invoke(StreamingError.AudioCaptureFailed(t.message))
            }
        } finally {
            running.set(false)
            runCatching { audioSource.stopAndRelease() }
        }
    }

    private fun notifyRevoked() {
        val revokedCallback = onRevoked
        if (revokedCallback != null) {
            revokedCallback.invoke()
        } else {
            onFatalError?.invoke(StreamingError.PairingRevoked)
        }
    }

    private fun notifyPeerDisconnected() {
        val disconnectedCallback = onPeerDisconnected
        if (disconnectedCallback != null) {
            disconnectedCallback.invoke()
        } else {
            onFatalError?.invoke(StreamingError.MacDisconnected)
        }
    }

    companion object {
        private const val MAX_CONSECUTIVE_READ_ERRORS = 10
    }
}
