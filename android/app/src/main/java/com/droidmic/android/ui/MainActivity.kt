package com.droidmic.android.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.droidmic.android.R
import com.droidmic.android.databinding.ActivityMainBinding
import com.droidmic.android.databinding.SheetMacSettingsBinding
import com.droidmic.android.discovery.MdnsMacDiscovery
import com.droidmic.android.model.ConnectionState
import com.droidmic.android.model.DiscoveredMac
import com.droidmic.android.model.EndpointValidator
import com.droidmic.android.model.MacEndpointResolver
import com.droidmic.android.model.StreamingError
import com.droidmic.android.model.StreamingSnapshot
import com.droidmic.android.prefs.AppLanguage
import com.droidmic.android.prefs.AppLanguageManager
import com.droidmic.android.prefs.EndpointPreferences
import com.droidmic.android.service.DroidMicService
import com.droidmic.android.service.DroidMicStateRepository
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var endpointPreferences: EndpointPreferences
    private lateinit var macDiscovery: MdnsMacDiscovery
    private lateinit var macAdapter: DiscoveredMacAdapter

    private var currentHost: String = ""
    private var currentPort: String = ""
    private var selectedMacLabel: String = ""
    private var suppressEndpointEditCallback = false
    private var pendingConnectAfterPermission = false
    private var isManualExpanded = false

    private var activeSheetDialog: BottomSheetDialog? = null
    private var activeSheetBinding: SheetMacSettingsBinding? = null

    private val statusDotDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val statusGlowDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        updatePermissionPrompt()
        if (pendingConnectAfterPermission && hasMicPermission()) {
            pendingConnectAfterPermission = false
            connectFromInputs()
        } else {
            pendingConnectAfterPermission = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(ContextCompat.getColor(this, R.color.canvas_obsidian))

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        isManualExpanded = savedInstanceState?.getBoolean(STATE_MANUAL_EXPANDED, false) ?: false

        applySystemBarInsets()

        endpointPreferences = EndpointPreferences(this)
        macDiscovery = MdnsMacDiscovery(this)

        val saved = endpointPreferences.load()
        currentHost = saved.host
        currentPort = saved.port

        macAdapter = DiscoveredMacAdapter { mac ->
            onMacSelected(mac)
        }
        macAdapter.setSelectedEndpoint(currentHost, currentPort)

        binding.statusDot.background = statusDotDrawable
        statusGlowDrawable.setColor(ContextCompat.getColor(this, R.color.status_live_glow))
        binding.statusDotGlow.background = statusGlowDrawable

        setupButtons()
        updatePermissionPrompt()
        observeFlows()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_MANUAL_EXPANDED, isManualExpanded)
    }

    override fun onStart() {
        super.onStart()
        macDiscovery.start()
        updatePermissionPrompt()
        updateSheetLiveUpdatesRow()
    }

    override fun onResume() {
        super.onResume()
        updateSheetLiveUpdatesRow()
    }

    override fun onStop() {
        macDiscovery.stop()
        super.onStop()
    }

    override fun onDestroy() {
        activeSheetDialog?.dismiss()
        activeSheetDialog = null
        activeSheetBinding = null
        super.onDestroy()
    }

    private fun applySystemBarInsets() {
        val baseLeft = binding.rootContainer.paddingLeft
        val baseTop = binding.rootContainer.paddingTop
        val baseRight = binding.rootContainer.paddingRight
        val baseBottom = binding.rootContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.rootContainer.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            insets
        }
    }

    private fun setupButtons() {
        binding.buttonMacSelector.setOnClickListener {
            showMacSettingsSheet(expandManual = false)
        }
        binding.buttonGrantPermission.setOnClickListener {
            requestRequiredPermissions(connectAfterGrant = false)
        }
        attachPressScale(binding.buttonConnectToggle)
        attachPressScale(binding.buttonMuteToggle)

        binding.buttonConnectToggle.setOnClickListener {
            val current = DroidMicStateRepository.state.value
            if (current.isStreamingOrConnecting) {
                DroidMicService.stopStreaming(this)
            } else {
                if (!hasMicPermission()) {
                    requestRequiredPermissions(connectAfterGrant = true)
                } else {
                    if (!hasNotificationPermission()) {
                        requestNotificationPermissionOnly()
                    }
                    connectFromInputs()
                }
            }
        }

        binding.buttonMuteToggle.setOnClickListener {
            if (DroidMicStateRepository.state.value.isStreamingOrConnecting) {
                DroidMicService.toggleMute(this)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }
            }
            false
        }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DroidMicStateRepository.state.collect { snapshot ->
                        renderStreamingState(snapshot)
                        updateSheetTelemetryAndInputLock(snapshot)
                    }
                }
                launch {
                    macDiscovery.discoveredMacs.collect { macs ->
                        macAdapter.submitList(macs)
                        maybeAutoSelectDiscoveredMac(macs)
                        renderStreamingState(DroidMicStateRepository.state.value)
                        updateSheetDiscoveryViews(
                            macs = macs,
                            scanning = macDiscovery.isDiscovering.value,
                        )
                    }
                }
                launch {
                    macDiscovery.isDiscovering.collect { scanning ->
                        updateSheetDiscoveryViews(
                            macs = macDiscovery.discoveredMacs.value,
                            scanning = scanning,
                        )
                    }
                }
                launch {
                    while (isActive) {
                        val snapshot = DroidMicStateRepository.state.value
                        if (snapshot.connectionState == ConnectionState.CONNECTED) {
                            renderKicker(snapshot)
                        }
                        delay(500L)
                    }
                }
            }
        }
    }

    private fun showMacSettingsSheet(expandManual: Boolean) {
        if (expandManual) {
            isManualExpanded = true
        }
        activeSheetDialog?.let { existing ->
            if (existing.isShowing) {
                if (expandManual) {
                    applySheetManualExpanded(true)
                }
                return
            }
        }

        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_DroidMic_BottomSheet)
        val sheetBinding = SheetMacSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        sheetBinding.recyclerDiscoveredMacs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = macAdapter
            itemAnimator = null
        }

        sheetBinding.buttonRefreshDiscovery.setOnClickListener {
            macDiscovery.restart()
        }

        sheetBinding.layoutManualHeader.setOnClickListener {
            isManualExpanded = !isManualExpanded
            applySheetManualExpanded(isManualExpanded)
        }

        suppressEndpointEditCallback = true
        sheetBinding.editHost.setText(currentHost)
        sheetBinding.editPort.setText(currentPort)
        suppressEndpointEditCallback = false

        sheetBinding.editHost.doAfterTextChanged { editable ->
            if (!suppressEndpointEditCallback) {
                currentHost = editable?.toString().orEmpty()
                selectedMacLabel = ""
                persistManualInputs()
                renderStreamingState(DroidMicStateRepository.state.value)
            }
        }
        sheetBinding.editPort.doAfterTextChanged { editable ->
            if (!suppressEndpointEditCallback) {
                currentPort = editable?.toString().orEmpty()
                selectedMacLabel = ""
                persistManualInputs()
                renderStreamingState(DroidMicStateRepository.state.value)
            }
        }

        sheetBinding.buttonLangSystem.setOnClickListener { applyLanguageFromSheet(AppLanguage.SYSTEM) }
        sheetBinding.buttonLangKo.setOnClickListener { applyLanguageFromSheet(AppLanguage.KOREAN) }
        sheetBinding.buttonLangEn.setOnClickListener { applyLanguageFromSheet(AppLanguage.ENGLISH) }

        sheetBinding.buttonOpenLiveUpdateSettings.setOnClickListener {
            openLiveUpdateSettings()
        }

        dialog.setOnDismissListener {
            activeSheetDialog = null
            activeSheetBinding = null
        }

        activeSheetDialog = dialog
        activeSheetBinding = sheetBinding

        applySheetManualExpanded(isManualExpanded)
        updateSheetLanguagePills()
        updateSheetDiscoveryViews(
            macs = macDiscovery.discoveredMacs.value,
            scanning = macDiscovery.isDiscovering.value,
        )
        updateSheetTelemetryAndInputLock(DroidMicStateRepository.state.value)
        updateSheetLiveUpdatesRow()

        dialog.show()
    }

    private fun applySheetManualExpanded(expanded: Boolean) {
        val sheet = activeSheetBinding ?: return
        sheet.layoutManualContent.visibility = if (expanded) View.VISIBLE else View.GONE
        sheet.iconManualChevron.rotation = if (expanded) 180f else 0f
    }

    private fun updateSheetDiscoveryViews(macs: List<DiscoveredMac>, scanning: Boolean) {
        val sheet = activeSheetBinding ?: return
        sheet.textDiscoveryEmpty.visibility = if (macs.isEmpty()) View.VISIBLE else View.GONE
        sheet.recyclerDiscoveredMacs.visibility = if (macs.isEmpty()) View.GONE else View.VISIBLE
        sheet.textDiscoveryStatus.visibility = if (scanning && macs.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateSheetTelemetryAndInputLock(snapshot: StreamingSnapshot) {
        val sheet = activeSheetBinding ?: return
        val active = snapshot.isStreamingOrConnecting
        sheet.editHost.isEnabled = !active
        sheet.editPort.isEnabled = !active

        val dbfs = if (active && !snapshot.isMuted) {
            EndpointValidator.linearToDbfs(snapshot.rms)
        } else {
            null
        }
        sheet.textLevelDb.text = if (dbfs != null) {
            getString(R.string.level_db_fmt, dbfs)
        } else {
            getString(R.string.level_db_silence)
        }
        sheet.textPacketsSent.text = snapshot.packetsSent.toString()
        sheet.textSendErrors.text = snapshot.sendErrors.toString()
    }

    private fun updateSheetLanguagePills() {
        val sheet = activeSheetBinding ?: return
        val current = AppLanguageManager.currentLanguage(this)
        styleLanguagePill(sheet.buttonLangSystem, current == AppLanguage.SYSTEM)
        styleLanguagePill(sheet.buttonLangKo, current == AppLanguage.KOREAN)
        styleLanguagePill(sheet.buttonLangEn, current == AppLanguage.ENGLISH)
    }

    private fun styleLanguagePill(view: android.widget.TextView, selected: Boolean) {
        view.setBackgroundResource(
            if (selected) R.drawable.bg_language_pill_selected else R.drawable.bg_language_pill_unselected,
        )
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.ink_on_light else R.color.ink_secondary,
            ),
        )
    }

    private fun applyLanguageFromSheet(selected: AppLanguage) {
        val current = AppLanguageManager.currentLanguage(this)
        if (selected == current) return
        activeSheetDialog?.dismiss()
        AppLanguageManager.applyLanguage(this, selected)
        if (DroidMicStateRepository.state.value.isStreamingOrConnecting) {
            DroidMicService.refreshNotificationLocale(this)
        }
    }

    private fun updateSheetLiveUpdatesRow() {
        val sheet = activeSheetBinding ?: return
        val shouldShow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val nm = getSystemService(NotificationManager::class.java)
            nm != null && !nm.canPostPromotedNotifications()
        } else {
            false
        }
        sheet.layoutLiveUpdatesSection.visibility = if (shouldShow) View.VISIBLE else View.GONE
    }

    private fun onMacSelected(mac: DiscoveredMac) {
        if (DroidMicStateRepository.state.value.isStreamingOrConnecting) {
            return
        }
        applySelectedMac(mac)
        if (DroidMicStateRepository.state.value.connectionState == ConnectionState.ERROR) {
            DroidMicStateRepository.setDisconnected(error = null)
        }
        renderStreamingState(DroidMicStateRepository.state.value)
        activeSheetDialog?.dismiss()
    }

    private fun maybeAutoSelectDiscoveredMac(macs: List<DiscoveredMac>) {
        val currentSnapshot = DroidMicStateRepository.state.value
        if (currentSnapshot.isStreamingOrConnecting) return

        val candidate = MacEndpointResolver.resolveAutoSelection(
            currentHost = currentHost,
            currentPort = currentPort,
            discoveredMacs = macs,
        ) ?: return

        applySelectedMac(candidate)

        if (currentSnapshot.connectionState == ConnectionState.ERROR &&
            currentSnapshot.error == StreamingError.InvalidEndpoint
        ) {
            DroidMicStateRepository.setDisconnected(error = null)
        }
    }

    private fun applySelectedMac(mac: DiscoveredMac) {
        selectedMacLabel = mac.displayName
        val targetHost = mac.host
        val targetPort = mac.port.toString()
        if (currentHost != targetHost || currentPort != targetPort) {
            currentHost = targetHost
            currentPort = targetPort
            activeSheetBinding?.let { sheet ->
                suppressEndpointEditCallback = true
                if (sheet.editHost.text?.toString().orEmpty() != targetHost) {
                    sheet.editHost.setText(targetHost)
                }
                if (sheet.editPort.text?.toString().orEmpty() != targetPort) {
                    sheet.editPort.setText(targetPort)
                }
                suppressEndpointEditCallback = false
            }
        }
        persistManualInputs()
    }

    private fun persistManualInputs() {
        endpointPreferences.save(currentHost, currentPort)
        macAdapter.setSelectedEndpoint(currentHost, currentPort)
    }

    private fun connectFromInputs() {
        val resolved = MacEndpointResolver.resolveConnectTarget(
            rawHost = currentHost,
            rawPort = currentPort,
            currentLabel = selectedMacLabel,
            discoveredMacs = macDiscovery.discoveredMacs.value,
        )
        if (resolved == null) {
            DroidMicStateRepository.setError(StreamingError.InvalidEndpoint)
            showMacSettingsSheet(expandManual = true)
            return
        }
        if (resolved.autoSelectedMac != null) {
            applySelectedMac(resolved.autoSelectedMac)
        } else {
            selectedMacLabel = resolved.label
            currentHost = resolved.host
            currentPort = resolved.port.toString()
            persistManualInputs()
        }
        DroidMicService.startStreaming(
            context = this,
            host = resolved.host,
            port = resolved.port,
            label = resolved.label,
        )
    }

    private fun resolveTargetName(snapshot: StreamingSnapshot): String? {
        if (snapshot.isStreamingOrConnecting) {
            return snapshot.targetLabel.ifBlank {
                snapshot.targetHost.ifBlank { null }
            }
        }
        if (selectedMacLabel.isNotBlank()) return selectedMacLabel
        val trimmedHost = currentHost.trim()
        val trimmedPort = currentPort.trim()
        val discovered = macDiscovery.discoveredMacs.value
        val matched = discovered.firstOrNull {
            it.host.equals(trimmedHost, ignoreCase = true) &&
                (trimmedPort.isEmpty() || it.port.toString() == trimmedPort)
        }
        if (matched != null) return matched.displayName
        if (trimmedHost.isNotEmpty() && EndpointValidator.isValid(trimmedHost, EndpointValidator.parsePort(trimmedPort))) {
            return trimmedHost
        }
        return discovered.firstOrNull()?.displayName
    }

    private fun formatElapsed(startedAtMs: Long): String {
        val elapsedSec = if (startedAtMs > 0L) {
            ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val mins = elapsedSec / 60L
        val secs = elapsedSec % 60L
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }

    private fun renderKicker(snapshot: StreamingSnapshot) {
        val isLive = snapshot.connectionState == ConnectionState.CONNECTED && !snapshot.isMuted
        val isMutedLive = snapshot.connectionState == ConnectionState.CONNECTED && snapshot.isMuted

        val dotColorRes = when {
            isLive -> R.color.status_live
            isMutedLive -> R.color.status_muted
            snapshot.connectionState == ConnectionState.CONNECTING -> R.color.status_connecting
            snapshot.connectionState == ConnectionState.ERROR -> R.color.status_error
            else -> R.color.status_idle
        }
        statusDotDrawable.setColor(ContextCompat.getColor(this, dotColorRes))
        binding.statusDotGlow.visibility = if (isLive) View.VISIBLE else View.INVISIBLE

        val kickerText = when {
            isLive -> getString(R.string.kicker_live_fmt, formatElapsed(snapshot.sessionStartedAtMs))
            isMutedLive -> getString(R.string.kicker_muted_fmt, formatElapsed(snapshot.sessionStartedAtMs))
            snapshot.connectionState == ConnectionState.CONNECTING -> getString(R.string.kicker_connecting)
            snapshot.connectionState == ConnectionState.ERROR -> getString(R.string.kicker_error)
            else -> getString(R.string.kicker_standby)
        }
        val kickerColorRes = when {
            isLive -> R.color.ink_primary
            isMutedLive -> R.color.ink_secondary
            snapshot.connectionState == ConnectionState.CONNECTING -> R.color.status_connecting
            snapshot.connectionState == ConnectionState.ERROR -> R.color.status_error
            else -> R.color.ink_tertiary
        }
        binding.textKicker.text = kickerText
        binding.textKicker.setTextColor(ContextCompat.getColor(this, kickerColorRes))
    }

    private fun renderStreamingState(snapshot: StreamingSnapshot) {
        // 1. Top-right Mac Selector
        val targetName = resolveTargetName(snapshot)
        if (targetName != null) {
            binding.textMacSelector.text = targetName
            binding.textMacSelector.setTextColor(ContextCompat.getColor(this, R.color.ink_primary))
            binding.iconMacChevron.imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ink_secondary))
        } else {
            binding.textMacSelector.setText(R.string.mac_selector_searching)
            binding.textMacSelector.setTextColor(ContextCompat.getColor(this, R.color.ink_secondary))
            binding.iconMacChevron.imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ink_tertiary))
        }

        // 2. Hero Kicker + Giant Bold Headline
        renderKicker(snapshot)

        val headlineRes = when (snapshot.connectionState) {
            ConnectionState.DISCONNECTED -> R.string.headline_ready
            ConnectionState.CONNECTING -> R.string.headline_connecting
            ConnectionState.CONNECTED ->
                if (snapshot.isMuted) R.string.headline_muted else R.string.headline_on_air
            ConnectionState.ERROR -> R.string.headline_error
        }
        binding.textHeadline.setText(headlineRes)

        // 3. Error Line ONLY when error occurs (zero filler subtitle otherwise)
        val error = snapshot.error
        if (error != null) {
            binding.textErrorBanner.visibility = View.VISIBLE
            binding.textErrorBanner.text = StreamingErrorFormatter.format(this, error)
        } else {
            binding.textErrorBanner.visibility = View.GONE
        }

        // 4. Centerpiece Colored Vertical Equalizer
        binding.levelMeterView.updateState(
            rmsLinear = snapshot.rms,
            peakLinear = snapshot.peak,
            isLive = snapshot.connectionState == ConnectionState.CONNECTED,
            isMuted = snapshot.isMuted,
        )

        // 5. Bottom Tactile Action Bar
        val active = snapshot.isStreamingOrConnecting
        if (active) {
            val darkSurface = ContextCompat.getColor(this, R.color.surface_elevated)
            val whiteInk = ContextCompat.getColor(this, R.color.ink_primary)
            binding.buttonConnectToggle.text = getString(R.string.action_disconnect)
            binding.buttonConnectToggle.backgroundTintList = ColorStateList.valueOf(darkSurface)
            binding.buttonConnectToggle.setTextColor(whiteInk)
            binding.buttonConnectToggle.setIconResource(R.drawable.ic_stop)
            binding.buttonConnectToggle.iconTint = ColorStateList.valueOf(whiteInk)
        } else {
            val whiteFill = ContextCompat.getColor(this, R.color.ink_primary)
            val obsidianInk = ContextCompat.getColor(this, R.color.ink_on_light)
            binding.buttonConnectToggle.text = getString(R.string.action_start_mic)
            binding.buttonConnectToggle.backgroundTintList = ColorStateList.valueOf(whiteFill)
            binding.buttonConnectToggle.setTextColor(obsidianInk)
            binding.buttonConnectToggle.setIconResource(R.drawable.ic_mic)
            binding.buttonConnectToggle.iconTint = ColorStateList.valueOf(obsidianInk)
        }

        binding.buttonMuteToggle.visibility = if (active) View.VISIBLE else View.GONE
        binding.buttonMuteToggle.isEnabled = active
        if (snapshot.isMuted) {
            val whiteFill = ContextCompat.getColor(this, R.color.ink_primary)
            val obsidianInk = ContextCompat.getColor(this, R.color.ink_on_light)
            binding.buttonMuteToggle.backgroundTintList = ColorStateList.valueOf(whiteFill)
            binding.buttonMuteToggle.setIconResource(R.drawable.ic_mic_off)
            binding.buttonMuteToggle.iconTint = ColorStateList.valueOf(obsidianInk)
            binding.buttonMuteToggle.contentDescription = getString(R.string.action_unmute)
        } else {
            val darkCircle = ContextCompat.getColor(this, R.color.surface_circle)
            val whiteInk = ContextCompat.getColor(this, R.color.ink_primary)
            binding.buttonMuteToggle.backgroundTintList = ColorStateList.valueOf(darkCircle)
            binding.buttonMuteToggle.setIconResource(R.drawable.ic_mic)
            binding.buttonMuteToggle.iconTint = ColorStateList.valueOf(whiteInk)
            binding.buttonMuteToggle.contentDescription = getString(R.string.action_mute)
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun updatePermissionPrompt() {
        binding.layoutPermissionPrompt.visibility =
            if (hasMicPermission()) View.GONE else View.VISIBLE
    }

    private fun openLiveUpdateSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val promoIntent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            if (runCatching { startActivity(promoIntent) }.isSuccess) {
                return
            }
        }
        val fallbackIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        runCatching { startActivity(fallbackIntent) }
    }

    private fun requestRequiredPermissions(connectAfterGrant: Boolean) {
        pendingConnectAfterPermission = connectAfterGrant
        val toRequest = buildList {
            if (!hasMicPermission()) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission()) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (toRequest.isNotEmpty()) {
            permissionLauncher.launch(toRequest.toTypedArray())
        }
    }

    private fun requestNotificationPermissionOnly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    companion object {
        private const val STATE_MANUAL_EXPANDED = "manual_expanded"
    }
}
