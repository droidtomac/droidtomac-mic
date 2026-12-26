package com.droidmic.android.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var endpointPreferences: EndpointPreferences
    private lateinit var macDiscovery: MdnsMacDiscovery
    private lateinit var macAdapter: DiscoveredMacAdapter

    private var selectedMacLabel: String = ""
    private var suppressEndpointEditCallback = false
    private var pendingConnectAfterPermission = false
    private var liveUpdatesBannerDismissed = false
    private var isAdvancedExpanded = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        updatePermissionBanner()
        if (pendingConnectAfterPermission && hasMicPermission()) {
            pendingConnectAfterPermission = false
            connectFromInputs()
        } else {
            pendingConnectAfterPermission = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        isAdvancedExpanded = savedInstanceState?.getBoolean(STATE_ADVANCED_EXPANDED, false) ?: false

        applySystemBarInsets()

        endpointPreferences = EndpointPreferences(this)
        macDiscovery = MdnsMacDiscovery(this)

        setupDiscoveredList()
        setupManualInputs()
        setupButtons()
        setAdvancedExpanded(isAdvancedExpanded)
        updateFirstTimeTipBanner()
        updateLanguageButtonLabel()
        updatePermissionBanner()
        updateLiveUpdatesBanner()
        observeFlows()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ADVANCED_EXPANDED, isAdvancedExpanded)
    }

    override fun onStart() {
        super.onStart()
        macDiscovery.start()
        updateLanguageButtonLabel()
        updatePermissionBanner()
        updateLiveUpdatesBanner()
    }

    override fun onResume() {
        super.onResume()
        updateLiveUpdatesBanner()
    }

    override fun onStop() {
        macDiscovery.stop()
        super.onStop()
    }

    private fun applySystemBarInsets() {
        val baseLeft = binding.mainContainer.paddingLeft
        val baseTop = binding.mainContainer.paddingTop
        val baseRight = binding.mainContainer.paddingRight
        val baseBottom = binding.mainContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.mainContainer.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            insets
        }
    }

    private fun setupDiscoveredList() {
        macAdapter = DiscoveredMacAdapter { mac ->
            onMacSelected(mac)
        }
        binding.recyclerDiscoveredMacs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = macAdapter
            itemAnimator = null
        }
    }

    private fun setupManualInputs() {
        val saved = endpointPreferences.load()
        suppressEndpointEditCallback = true
        binding.editHost.setText(saved.host)
        binding.editPort.setText(saved.port)
        suppressEndpointEditCallback = false
        macAdapter.setSelectedEndpoint(saved.host, saved.port)

        binding.editHost.doAfterTextChanged {
            if (!suppressEndpointEditCallback) {
                selectedMacLabel = ""
                persistManualInputs()
                renderStreamingState(DroidMicStateRepository.state.value)
            }
        }
        binding.editPort.doAfterTextChanged {
            if (!suppressEndpointEditCallback) {
                selectedMacLabel = ""
                persistManualInputs()
                renderStreamingState(DroidMicStateRepository.state.value)
            }
        }
    }

    private fun setupButtons() {
        binding.buttonLanguage.setOnClickListener {
            showLanguagePickerDialog()
        }
        binding.buttonGrantPermission.setOnClickListener {
            requestRequiredPermissions(connectAfterGrant = false)
        }
        binding.buttonOpenLiveUpdateSettings.setOnClickListener {
            openLiveUpdateSettings()
        }
        binding.buttonDismissLiveUpdateBanner.setOnClickListener {
            liveUpdatesBannerDismissed = true
            updateLiveUpdatesBanner()
        }
        binding.buttonDismissTip.setOnClickListener {
            endpointPreferences.setFirstTimeTipDismissed(true)
            updateFirstTimeTipBanner()
        }
        binding.layoutAdvancedHeader.setOnClickListener {
            setAdvancedExpanded(!isAdvancedExpanded)
        }
        binding.buttonRefreshDiscovery.setOnClickListener {
            macDiscovery.restart()
        }
        binding.buttonConnectToggle.setOnClickListener {
            val current = DroidMicStateRepository.state.value
            if (current.isStreamingOrConnecting) {
                DroidMicService.stopStreaming(this)
            } else {
                if (!hasMicPermission()) {
                    requestRequiredPermissions(connectAfterGrant = true)
                } else {
                    // Request POST_NOTIFICATIONS opportunistically on Android 13+ without blocking connect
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

    private fun setAdvancedExpanded(expanded: Boolean) {
        isAdvancedExpanded = expanded
        binding.layoutAdvancedContent.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.textAdvancedChevron.text = if (expanded) "▾" else "▸"
    }

    private fun updateFirstTimeTipBanner() {
        binding.cardFirstTimeTip.visibility =
            if (endpointPreferences.isFirstTimeTipDismissed()) View.GONE else View.VISIBLE
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DroidMicStateRepository.state.collect { snapshot ->
                        renderStreamingState(snapshot)
                    }
                }
                launch {
                    macDiscovery.discoveredMacs.collect { macs ->
                        macAdapter.submitList(macs)
                        binding.textDiscoveryEmpty.visibility =
                            if (macs.isEmpty()) View.VISIBLE else View.GONE
                        binding.recyclerDiscoveredMacs.visibility =
                            if (macs.isEmpty()) View.GONE else View.VISIBLE
                        updateDiscoveryStatusVisibility(
                            scanning = macDiscovery.isDiscovering.value,
                            hasMacs = macs.isNotEmpty(),
                        )
                        maybeAutoSelectDiscoveredMac(macs)
                        renderStreamingState(DroidMicStateRepository.state.value)
                    }
                }
                launch {
                    macDiscovery.isDiscovering.collect { scanning ->
                        updateDiscoveryStatusVisibility(
                            scanning = scanning,
                            hasMacs = macDiscovery.discoveredMacs.value.isNotEmpty(),
                        )
                    }
                }
            }
        }
    }

    private fun updateDiscoveryStatusVisibility(scanning: Boolean, hasMacs: Boolean) {
        binding.textDiscoveryStatus.visibility =
            if (scanning && !hasMacs) View.VISIBLE else View.GONE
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
    }

    private fun maybeAutoSelectDiscoveredMac(macs: List<DiscoveredMac>) {
        val currentSnapshot = DroidMicStateRepository.state.value
        if (currentSnapshot.isStreamingOrConnecting) return

        val candidate = MacEndpointResolver.resolveAutoSelection(
            currentHost = binding.editHost.text?.toString().orEmpty(),
            currentPort = binding.editPort.text?.toString().orEmpty(),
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
        val currentHost = binding.editHost.text?.toString().orEmpty()
        val currentPort = binding.editPort.text?.toString().orEmpty()
        if (currentHost != targetHost || currentPort != targetPort) {
            suppressEndpointEditCallback = true
            if (currentHost != targetHost) {
                binding.editHost.setText(targetHost)
            }
            if (currentPort != targetPort) {
                binding.editPort.setText(targetPort)
            }
            suppressEndpointEditCallback = false
        }
        persistManualInputs()
    }

    private fun persistManualInputs() {
        val host = binding.editHost.text?.toString().orEmpty()
        val port = binding.editPort.text?.toString().orEmpty()
        endpointPreferences.save(host, port)
        macAdapter.setSelectedEndpoint(host, port)
    }

    private fun connectFromInputs() {
        val resolved = MacEndpointResolver.resolveConnectTarget(
            rawHost = binding.editHost.text?.toString().orEmpty(),
            rawPort = binding.editPort.text?.toString().orEmpty(),
            currentLabel = selectedMacLabel,
            discoveredMacs = macDiscovery.discoveredMacs.value,
        )
        if (resolved == null) {
            setAdvancedExpanded(true)
            DroidMicStateRepository.setError(StreamingError.InvalidEndpoint)
            return
        }
        if (resolved.autoSelectedMac != null) {
            applySelectedMac(resolved.autoSelectedMac)
        } else {
            selectedMacLabel = resolved.label
            endpointPreferences.save(resolved.host, resolved.port.toString())
            macAdapter.setSelectedEndpoint(resolved.host, resolved.port.toString())
        }
        DroidMicService.startStreaming(
            context = this,
            host = resolved.host,
            port = resolved.port,
            label = resolved.label,
        )
    }

    private fun resolveIdleReadyTargetName(): String? {
        if (selectedMacLabel.isNotBlank()) return selectedMacLabel
        val currentHost = binding.editHost.text?.toString()?.trim().orEmpty()
        val currentPort = binding.editPort.text?.toString()?.trim().orEmpty()
        val discovered = macDiscovery.discoveredMacs.value
        val matched = discovered.firstOrNull {
            it.host.equals(currentHost, ignoreCase = true) &&
                (currentPort.isEmpty() || it.port.toString() == currentPort)
        }
        if (matched != null) return matched.displayName
        if (currentHost.isNotEmpty() && EndpointValidator.isValid(currentHost, EndpointValidator.parsePort(currentPort))) {
            return currentHost
        }
        return discovered.firstOrNull()?.displayName
    }

    private fun renderStreamingState(snapshot: StreamingSnapshot) {
        val readyTarget = if (snapshot.connectionState == ConnectionState.DISCONNECTED) {
            resolveIdleReadyTargetName()
        } else {
            null
        }

        val dotColor = when (snapshot.connectionState) {
            ConnectionState.CONNECTED ->
                if (snapshot.isMuted) R.color.status_muted else R.color.status_connected
            ConnectionState.CONNECTING -> R.color.status_connecting
            ConnectionState.DISCONNECTED ->
                if (readyTarget != null) R.color.brand_primary else R.color.status_disconnected
            ConnectionState.ERROR -> R.color.status_error
        }
        binding.statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, dotColor))
        }

        val statusText = when (snapshot.connectionState) {
            ConnectionState.DISCONNECTED -> if (readyTarget != null) {
                getString(R.string.status_ready_fmt, readyTarget)
            } else {
                getString(R.string.status_searching_mac)
            }
            ConnectionState.CONNECTING -> getString(R.string.status_connecting)
            ConnectionState.CONNECTED -> {
                val targetName = snapshot.targetLabel.ifBlank { snapshot.displayTarget }
                val base = getString(R.string.status_connected_fmt, targetName)
                if (snapshot.isMuted) base + getString(R.string.status_muted_suffix) else base
            }
            ConnectionState.ERROR -> getString(R.string.status_error_prefix)
        }
        binding.textStatus.text = statusText

        val error = snapshot.error
        if (error != null) {
            binding.textErrorBanner.visibility = View.VISIBLE
            binding.textErrorBanner.text = StreamingErrorFormatter.format(this, error)
            if (error == StreamingError.InvalidEndpoint && !isAdvancedExpanded) {
                setAdvancedExpanded(true)
            }
        } else {
            binding.textErrorBanner.visibility = View.GONE
        }

        val active = snapshot.isStreamingOrConnecting
        binding.layoutHeroLevelMeter.visibility = if (active) View.VISIBLE else View.GONE

        binding.buttonConnectToggle.text =
            getString(if (active) R.string.action_disconnect else R.string.action_connect)
        binding.buttonConnectToggle.setIconResource(
            if (active) R.drawable.ic_stop else R.drawable.ic_mic,
        )

        binding.buttonMuteToggle.visibility = if (active) View.VISIBLE else View.GONE
        binding.buttonMuteToggle.isEnabled = active
        binding.buttonMuteToggle.text =
            getString(if (snapshot.isMuted) R.string.action_unmute else R.string.action_mute)
        binding.buttonMuteToggle.setIconResource(
            if (snapshot.isMuted) R.drawable.ic_mic else R.drawable.ic_mic_off,
        )

        binding.editHost.isEnabled = !active
        binding.editPort.isEnabled = !active

        binding.levelMeterView.updateLevels(
            rmsLinear = snapshot.rms,
            peakLinear = snapshot.peak,
            isMuted = snapshot.isMuted || !active,
        )

        val dbfs = if (active && !snapshot.isMuted) {
            EndpointValidator.linearToDbfs(snapshot.rms)
        } else {
            null
        }
        binding.textLevelDb.text = if (dbfs != null) {
            getString(R.string.level_db_fmt, dbfs)
        } else {
            getString(R.string.level_db_silence)
        }
        binding.textPacketsSent.text = snapshot.packetsSent.toString()
        binding.textSendErrors.text = snapshot.sendErrors.toString()
        updateLiveUpdatesBanner()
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

    private fun updatePermissionBanner() {
        binding.cardPermissionBanner.visibility =
            if (hasMicPermission()) View.GONE else View.VISIBLE
    }

    private fun updateLiveUpdatesBanner() {
        val shouldShow = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && !liveUpdatesBannerDismissed
        ) {
            val nm = getSystemService(NotificationManager::class.java)
            nm != null && !nm.canPostPromotedNotifications()
        } else {
            false
        }
        binding.cardLiveUpdatesBanner.visibility = if (shouldShow) View.VISIBLE else View.GONE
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

    private fun updateLanguageButtonLabel() {
        val current = AppLanguageManager.currentLanguage(this)
        val badgeRes = when (current) {
            AppLanguage.SYSTEM -> R.string.language_badge_system
            AppLanguage.KOREAN -> R.string.language_badge_ko
            AppLanguage.ENGLISH -> R.string.language_badge_en
        }
        binding.buttonLanguage.setText(badgeRes)
    }

    private fun showLanguagePickerDialog() {
        val options = arrayOf(AppLanguage.SYSTEM, AppLanguage.KOREAN, AppLanguage.ENGLISH)
        val labels = arrayOf(
            getString(R.string.language_option_system),
            getString(R.string.language_option_ko),
            getString(R.string.language_option_en),
        )
        val current = AppLanguageManager.currentLanguage(this)
        val checkedIndex = options.indexOf(current).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.language_dialog_title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = options[which]
                dialog.dismiss()
                if (selected != current) {
                    AppLanguageManager.applyLanguage(this, selected)
                    updateLanguageButtonLabel()
                    if (DroidMicStateRepository.state.value.isStreamingOrConnecting) {
                        DroidMicService.refreshNotificationLocale(this)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun requestNotificationPermissionOnly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    companion object {
        private const val STATE_ADVANCED_EXPANDED = "advanced_expanded"
    }
}
