package com.securescreen.app.ui.permissions

import android.Manifest
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.securescreen.app.R
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.OemBatteryOptimizationHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.databinding.ActivityPermissionsBinding
import com.securescreen.app.service.AccessibilityStatus

class PermissionsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPermissionsBinding
    private lateinit var repository: AppRepository

    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, R.string.notification_permission_required, Toast.LENGTH_LONG)
                    .show()
            }
            refreshState()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPermissionsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = AppRepository(applicationContext)
        setupTopBar()
        setupListeners()
        refreshState()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
    }

    private fun setupTopBar() {
        binding.topAppBar.setNavigationOnClickListener {
            finish()
        }
    }

    private fun setupListeners() {
        binding.grantUsageAccessButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }

        binding.grantNotificationPermissionButton.setOnClickListener {
            requestNotificationPermission()
        }

        binding.grantAccessibilityPermissionButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.grantOverlayPermissionButton.setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }

        binding.grantExactAlarmPermissionButton.setOnClickListener {
            requestExactAlarmPermission()
        }

        binding.openBatteryOptimizationButton.setOnClickListener {
            requestBatteryOptimizationExemption()
        }

        binding.autoStartOnBootSwitch.setOnCheckedChangeListener { _, isChecked ->
            repository.setAutoStartOnBootEnabled(isChecked)
        }
    }

    private fun refreshState() {
        val usageGranted = PermissionUtils.hasUsageStatsPermission(this)
        val notificationGranted = PermissionUtils.hasNotificationPermission(this)
        val accessibilityStatus = PermissionUtils.getAccessibilityStatus(this)
        val accessibilityHealthy = accessibilityStatus == AccessibilityStatus.CONNECTED_HEALTHY
        val batteryIgnored = PermissionUtils.isIgnoringBatteryOptimizations(this)
        val overlayRequired = PermissionUtils.isOverlayPermissionRequired(repository.isWatermarkEnabled())
        val overlayGranted = PermissionUtils.canDrawOverlays(this)

        val exactAlarmAllowed = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            null
        } else {
            getSystemService(android.app.AlarmManager::class.java).canScheduleExactAlarms()
        }
        updatePermissionChip(binding.usageAccessChip, "Usage Access", usageGranted, "Granted", "Not granted")
        updatePermissionChip(binding.notificationChip, "Notifications", notificationGranted, "Granted", "Not granted")
        updateAccessibilityChip(binding.accessibilityChip, accessibilityStatus)
        updatePermissionChip(binding.batteryOptimizationChip, "Battery", batteryIgnored, "Ignored", "Restricted")
        updatePermissionChip(
            binding.exactAlarmChip,
            "Exact Alarm",
            exactAlarmAllowed,
            "Granted",
            "Not granted",
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) "N/A" else null
        )

        binding.grantUsageAccessButton.visibility = if (usageGranted) android.view.View.GONE else android.view.View.VISIBLE
        binding.grantNotificationPermissionButton.visibility = if (notificationGranted) android.view.View.GONE else android.view.View.VISIBLE
        binding.grantAccessibilityPermissionButton.visibility = if (accessibilityHealthy) android.view.View.GONE else android.view.View.VISIBLE
        if (overlayRequired) {
            binding.overlayChip.visibility = android.view.View.VISIBLE
            updatePermissionChip(binding.overlayChip, "Overlay", overlayGranted, "Granted", "Not granted")
            binding.grantOverlayPermissionButton.visibility =
                if (overlayGranted) android.view.View.GONE else android.view.View.VISIBLE
        } else {
            binding.overlayChip.visibility = android.view.View.GONE
            binding.grantOverlayPermissionButton.visibility = android.view.View.GONE
        }
        binding.grantExactAlarmPermissionButton.visibility = if (exactAlarmAllowed == true) android.view.View.GONE else android.view.View.VISIBLE
        binding.openBatteryOptimizationButton.visibility = if (batteryIgnored) android.view.View.GONE else android.view.View.VISIBLE

        binding.autoStartOnBootSwitch.isChecked = repository.isAutoStartOnBootEnabled()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            openAppNotificationSettings()
            return
        }

        requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun requestExactAlarmPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Toast.makeText(this, getString(R.string.exact_alarm_not_required), Toast.LENGTH_SHORT).show()
            return
        }

        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
    }

    private fun openAppNotificationSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        startActivity(intent)
    }

    private fun openBatteryOptimizationGuide() {
        val guidance = OemBatteryOptimizationHelper.getGuidance()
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
    }

    private fun requestBatteryOptimizationExemption() {
        val guidance = OemBatteryOptimizationHelper.getGuidance()
        if (guidance.requiresExtraOemSteps) {
            openBatteryOptimizationGuide()
            return
        }
        if (!OemBatteryOptimizationHelper.openSettingsBestEffort(this)) {
            Toast.makeText(this, R.string.unable_to_open_settings, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateAccessibilityChip(chip: Chip, status: AccessibilityStatus) {
        val (text, colorRes) = when (status) {
            AccessibilityStatus.CONNECTED_HEALTHY -> "✓ Accessibility Connected" to R.color.status_active
            AccessibilityStatus.CONNECTED_INITIALIZING -> "Accessibility Starting" to R.color.warning_amber
            AccessibilityStatus.ENABLED_DISCONNECTED -> "Accessibility Disconnected" to R.color.warning_amber
            AccessibilityStatus.CONNECTED_ERROR -> "Accessibility Error" to R.color.error_red
            AccessibilityStatus.DISABLED_IN_SETTINGS -> "Accessibility Not granted" to R.color.text_secondary
        }
        chip.text = text
        chip.isCheckable = false
        chip.isClickable = false
        chip.chipBackgroundColor = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.surface_container_high)
        )
        chip.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun updatePermissionChip(
        chip: Chip,
        label: String,
        granted: Boolean?,
        positiveLabel: String,
        negativeLabel: String,
        unavailableLabel: String? = null
    ) {
        val (text, colorRes) = when (granted) {
            true -> "✓ $label $positiveLabel" to R.color.surface_container_high
            false -> "$label $negativeLabel" to R.color.surface_container_high
            null -> "$label ${unavailableLabel ?: "N/A"}" to R.color.surface_container_high
        }

        chip.text = text
        chip.isCheckable = false
        chip.isClickable = false
        chip.chipBackgroundColor = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        chip.setTextColor(
            ContextCompat.getColor(
                this,
                when (granted) {
                    true -> R.color.status_active
                    false -> R.color.text_secondary
                    null -> R.color.status_warning
                }
            )
        )
    }
}
