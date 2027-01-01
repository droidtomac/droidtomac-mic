package com.droidtomac.mic.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.droidtomac.mic.R
import com.droidtomac.mic.audio.AndroidAudioRecordSource
import com.droidtomac.mic.audio.ZeroGcAudioCaptureLoop
import com.droidtomac.mic.model.ConnectionState
import com.droidtomac.mic.model.EndpointValidator
import com.droidtomac.mic.model.PinInputHelper
import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.model.StreamingSnapshot
import com.droidtomac.mic.nativebridge.ManagedSenderBridge
import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.nativebridge.SenderBridge
import com.droidtomac.mic.prefs.AppLanguageManager
import com.droidtomac.mic.prefs.EndpointPreferences
import com.droidtomac.mic.ui.MainActivity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure decision helper determining whether a dismissed foreground streaming
 * notification should be immediately re-posted (Android 14+ allows swiping away
 * ongoing foreground notifications even while the service keeps streaming).
 */
object NotificationPersistencePolicy {
    fun shouldRepostOnDismiss(
        connectionState: ConnectionState,
        isStopping: Boolean,
    ): Boolean {
        if (isStopping) return false
        return connectionState == ConnectionState.PAIRING_REQUESTING ||
            connectionState == ConnectionState.PAIRING_PIN_REQUIRED ||
            connectionState == ConnectionState.CONNECTING ||
            connectionState == ConnectionState.CONNECTED ||
            connectionState == ConnectionState.RECONNECTING
    }

    fun shouldRepostOnDismiss(
        snapshot: StreamingSnapshot,
        isStopping: Boolean,
    ): Boolean = shouldRepostOnDismiss(
        connectionState = snapshot.connectionState,
        isStopping = isStopping,
    )
}

/**
 * Presentation mode for the Concept C custom streaming notification.
 */
enum class StreamingNotificationMode {
    CONNECTING,
    RECONNECTING,
    MUTED,
    LIVE,
}

object StreamingNotificationPolicy {
    /**
     * Silent IMPORTANCE_DEFAULT channel for the persistent ongoing microphone notification.
     */
    const val LIVE_CHANNEL_ID = "droidtomac_live_streaming"
    const val LIVE_CHANNEL_IMPORTANCE = NotificationManager.IMPORTANCE_DEFAULT

    fun modeFor(
        connectionState: ConnectionState,
        isMuted: Boolean,
    ): StreamingNotificationMode = when {
        connectionState == ConnectionState.PAIRING_REQUESTING ||
            connectionState == ConnectionState.PAIRING_PIN_REQUIRED ||
            connectionState == ConnectionState.CONNECTING -> StreamingNotificationMode.CONNECTING
        connectionState == ConnectionState.RECONNECTING -> StreamingNotificationMode.RECONNECTING
        isMuted -> StreamingNotificationMode.MUTED
        else -> StreamingNotificationMode.LIVE
    }

    /**
     * Format a clean, editorial notification title without duplicating the app name
     * or appending noisy `(IP:port)` suffixes when a friendly Mac display name exists.
     */
    fun formatCleanNotificationTitle(
        targetLabel: String,
        targetHost: String,
        fallbackTitle: String,
    ): String {
        val cleanedLabel = stripEndpointSuffix(targetLabel.trim())
        if (cleanedLabel.isNotEmpty()) return cleanedLabel
        val cleanedHost = targetHost.trim().substringBefore(':')
        if (cleanedHost.isNotEmpty()) return cleanedHost
        return fallbackTitle
    }

    /**
     * Converts a wall-clock session start timestamp into a [SystemClock.elapsedRealtime]
     * base suitable for [RemoteViews.setChronometer].
     */
    fun toElapsedRealtimeBase(
        wallStartedAtMs: Long,
        nowWallMs: Long,
        nowElapsedRealtimeMs: Long,
    ): Long {
        val elapsedSinceStart = (nowWallMs - wallStartedAtMs).coerceAtLeast(0L)
        return (nowElapsedRealtimeMs - elapsedSinceStart).coerceAtLeast(0L)
    }

    private fun stripEndpointSuffix(raw: String): String {
        if (!raw.endsWith(")")) return raw
        val openIdx = raw.lastIndexOf(" (")
        if (openIdx <= 0) return raw
        val inside = raw.substring(openIdx + 2, raw.length - 1).trim()
        val looksLikeHostPort = inside.contains(':') && inside.none { it.isWhitespace() }
        return if (looksLikeHostPort) raw.substring(0, openIdx).trim() else raw
    }
}

/**
 * Tracks a single session start timestamp so the Live Update / Now Bar chronometer
 * keeps running smoothly across CONNECTING -> CONNECTED transitions, mute toggles,
 * locale refreshes, and notification reposts, and resets only on disconnect.
 */
class StreamingChronometerTracker {
    private val startedAtMs = AtomicLong(0L)

    fun startNewSession(nowMs: Long): Long {
        val normalized = nowMs.coerceAtLeast(1L)
        startedAtMs.set(normalized)
        return normalized
    }

    fun currentOrStart(nowMs: Long): Long {
        val normalized = nowMs.coerceAtLeast(1L)
        while (true) {
            val current = startedAtMs.get()
            if (current > 0L) return current
            if (startedAtMs.compareAndSet(0L, normalized)) return normalized
        }
    }

    fun currentTimestampOrNull(): Long? = startedAtMs.get().takeIf { it > 0L }

    fun reset() {
        startedAtMs.set(0L)
    }
}

/**
 * Microphone Foreground Service handling 4-digit PIN / trusted-token pairing first
 * (0 audio captured until APPROVED) and then running the high-priority, zero-GC audio
 * capture loop under screen lock via a partial WakeLock.
 */
class DroidToMacService : Service() {

    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DroidToMac-Control").apply { isDaemon = true }
    }

    private lateinit var endpointPreferences: EndpointPreferences

    private val mutedFlag = AtomicBoolean(false)
    private val stoppingFlag = AtomicBoolean(false)
    private val pairingCancelled = AtomicBoolean(false)
    private val awaitingPinSubmitResult = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val chronometerTracker = StreamingChronometerTracker()
    private val sessionLock = Any()

    private var activeSender: SenderBridge? = null
    private var activeLoop: ZeroGcAudioCaptureLoop? = null
    private var captureThread: Thread? = null
    private var pairingThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var currentTargetLabel: String = ""
    private var currentTargetHost: String = ""
    private var currentTargetMacIdHex: String? = null

    override fun onCreate() {
        super.onCreate()
        endpointPreferences = EndpointPreferences(this)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty().trim()
                val port = intent.getIntExtra(EXTRA_PORT, 0)
                val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().trim()
                val macIdHex = intent.getStringExtra(EXTRA_MAC_ID_HEX)?.trim()?.takeIf { it.isNotEmpty() }
                handleStartRequest(host, port, label, macIdHex)
            }
            ACTION_SUBMIT_PIN -> {
                val pin = PinInputHelper.sanitize(intent.getStringExtra(EXTRA_PIN).orEmpty())
                if (PinInputHelper.isComplete(pin)) {
                    controlExecutor.execute {
                        submitPinInternal(pin)
                    }
                }
            }
            ACTION_CANCEL_PAIRING -> {
                cancelActiveSessionAndStop(error = null)
            }
            ACTION_TOGGLE_MUTE -> {
                val nextMuted = !mutedFlag.get()
                applyMute(nextMuted)
            }
            ACTION_SET_MUTE -> {
                val muted = intent.getBooleanExtra(EXTRA_MUTED, false)
                applyMute(muted)
            }
            ACTION_REFRESH_LOCALE -> {
                ensureNotificationChannel()
                val snapshot = DroidToMacStateRepository.state.value
                if (NotificationPersistencePolicy.shouldRepostOnDismiss(snapshot, stoppingFlag.get())) {
                    updateNotification(
                        connectionState = snapshot.connectionState,
                        targetLabel = currentTargetLabel.ifBlank { snapshot.targetLabel },
                        targetHost = currentTargetHost.ifBlank { snapshot.targetHost },
                        isMuted = mutedFlag.get(),
                    )
                }
            }
            ACTION_REPOST_NOTIFICATION -> {
                val snapshot = DroidToMacStateRepository.state.value
                if (NotificationPersistencePolicy.shouldRepostOnDismiss(snapshot, stoppingFlag.get())) {
                    ensureNotificationChannel()
                    repostForegroundNotification(
                        connectionState = snapshot.connectionState,
                        targetLabel = currentTargetLabel.ifBlank { snapshot.targetLabel },
                        targetHost = currentTargetHost.ifBlank { snapshot.targetHost },
                        isMuted = mutedFlag.get(),
                    )
                } else {
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                cancelActiveSessionAndStop(error = null)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stoppingFlag.set(true)
        pairingCancelled.set(true)
        stopStreamingInternal(error = null)
        controlExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun cancelActiveSessionAndStop(error: StreamingError?) {
        stoppingFlag.set(true)
        pairingCancelled.set(true)
        sessionGeneration.incrementAndGet()
        synchronized(sessionLock) {
            pairingThread?.interrupt()
        }
        controlExecutor.execute {
            stopStreamingInternal(error = error)
            stopForegroundAndSelf()
        }
    }

    private fun handleStartRequest(
        host: String,
        port: Int,
        label: String,
        macIdHex: String?,
    ) {
        if (!EndpointValidator.isValid(host, port)) {
            stoppingFlag.set(true)
            DroidToMacStateRepository.setDisconnected(StreamingError.InvalidEndpoint)
            stopForegroundAndSelf()
            return
        }
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPermission) {
            stoppingFlag.set(true)
            DroidToMacStateRepository.setDisconnected(StreamingError.MicPermissionRequired)
            stopForegroundAndSelf()
            return
        }

        val generation = sessionGeneration.incrementAndGet()
        stoppingFlag.set(false)
        pairingCancelled.set(false)
        awaitingPinSubmitResult.set(false)
        ensureNotificationChannel()

        currentTargetLabel = label
        currentTargetHost = host
        currentTargetMacIdHex = macIdHex
        mutedFlag.set(false)

        val startedAtMs = chronometerTracker.startNewSession(System.currentTimeMillis())
        DroidToMacStateRepository.setPairingRequesting(
            host = host,
            port = port,
            label = label,
            macIdHex = macIdHex,
            muted = false,
            sessionStartedAtMs = startedAtMs,
        )

        // Promote to foreground immediately on main thread (0 audio captured until APPROVED).
        val initialNotification = buildNotification(
            connectionState = ConnectionState.PAIRING_REQUESTING,
            targetLabel = label,
            targetHost = host,
            isMuted = false,
        )
        startForegroundWithMicType(initialNotification)

        controlExecutor.execute {
            startPairingInternal(
                generation = generation,
                host = host,
                port = port,
                label = label,
                macIdHex = macIdHex,
            )
        }
    }

    private fun startPairingInternal(
        generation: Long,
        host: String,
        port: Int,
        label: String,
        macIdHex: String?,
    ) {
        if (sessionGeneration.get() != generation || stoppingFlag.get()) return

        stopStreamingInternal(error = null, preserveState = true)
        if (sessionGeneration.get() != generation || stoppingFlag.get()) return

        acquireWakeLock()

        val sender = try {
            ManagedSenderBridge()
        } catch (t: Throwable) {
            releaseWakeLock()
            DroidToMacStateRepository.setDisconnected(
                StreamingError.NativeLibraryLoadFailed(t.message ?: t.javaClass.simpleName),
            )
            stopForegroundAndSelf()
            return
        }

        if (!sender.isOpen) {
            releaseWakeLock()
            DroidToMacStateRepository.setDisconnected(StreamingError.NativeHandleAllocFailed)
            stopForegroundAndSelf()
            return
        }

        val deviceName = resolveAndroidDeviceName()
        val displayMacName = label.ifBlank { host }

        val thread = Thread(
            {
                val runner = PairingHandshakeRunner(
                    sender = sender,
                    trustedMacs = endpointPreferences,
                )
                val outcome = runner.execute(
                    host = host,
                    port = port,
                    label = label,
                    macIdHex = macIdHex,
                    deviceName = deviceName,
                    sampleRate = NativeContract.DEFAULT_SAMPLE_RATE,
                    isCancelled = {
                        pairingCancelled.get() || stoppingFlag.get() || sessionGeneration.get() != generation
                    },
                    awaitingPinSubmitResult = awaitingPinSubmitResult,
                    listener = object : PairingProgressListener {
                        override fun onPinRequired(remainingAttempts: Int) {
                            if (sessionGeneration.get() == generation && !pairingCancelled.get()) {
                                DroidToMacStateRepository.setPairingPinRequired(
                                    macName = displayMacName,
                                    remainingAttempts = remainingAttempts,
                                )
                            }
                        }

                        override fun onPinInvalid(remainingAttempts: Int) {
                            if (sessionGeneration.get() == generation && !pairingCancelled.get()) {
                                DroidToMacStateRepository.setPinInvalid(remainingAttempts)
                            }
                        }
                    },
                )

                if (sessionGeneration.get() != generation || stoppingFlag.get() || pairingCancelled.get()) {
                    return@Thread
                }

                controlExecutor.execute {
                    if (sessionGeneration.get() != generation || stoppingFlag.get() || pairingCancelled.get()) {
                        return@execute
                    }
                    when (outcome) {
                        is PairingOutcome.Approved -> {
                            startAudioAfterApprovalInternal(
                                generation = generation,
                                sender = sender,
                                host = host,
                                port = port,
                                label = label,
                                approvedMacIdHex = outcome.macIdHex,
                            )
                        }
                        PairingOutcome.CancelledByUser -> {
                            stopStreamingInternal(error = null)
                            stopForegroundAndSelf()
                        }
                        is PairingOutcome.Failed -> {
                            stopStreamingInternal(error = outcome.error)
                            stopForegroundAndSelf()
                        }
                    }
                }
            },
            "DroidToMac-PairingPoll",
        ).apply {
            isDaemon = true
        }

        synchronized(sessionLock) {
            activeSender = sender
            pairingThread = thread
        }
        thread.start()
    }

    private fun submitPinInternal(pinCode: String) {
        val sender = synchronized(sessionLock) { activeSender } ?: return
        DroidToMacStateRepository.setPinSubmitting(true)
        awaitingPinSubmitResult.set(true)
        val result = sender.submitPairPin(pinCode)
        if (result != 0) {
            awaitingPinSubmitResult.set(false)
            DroidToMacStateRepository.setPinSubmitting(false)
        }
    }

    private fun startAudioAfterApprovalInternal(
        generation: Long,
        sender: SenderBridge,
        host: String,
        port: Int,
        label: String,
        approvedMacIdHex: String,
    ) {
        if (sessionGeneration.get() != generation || stoppingFlag.get() || pairingCancelled.get()) {
            return
        }

        currentTargetMacIdHex = approvedMacIdHex
        DroidToMacStateRepository.setConnecting(
            host = host,
            port = port,
            label = label,
            muted = mutedFlag.get(),
            macIdHex = approvedMacIdHex,
        )
        sender.setMuted(mutedFlag.get())

        val audioSource = try {
            AndroidAudioRecordSource(
                sampleRate = NativeContract.DEFAULT_SAMPLE_RATE,
                frameSamples = NativeContract.DEFAULT_FRAME_SAMPLES,
            )
        } catch (t: Throwable) {
            stopStreamingInternal(error = StreamingError.MicrophoneInitFailed(t.message))
            stopForegroundAndSelf()
            return
        }

        val loop = ZeroGcAudioCaptureLoop(
            sender = sender,
            audioSource = audioSource,
            frameSamples = NativeContract.DEFAULT_FRAME_SAMPLES,
            onStats = { _, rms, peak, packetsSent, sendErrors ->
                DroidToMacStateRepository.updateTelemetry(
                    rms = rms,
                    peak = peak,
                    packetsSent = packetsSent,
                    sendErrors = sendErrors,
                )
            },
            onConnectionHealthChanged = { reconnecting ->
                if (!stoppingFlag.get() && sessionGeneration.get() == generation) {
                    if (reconnecting) {
                        DroidToMacStateRepository.setReconnecting()
                    } else {
                        DroidToMacStateRepository.setReconnected()
                    }
                    val nextState = if (reconnecting) {
                        ConnectionState.RECONNECTING
                    } else {
                        ConnectionState.CONNECTED
                    }
                    updateNotification(
                        connectionState = nextState,
                        targetLabel = label,
                        targetHost = host,
                        isMuted = mutedFlag.get(),
                    )
                }
            },
            onPeerDisconnected = {
                stoppingFlag.set(true)
                controlExecutor.execute {
                    stopStreamingInternal(error = StreamingError.MacDisconnected)
                    stopForegroundAndSelf()
                }
            },
            onRevoked = {
                endpointPreferences.removeTrustedMacMatching(approvedMacIdHex, host)
                stoppingFlag.set(true)
                controlExecutor.execute {
                    stopStreamingInternal(error = StreamingError.PairingRevoked)
                    stopForegroundAndSelf()
                }
            },
            onFatalError = { error ->
                stoppingFlag.set(true)
                controlExecutor.execute {
                    stopStreamingInternal(error = error)
                    stopForegroundAndSelf()
                }
            },
        )

        val thread = Thread(
            { loop.runLoop() },
            "DroidToMac-AudioCapture",
        ).apply {
            priority = Thread.MAX_PRIORITY
        }

        synchronized(sessionLock) {
            if (activeSender !== sender || sessionGeneration.get() != generation) {
                runCatching { audioSource.stopAndRelease() }
                return
            }
            activeLoop = loop
            captureThread = thread
        }

        DroidToMacStateRepository.setConnected(
            host = host,
            port = port,
            label = label,
            muted = mutedFlag.get(),
            macIdHex = approvedMacIdHex,
        )
        updateNotification(
            connectionState = ConnectionState.CONNECTED,
            targetLabel = label,
            targetHost = host,
            isMuted = mutedFlag.get(),
        )
        thread.start()
    }

    private fun resolveAndroidDeviceName(): String {
        val globalName = runCatching {
            Settings.Global.getString(contentResolver, "device_name")
        }.getOrNull()?.trim().orEmpty()
        if (globalName.isNotEmpty()) return globalName
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isNotEmpty()) return model
        return "Android"
    }

    private fun applyMute(muted: Boolean) {
        mutedFlag.set(muted)
        val sender = synchronized(sessionLock) { activeSender }
        sender?.setMuted(muted)
        DroidToMacStateRepository.setMuted(muted)

        val snapshot = DroidToMacStateRepository.state.value
        if (snapshot.isStreamingOrConnecting) {
            updateNotification(
                connectionState = snapshot.connectionState,
                targetLabel = currentTargetLabel.ifBlank { snapshot.targetLabel },
                targetHost = currentTargetHost.ifBlank { snapshot.targetHost },
                isMuted = muted,
            )
        }
    }

    private fun stopStreamingInternal(
        error: StreamingError?,
        preserveState: Boolean = false,
    ) {
        val pairingToJoin: Thread?
        val loopToStop: ZeroGcAudioCaptureLoop?
        val threadToJoin: Thread?
        val senderToClose: SenderBridge?

        pairingCancelled.set(true)
        awaitingPinSubmitResult.set(false)

        synchronized(sessionLock) {
            pairingToJoin = pairingThread
            loopToStop = activeLoop
            threadToJoin = captureThread
            senderToClose = activeSender
            pairingThread = null
            activeLoop = null
            captureThread = null
            activeSender = null
        }

        // 1. Stop pairing poll thread first so it never calls pollPairing after nativeDestroy.
        if (pairingToJoin != null && pairingToJoin !== Thread.currentThread()) {
            pairingToJoin.interrupt()
            try {
                pairingToJoin.join(2_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        // 2. Signal capture loop to exit and wait for audio thread before nativeDestroy.
        loopToStop?.stop()
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(2_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        // 3. Gracefully send Disconnect packets and free native memory.
        runCatching { senderToClose?.disconnect() }
        runCatching { senderToClose?.close() }

        // 4. Always release partial wake lock.
        releaseWakeLock()
        mutedFlag.set(false)

        if (!preserveState) {
            stoppingFlag.set(true)
            chronometerTracker.reset()
            DroidToMacStateRepository.setDisconnected(error)
        } else {
            pairingCancelled.set(false)
        }
    }

    private fun stopForegroundAndSelf() {
        stoppingFlag.set(true)
        chronometerTracker.reset()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startForegroundWithMicType(notification: Notification) {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun acquireWakeLock() {
        synchronized(sessionLock) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) {
                if (wakeLock == null) {
                    wakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "DroidToMac:AudioStreaming",
                    ).apply {
                        setReferenceCounted(false)
                    }
                }
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire()
                }
            }

            runCatching {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    if (wifiLock == null) {
                        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        } else {
                            @Suppress("DEPRECATION")
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF
                        }
                        wifiLock = wm.createWifiLock(lockMode, "DroidToMac:WifiAudioStreaming").apply {
                            setReferenceCounted(false)
                        }
                    }
                    if (wifiLock?.isHeld == false) {
                        wifiLock?.acquire()
                    }
                }
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(sessionLock) {
            runCatching {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
            }
            runCatching {
                if (wifiLock?.isHeld == true) {
                    wifiLock?.release()
                }
            }
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val localized = AppLanguageManager.localizedContext(this)
        val channel = NotificationChannel(
            CHANNEL_ID,
            localized.getString(R.string.notification_channel_name),
            CHANNEL_IMPORTANCE,
        ).apply {
            description = localized.getString(R.string.notification_channel_desc)
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(
        connectionState: ConnectionState,
        targetLabel: String,
        targetHost: String,
        isMuted: Boolean,
    ) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(
            NOTIFICATION_ID,
            buildNotification(connectionState, targetLabel, targetHost, isMuted),
        )
    }

    private fun repostForegroundNotification(
        connectionState: ConnectionState,
        targetLabel: String,
        targetHost: String,
        isMuted: Boolean,
    ) {
        val notification = buildNotification(connectionState, targetLabel, targetHost, isMuted)
        try {
            startForegroundWithMicType(notification)
        } catch (_: RuntimeException) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        connectionState: ConnectionState,
        targetLabel: String,
        targetHost: String,
        isMuted: Boolean,
    ): Notification {
        val localized = AppLanguageManager.localizedContext(this)
        val openAppIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val muteIntent = PendingIntent.getService(
            this,
            REQ_TOGGLE_MUTE,
            Intent(this, DroidToMacService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, DroidToMacService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val repostIntent = PendingIntent.getService(
            this,
            REQ_REPOST_NOTIFICATION,
            Intent(this, DroidToMacService::class.java).setAction(ACTION_REPOST_NOTIFICATION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val mode = StreamingNotificationPolicy.modeFor(connectionState, isMuted)

        val title = StreamingNotificationPolicy.formatCleanNotificationTitle(
            targetLabel = targetLabel,
            targetHost = targetHost,
            fallbackTitle = localized.getString(R.string.notification_title_connecting),
        )
        val subtitle = when (mode) {
            StreamingNotificationMode.CONNECTING ->
                localized.getString(R.string.notification_text_connecting)
            StreamingNotificationMode.RECONNECTING ->
                localized.getString(R.string.notification_text_reconnecting)
            StreamingNotificationMode.MUTED ->
                localized.getString(R.string.notification_text_muted)
            StreamingNotificationMode.LIVE ->
                localized.getString(R.string.notification_text_streaming)
        }
        val accentColorRes = when (mode) {
            StreamingNotificationMode.LIVE -> R.color.status_live
            StreamingNotificationMode.RECONNECTING -> R.color.status_warning
            StreamingNotificationMode.CONNECTING,
            StreamingNotificationMode.MUTED,
            -> R.color.ink_tertiary
        }

        val nowWallMs = System.currentTimeMillis()
        val startedAtMs = chronometerTracker.currentOrStart(nowWallMs)
        val chronometerBase = StreamingNotificationPolicy.toElapsedRealtimeBase(
            wallStartedAtMs = startedAtMs,
            nowWallMs = nowWallMs,
            nowElapsedRealtimeMs = SystemClock.elapsedRealtime(),
        )

        val dotDrawableRes = when (mode) {
            StreamingNotificationMode.LIVE -> R.drawable.bg_notif_dot_live
            StreamingNotificationMode.RECONNECTING -> R.drawable.bg_notif_dot_warning
            StreamingNotificationMode.CONNECTING,
            StreamingNotificationMode.MUTED,
            -> R.drawable.bg_notif_dot_idle
        }

        // Compact (collapsed) custom view — zero box-in-box, fits cleanly inside DecoratedCustomViewStyle
        val compactViews = RemoteViews(packageName, R.layout.notification_streaming_compact).apply {
            setImageViewResource(R.id.notif_compact_dot, dotDrawableRes)
            setTextViewText(R.id.notif_compact_title, title)
            setTextViewText(R.id.notif_compact_subtitle, subtitle)
            setChronometer(R.id.notif_compact_chronometer, chronometerBase, null, true)
        }

        // Expanded custom view — Concept C typography, dark/amber mute pill + red End pill
        val expandedViews = RemoteViews(packageName, R.layout.notification_streaming_expanded).apply {
            setImageViewResource(R.id.notif_dot, dotDrawableRes)
            setTextViewText(R.id.notif_badge_live, localized.getString(R.string.notification_badge_live))
            setTextViewText(R.id.notif_badge_muted, localized.getString(R.string.notification_badge_muted))
            setTextViewText(R.id.notif_badge_connecting, localized.getString(R.string.notification_badge_connecting))
            setTextViewText(R.id.notif_badge_reconnecting, localized.getString(R.string.notification_badge_reconnecting))
            setViewVisibility(R.id.notif_badge_live, if (mode == StreamingNotificationMode.LIVE) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.notif_badge_muted, if (mode == StreamingNotificationMode.MUTED) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.notif_badge_connecting, if (mode == StreamingNotificationMode.CONNECTING) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.notif_badge_reconnecting, if (mode == StreamingNotificationMode.RECONNECTING) View.VISIBLE else View.GONE)

            setChronometer(R.id.notif_chronometer, chronometerBase, null, true)
            setTextViewText(R.id.notif_title, title)

            setTextViewText(R.id.notif_mute_label, localized.getString(R.string.action_mute))
            setTextViewText(R.id.notif_unmute_label, localized.getString(R.string.action_unmute))
            setTextViewText(R.id.notif_end_label, localized.getString(R.string.action_end))

            setViewVisibility(R.id.notif_btn_mute, if (isMuted) View.GONE else View.VISIBLE)
            setViewVisibility(R.id.notif_btn_unmute, if (isMuted) View.VISIBLE else View.GONE)

            setOnClickPendingIntent(R.id.notif_btn_mute, muteIntent)
            setOnClickPendingIntent(R.id.notif_btn_unmute, muteIntent)
            setOnClickPendingIntent(R.id.notif_btn_end, stopIntent)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
            .setColor(ContextCompat.getColor(this, accentColorRes))
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(compactViews)
            .setCustomBigContentView(expandedViews)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setWhen(startedAtMs)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent)
            .setDeleteIntent(repostIntent)
            .build()
            .apply {
                flags = flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
            }
    }

    companion object {
        const val ACTION_START = "com.droidtomac.mic.action.START"
        const val ACTION_SUBMIT_PIN = "com.droidtomac.mic.action.SUBMIT_PIN"
        const val ACTION_CANCEL_PAIRING = "com.droidtomac.mic.action.CANCEL_PAIRING"
        const val ACTION_TOGGLE_MUTE = "com.droidtomac.mic.action.TOGGLE_MUTE"
        const val ACTION_SET_MUTE = "com.droidtomac.mic.action.SET_MUTE"
        const val ACTION_REFRESH_LOCALE = "com.droidtomac.mic.action.REFRESH_LOCALE"
        const val ACTION_REPOST_NOTIFICATION = "com.droidtomac.mic.action.REPOST_NOTIFICATION"
        const val ACTION_STOP = "com.droidtomac.mic.action.STOP"

        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_LABEL = "extra_label"
        const val EXTRA_MAC_ID_HEX = "extra_mac_id_hex"
        const val EXTRA_PIN = "extra_pin"
        const val EXTRA_MUTED = "extra_muted"

        const val CHANNEL_ID = StreamingNotificationPolicy.LIVE_CHANNEL_ID
        const val CHANNEL_IMPORTANCE = StreamingNotificationPolicy.LIVE_CHANNEL_IMPORTANCE
        private const val NOTIFICATION_ID = 1001
        private const val REQ_OPEN_APP = 101
        private const val REQ_TOGGLE_MUTE = 102
        private const val REQ_STOP = 103
        private const val REQ_REPOST_NOTIFICATION = 104

        fun startStreaming(
            context: Context,
            host: String,
            port: Int,
            label: String,
            macIdHex: String? = null,
        ) {
            val intent = Intent(context, DroidToMacService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_HOST, host)
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_LABEL, label)
                if (!macIdHex.isNullOrBlank()) {
                    putExtra(EXTRA_MAC_ID_HEX, macIdHex)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun submitPairPin(context: Context, pinCode: String) {
            val intent = Intent(context, DroidToMacService::class.java).apply {
                action = ACTION_SUBMIT_PIN
                putExtra(EXTRA_PIN, pinCode)
            }
            context.startService(intent)
        }

        fun cancelPairing(context: Context) {
            val intent = Intent(context, DroidToMacService::class.java).apply {
                action = ACTION_CANCEL_PAIRING
            }
            context.startService(intent)
        }

        fun toggleMute(context: Context) {
            val intent = Intent(context, DroidToMacService::class.java).apply {
                action = ACTION_TOGGLE_MUTE
            }
            context.startService(intent)
        }

        fun refreshNotificationLocale(context: Context) {
            val intent = Intent(context, DroidToMacService::class.java).apply {
                action = ACTION_REFRESH_LOCALE
            }
            runCatching { context.startService(intent) }
        }

        fun stopStreaming(context: Context) {
            val intent = Intent(context, DroidToMacService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
