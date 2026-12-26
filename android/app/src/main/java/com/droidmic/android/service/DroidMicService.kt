package com.droidmic.android.service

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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.droidmic.android.R
import com.droidmic.android.audio.AndroidAudioRecordSource
import com.droidmic.android.audio.ZeroGcAudioCaptureLoop
import com.droidmic.android.model.ConnectionState
import com.droidmic.android.model.EndpointValidator
import com.droidmic.android.model.StreamingError
import com.droidmic.android.model.StreamingSnapshot
import com.droidmic.android.nativebridge.ManagedSenderBridge
import com.droidmic.android.nativebridge.NativeContract
import com.droidmic.android.nativebridge.SenderBridge
import com.droidmic.android.prefs.AppLanguageManager
import com.droidmic.android.ui.MainActivity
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
        return connectionState == ConnectionState.CONNECTING ||
            connectionState == ConnectionState.CONNECTED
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
    MUTED,
    LIVE,
}

object StreamingNotificationPolicy {
    /**
     * Silent IMPORTANCE_DEFAULT channel for the persistent ongoing microphone notification.
     */
    const val LIVE_CHANNEL_ID = "droidmic_live_streaming_v2"
    const val LEGACY_CHANNEL_ID = "droidmic_streaming"
    const val LIVE_CHANNEL_IMPORTANCE = NotificationManager.IMPORTANCE_DEFAULT

    fun modeFor(
        connectionState: ConnectionState,
        isMuted: Boolean,
    ): StreamingNotificationMode = when {
        connectionState == ConnectionState.CONNECTING -> StreamingNotificationMode.CONNECTING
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
 * Microphone Foreground Service running the high-priority, zero-GC audio capture loop
 * and keeping streaming alive under screen lock via a partial WakeLock.
 */
class DroidMicService : Service() {

    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DroidMic-Control").apply { isDaemon = true }
    }

    private val mutedFlag = AtomicBoolean(false)
    private val stoppingFlag = AtomicBoolean(false)
    private val chronometerTracker = StreamingChronometerTracker()
    private val sessionLock = Any()

    private var activeSender: SenderBridge? = null
    private var activeLoop: ZeroGcAudioCaptureLoop? = null
    private var captureThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var currentTargetLabel: String = ""
    private var currentTargetHost: String = ""

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty().trim()
                val port = intent.getIntExtra(EXTRA_PORT, 0)
                val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().trim()
                handleStartRequest(host, port, label)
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
                val snapshot = DroidMicStateRepository.state.value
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
                val snapshot = DroidMicStateRepository.state.value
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
                stoppingFlag.set(true)
                controlExecutor.execute {
                    stopStreamingInternal(error = null)
                    stopForegroundAndSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stoppingFlag.set(true)
        stopStreamingInternal(error = null)
        controlExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun handleStartRequest(host: String, port: Int, label: String) {
        if (!EndpointValidator.isValid(host, port)) {
            stoppingFlag.set(true)
            DroidMicStateRepository.setDisconnected(StreamingError.InvalidEndpoint)
            stopForegroundAndSelf()
            return
        }
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPermission) {
            stoppingFlag.set(true)
            DroidMicStateRepository.setDisconnected(StreamingError.MicPermissionRequired)
            stopForegroundAndSelf()
            return
        }

        stoppingFlag.set(false)
        ensureNotificationChannel()
        currentTargetLabel = label
        currentTargetHost = host
        mutedFlag.set(false)
        val startedAtMs = chronometerTracker.startNewSession(System.currentTimeMillis())
        DroidMicStateRepository.setConnecting(
            host = host,
            port = port,
            label = label,
            muted = false,
            sessionStartedAtMs = startedAtMs,
        )

        // Promote to foreground immediately on main thread before background connect starts.
        val initialNotification = buildNotification(
            connectionState = ConnectionState.CONNECTING,
            targetLabel = label,
            targetHost = host,
            isMuted = false,
        )
        startForegroundWithMicType(initialNotification)

        controlExecutor.execute {
            startStreamingInternal(host, port, label)
        }
    }

    private fun startStreamingInternal(
        host: String,
        port: Int,
        label: String,
    ) {
        stopStreamingInternal(error = null, preserveState = true)

        acquireWakeLock()

        val sender = try {
            ManagedSenderBridge()
        } catch (t: Throwable) {
            releaseWakeLock()
            DroidMicStateRepository.setDisconnected(
                StreamingError.NativeLibraryLoadFailed(t.message ?: t.javaClass.simpleName),
            )
            stopForegroundAndSelf()
            return
        }

        if (!sender.isOpen) {
            releaseWakeLock()
            DroidMicStateRepository.setDisconnected(StreamingError.NativeHandleAllocFailed)
            stopForegroundAndSelf()
            return
        }

        val connectResult = sender.connect(host, port, NativeContract.DEFAULT_SAMPLE_RATE)
        if (connectResult != 0) {
            sender.close()
            releaseWakeLock()
            DroidMicStateRepository.setDisconnected(
                StreamingError.ConnectFailed(connectResult),
            )
            stopForegroundAndSelf()
            return
        }

        sender.setMuted(mutedFlag.get())

        val audioSource = try {
            AndroidAudioRecordSource(
                sampleRate = NativeContract.DEFAULT_SAMPLE_RATE,
                frameSamples = NativeContract.DEFAULT_FRAME_SAMPLES,
            )
        } catch (t: Throwable) {
            sender.disconnect()
            sender.close()
            releaseWakeLock()
            DroidMicStateRepository.setDisconnected(
                StreamingError.MicrophoneInitFailed(t.message),
            )
            stopForegroundAndSelf()
            return
        }

        val loop = ZeroGcAudioCaptureLoop(
            sender = sender,
            audioSource = audioSource,
            frameSamples = NativeContract.DEFAULT_FRAME_SAMPLES,
            onStats = { _, rms, peak, packetsSent, sendErrors ->
                DroidMicStateRepository.updateTelemetry(
                    rms = rms,
                    peak = peak,
                    packetsSent = packetsSent,
                    sendErrors = sendErrors,
                )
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
            "DroidMic-AudioCapture",
        ).apply {
            priority = Thread.MAX_PRIORITY
        }

        synchronized(sessionLock) {
            activeSender = sender
            activeLoop = loop
            captureThread = thread
        }

        DroidMicStateRepository.setConnected(host, port, label, muted = mutedFlag.get())
        updateNotification(
            connectionState = ConnectionState.CONNECTED,
            targetLabel = label,
            targetHost = host,
            isMuted = mutedFlag.get(),
        )
        thread.start()
    }

    private fun applyMute(muted: Boolean) {
        mutedFlag.set(muted)
        val sender = synchronized(sessionLock) { activeSender }
        sender?.setMuted(muted)
        DroidMicStateRepository.setMuted(muted)

        val snapshot = DroidMicStateRepository.state.value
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
        val loopToStop: ZeroGcAudioCaptureLoop?
        val threadToJoin: Thread?
        val senderToClose: SenderBridge?

        synchronized(sessionLock) {
            loopToStop = activeLoop
            threadToJoin = captureThread
            senderToClose = activeSender
            activeLoop = null
            captureThread = null
            activeSender = null
        }

        // 1. Signal capture loop to exit and wait for audio thread before nativeDestroy.
        loopToStop?.stop()
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(2_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        // 2. Gracefully send Disconnect packets and free native memory.
        runCatching { senderToClose?.disconnect() }
        runCatching { senderToClose?.close() }

        // 3. Always release partial wake lock.
        releaseWakeLock()
        mutedFlag.set(false)

        if (!preserveState) {
            stoppingFlag.set(true)
            chronometerTracker.reset()
            DroidMicStateRepository.setDisconnected(error)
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
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "DroidMic:AudioStreaming",
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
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
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        // Cleanly remove the legacy IMPORTANCE_LOW channel so Live Updates / Now Bar
        // promotion is never disqualified by low channel importance on Android 16+ / One UI 8+.
        manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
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
            Intent(this, DroidMicService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, DroidMicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val repostIntent = PendingIntent.getService(
            this,
            REQ_REPOST_NOTIFICATION,
            Intent(this, DroidMicService::class.java).setAction(ACTION_REPOST_NOTIFICATION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val mode = StreamingNotificationPolicy.modeFor(connectionState, isMuted)
        val isLive = mode == StreamingNotificationMode.LIVE

        val title = StreamingNotificationPolicy.formatCleanNotificationTitle(
            targetLabel = targetLabel,
            targetHost = targetHost,
            fallbackTitle = localized.getString(R.string.notification_title_connecting),
        )
        val subtitle = when (mode) {
            StreamingNotificationMode.CONNECTING ->
                localized.getString(R.string.notification_text_connecting)
            StreamingNotificationMode.MUTED ->
                localized.getString(R.string.notification_text_muted)
            StreamingNotificationMode.LIVE ->
                localized.getString(R.string.notification_text_streaming)
        }
        val accentColorRes = if (isLive) R.color.status_live else R.color.ink_tertiary

        val nowWallMs = System.currentTimeMillis()
        val startedAtMs = chronometerTracker.currentOrStart(nowWallMs)
        val chronometerBase = StreamingNotificationPolicy.toElapsedRealtimeBase(
            wallStartedAtMs = startedAtMs,
            nowWallMs = nowWallMs,
            nowElapsedRealtimeMs = SystemClock.elapsedRealtime(),
        )

        val dotDrawableRes = if (isLive) R.drawable.bg_notif_dot_live else R.drawable.bg_notif_dot_idle

        // Compact (collapsed) custom view — zero box-in-box, fits cleanly inside DecoratedCustomViewStyle
        val compactViews = RemoteViews(packageName, R.layout.notification_streaming_compact).apply {
            setImageViewResource(R.id.notif_compact_dot, dotDrawableRes)
            setTextViewText(R.id.notif_compact_title, title)
            setTextViewText(R.id.notif_compact_subtitle, subtitle)
            setChronometer(R.id.notif_compact_chronometer, chronometerBase, null, true)
            setImageViewResource(
                R.id.notif_compact_accent,
                if (isLive) R.drawable.bg_notif_spectrum_strip_live else R.drawable.bg_notif_spectrum_strip_idle,
            )
        }

        // Expanded custom view — Concept C typography, studio spectrum vector, dark/amber mute pill + red End pill
        val expandedViews = RemoteViews(packageName, R.layout.notification_streaming_expanded).apply {
            setImageViewResource(R.id.notif_dot, dotDrawableRes)
            setTextViewText(R.id.notif_badge_live, localized.getString(R.string.notification_badge_live))
            setTextViewText(R.id.notif_badge_muted, localized.getString(R.string.notification_badge_muted))
            setTextViewText(R.id.notif_badge_connecting, localized.getString(R.string.notification_badge_connecting))
            setViewVisibility(R.id.notif_badge_live, if (mode == StreamingNotificationMode.LIVE) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.notif_badge_muted, if (mode == StreamingNotificationMode.MUTED) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.notif_badge_connecting, if (mode == StreamingNotificationMode.CONNECTING) View.VISIBLE else View.GONE)

            setChronometer(R.id.notif_chronometer, chronometerBase, null, true)
            setTextViewText(R.id.notif_title, title)
            setImageViewResource(
                R.id.notif_spectrum,
                if (isLive) R.drawable.ic_notif_spectrum_live else R.drawable.ic_notif_spectrum_idle,
            )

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
        const val ACTION_START = "com.droidmic.android.action.START"
        const val ACTION_TOGGLE_MUTE = "com.droidmic.android.action.TOGGLE_MUTE"
        const val ACTION_SET_MUTE = "com.droidmic.android.action.SET_MUTE"
        const val ACTION_REFRESH_LOCALE = "com.droidmic.android.action.REFRESH_LOCALE"
        const val ACTION_REPOST_NOTIFICATION = "com.droidmic.android.action.REPOST_NOTIFICATION"
        const val ACTION_STOP = "com.droidmic.android.action.STOP"

        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_LABEL = "extra_label"
        const val EXTRA_MUTED = "extra_muted"

        const val CHANNEL_ID = StreamingNotificationPolicy.LIVE_CHANNEL_ID
        const val LEGACY_CHANNEL_ID = StreamingNotificationPolicy.LEGACY_CHANNEL_ID
        const val CHANNEL_IMPORTANCE = StreamingNotificationPolicy.LIVE_CHANNEL_IMPORTANCE
        private const val NOTIFICATION_ID = 1001
        private const val REQ_OPEN_APP = 101
        private const val REQ_TOGGLE_MUTE = 102
        private const val REQ_STOP = 103
        private const val REQ_REPOST_NOTIFICATION = 104

        fun startStreaming(context: Context, host: String, port: Int, label: String) {
            val intent = Intent(context, DroidMicService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_HOST, host)
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_LABEL, label)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun toggleMute(context: Context) {
            val intent = Intent(context, DroidMicService::class.java).apply {
                action = ACTION_TOGGLE_MUTE
            }
            context.startService(intent)
        }

        fun refreshNotificationLocale(context: Context) {
            val intent = Intent(context, DroidMicService::class.java).apply {
                action = ACTION_REFRESH_LOCALE
            }
            runCatching { context.startService(intent) }
        }

        fun stopStreaming(context: Context) {
            val intent = Intent(context, DroidMicService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
