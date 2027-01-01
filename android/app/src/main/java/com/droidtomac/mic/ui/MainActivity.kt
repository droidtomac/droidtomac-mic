package com.droidtomac.mic.ui

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.droidtomac.mic.R
import com.droidtomac.mic.databinding.ActivityMainBinding
import com.droidtomac.mic.databinding.DialogPairPinBinding
import com.droidtomac.mic.databinding.SheetMacSettingsBinding
import com.droidtomac.mic.databinding.SheetMacSetupGuideBinding
import com.droidtomac.mic.discovery.MdnsMacDiscovery
import com.droidtomac.mic.model.ConnectionState
import com.droidtomac.mic.model.DiscoveredMac
import com.droidtomac.mic.model.EndpointValidator
import com.droidtomac.mic.model.MacEndpointResolver
import com.droidtomac.mic.model.MacSelectorDisplay
import com.droidtomac.mic.model.PinError
import com.droidtomac.mic.model.PinInputHelper
import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.model.StreamingSnapshot
import com.droidtomac.mic.network.WifiStatusMonitor
import com.droidtomac.mic.prefs.AppLanguage
import com.droidtomac.mic.prefs.AppLanguageManager
import com.droidtomac.mic.prefs.EndpointPreferences
import com.droidtomac.mic.service.DroidToMacService
import com.droidtomac.mic.service.DroidToMacStateRepository
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var endpointPreferences: EndpointPreferences
    private lateinit var macDiscovery: MdnsMacDiscovery
    private lateinit var wifiStatusMonitor: WifiStatusMonitor
    private lateinit var macAdapter: DiscoveredMacAdapter

    private var currentHost: String = ""
    private var currentPort: String = ""
    private var isManualEndpoint: Boolean = false
    private var selectedMacLabel: String = ""
    private var selectedMacIdHex: String? = null
    private var currentReadinessBanner: ReadinessBanner = ReadinessBanner.NONE
    private var suppressEndpointEditCallback = false
    private var pendingConnectAfterPermission = false
    private var hasAutoPromptedPermissions = false
    private var micPermissionRationaleBeforeRequest = false
    private var micPermissionRequestStartedAtMs = 0L
    private var isManualExpanded = false
    private var isDiscoveryDelayed = false
    private var discoveryDelayJob: kotlinx.coroutines.Job? = null

    private var lastMuteButtonActive: Boolean? = null
    private var muteButtonAnimator: ValueAnimator? = null
    private var lastRenderedConnectionState: ConnectionState? = null

    private var activeSheetDialog: BottomSheetDialog? = null
    private var activeSheetBinding: SheetMacSettingsBinding? = null
    private var activeSetupGuideDialog: BottomSheetDialog? = null

    private var activePinDialog: AppCompatDialog? = null
    private var activePinBinding: DialogPairPinBinding? = null
    private var isDismissingPinDialogProgrammatically = false
    private var suppressPinTextCallback = false
    private var pinBoxErrorHighlight = false
    private var lastHandledPinInvalidNonce = 0
    private var lastSubmittedPin = ""

    private val statusDotDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val statusGlowDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val easeOutInterpolator = DecelerateInterpolator()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val connectAfterGrant = pendingConnectAfterPermission
        pendingConnectAfterPermission = false

        if (Manifest.permission.RECORD_AUDIO !in results) {
            return@registerForActivityResult
        }

        val granted = hasMicPermission()
        val rationaleAfter = shouldShowMicPermissionRationale()
        val elapsedMs = (SystemClock.elapsedRealtime() - micPermissionRequestStartedAtMs).coerceAtLeast(0L)
        val outcome = MicPermissionPolicy.evaluateMicPermissionResult(
            granted = granted,
            connectAfterGrant = connectAfterGrant,
            rationaleBeforeRequest = micPermissionRationaleBeforeRequest,
            rationaleAfterRequest = rationaleAfter,
            elapsedMs = elapsedMs,
            previouslyPermanentlyDenied = endpointPreferences.isMicPermissionPermanentlyDenied(),
        )

        endpointPreferences.setMicPermissionPermanentlyDenied(outcome.permanentlyDenied)

        if (granted) {
            clearMicPermissionErrorIfActive()
            val snapshot = DroidToMacStateRepository.state.value
            renderStreamingState(snapshot)
            updateSheetSetupChecklist(snapshot)
            if (outcome.shouldConnectNow) {
                connectFromInputs()
            }
            return@registerForActivityResult
        }

        val snapshot = DroidToMacStateRepository.state.value
        renderStreamingState(snapshot)
        updateSheetSetupChecklist(snapshot)

        if (outcome.shouldShowPermissionError) {
            DroidToMacStateRepository.setError(StreamingError.MicPermissionRequired)
        }
        if (outcome.shouldOpenSettings) {
            openAppPermissionSettings()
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
        hasAutoPromptedPermissions =
            savedInstanceState?.getBoolean(STATE_AUTO_PROMPTED_PERMISSIONS, false) ?: false
        pendingConnectAfterPermission =
            savedInstanceState?.getBoolean(STATE_PENDING_CONNECT_AFTER_PERMISSION, false) ?: false

        applySystemBarInsets()

        endpointPreferences = EndpointPreferences(this)
        macDiscovery = MdnsMacDiscovery(this)
        wifiStatusMonitor = WifiStatusMonitor(this)

        val saved = endpointPreferences.load()
        currentHost = saved.host
        currentPort = saved.port
        isManualEndpoint = saved.isManual

        macAdapter = DiscoveredMacAdapter(
            isTrustedMac = { mac -> endpointPreferences.isTrustedMac(mac.macIdHex, mac.host) },
            onForgetTrustedMac = { mac -> forgetTrustedMac(mac) },
            onSelectMac = { mac -> onMacSelected(mac) },
        )
        macAdapter.setSelectedEndpoint(currentHost, currentPort)

        binding.statusDot.background = statusDotDrawable
        val glowCenterColor = ContextCompat.getColor(this, R.color.status_live_glow)
        statusGlowDrawable.apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = resources.displayMetrics.density * 9f
            colors = intArrayOf(glowCenterColor, Color.TRANSPARENT)
        }
        binding.statusDotGlow.background = statusGlowDrawable

        setupButtons()
        observeFlows()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_MANUAL_EXPANDED, isManualExpanded)
        outState.putBoolean(STATE_AUTO_PROMPTED_PERMISSIONS, hasAutoPromptedPermissions)
        outState.putBoolean(STATE_PENDING_CONNECT_AFTER_PERMISSION, pendingConnectAfterPermission)
    }

    override fun onStart() {
        super.onStart()
        wifiStatusMonitor.start()
        macDiscovery.start()
        syncMicPermissionState()
        rescheduleDiscoveryDelayTimer()
    }

    override fun onStop() {
        discoveryDelayJob?.cancel()
        discoveryDelayJob = null
        macDiscovery.stop()
        wifiStatusMonitor.stop()
        super.onStop()
    }

    override fun onDestroy() {
        muteButtonAnimator?.cancel()
        muteButtonAnimator = null
        dismissPinDialogProgrammatically()
        activeSetupGuideDialog?.dismiss()
        activeSetupGuideDialog = null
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
        binding.buttonMacSetupPrompt.setOnClickListener {
            showMacSetupGuideSheet()
        }
        binding.buttonReadinessAction.setOnClickListener {
            when (currentReadinessBanner) {
                ReadinessBanner.WIFI_OFF -> openWifiSettings()
                ReadinessBanner.MAC_APP_NEEDED -> {
                    if (isDiscoveryDelayed) {
                        showMacSettingsSheet(expandManual = true)
                    } else {
                        isDiscoveryDelayed = false
                        macDiscovery.refresh()
                        rescheduleDiscoveryDelayTimer()
                    }
                }
                ReadinessBanner.NONE -> Unit
            }
        }
        attachPressScale(binding.buttonConnectToggle, pressedScale = 0.988f)
        attachPressScale(binding.buttonMuteToggle, pressedScale = 0.98f)

        binding.buttonConnectToggle.setOnClickListener {
            val current = DroidToMacStateRepository.state.value
            if (current.isPairing) {
                DroidToMacService.cancelPairing(this)
            } else if (current.isStreamingOrConnecting) {
                DroidToMacService.stopStreaming(this)
            } else {
                val hasDiscoveredMac = macDiscovery.discoveredMacs.value.isNotEmpty()
                if (MacSetupGuidePolicy.shouldOpenGuideOnStartTap(
                        hasDiscoveredMac = hasDiscoveredMac,
                        hasManualHost = hasValidManualHost(),
                    )
                ) {
                    showMacSetupGuideSheet()
                    return@setOnClickListener
                }
                val shouldPromptMac = MacEndpointResolver.shouldPromptMacSelection(
                    rawHost = currentHost,
                    rawPort = currentPort,
                    isManualEndpoint = isManualEndpoint,
                    discoveredMacs = macDiscovery.discoveredMacs.value,
                    currentMacIdHex = selectedMacIdHex,
                    isTrusted = { mac -> endpointPreferences.isTrustedMac(mac.macIdHex, mac.host) },
                )
                if (shouldPromptMac) {
                    showMacSettingsSheet(expandManual = false)
                    return@setOnClickListener
                }
                when (
                    MicPermissionPolicy.decideStartMicTapAction(
                        hasMicPermission = hasMicPermission(),
                        recordedPermanentlyDenied = endpointPreferences.isMicPermissionPermanentlyDenied(),
                        shouldShowRationale = shouldShowMicPermissionRationale(),
                    )
                ) {
                    MicPermissionTapAction.CONNECT_NOW -> {
                        if (!hasNotificationPermission()) {
                            requestNotificationPermissionOnly()
                        }
                        connectFromInputs()
                    }
                    MicPermissionTapAction.REQUEST_SYSTEM_DIALOG -> {
                        requestRequiredPermissions(
                            connectAfterGrant = true,
                            includeNotificationPermission = true,
                        )
                    }
                    MicPermissionTapAction.OPEN_APP_SETTINGS -> {
                        DroidToMacStateRepository.setError(StreamingError.MicPermissionRequired)
                        openAppPermissionSettings()
                    }
                }
            }
        }

        binding.buttonMuteToggle.setOnClickListener {
            if (DroidToMacStateRepository.state.value.isStreamingOrConnecting) {
                DroidToMacService.toggleMute(this)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressScale(view: View, pressedScale: Float) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .setDuration(80L)
                        .setInterpolator(easeOutInterpolator)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(110L)
                        .setInterpolator(easeOutInterpolator)
                        .start()
                }
            }
            false
        }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DroidToMacStateRepository.state.collect { snapshot ->
                        renderStreamingState(snapshot)
                        updateSheetTelemetryAndInputLock(snapshot)
                        updateSheetSetupChecklist(snapshot)
                    }
                }
                launch {
                    wifiStatusMonitor.isWifiConnected.collect {
                        rescheduleDiscoveryDelayTimer()
                        val snapshot = DroidToMacStateRepository.state.value
                        renderStreamingState(snapshot)
                        updateSheetSetupChecklist(snapshot)
                    }
                }
                launch {
                    macDiscovery.discoveredMacs.collect { macs ->
                        macAdapter.submitList(macs)
                        maybeAutoSelectDiscoveredMac(macs)
                        rescheduleDiscoveryDelayTimer()
                        val snapshot = DroidToMacStateRepository.state.value
                        renderStreamingState(snapshot)
                        updateSheetSetupChecklist(snapshot)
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
                        val snapshot = DroidToMacStateRepository.state.value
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

        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_DroidToMac_BottomSheet)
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
            sheetBinding.iconRefreshDiscovery.animate().cancel()
            sheetBinding.iconRefreshDiscovery.rotation = 0f
            sheetBinding.iconRefreshDiscovery.animate()
                .rotation(360f)
                .setDuration(360L)
                .setInterpolator(easeOutInterpolator)
                .start()
            isDiscoveryDelayed = false
            macDiscovery.refresh()
            rescheduleDiscoveryDelayTimer()
        }

        sheetBinding.buttonDiscoveryManualHint.setOnClickListener {
            isManualExpanded = true
            applySheetManualExpanded(true)
            sheetBinding.editHost.requestFocus()
        }

        sheetBinding.rowSetupBattery.setOnClickListener {
            openBatteryOptimizationSettings()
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
                isManualEndpoint = currentHost.trim().isNotEmpty()
                selectedMacLabel = ""
                selectedMacIdHex = null
                persistManualInputs()
                val snapshot = DroidToMacStateRepository.state.value
                renderStreamingState(snapshot)
                updateSheetSetupChecklist(snapshot)
            }
        }
        sheetBinding.editPort.doAfterTextChanged { editable ->
            if (!suppressEndpointEditCallback) {
                currentPort = editable?.toString().orEmpty()
                isManualEndpoint = currentHost.trim().isNotEmpty()
                selectedMacLabel = ""
                selectedMacIdHex = null
                persistManualInputs()
                val snapshot = DroidToMacStateRepository.state.value
                renderStreamingState(snapshot)
                updateSheetSetupChecklist(snapshot)
            }
        }

        sheetBinding.layoutMacSetupGuideRow.setOnClickListener {
            dialog.dismiss()
            showMacSetupGuideSheet()
        }

        sheetBinding.buttonLangSystem.setOnClickListener { applyLanguageFromSheet(AppLanguage.SYSTEM) }
        sheetBinding.buttonLangKo.setOnClickListener { applyLanguageFromSheet(AppLanguage.KOREAN) }
        sheetBinding.buttonLangEn.setOnClickListener { applyLanguageFromSheet(AppLanguage.ENGLISH) }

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
        val snapshot = DroidToMacStateRepository.state.value
        updateSheetTelemetryAndInputLock(snapshot)
        updateSheetSetupChecklist(snapshot)

        dialog.show()
    }

    private fun showMacSetupGuideSheet() {
        activeSetupGuideDialog?.let { existing ->
            if (existing.isShowing) return
        }

        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_DroidToMac_BottomSheet)
        val guideBinding = SheetMacSetupGuideBinding.inflate(layoutInflater)
        dialog.setContentView(guideBinding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        attachPressScale(guideBinding.buttonSendSetupLink, pressedScale = 0.988f)
        attachPressScale(guideBinding.buttonCopySetupLink, pressedScale = 0.988f)

        guideBinding.buttonSendSetupLink.setOnClickListener {
            shareMacSetupLink()
        }
        guideBinding.buttonCopySetupLink.setOnClickListener {
            copyMacSetupLink(guideBinding)
        }

        dialog.setOnDismissListener {
            if (activeSetupGuideDialog === dialog) {
                activeSetupGuideDialog = null
            }
        }

        activeSetupGuideDialog = dialog
        dialog.show()
    }

    private fun shareMacSetupLink() {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.app_name))
            putExtra(Intent.EXTRA_TEXT, MacSetupGuidePolicy.MAC_SETUP_URL)
        }
        val chooser = Intent.createChooser(
            shareIntent,
            getString(R.string.mac_setup_share_chooser_title),
        )
        runCatching { startActivity(chooser) }
    }

    private fun copyMacSetupLink(guideBinding: SheetMacSetupGuideBinding) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(
                getString(R.string.app_name),
                MacSetupGuidePolicy.MAC_SETUP_URL,
            ),
        )
        guideBinding.buttonCopySetupLink.setText(R.string.mac_setup_link_copied)
        guideBinding.buttonCopySetupLink.removeCallbacks(resetCopyLabelRunnable)
        guideBinding.buttonCopySetupLink.postDelayed(resetCopyLabelRunnable, 1_800L)
        Toast.makeText(this, R.string.mac_setup_link_copied, Toast.LENGTH_SHORT).show()
    }

    private val resetCopyLabelRunnable = Runnable {
        val dialog = activeSetupGuideDialog ?: return@Runnable
        if (!dialog.isShowing) return@Runnable
        dialog.findViewById<com.google.android.material.button.MaterialButton>(
            R.id.buttonCopySetupLink,
        )?.setText(R.string.mac_setup_action_copy_link)
    }

    private fun applySheetManualExpanded(expanded: Boolean) {
        val sheet = activeSheetBinding ?: return
        sheet.layoutManualContent.visibility = if (expanded) View.VISIBLE else View.GONE
        sheet.iconManualChevron.animate()
            .rotation(if (expanded) 180f else 0f)
            .setDuration(140L)
            .setInterpolator(easeOutInterpolator)
            .start()
    }

    private fun updateSheetDiscoveryViews(macs: List<DiscoveredMac>, scanning: Boolean) {
        val sheet = activeSheetBinding ?: return
        val hasMacs = macs.isNotEmpty()
        sheet.recyclerDiscoveredMacs.visibility = if (hasMacs) View.VISIBLE else View.GONE
        sheet.layoutDiscoveryEmptyState.visibility = if (hasMacs) View.GONE else View.VISIBLE
        if (!hasMacs) {
            sheet.textDiscoveryStatus.visibility = if (scanning) View.VISIBLE else View.GONE
        }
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
        if (DroidToMacStateRepository.state.value.isStreamingOrConnecting) {
            DroidToMacService.refreshNotificationLocale(this)
        }
    }

    private fun forgetTrustedMac(mac: DiscoveredMac) {
        if (DroidToMacStateRepository.state.value.isStreamingOrConnecting) return
        endpointPreferences.removeTrustedMacMatching(mac.macIdHex, mac.host)
        macAdapter.refreshTrustBadges()
        renderStreamingState(DroidToMacStateRepository.state.value)
    }

    private fun onMacSelected(mac: DiscoveredMac) {
        if (DroidToMacStateRepository.state.value.isStreamingOrConnecting) {
            return
        }
        applySelectedMac(mac)
        if (DroidToMacStateRepository.state.value.connectionState == ConnectionState.ERROR) {
            DroidToMacStateRepository.setDisconnected(error = null)
        }
        renderStreamingState(DroidToMacStateRepository.state.value)
        activeSheetDialog?.dismiss()
    }

    private fun maybeAutoSelectDiscoveredMac(macs: List<DiscoveredMac>) {
        val currentSnapshot = DroidToMacStateRepository.state.value
        if (currentSnapshot.isStreamingOrConnecting) return

        val candidate = MacEndpointResolver.resolveAutoSelection(
            currentHost = currentHost,
            currentPort = currentPort,
            discoveredMacs = macs,
            currentMacIdHex = selectedMacIdHex,
            isManualEndpoint = isManualEndpoint,
            isTrusted = { mac -> endpointPreferences.isTrustedMac(mac.macIdHex, mac.host) },
        )

        if (candidate != null) {
            applySelectedMac(candidate)
            if (currentSnapshot.connectionState == ConnectionState.ERROR &&
                currentSnapshot.error == StreamingError.InvalidEndpoint
            ) {
                DroidToMacStateRepository.setDisconnected(error = null)
            }
        } else if (!isManualEndpoint && macs.size >= 2 && currentHost.isNotBlank()) {
            // Clear stale cached non-manual host that no longer matches any discovered Mac
            // so the user cleanly sees "Select Mac (N)" and picks their Mac explicitly.
            clearDiscoveredSelection()
        }
    }

    private fun clearDiscoveredSelection() {
        selectedMacLabel = ""
        selectedMacIdHex = null
        currentHost = ""
        currentPort = ""
        activeSheetBinding?.let { sheet ->
            suppressEndpointEditCallback = true
            if (sheet.editHost.text?.toString().orEmpty().isNotEmpty()) {
                sheet.editHost.setText("")
            }
            if (sheet.editPort.text?.toString().orEmpty().isNotEmpty()) {
                sheet.editPort.setText("")
            }
            suppressEndpointEditCallback = false
        }
        persistManualInputs()
    }

    private fun applySelectedMac(mac: DiscoveredMac) {
        selectedMacLabel = mac.displayName
        selectedMacIdHex = mac.macIdHex
        isManualEndpoint = false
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
        endpointPreferences.save(currentHost, currentPort, isManual = isManualEndpoint)
        macAdapter.setSelectedEndpoint(currentHost, currentPort)
    }

    private fun hasValidManualHost(): Boolean {
        if (!isManualEndpoint) return false
        val host = currentHost.trim()
        val port = EndpointValidator.parsePort(currentPort.trim())
        return EndpointValidator.isValid(host, port)
    }

    private fun evaluateReadiness(snapshot: StreamingSnapshot): SetupReadinessState =
        SetupReadinessPolicy.evaluate(
            hasMicPermission = hasMicPermission(),
            isWifiConnected = wifiStatusMonitor.isWifiConnected.value,
            hasDiscoveredMac = macDiscovery.discoveredMacs.value.isNotEmpty(),
            hasManualHost = hasValidManualHost(),
            isStreamingOrConnecting = snapshot.isStreamingOrConnecting,
        )

    private fun updateSheetSetupChecklist(snapshot: StreamingSnapshot) {
        val sheet = activeSheetBinding ?: return
        val readiness = evaluateReadiness(snapshot)
        val okColor = ContextCompat.getColor(this, R.color.ink_primary)
        val warnColor = ContextCompat.getColor(this, R.color.status_warning)

        sheet.dotSetupMic.setBackgroundResource(
            if (readiness.micOk) R.drawable.bg_checklist_dot_ready else R.drawable.bg_checklist_dot_warning,
        )
        sheet.textSetupMicStatus.setText(
            if (readiness.micOk) R.string.setup_state_allowed else R.string.setup_state_needed,
        )
        sheet.textSetupMicStatus.setTextColor(if (readiness.micOk) okColor else warnColor)

        sheet.dotSetupWifi.setBackgroundResource(
            if (readiness.wifiOk) R.drawable.bg_checklist_dot_ready else R.drawable.bg_checklist_dot_warning,
        )
        sheet.textSetupWifiStatus.setText(
            if (readiness.wifiOk) R.string.setup_state_connected else R.string.setup_state_off,
        )
        sheet.textSetupWifiStatus.setTextColor(if (readiness.wifiOk) okColor else warnColor)

        sheet.dotSetupMac.setBackgroundResource(
            if (readiness.macOk) R.drawable.bg_checklist_dot_ready else R.drawable.bg_checklist_dot_warning,
        )
        sheet.textSetupMacStatus.setText(
            if (readiness.macOk) R.string.setup_state_available else R.string.setup_state_not_found,
        )
        sheet.textSetupMacStatus.setTextColor(if (readiness.macOk) okColor else warnColor)

        val batteryUnrestricted = isIgnoringBatteryOptimizations()
        sheet.dotSetupBattery.setBackgroundResource(
            if (batteryUnrestricted) R.drawable.bg_checklist_dot_ready else R.drawable.bg_checklist_dot_warning,
        )
        sheet.textSetupBatteryStatus.setText(
            if (batteryUnrestricted) R.string.setup_state_unrestricted else R.string.setup_state_optimized,
        )
        sheet.textSetupBatteryStatus.setTextColor(if (batteryUnrestricted) okColor else warnColor)
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(true)
    }

    private fun openBatteryOptimizationSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            ),
        )
        for (intent in candidates) {
            if (runCatching { startActivity(intent) }.isSuccess) {
                return
            }
        }
    }

    private fun rescheduleDiscoveryDelayTimer() {
        val shouldWait = wifiStatusMonitor.isWifiConnected.value &&
            macDiscovery.discoveredMacs.value.isEmpty() &&
            !hasValidManualHost() &&
            !DroidToMacStateRepository.state.value.isStreamingOrConnecting
        if (!shouldWait) {
            discoveryDelayJob?.cancel()
            discoveryDelayJob = null
            if (isDiscoveryDelayed) {
                isDiscoveryDelayed = false
            }
            return
        }
        if (isDiscoveryDelayed || discoveryDelayJob?.isActive == true) return
        discoveryDelayJob = lifecycleScope.launch {
            delay(DISCOVERY_DELAY_MS)
            if (wifiStatusMonitor.isWifiConnected.value &&
                macDiscovery.discoveredMacs.value.isEmpty() &&
                !hasValidManualHost() &&
                !DroidToMacStateRepository.state.value.isStreamingOrConnecting
            ) {
                isDiscoveryDelayed = true
                renderStreamingState(DroidToMacStateRepository.state.value)
            }
        }
    }

    private fun openWifiSettings() {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
            }
            add(Intent(Settings.ACTION_WIFI_SETTINGS))
            add(Intent(Settings.ACTION_WIRELESS_SETTINGS))
        }
        for (intent in candidates) {
            if (runCatching { startActivity(intent) }.isSuccess) {
                return
            }
        }
    }

    private fun connectFromInputs() {
        val discovered = macDiscovery.discoveredMacs.value
        val isTrusted: (DiscoveredMac) -> Boolean = { mac ->
            endpointPreferences.isTrustedMac(mac.macIdHex, mac.host)
        }

        if (MacEndpointResolver.shouldPromptMacSelection(
                rawHost = currentHost,
                rawPort = currentPort,
                isManualEndpoint = isManualEndpoint,
                discoveredMacs = discovered,
                currentMacIdHex = selectedMacIdHex,
                isTrusted = isTrusted,
            )
        ) {
            showMacSettingsSheet(expandManual = false)
            return
        }

        val resolved = MacEndpointResolver.resolveConnectTarget(
            rawHost = currentHost,
            rawPort = currentPort,
            currentLabel = selectedMacLabel,
            discoveredMacs = discovered,
            currentMacIdHex = selectedMacIdHex,
            isManualEndpoint = isManualEndpoint,
            isTrusted = isTrusted,
        )
        if (resolved == null) {
            DroidToMacStateRepository.setError(StreamingError.InvalidEndpoint)
            showMacSettingsSheet(expandManual = true)
            return
        }
        if (resolved.autoSelectedMac != null) {
            applySelectedMac(resolved.autoSelectedMac)
        } else {
            selectedMacLabel = resolved.label
            selectedMacIdHex = resolved.macIdHex
            currentHost = resolved.host
            currentPort = resolved.port.toString()
            persistManualInputs()
        }
        DroidToMacService.startStreaming(
            context = this,
            host = resolved.host,
            port = resolved.port,
            label = resolved.label,
            macIdHex = resolved.macIdHex,
        )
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

    private fun renderKicker(
        snapshot: StreamingSnapshot,
        readiness: SetupReadinessState = evaluateReadiness(snapshot),
    ) {
        val isLive = snapshot.connectionState == ConnectionState.CONNECTED && !snapshot.isMuted
        val isMutedLive = snapshot.connectionState == ConnectionState.CONNECTED && snapshot.isMuted
        val isReconnecting = snapshot.connectionState == ConnectionState.RECONNECTING
        val isConnectingOrPairing = snapshot.connectionState == ConnectionState.CONNECTING || snapshot.isPairing

        val dotColorRes = when {
            isLive -> R.color.status_live
            isMutedLive -> R.color.status_muted
            isReconnecting -> R.color.status_warning
            isConnectingOrPairing -> R.color.status_connecting
            snapshot.connectionState == ConnectionState.ERROR -> R.color.status_error
            readiness.readinessBanner != ReadinessBanner.NONE -> R.color.status_warning
            readiness.isFullyReady -> R.color.status_ready
            else -> R.color.status_idle
        }
        statusDotDrawable.setColor(ContextCompat.getColor(this, dotColorRes))
        binding.statusDotGlow.visibility = if (isLive) View.VISIBLE else View.INVISIBLE

        val kickerText = when {
            isLive -> getString(R.string.kicker_live_fmt, formatElapsed(snapshot.sessionStartedAtMs))
            isMutedLive -> getString(R.string.kicker_muted_fmt, formatElapsed(snapshot.sessionStartedAtMs))
            isReconnecting -> getString(R.string.kicker_reconnecting)
            isConnectingOrPairing -> getString(R.string.kicker_connecting)
            snapshot.connectionState == ConnectionState.ERROR -> getString(R.string.kicker_error)
            readiness.readinessBanner == ReadinessBanner.WIFI_OFF -> getString(R.string.kicker_wifi_off)
            readiness.readinessBanner == ReadinessBanner.MAC_APP_NEEDED -> getString(R.string.kicker_mac_needed)
            readiness.isFullyReady -> getString(R.string.kicker_ready)
            else -> getString(R.string.kicker_standby)
        }
        val kickerColorRes = when {
            isLive -> R.color.ink_primary
            isMutedLive -> R.color.ink_secondary
            isReconnecting -> R.color.status_warning
            isConnectingOrPairing -> R.color.status_connecting
            snapshot.connectionState == ConnectionState.ERROR -> R.color.status_error
            readiness.readinessBanner != ReadinessBanner.NONE -> R.color.status_warning
            readiness.isFullyReady -> R.color.ink_secondary
            else -> R.color.ink_tertiary
        }
        binding.textKicker.text = kickerText
        binding.textKicker.setTextColor(ContextCompat.getColor(this, kickerColorRes))
    }

    private fun renderStreamingState(snapshot: StreamingSnapshot) {
        val readiness = evaluateReadiness(snapshot)
        currentReadinessBanner = readiness.readinessBanner

        if (lastRenderedConnectionState != snapshot.connectionState) {
            lastRenderedConnectionState = snapshot.connectionState
            macAdapter.refreshTrustBadges()
        }
        macAdapter.setActionsLocked(snapshot.isStreamingOrConnecting)

        // 1. Top-right Mac Selector
        val selectorDisplay = MacEndpointResolver.resolveSelectorDisplay(
            snapshot = snapshot,
            currentHost = currentHost,
            currentPort = currentPort,
            selectedMacLabel = selectedMacLabel,
            currentMacIdHex = selectedMacIdHex,
            isManualEndpoint = isManualEndpoint,
            discoveredMacs = macDiscovery.discoveredMacs.value,
        )
        when (selectorDisplay) {
            is MacSelectorDisplay.Selected -> {
                binding.textMacSelector.text = selectorDisplay.name
                binding.textMacSelector.setTextColor(ContextCompat.getColor(this, R.color.ink_primary))
                if (selectorDisplay.otherCount > 0) {
                    binding.textMacSelectorSuffix.visibility = View.VISIBLE
                    binding.textMacSelectorSuffix.text =
                        getString(R.string.mac_selector_others_fmt, selectorDisplay.otherCount)
                    binding.textMacSelectorSuffix.setTextColor(
                        ContextCompat.getColor(this, R.color.ink_secondary),
                    )
                } else {
                    binding.textMacSelectorSuffix.visibility = View.GONE
                }
                binding.iconMacChevron.imageTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ink_secondary))
            }
            is MacSelectorDisplay.SelectPrompt -> {
                binding.textMacSelector.text =
                    getString(R.string.mac_selector_choose_fmt, selectorDisplay.count)
                val amberColor = ContextCompat.getColor(this, R.color.status_warning)
                binding.textMacSelector.setTextColor(amberColor)
                binding.textMacSelectorSuffix.visibility = View.GONE
                binding.iconMacChevron.imageTintList = ColorStateList.valueOf(amberColor)
            }
            MacSelectorDisplay.Searching -> {
                binding.textMacSelector.setText(R.string.mac_selector_searching)
                binding.textMacSelector.setTextColor(ContextCompat.getColor(this, R.color.ink_secondary))
                binding.textMacSelectorSuffix.visibility = View.GONE
                binding.iconMacChevron.imageTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ink_tertiary))
            }
        }

        // 2. Hero Kicker + Giant Bold Headline
        renderKicker(snapshot, readiness)

        val headlineRes = when (snapshot.connectionState) {
            ConnectionState.DISCONNECTED -> when (readiness.readinessBanner) {
                ReadinessBanner.WIFI_OFF -> R.string.headline_wifi_needed
                ReadinessBanner.MAC_APP_NEEDED -> R.string.headline_waiting_for_mac
                ReadinessBanner.NONE -> R.string.headline_ready
            }
            ConnectionState.PAIRING_REQUESTING,
            ConnectionState.PAIRING_PIN_REQUIRED,
            ConnectionState.CONNECTING,
            -> R.string.headline_connecting
            ConnectionState.CONNECTED ->
                if (snapshot.isMuted) R.string.headline_muted else R.string.headline_on_air
            ConnectionState.RECONNECTING -> R.string.headline_reconnecting
            ConnectionState.ERROR -> R.string.headline_error
        }
        binding.textHeadline.setText(headlineRes)

        // 3. Reserved Feedback Slot (Error OR Style 1 Exception-Only 1-Line Amber Cue; INVISIBLE when ready)
        val error = snapshot.error
        if (error != null) {
            binding.textErrorBanner.visibility = View.VISIBLE
            binding.textErrorBanner.text = StreamingErrorFormatter.format(this, error)
            binding.layoutReadinessCue.visibility = View.INVISIBLE
            binding.buttonReadinessAction.isEnabled = false
        } else {
            binding.textErrorBanner.visibility = View.INVISIBLE
            binding.textErrorBanner.text = ""
            when (readiness.readinessBanner) {
                ReadinessBanner.WIFI_OFF -> {
                    binding.layoutReadinessCue.visibility = View.VISIBLE
                    binding.buttonReadinessAction.isEnabled = true
                    binding.textReadinessCue.setText(R.string.readiness_wifi_cue)
                    binding.buttonReadinessAction.setText(R.string.readiness_wifi_action)
                }
                ReadinessBanner.MAC_APP_NEEDED -> {
                    binding.layoutReadinessCue.visibility = View.VISIBLE
                    binding.buttonReadinessAction.isEnabled = true
                    if (isDiscoveryDelayed) {
                        binding.textReadinessCue.setText(R.string.readiness_mac_delayed_cue)
                        binding.buttonReadinessAction.setText(R.string.readiness_manual_ip_action)
                    } else {
                        binding.textReadinessCue.setText(R.string.readiness_mac_cue)
                        binding.buttonReadinessAction.setText(R.string.discovery_refresh)
                    }
                }
                ReadinessBanner.NONE -> {
                    binding.layoutReadinessCue.visibility = View.INVISIBLE
                    binding.buttonReadinessAction.isEnabled = false
                }
            }
        }

        // 4. Centerpiece Colored Vertical Equalizer + Zero-Jump Idle Mac Setup Link
        binding.levelMeterView.updateState(
            rmsLinear = snapshot.rms,
            peakLinear = snapshot.peak,
            isLive = snapshot.connectionState == ConnectionState.CONNECTED,
            isMuted = snapshot.isMuted,
        )
        val showIdleSetupPrompt = MacSetupGuidePolicy.shouldShowIdlePrompt(
            hasDiscoveredMac = macDiscovery.discoveredMacs.value.isNotEmpty(),
            hasManualHost = hasValidManualHost(),
            isStreamingOrConnecting = snapshot.isStreamingOrConnecting,
        )
        binding.buttonMacSetupPrompt.visibility =
            if (showIdleSetupPrompt) View.VISIBLE else View.GONE

        // 5. Bottom Tactile Action Bar
        val active = snapshot.isStreamingOrConnecting
        val rippleOnDark = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ripple_on_dark))
        val rippleOnLight = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ripple_on_light))

        if (active) {
            val darkSurface = ContextCompat.getColor(this, R.color.surface_elevated)
            val whiteInk = ContextCompat.getColor(this, R.color.ink_primary)
            binding.buttonConnectToggle.text = getString(R.string.action_disconnect)
            binding.buttonConnectToggle.backgroundTintList = ColorStateList.valueOf(darkSurface)
            binding.buttonConnectToggle.setTextColor(whiteInk)
            binding.buttonConnectToggle.setIconResource(R.drawable.ic_stop)
            binding.buttonConnectToggle.iconTint = ColorStateList.valueOf(whiteInk)
            binding.buttonConnectToggle.rippleColor = rippleOnDark
        } else {
            val whiteFill = ContextCompat.getColor(this, R.color.ink_primary)
            val obsidianInk = ContextCompat.getColor(this, R.color.ink_on_light)
            val needsMacSetup = MacSetupGuidePolicy.shouldOpenGuideOnStartTap(
                hasDiscoveredMac = macDiscovery.discoveredMacs.value.isNotEmpty(),
                hasManualHost = hasValidManualHost(),
            )
            binding.buttonConnectToggle.text = getString(
                if (needsMacSetup) R.string.action_setup_mac else R.string.action_start_mic,
            )
            binding.buttonConnectToggle.backgroundTintList = ColorStateList.valueOf(whiteFill)
            binding.buttonConnectToggle.setTextColor(obsidianInk)
            if (needsMacSetup) {
                binding.buttonConnectToggle.icon = null
            } else {
                binding.buttonConnectToggle.setIconResource(R.drawable.ic_mic)
                binding.buttonConnectToggle.iconTint = ColorStateList.valueOf(obsidianInk)
            }
            binding.buttonConnectToggle.rippleColor = rippleOnLight
        }

        val canMute = snapshot.connectionState == ConnectionState.CONNECTED ||
            snapshot.connectionState == ConnectionState.CONNECTING
        updateMuteButtonPresence(active = canMute)
        binding.buttonMuteToggle.isEnabled = canMute
        if (snapshot.isMuted) {
            val whiteFill = ContextCompat.getColor(this, R.color.ink_primary)
            val obsidianInk = ContextCompat.getColor(this, R.color.ink_on_light)
            binding.buttonMuteToggle.backgroundTintList = ColorStateList.valueOf(whiteFill)
            binding.buttonMuteToggle.setIconResource(R.drawable.ic_mic_off)
            binding.buttonMuteToggle.iconTint = ColorStateList.valueOf(obsidianInk)
            binding.buttonMuteToggle.rippleColor = rippleOnLight
            binding.buttonMuteToggle.contentDescription = getString(R.string.action_unmute)
        } else {
            val darkCircle = ContextCompat.getColor(this, R.color.surface_circle)
            val whiteInk = ContextCompat.getColor(this, R.color.ink_primary)
            binding.buttonMuteToggle.backgroundTintList = ColorStateList.valueOf(darkCircle)
            binding.buttonMuteToggle.setIconResource(R.drawable.ic_mic)
            binding.buttonMuteToggle.iconTint = ColorStateList.valueOf(whiteInk)
            binding.buttonMuteToggle.rippleColor = rippleOnDark
            binding.buttonMuteToggle.contentDescription = getString(R.string.action_mute)
        }

        // 6. Concept C 4-Digit PIN Dialog Sync
        syncPinDialog(snapshot)
    }

    private fun syncPinDialog(snapshot: StreamingSnapshot) {
        if (snapshot.connectionState != ConnectionState.PAIRING_PIN_REQUIRED) {
            lastHandledPinInvalidNonce = 0
            lastSubmittedPin = ""
            pinBoxErrorHighlight = false
            dismissPinDialogProgrammatically()
            return
        }

        if (activePinDialog?.isShowing != true) {
            showPinDialog(snapshot)
        }

        val pinBinding = activePinBinding ?: return
        val macName = snapshot.pendingPinMacName.ifBlank {
            snapshot.targetLabel.ifBlank { snapshot.targetHost }
        }
        pinBinding.textPinMacName.text = macName

        if (snapshot.pinError == PinError.INVALID_CODE) {
            pinBinding.textPinError.text = if (snapshot.pinRemainingAttempts > 0) {
                getString(R.string.pin_error_invalid_remaining_fmt, snapshot.pinRemainingAttempts)
            } else {
                getString(R.string.pin_error_invalid)
            }
            pinBinding.textPinError.visibility = View.VISIBLE
        } else {
            pinBinding.textPinError.text = ""
            pinBinding.textPinError.visibility = View.INVISIBLE
        }

        if (snapshot.pinInvalidNonce > lastHandledPinInvalidNonce) {
            lastHandledPinInvalidNonce = snapshot.pinInvalidNonce
            lastSubmittedPin = ""
            pinBoxErrorHighlight = true
            suppressPinTextCallback = true
            pinBinding.editPinCode.setText("")
            suppressPinTextCallback = false
            renderPinBoxes(pinBinding, "", showError = true)
            focusPinInputAndShowKeyboard(pinBinding)
        } else {
            val currentDigits = PinInputHelper.sanitize(pinBinding.editPinCode.text?.toString().orEmpty())
            renderPinBoxes(pinBinding, currentDigits, showError = pinBoxErrorHighlight)
        }
    }

    private fun showPinDialog(snapshot: StreamingSnapshot) {
        dismissPinDialogProgrammatically()
        activeSetupGuideDialog?.dismiss()
        activeSheetDialog?.dismiss()

        val dialog = AppCompatDialog(this)
        dialog.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        val pinBinding = DialogPairPinBinding.inflate(layoutInflater)
        dialog.setContentView(pinBinding.root)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(true)

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setDimAmount(0.68f)
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            )
            val horizontalMarginPx = (24f * resources.displayMetrics.density).roundToInt()
            val maxCardWidthPx = (340f * resources.displayMetrics.density).roundToInt()
            val targetWidth = minOf(
                resources.displayMetrics.widthPixels - (horizontalMarginPx * 2),
                maxCardWidthPx,
            ).coerceAtLeast(ViewGroup.LayoutParams.WRAP_CONTENT)
            setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        lastSubmittedPin = ""
        pinBoxErrorHighlight = false
        lastHandledPinInvalidNonce = snapshot.pinInvalidNonce

        pinBinding.textPinMacName.text = snapshot.pendingPinMacName.ifBlank {
            snapshot.targetLabel.ifBlank { snapshot.targetHost }
        }
        renderPinBoxes(pinBinding, "", showError = false)

        pinBinding.layoutPinBoxesContainer.setOnClickListener {
            focusPinInputAndShowKeyboard(pinBinding)
        }

        pinBinding.editPinCode.doAfterTextChanged { editable ->
            if (suppressPinTextCallback) return@doAfterTextChanged
            val raw = editable?.toString().orEmpty()
            val sanitized = PinInputHelper.sanitize(raw)
            if (raw != sanitized) {
                suppressPinTextCallback = true
                pinBinding.editPinCode.setText(sanitized)
                pinBinding.editPinCode.setSelection(sanitized.length)
                suppressPinTextCallback = false
            }

            if (sanitized.isNotEmpty() && pinBoxErrorHighlight) {
                pinBoxErrorHighlight = false
                pinBinding.textPinError.visibility = View.INVISIBLE
            }

            renderPinBoxes(pinBinding, sanitized, showError = pinBoxErrorHighlight)

            val currentSnapshot = DroidToMacStateRepository.state.value
            if (PinInputHelper.isComplete(sanitized) &&
                !currentSnapshot.isPinSubmitting &&
                sanitized != lastSubmittedPin
            ) {
                lastSubmittedPin = sanitized
                DroidToMacService.submitPairPin(this, sanitized)
            }
        }

        pinBinding.buttonPinCancel.setOnClickListener {
            dismissPinDialogProgrammatically()
            DroidToMacService.cancelPairing(this)
        }

        dialog.setOnCancelListener {
            if (!isDismissingPinDialogProgrammatically) {
                DroidToMacService.cancelPairing(this)
            }
        }

        dialog.setOnDismissListener {
            if (activePinDialog === dialog) {
                activePinDialog = null
                activePinBinding = null
            }
        }

        activePinDialog = dialog
        activePinBinding = pinBinding
        dialog.show()
        pinBinding.editPinCode.post {
            focusPinInputAndShowKeyboard(pinBinding)
        }
    }

    private fun dismissPinDialogProgrammatically() {
        val dialog = activePinDialog ?: return
        isDismissingPinDialogProgrammatically = true
        runCatching { dialog.dismiss() }
        isDismissingPinDialogProgrammatically = false
        activePinDialog = null
        activePinBinding = null
    }

    private fun focusPinInputAndShowKeyboard(pinBinding: DialogPairPinBinding) {
        val input = pinBinding.editPinCode
        input.requestFocus()
        input.setSelection(input.text?.length ?: 0)
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun renderPinBoxes(
        pinBinding: DialogPairPinBinding,
        digits: String,
        showError: Boolean,
    ) {
        val boxes = arrayOf(
            pinBinding.textPinDigit0,
            pinBinding.textPinDigit1,
            pinBinding.textPinDigit2,
            pinBinding.textPinDigit3,
        )
        val activeIndex = digits.length.coerceAtMost(boxes.lastIndex)
        for (i in boxes.indices) {
            val box = boxes[i]
            box.text = digits.getOrNull(i)?.toString().orEmpty()
            val bgRes = when {
                showError -> R.drawable.bg_pin_box_error
                i == activeIndex && digits.length < boxes.size -> R.drawable.bg_pin_box_active
                else -> R.drawable.bg_pin_box_idle
            }
            box.setBackgroundResource(bgRes)
        }
    }

    private fun updateMuteButtonPresence(active: Boolean) {
        val density = resources.displayMetrics.density
        val targetWidthPx = (56f * density).roundToInt()
        val targetMarginPx = (12f * density).roundToInt()
        val previous = lastMuteButtonActive
        lastMuteButtonActive = active

        if (previous == active) return

        muteButtonAnimator?.cancel()
        val muteBtn = binding.buttonMuteToggle
        val params = muteBtn.layoutParams as LinearLayout.LayoutParams

        // Skip animation on initial render
        if (previous == null) {
            params.width = if (active) targetWidthPx else 0
            params.marginStart = if (active) targetMarginPx else 0
            muteBtn.layoutParams = params
            muteBtn.alpha = if (active) 1f else 0f
            muteBtn.visibility = if (active) View.VISIBLE else View.GONE
            return
        }

        if (active) {
            muteBtn.visibility = View.VISIBLE
        }
        val startFraction = if (params.width > 0) {
            (params.width.toFloat() / targetWidthPx.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val endFraction = if (active) 1f else 0f

        muteButtonAnimator = ValueAnimator.ofFloat(startFraction, endFraction).apply {
            duration = 160L
            interpolator = easeOutInterpolator
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val lp = muteBtn.layoutParams as LinearLayout.LayoutParams
                lp.width = (targetWidthPx * f).roundToInt()
                lp.marginStart = (targetMarginPx * f).roundToInt()
                muteBtn.layoutParams = lp
                muteBtn.alpha = f
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!active) {
                        muteBtn.visibility = View.GONE
                    }
                }
            })
            start()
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

    private fun shouldShowMicPermissionRationale(): Boolean =
        ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)

    private fun syncMicPermissionState() {
        if (hasMicPermission()) {
            endpointPreferences.setMicPermissionPermanentlyDenied(false)
            clearMicPermissionErrorIfActive()
        }
        val snapshot = DroidToMacStateRepository.state.value
        renderStreamingState(snapshot)
        updateSheetSetupChecklist(snapshot)
    }

    private fun clearMicPermissionErrorIfActive() {
        val current = DroidToMacStateRepository.state.value
        if (current.connectionState == ConnectionState.ERROR &&
            current.error == StreamingError.MicPermissionRequired
        ) {
            DroidToMacStateRepository.setDisconnected(error = null)
        }
    }

    private fun maybeAutoPromptPermissions() {
        val shouldPrompt = MicPermissionPolicy.shouldAutoPromptOnLaunch(
            hasMicPermission = hasMicPermission(),
            hasAutoPromptedThisSession = hasAutoPromptedPermissions,
            recordedPermanentlyDenied = endpointPreferences.isMicPermissionPermanentlyDenied(),
            shouldShowRationale = shouldShowMicPermissionRationale(),
        )
        if (shouldPrompt) {
            hasAutoPromptedPermissions = true
            requestRequiredPermissions(
                connectAfterGrant = false,
                includeNotificationPermission = true,
            )
        }
    }

    private fun requestRequiredPermissions(
        connectAfterGrant: Boolean,
        includeNotificationPermission: Boolean,
    ) {
        val toRequest = buildList {
            if (!hasMicPermission()) add(Manifest.permission.RECORD_AUDIO)
            if (includeNotificationPermission &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasNotificationPermission()
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (toRequest.isEmpty()) {
            if (connectAfterGrant) {
                connectFromInputs()
            }
            return
        }
        pendingConnectAfterPermission = connectAfterGrant
        if (Manifest.permission.RECORD_AUDIO in toRequest) {
            micPermissionRationaleBeforeRequest = shouldShowMicPermissionRationale()
            micPermissionRequestStartedAtMs = SystemClock.elapsedRealtime()
        }
        permissionLauncher.launch(toRequest.toTypedArray())
    }

    private fun requestNotificationPermissionOnly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    private fun openAppPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        runCatching { startActivity(intent) }
    }

    companion object {
        private const val DISCOVERY_DELAY_MS = 6_000L
        private const val STATE_MANUAL_EXPANDED = "manual_expanded"
        private const val STATE_AUTO_PROMPTED_PERMISSIONS = "auto_prompted_permissions"
        private const val STATE_PENDING_CONNECT_AFTER_PERMISSION = "pending_connect_after_permission"
    }
}
