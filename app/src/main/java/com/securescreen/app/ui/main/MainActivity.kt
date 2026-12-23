package com.securescreen.app.ui.main

import android.Manifest
import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.transition.TransitionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.securescreen.app.R
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.OemBatteryOptimizationHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.UpdateNotificationManager
import com.securescreen.app.data.log.ProcessDiagnosticsTracker
import com.securescreen.app.databinding.ActivityMainBinding
import com.securescreen.app.databinding.ViewPermissionGridCardBinding
import com.securescreen.app.service.AccessibilityStatus
import com.securescreen.app.service.ForegroundService
import com.securescreen.app.service.ProtectionHealthSnapshot
import com.securescreen.app.service.ProtectionHealthStateMachine
import com.securescreen.app.service.ProtectionRuntimeState
import com.securescreen.app.service.SecureAccessibilityService
import com.securescreen.app.ui.protectedapps.ProtectedAppsActivity
import com.securescreen.app.ui.permissions.PermissionsActivity
import com.securescreen.app.ui.settings.SettingsActivity

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private lateinit var repository: AppRepository
    private var protectedPackages: Set<String> = emptySet()
    private var pendingEnableProtectionAfterNotificationPermission = false
    private var pendingRestoreServiceAfterNotificationPermission = false

    private val protectionStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ForegroundService.ACTION_PROTECTION_STATE_CHANGED) {
                viewModel.loadState()
            }
        }
    }

    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (pendingRestoreServiceAfterNotificationPermission) {
                    ForegroundService.start(this)
                    ForegroundService.setProtectionEnabled(this, repository.isProtectionEnabled())
                }
                if (pendingEnableProtectionAfterNotificationPermission) {
                    enableProtectionInternal()
                }
            } else {
                Toast.makeText(
                    this,
                    R.string.notification_permission_required,
                    Toast.LENGTH_LONG
                ).show()
            }

            pendingEnableProtectionAfterNotificationPermission = false
            pendingRestoreServiceAfterNotificationPermission = false
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = AppRepository(applicationContext)
        ProcessDiagnosticsTracker.collectAndLogHistoricalProcessExits(this)
        UpdateNotificationManager.check(this)
        maybeShowFirstRunBatteryPrompt()
        setupTopBar()
        setupClicks()
        setupModeSelector()
        observeViewModel()

        viewModel.loadState()

        // Restore monitoring automatically if user had protection enabled.
        if (repository.isProtectionEnabled()) {
            if (ensureNotificationPermissionForServiceStart(fromUserEnable = false)) {
                ForegroundService.start(this)
                ForegroundService.setProtectionEnabled(this, true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.loadState()
        refreshDashboard()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ForegroundService.ACTION_PROTECTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(protectionStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(protectionStateReceiver, filter)
        }
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(protectionStateReceiver) }
    }

    private fun setupTopBar() {
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun setupClicks() {
        binding.enableProtectionButton.setOnClickListener {
            handleProtectionToggle()
        }

        binding.managePermissionsButton.setOnClickListener {
            startActivity(Intent(this, PermissionsActivity::class.java))
        }

        binding.manageProtectedAppsButton.setOnClickListener {
            startActivity(Intent(this, ProtectedAppsActivity::class.java))
        }

        binding.usageAccessCard.root.setOnClickListener {
            openSettingsIntent(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        binding.accessibilityCard.root.setOnClickListener {
            openSettingsIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.batteryOptimizationCard.root.setOnClickListener {
            openBatteryPermissionFlow()
        }
        binding.notificationCard.root.setOnClickListener {
            openNotificationPermissionFlow()
        }
        binding.exactAlarmCard.root.setOnClickListener {
            openExactAlarmPermissionFlow()
        }
    }

    private fun setupModeSelector() {
        binding.appWiseModeButton.setOnClickListener {
            setProtectionMode(systemWide = false)
        }
        binding.systemWideModeButton.setOnClickListener {
            setProtectionMode(systemWide = true)
        }
    }

    private fun setProtectionMode(systemWide: Boolean) {
        if (repository.isAggressiveModeEnabled() == systemWide) return
        TransitionManager.beginDelayedTransition(binding.modeCard)
        repository.setAggressiveModeEnabled(systemWide)
        refreshDashboard()
    }

    private fun observeViewModel() {
        viewModel.protectedPackages.observe(this) { packages ->
            protectedPackages = packages
            refreshDashboard()
        }

        viewModel.serviceEnabled.observe(this) { enabled ->
            renderStatus(enabled)
        }
    }

    private fun refreshDashboard() {
        syncModeSelector()
        renderStatus(viewModel.serviceEnabled.value == true)
        renderPermissions()
        renderModeCard()
        renderProtectedAppsCard()
    }

    private fun syncModeSelector() {
        val systemWide = repository.isAggressiveModeEnabled()
        val selectedBg = ContextCompat.getColor(this, R.color.mode_selected_bg)
        val selectedStroke = ContextCompat.getColor(this, R.color.mode_selected_stroke)
        val transparent = ContextCompat.getColor(this, android.R.color.transparent)
        val primaryText = ContextCompat.getColor(this, R.color.text_primary)
        val secondaryText = ContextCompat.getColor(this, R.color.text_secondary)

        binding.appWiseModeButton.setCardBackgroundColor(if (!systemWide) selectedBg else transparent)
        binding.appWiseModeButton.strokeColor = if (!systemWide) selectedStroke else transparent
        binding.appWiseModeText.setTextColor(if (!systemWide) primaryText else secondaryText)

        binding.systemWideModeButton.setCardBackgroundColor(if (systemWide) selectedBg else transparent)
        binding.systemWideModeButton.strokeColor = if (systemWide) selectedStroke else transparent
        binding.systemWideModeText.setTextColor(if (systemWide) primaryText else secondaryText)
    }

    private fun renderStatus(enabled: Boolean) {
        val runtimeState = if (!enabled) {
            ProtectionRuntimeState.INACTIVE
        } else if (ForegroundService.isRunning()) {
            ForegroundService.currentRuntimeState
        } else {
            val a11yStatus = PermissionUtils.getAccessibilityStatus(this)
            ProtectionHealthStateMachine.evaluate(
                ProtectionHealthSnapshot(
                    protectionEnabled = true,
                    usageAccessGranted = PermissionUtils.hasUsageStatsPermission(this),
                    accessibilityEnabledInSettings = a11yStatus != AccessibilityStatus.DISABLED_IN_SETTINGS,
                    accessibilityConnected = SecureAccessibilityService.isServiceConnected(),
                    accessibilityInitializedHealthy = SecureAccessibilityService.isServiceHealthy(),
                    recoveryErrorReason = SecureAccessibilityService.lastInitError
                )
            ).runtimeState
        }

        val (statusTextRes, statusColor, statusSymbol) = when (runtimeState) {
            ProtectionRuntimeState.ACTIVE ->
                Triple(R.string.status_active, R.color.status_active, "●")
            ProtectionRuntimeState.PAUSED_ACCESSIBILITY ->
                Triple(R.string.status_paused_accessibility, R.color.warning_amber, "◐")
            ProtectionRuntimeState.PAUSED_PERMISSIONS ->
                Triple(R.string.status_paused_permissions, R.color.warning_amber, "◐")
            ProtectionRuntimeState.RECOVERING ->
                Triple(R.string.status_recovering, R.color.warning_amber, "◌")
            ProtectionRuntimeState.ERROR ->
                Triple(R.string.status_error, R.color.error_red, "!")
            ProtectionRuntimeState.INACTIVE ->
                Triple(R.string.status_inactive, R.color.status_inactive, "○")
        }

        val (chipBgRes, chipStrokeRes) = when (runtimeState) {
            ProtectionRuntimeState.ACTIVE -> R.color.perm_card_granted_bg to R.color.perm_card_granted_stroke
            ProtectionRuntimeState.PAUSED_ACCESSIBILITY,
            ProtectionRuntimeState.PAUSED_PERMISSIONS,
            ProtectionRuntimeState.RECOVERING -> R.color.perm_card_warning_bg to R.color.perm_card_warning_stroke
            ProtectionRuntimeState.ERROR -> R.color.perm_card_error_bg to R.color.perm_card_error_stroke
            ProtectionRuntimeState.INACTIVE -> R.color.surface_container to R.color.surface_border
        }

        val modeTitleRes = if (repository.isAggressiveModeEnabled()) {
            R.string.systemwide_mode_title
        } else {
            R.string.app_specific_mode_title
        }

        binding.statusValue.setTextColor(ContextCompat.getColor(this, statusColor))
        binding.statusChipCard.setCardBackgroundColor(ContextCompat.getColor(this, chipBgRes))
        binding.statusChipCard.strokeColor = ContextCompat.getColor(this, chipStrokeRes)
        binding.currentModeValue.text = getString(modeTitleRes)
        val count = protectedPackages.size
        binding.protectedAppsSummary.text = if (repository.isAggressiveModeEnabled()) {
            getString(R.string.systemwide_active_note)
        } else {
            resources.getQuantityString(R.plurals.protected_apps_plural, count, count)
        }
        binding.enableProtectionButton.text = if (enabled) {
            getString(R.string.disable_protection)
        } else {
            getString(R.string.enable_protection)
        }
        binding.enableProtectionButton.setIconResource(
            if (enabled) R.drawable.ic_pause_circle_24 else R.drawable.ic_security
        )

        binding.statusValue.text = buildString {
            append(statusSymbol)
            append(' ')
            append(getString(statusTextRes))
        }
    }

    private fun renderPermissions() {
        val usageGranted = PermissionUtils.hasUsageStatsPermission(this)
        val batteryIgnored = PermissionUtils.isIgnoringBatteryOptimizations(this)
        val accessibilityStatus = PermissionUtils.getAccessibilityStatus(this)
        val accessibilityHealthy = accessibilityStatus == AccessibilityStatus.CONNECTED_HEALTHY
        val notificationGranted = PermissionUtils.hasNotificationPermission(this)
        val exactAlarmAllowed = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            true
        } else {
            getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        }
        val grantedCount = listOf(
            usageGranted,
            batteryIgnored,
            accessibilityHealthy,
            notificationGranted,
            exactAlarmAllowed
        ).count { it }
        val allGranted = grantedCount == 5

        binding.permissionsSummaryText.text = getString(
            R.string.permissions_granted_compact,
            grantedCount,
            5
        )
        binding.permissionsSummaryText.setTextColor(
            ContextCompat.getColor(this, if (allGranted) R.color.status_active else R.color.warning_amber)
        )
        binding.permissionsSummaryBadge.setCardBackgroundColor(
            ContextCompat.getColor(
                this,
                if (allGranted) R.color.perm_card_granted_bg else R.color.perm_card_warning_bg
            )
        )
        binding.permissionsSummaryBadge.strokeColor = ContextCompat.getColor(
            this,
            if (allGranted) R.color.perm_card_granted_stroke else R.color.perm_card_warning_stroke
        )
        binding.permissionsSummaryIcon.setImageResource(
            if (allGranted) R.drawable.ic_verified_badge_24 else R.drawable.ic_warning_24
        )
        binding.permissionsSummaryIcon.setColorFilter(
            ContextCompat.getColor(this, if (allGranted) R.color.accent_green else R.color.warning_amber)
        )

        applyPermissionCard(
            card = binding.usageAccessCard,
            iconRes = R.drawable.ic_perm_usage_access_24,
            titleRes = R.string.perm_title_usage_access,
            granted = usageGranted
        )
        applyAccessibilityCard(binding.accessibilityCard, accessibilityStatus)
        applyPermissionCard(
            card = binding.batteryOptimizationCard,
            iconRes = R.drawable.ic_perm_battery_24,
            titleRes = R.string.perm_title_battery,
            granted = batteryIgnored
        )
        applyPermissionCard(
            card = binding.notificationCard,
            iconRes = R.drawable.ic_perm_notifications_24,
            titleRes = R.string.perm_title_notifications,
            granted = notificationGranted
        )
        applyPermissionCard(
            card = binding.exactAlarmCard,
            iconRes = R.drawable.ic_perm_alarm_24,
            titleRes = R.string.perm_title_exact_alarm,
            granted = exactAlarmAllowed
        )

        binding.allPermissionsActiveRow.visibility = if (allGranted) View.VISIBLE else View.GONE
        binding.managePermissionsButton.visibility = if (allGranted) View.GONE else View.VISIBLE
    }

    private fun renderModeCard() {
        binding.modeDescription.text = getString(
            if (repository.isAggressiveModeEnabled()) {
                R.string.mode_description_systemwide
            } else {
                R.string.mode_description_appwise
            }
        )
    }

    private fun renderProtectedAppsCard() {
        val count = protectedPackages.size
        binding.appWiseCountText.text = resources.getQuantityString(R.plurals.apps_count_badge, count, count)
        binding.manageProtectedAppsText.text = getString(R.string.select_protected_apps_count, count)
        binding.manageProtectedAppsButton.visibility = if (repository.isAggressiveModeEnabled()) {
            View.GONE
        } else {
            View.VISIBLE
        }
    }

    private fun applyAccessibilityCard(
        card: ViewPermissionGridCardBinding,
        status: AccessibilityStatus
    ) {
        val (statusTextRes, stateStyle) = when (status) {
            AccessibilityStatus.CONNECTED_HEALTHY ->
                R.string.permission_granted to PermissionCardVisual.GRANTED
            AccessibilityStatus.CONNECTED_INITIALIZING ->
                R.string.perm_status_starting to PermissionCardVisual.WARNING
            AccessibilityStatus.ENABLED_DISCONNECTED ->
                R.string.perm_status_disconnected to PermissionCardVisual.WARNING
            AccessibilityStatus.CONNECTED_ERROR ->
                R.string.perm_status_error to PermissionCardVisual.ERROR
            AccessibilityStatus.DISABLED_IN_SETTINGS ->
                R.string.permission_not_granted to PermissionCardVisual.MISSING
        }
        bindPermissionCard(
            card = card,
            iconRes = R.drawable.ic_perm_accessibility_24,
            titleRes = R.string.perm_title_accessibility,
            statusTextRes = statusTextRes,
            visual = stateStyle
        )
    }

    private fun applyPermissionCard(
        card: ViewPermissionGridCardBinding,
        @DrawableRes iconRes: Int,
        titleRes: Int,
        granted: Boolean
    ) {
        bindPermissionCard(
            card = card,
            iconRes = iconRes,
            titleRes = titleRes,
            statusTextRes = if (granted) R.string.permission_granted else R.string.permission_not_granted,
            visual = if (granted) PermissionCardVisual.GRANTED else PermissionCardVisual.MISSING
        )
    }

    private fun bindPermissionCard(
        card: ViewPermissionGridCardBinding,
        @DrawableRes iconRes: Int,
        titleRes: Int,
        statusTextRes: Int,
        visual: PermissionCardVisual
    ) {
        card.permissionIcon.setImageResource(iconRes)
        card.permissionTitle.setText(titleRes)
        card.permissionStatusText.setText(statusTextRes)

        card.root.setCardBackgroundColor(ContextCompat.getColor(this, visual.bgColorRes))
        card.root.strokeColor = ContextCompat.getColor(this, visual.strokeColorRes)
        card.permissionIcon.setColorFilter(ContextCompat.getColor(this, visual.iconTintRes))
        card.permissionStatusIcon.setImageResource(visual.statusIconRes)
        card.permissionStatusIcon.setColorFilter(ContextCompat.getColor(this, visual.statusTintRes))
        card.permissionStatusText.setTextColor(ContextCompat.getColor(this, visual.statusTextColorRes))
    }

    private fun openSettingsIntent(intent: Intent) {
        runCatching {
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, R.string.unable_to_open_settings, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openBatteryPermissionFlow() {
        val guidance = OemBatteryOptimizationHelper.getGuidance()
        if (guidance.requiresExtraOemSteps) {
            MaterialAlertDialogBuilder(this)
                .setTitle(guidance.title)
                .setMessage(guidance.instructions)
                .setPositiveButton(R.string.battery_oem_dialog_positive) { _, _ ->
                    if (!OemBatteryOptimizationHelper.openSettingsBestEffort(this)) {
                        Toast.makeText(this, R.string.unable_to_open_settings, Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.battery_oem_dialog_dismiss, null)
                .show()
            return
        }
        if (!OemBatteryOptimizationHelper.openSettingsBestEffort(this)) {
            Toast.makeText(this, R.string.unable_to_open_settings, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openNotificationPermissionFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !PermissionUtils.hasNotificationPermission(this)
        ) {
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        }
        openSettingsIntent(intent)
    }

    private fun openExactAlarmPermissionFlow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Toast.makeText(this, R.string.exact_alarm_not_required, Toast.LENGTH_SHORT).show()
            return
        }
        openSettingsIntent(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
    }

    private enum class PermissionCardVisual(
        @ColorRes val bgColorRes: Int,
        @ColorRes val strokeColorRes: Int,
        @ColorRes val iconTintRes: Int,
        @DrawableRes val statusIconRes: Int,
        @ColorRes val statusTintRes: Int,
        @ColorRes val statusTextColorRes: Int
    ) {
        GRANTED(
            bgColorRes = R.color.perm_card_granted_bg,
            strokeColorRes = R.color.perm_card_granted_stroke,
            iconTintRes = R.color.text_primary,
            statusIconRes = R.drawable.ic_check_circle_16,
            statusTintRes = R.color.status_active,
            statusTextColorRes = R.color.text_secondary
        ),
        WARNING(
            bgColorRes = R.color.perm_card_warning_bg,
            strokeColorRes = R.color.perm_card_warning_stroke,
            iconTintRes = R.color.warning_amber,
            statusIconRes = R.drawable.ic_warning_24,
            statusTintRes = R.color.warning_amber,
            statusTextColorRes = R.color.warning_amber
        ),
        ERROR(
            bgColorRes = R.color.perm_card_error_bg,
            strokeColorRes = R.color.perm_card_error_stroke,
            iconTintRes = R.color.error_red,
            statusIconRes = R.drawable.ic_error_24,
            statusTintRes = R.color.error_red,
            statusTextColorRes = R.color.error_red
        ),
        MISSING(
            bgColorRes = R.color.surface_container_high,
            strokeColorRes = R.color.surface_border,
            iconTintRes = R.color.text_secondary,
            statusIconRes = R.drawable.ic_status_circle_outline_16,
            statusTintRes = R.color.text_secondary,
            statusTextColorRes = R.color.text_secondary
        )
    }

    private fun handleProtectionToggle() {
        val currentlyEnabled = viewModel.serviceEnabled.value == true

        if (!currentlyEnabled) {
            enableProtectionInternal()
        } else {
            ForegroundService.setProtectionEnabled(this, false)
            viewModel.setServiceEnabled(false)
        }
    }

    private fun enableProtectionInternal() {
        if (!ensureNotificationPermissionForServiceStart(fromUserEnable = true)) {
            return
        }

        if (!ensureExactAlarmPermission()) {
            return
        }

        if (viewModel.serviceEnabled.value == true) {
            return
        }

        if (!PermissionUtils.hasUsageStatsPermission(this)) {
            Toast.makeText(this, R.string.usage_access_required, Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            return
        }

        val a11yStatus = PermissionUtils.getAccessibilityStatus(this)
        if (a11yStatus == AccessibilityStatus.DISABLED_IN_SETTINGS) {
            Toast.makeText(this, R.string.accessibility_permission_required, Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (a11yStatus == AccessibilityStatus.ENABLED_DISCONNECTED ||
            a11yStatus == AccessibilityStatus.CONNECTED_ERROR
        ) {
            Toast.makeText(this, R.string.accessibility_service_disconnected, Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        if (PermissionUtils.isOverlayPermissionRequired(repository.isWatermarkEnabled()) &&
            !PermissionUtils.canDrawOverlays(this)
        ) {
            Toast.makeText(this, R.string.overlay_permission_required, Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            return
        }

        ForegroundService.start(this)
        ForegroundService.setProtectionEnabled(this, true)
        viewModel.setServiceEnabled(true)
    }

    private fun ensureNotificationPermissionForServiceStart(fromUserEnable: Boolean): Boolean {
        if (PermissionUtils.hasNotificationPermission(this)) {
            return true
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true
        }

        if (fromUserEnable) {
            pendingEnableProtectionAfterNotificationPermission = true
        } else {
            pendingRestoreServiceAfterNotificationPermission = true
        }

        requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        return false
    }

    private fun ensureExactAlarmPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true
        }

        val alarmManager = getSystemService(AlarmManager::class.java)
        if (alarmManager.canScheduleExactAlarms()) {
            return true
        }

        Toast.makeText(this, R.string.exact_alarm_permission_required, Toast.LENGTH_LONG).show()
        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
        return false
    }

    private fun maybeShowFirstRunBatteryPrompt() {
        if (repository.isBatteryPromptDismissed()) return
        val guidance = OemBatteryOptimizationHelper.getGuidance()
        val needsPrompt = !PermissionUtils.isIgnoringBatteryOptimizations(this) ||
            guidance.requiresExtraOemSteps
        if (!needsPrompt) return

        MaterialAlertDialogBuilder(this)
            .setTitle(guidance.title)
            .setMessage(guidance.instructions)
            .setPositiveButton(R.string.battery_oem_dialog_positive) { _, _ ->
                repository.setBatteryPromptDismissed(true)
                OemBatteryOptimizationHelper.openSettingsBestEffort(this)
            }
            .setNegativeButton(R.string.battery_oem_dialog_dismiss) { _, _ ->
                repository.setBatteryPromptDismissed(true)
            }
            .setOnCancelListener {
                repository.setBatteryPromptDismissed(true)
            }
            .show()
    }
}
