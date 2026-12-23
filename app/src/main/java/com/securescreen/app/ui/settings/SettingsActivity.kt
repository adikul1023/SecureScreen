package com.securescreen.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import com.securescreen.app.R
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.DownloadUpdateResult
import com.securescreen.app.data.InAppUpdateManager
import com.securescreen.app.data.InstallMethod
import com.securescreen.app.data.OemBatteryOptimizationHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.UpdateInfo
import com.securescreen.app.data.UpdateInstallResult
import com.securescreen.app.data.UpdateNotificationManager
import com.securescreen.app.data.log.DiagnosticReportGenerator
import com.securescreen.app.data.log.ProcessDiagnosticsTracker
import com.securescreen.app.data.log.SecurityLogDatabaseHelper
import com.securescreen.app.databinding.ActivitySettingsBinding
import com.securescreen.app.databinding.DialogWriteSecureSetupBinding
import com.securescreen.app.service.ForegroundService
import com.securescreen.app.service.ShizukuGrantResult
import com.securescreen.app.service.WriteSecureSettingsSetupHelper
import com.securescreen.app.service.WriteSecureSettingsState
import com.google.android.material.slider.Slider
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.securescreen.app.data.UpdateChecker
import rikka.shizuku.Shizuku
import java.io.File

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repository: AppRepository
    private var pendingEnableWatermarkAfterOverlayPermission = false
    private var isUpdatingWatermarkSwitch = false
    private var isUpdatingAutoReenableSwitch = false
    private var activeSetupDialog: AlertDialog? = null
    private var activeSetupBinding: DialogWriteSecureSetupBinding? = null
    private var awaitingShizukuPermission = false
    private var latestUpdateInfo: UpdateInfo? = null
    private var pendingDownloadedApkFile: File? = null
    private var isUpdateFlowActive = false
    private var pendingAutoStartUpdate = false
    private var waitingForUnknownSourcesPermission = false

    private val unknownSourcesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            waitingForUnknownSourcesPermission = false
            val update = latestUpdateInfo ?: return@registerForActivityResult
            if (packageManager.canRequestPackageInstalls() && pendingDownloadedApkFile?.exists() == true) {
                launchAndroidInstallerWithPendingApk(update)
            }
        }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode != SHIZUKU_PERMISSION_REQUEST_CODE) return@OnRequestPermissionResultListener
            awaitingShizukuPermission = false
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                executeGrantViaShizuku()
            } else {
                showSetupError(getString(R.string.write_secure_shizuku_denied))
            }
        }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshSetupDialogState()
        updateReliabilityControlsState()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        if (awaitingShizukuPermission) {
            awaitingShizukuPermission = false
            showSetupError(getString(R.string.write_secure_shizuku_binder_dead))
        }
        refreshSetupDialogState()
        updateReliabilityControlsState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pendingAutoStartUpdate = intent?.getBooleanExtra(EXTRA_START_IN_APP_UPDATE, false) == true
        repository = AppRepository(applicationContext)
        setupToolbar()
        setupViews()
        setupListeners()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_START_IN_APP_UPDATE, false)) {
            val update = latestUpdateInfo
            if (update != null && !isUpdateFlowActive) {
                startInAppUpdate(update)
            } else {
                pendingAutoStartUpdate = true
            }
        }
    }

    override fun onStart() {
        super.onStart()
        runCatching {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        }
    }

    override fun onStop() {
        super.onStop()
        runCatching {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        }
    }

    override fun onResume() {
        super.onResume()
        val overlayGranted = PermissionUtils.canDrawOverlays(this)
        if (pendingEnableWatermarkAfterOverlayPermission) {
            pendingEnableWatermarkAfterOverlayPermission = false
            repository.setWatermarkEnabled(overlayGranted)
            setWatermarkSwitchChecked(overlayGranted)
        } else if (!overlayGranted && repository.isWatermarkEnabled()) {
            repository.setWatermarkEnabled(false)
            setWatermarkSwitchChecked(false)
        } else {
            setWatermarkSwitchChecked(repository.isWatermarkEnabled())
        }
        updateOverlayPermissionState()
        updateReliabilityControlsState()
        refreshSetupDialogState()
        if (!isUpdateFlowActive && !waitingForUnknownSourcesPermission) {
            checkForUpdates()
        }
    }

    private fun setupViews() {
        setWatermarkSwitchChecked(repository.isWatermarkEnabled())

        val opacity = repository.getWatermarkOpacityPercent().toFloat()
        binding.opacitySlider.value = opacity
        binding.opacityValue.text = getString(R.string.opacity_value, opacity.toInt())

        updateOverlayPermissionState()
        updateReliabilityControlsState()
        binding.versionValue.text = getVersionText()

        val currentLocales = AppCompatDelegate.getApplicationLocales()
        val currentLocaleTag = if (currentLocales.isEmpty) "" else currentLocales.get(0)?.toLanguageTag() ?: ""
        
        val languageTextRes = when (currentLocaleTag) {
            "en" -> R.string.language_english
            "zh-CN" -> R.string.language_chinese_simplified
            "es" -> R.string.language_spanish
            "fr" -> R.string.language_french
            "ja" -> R.string.language_japanese
            else -> R.string.language_system_default
        }
        binding.languageValue.setText(languageTextRes)
    }

    private fun setupToolbar() {
        binding.backButton.setOnClickListener {
            finish()
        }
    }

    private fun setupListeners() {
        binding.securityLogsCard.setOnClickListener {
            startActivity(Intent(this, com.securescreen.app.ui.logs.SecurityLogsActivity::class.java))
        }

        binding.languageCard.setOnClickListener {
            showLanguageSelectionDialog()
        }

        binding.watermarkSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingWatermarkSwitch) return@setOnCheckedChangeListener
            if (isChecked && !PermissionUtils.canDrawOverlays(this)) {
                pendingEnableWatermarkAfterOverlayPermission = true
                Toast.makeText(this, R.string.overlay_permission_required, Toast.LENGTH_LONG).show()
                setWatermarkSwitchChecked(false)
                openOverlayPermissionScreen()
                return@setOnCheckedChangeListener
            }
            repository.setWatermarkEnabled(isChecked)
            updateOverlayPermissionState()
        }

        binding.opacitySlider.addOnChangeListener(
            Slider.OnChangeListener { _, value, _ ->
                val opacity = value.toInt()
                binding.opacityValue.text = getString(R.string.opacity_value, opacity)
                repository.setWatermarkOpacityPercent(opacity)
            }
        )

        binding.grantOverlayPermissionButton.setOnClickListener {
            openOverlayPermissionScreen()
        }

        binding.alertDebounceSlider.addOnChangeListener(
            Slider.OnChangeListener { _, value, _ ->
                val sec = value.toInt()
                repository.setAlertDebounceSeconds(sec)
                updateAlertDebounceLabel(sec)
            }
        )

        binding.autoReenableSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingAutoReenableSwitch) return@setOnCheckedChangeListener
            if (isChecked && !PermissionUtils.hasWriteSecureSettingsPermission(this)) {
                setAutoReenableSwitchChecked(false)
                showWriteSecureSetupDialog()
                return@setOnCheckedChangeListener
            }
            repository.setAutoReenableAccessibilityEnabled(isChecked)
            updateReliabilityControlsState()
        }

        binding.autoReenableSetupButton.setOnClickListener {
            showWriteSecureSetupDialog()
        }

        binding.oemBatteryGuideButton.setOnClickListener {
            showOemBatteryGuidanceDialog()
        }

        binding.shareDiagnosticsButton.setOnClickListener {
            shareDiagnosticReport()
        }

        binding.githubButton.setOnClickListener {
            openUrl(GITHUB_URL)
        }
        binding.buyMeACoffeeButton.setOnClickListener {
            openUrl(BUY_ME_A_COFFEE_URL)
        }
        binding.updateButton.setOnClickListener {
            val update = latestUpdateInfo ?: return@setOnClickListener
            startInAppUpdate(update)
        }
    }

    private fun openOverlayPermissionScreen() {
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun setWatermarkSwitchChecked(checked: Boolean) {
        if (binding.watermarkSwitch.isChecked == checked) return
        isUpdatingWatermarkSwitch = true
        try {
            binding.watermarkSwitch.isChecked = checked
        } finally {
            isUpdatingWatermarkSwitch = false
        }
    }

    private fun updateOverlayPermissionState() {
        val overlayRequired = PermissionUtils.isOverlayPermissionRequired(repository.isWatermarkEnabled())
        binding.overlayPermissionContainer.visibility = if (overlayRequired) View.VISIBLE else View.GONE
        if (!overlayRequired) return

        val granted = PermissionUtils.canDrawOverlays(this)
        binding.overlayPermissionState.text = if (granted) {
            getString(R.string.permission_granted)
        } else {
            getString(R.string.permission_not_granted)
        }
        binding.overlayPermissionState.setTextColor(
            ContextCompat.getColor(
                this,
                if (granted) R.color.status_active else R.color.status_inactive
            )
        )
        binding.overlayPermissionBadge.setCardBackgroundColor(
            ContextCompat.getColor(
                this,
                if (granted) R.color.perm_card_granted_bg else R.color.surface_container_high
            )
        )
        binding.overlayPermissionBadge.strokeColor = ContextCompat.getColor(
            this,
            if (granted) R.color.perm_card_granted_stroke else R.color.surface_border
        )
        binding.grantOverlayPermissionButton.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun setAutoReenableSwitchChecked(checked: Boolean) {
        if (binding.autoReenableSwitch.isChecked == checked) return
        isUpdatingAutoReenableSwitch = true
        try {
            binding.autoReenableSwitch.isChecked = checked
        } finally {
            isUpdatingAutoReenableSwitch = false
        }
    }

    private fun updateReliabilityControlsState() {
        val debounceSec = repository.getAlertDebounceSeconds()
        binding.alertDebounceSlider.value = debounceSec.toFloat()
        updateAlertDebounceLabel(debounceSec)

        val state = WriteSecureSettingsSetupHelper.detectState(this)
        val granted = state == WriteSecureSettingsState.GRANTED
        binding.autoReenableSwitch.isEnabled = granted
        setAutoReenableSwitchChecked(granted && repository.isAutoReenableAccessibilityEnabled())
        binding.autoReenableSetupButton.visibility = if (granted) View.GONE else View.VISIBLE

        val statusTextRes = when (state) {
            WriteSecureSettingsState.GRANTED -> R.string.auto_reenable_permission_granted
            WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_AVAILABLE ->
                R.string.auto_reenable_status_shizuku_available
            WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_INSTALLED_NOT_RUNNING ->
                R.string.auto_reenable_status_shizuku_stopped
            WriteSecureSettingsState.NOT_GRANTED_NO_SHIZUKU ->
                R.string.auto_reenable_status_no_shizuku
        }
        binding.autoReenablePermissionState.text = getString(statusTextRes)
        binding.autoReenablePermissionState.setTextColor(
            ContextCompat.getColor(
                this,
                if (granted) R.color.status_active else R.color.text_secondary
            )
        )
        binding.autoReenableStatusBadge.setCardBackgroundColor(
            ContextCompat.getColor(
                this,
                if (granted) R.color.perm_card_granted_bg else R.color.surface_container_high
            )
        )
        binding.autoReenableStatusBadge.strokeColor = ContextCompat.getColor(
            this,
            if (granted) R.color.perm_card_granted_stroke else R.color.surface_border
        )
    }

    private fun showWriteSecureSetupDialog() {
        activeSetupDialog?.dismiss()
        val dialogBinding = DialogWriteSecureSetupBinding.inflate(layoutInflater)
        activeSetupBinding = dialogBinding

        val adbCommand = WriteSecureSettingsSetupHelper.buildAdbGrantCommand(packageName)
        dialogBinding.adbCommandText.text = adbCommand

        dialogBinding.methodToggleGroup.check(R.id.adbTabButton)
        updateMethodTabVisibility(dialogBinding, showAdb = true)

        dialogBinding.methodToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            updateMethodTabVisibility(dialogBinding, showAdb = checkedId == R.id.adbTabButton)
        }

        dialogBinding.copyAdbCommandButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("ADB Grant Command", adbCommand))
            Toast.makeText(this, R.string.write_secure_command_copied, Toast.LENGTH_SHORT).show()
        }

        dialogBinding.fallbackAdbButton.setOnClickListener {
            dialogBinding.methodToggleGroup.check(R.id.adbTabButton)
        }

        dialogBinding.grantWithShizukuButton.setOnClickListener {
            startShizukuGrantFlow(dialogBinding)
        }

        dialogBinding.openShizukuButton.setOnClickListener {
            val launchIntent = WriteSecureSettingsSetupHelper.getShizukuLaunchIntent(this)
            val launched = launchIntent != null && runCatching {
                startActivity(launchIntent)
                true
            }.getOrDefault(false)
            if (!launched) {
                Toast.makeText(this, R.string.write_secure_open_failed, Toast.LENGTH_SHORT).show()
            }
        }

        dialogBinding.downloadShizukuGithubButton.setOnClickListener {
            val opened = WriteSecureSettingsSetupHelper.openUrlWithFallback(
                this,
                WriteSecureSettingsSetupHelper.buildShizukuDownloadIntents(usePlayStore = false)
            )
            if (!opened) {
                Toast.makeText(this, R.string.write_secure_open_failed, Toast.LENGTH_SHORT).show()
            }
        }

        dialogBinding.downloadShizukuPlayButton.setOnClickListener {
            val opened = WriteSecureSettingsSetupHelper.openUrlWithFallback(
                this,
                WriteSecureSettingsSetupHelper.buildShizukuDownloadIntents(usePlayStore = true)
            )
            if (!opened) {
                Toast.makeText(this, R.string.write_secure_open_failed, Toast.LENGTH_SHORT).show()
            }
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()

        dialogBinding.closeSetupDialogButton.setOnClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            awaitingShizukuPermission = false
            activeSetupDialog = null
            activeSetupBinding = null
        }

        activeSetupDialog = dialog
        refreshSetupDialogState()
        dialog.show()
    }

    private fun updateMethodTabVisibility(
        dialogBinding: DialogWriteSecureSetupBinding,
        showAdb: Boolean
    ) {
        dialogBinding.adbSection.visibility = if (showAdb) View.VISIBLE else View.GONE
        dialogBinding.shizukuSection.visibility = if (showAdb) View.GONE else View.VISIBLE
        if (showAdb) {
            dialogBinding.fallbackAdbButton.visibility = View.GONE
        }
    }

    private fun refreshSetupDialogState() {
        val dialogBinding = activeSetupBinding ?: return
        val state = WriteSecureSettingsSetupHelper.detectState(this)

        when (state) {
            WriteSecureSettingsState.GRANTED -> {
                dialogBinding.setupFeedbackText.visibility = View.VISIBLE
                dialogBinding.setupFeedbackText.text = getString(R.string.auto_reenable_permission_granted)
                dialogBinding.setupFeedbackText.setTextColor(
                    ContextCompat.getColor(this, R.color.status_active)
                )
                dialogBinding.fallbackAdbButton.visibility = View.GONE
                dialogBinding.shizukuStatusHint.visibility = View.GONE
                dialogBinding.grantWithShizukuButton.visibility = View.GONE
                dialogBinding.openShizukuButton.visibility = View.GONE
                dialogBinding.downloadShizukuGithubButton.visibility = View.GONE
                dialogBinding.downloadShizukuPlayButton.visibility = View.GONE
            }

            WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_AVAILABLE -> {
                dialogBinding.shizukuStatusHint.visibility = View.GONE
                dialogBinding.grantWithShizukuButton.visibility = View.VISIBLE
                dialogBinding.grantWithShizukuButton.isEnabled = true
                dialogBinding.grantWithShizukuButton.text =
                    getString(R.string.write_secure_grant_with_shizuku)
                dialogBinding.openShizukuButton.visibility = View.GONE
                dialogBinding.downloadShizukuGithubButton.visibility = View.GONE
                dialogBinding.downloadShizukuPlayButton.visibility = View.GONE
            }

            WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_INSTALLED_NOT_RUNNING -> {
                dialogBinding.shizukuStatusHint.visibility = View.VISIBLE
                dialogBinding.shizukuStatusHint.text = getString(R.string.write_secure_shizuku_not_running)
                dialogBinding.grantWithShizukuButton.visibility = View.GONE
                dialogBinding.openShizukuButton.visibility = View.VISIBLE
                dialogBinding.downloadShizukuGithubButton.visibility = View.GONE
                dialogBinding.downloadShizukuPlayButton.visibility = View.GONE
            }

            WriteSecureSettingsState.NOT_GRANTED_NO_SHIZUKU -> {
                dialogBinding.shizukuStatusHint.visibility = View.VISIBLE
                dialogBinding.shizukuStatusHint.text = getString(R.string.write_secure_shizuku_not_installed)
                dialogBinding.grantWithShizukuButton.visibility = View.GONE
                dialogBinding.openShizukuButton.visibility = View.GONE
                dialogBinding.downloadShizukuGithubButton.visibility = View.VISIBLE
                dialogBinding.downloadShizukuPlayButton.visibility = View.VISIBLE
            }
        }
    }

    private fun startShizukuGrantFlow(dialogBinding: DialogWriteSecureSetupBinding) {
        if (!WriteSecureSettingsSetupHelper.isShizukuBinderRunning()) {
            showSetupError(getString(R.string.write_secure_shizuku_binder_dead))
            refreshSetupDialogState()
            return
        }

        dialogBinding.setupFeedbackText.visibility = View.GONE
        dialogBinding.fallbackAdbButton.visibility = View.GONE
        dialogBinding.grantWithShizukuButton.isEnabled = false
        dialogBinding.grantWithShizukuButton.text = getString(R.string.write_secure_granting_shizuku)

        if (WriteSecureSettingsSetupHelper.hasShizukuPermission()) {
            executeGrantViaShizuku()
        } else {
            awaitingShizukuPermission = true
            runCatching {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            }.onFailure { throwable ->
                awaitingShizukuPermission = false
                showSetupError(
                    getString(
                        R.string.write_secure_shizuku_command_failed,
                        throwable.message ?: throwable.javaClass.simpleName
                    )
                )
            }
        }
    }

    private fun executeGrantViaShizuku() {
        val dialogBinding = activeSetupBinding
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                WriteSecureSettingsSetupHelper.grantViaShizukuBlocking(packageName)
            }
            when (result) {
                is ShizukuGrantResult.Success -> {
                    val granted = PermissionUtils.hasWriteSecureSettingsPermission(this@SettingsActivity)
                    if (granted) {
                        updateReliabilityControlsState()
                        refreshSetupDialogState()
                    } else {
                        showSetupError(
                            getString(
                                R.string.write_secure_shizuku_command_failed,
                                "Permission check remained denied after command"
                            )
                        )
                    }
                }

                is ShizukuGrantResult.PermissionDenied -> {
                    showSetupError(getString(R.string.write_secure_shizuku_denied))
                }

                is ShizukuGrantResult.BinderDead -> {
                    showSetupError(getString(R.string.write_secure_shizuku_binder_dead))
                    refreshSetupDialogState()
                }

                is ShizukuGrantResult.CommandFailed -> {
                    val detail = listOfNotNull(
                        result.exitCode?.let { "exit $it" },
                        result.stderr
                    ).joinToString(": ").ifBlank { "unknown error" }
                    showSetupError(getString(R.string.write_secure_shizuku_command_failed, detail))
                }
            }
            if (dialogBinding != null &&
                PermissionUtils.hasWriteSecureSettingsPermission(this@SettingsActivity).not()
            ) {
                dialogBinding.grantWithShizukuButton.isEnabled = true
                dialogBinding.grantWithShizukuButton.text =
                    getString(R.string.write_secure_grant_with_shizuku)
            }
        }
    }

    private fun showSetupError(message: String) {
        val dialogBinding = activeSetupBinding ?: return
        dialogBinding.setupFeedbackText.visibility = View.VISIBLE
        dialogBinding.setupFeedbackText.text = message
        dialogBinding.setupFeedbackText.setTextColor(
            ContextCompat.getColor(this, R.color.error_red)
        )
        dialogBinding.fallbackAdbButton.visibility =
            if (dialogBinding.adbSection.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        dialogBinding.grantWithShizukuButton.isEnabled = true
        dialogBinding.grantWithShizukuButton.text = getString(R.string.write_secure_grant_with_shizuku)
    }

    private fun updateAlertDebounceLabel(seconds: Int) {
        binding.alertDebounceValue.text = if (seconds == 0) {
            getString(R.string.alert_debounce_immediate)
        } else {
            getString(R.string.alert_debounce_seconds, seconds)
        }
    }

    private fun showOemBatteryGuidanceDialog() {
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

    private fun shareDiagnosticReport() {
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                ProcessDiagnosticsTracker.collectAndLogHistoricalProcessExits(applicationContext)
                val events = SecurityLogDatabaseHelper(applicationContext).getEvents(limit = 100)
                DiagnosticReportGenerator.generateRedactedReport(applicationContext, events)
            }
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.share_report_subject))
                putExtra(Intent.EXTRA_TEXT, report)
            }
            startActivity(Intent.createChooser(shareIntent, getString(R.string.share_diagnostics_button)))
        }
    }

    private fun checkForUpdates() {
        if (isUpdateFlowActive) return
        binding.updateStatus.text = getString(R.string.checking_for_updates)
        lifecycleScope.launch {
            val update = withContext(Dispatchers.IO) {
                UpdateChecker.check(applicationContext)
            }
            if (isUpdateFlowActive) return@launch
            if (update == null) {
                latestUpdateInfo = null
                binding.updateStatus.text = getString(R.string.up_to_date)
                binding.updateButton.visibility = View.GONE
            } else {
                latestUpdateInfo = update
                binding.updateStatus.text = getString(R.string.update_available, update.versionName)
                binding.updateButton.setText(
                    if (update.apkDownloadUrl != null) R.string.install_update else R.string.open_update
                )
                binding.updateButton.isEnabled = true
                binding.updateButton.visibility = View.VISIBLE
                if (pendingAutoStartUpdate) {
                    pendingAutoStartUpdate = false
                    startInAppUpdate(update)
                }
            }
        }
    }

    private fun startInAppUpdate(update: UpdateInfo) {
        if (isUpdateFlowActive) return
        if (update.apkDownloadUrl == null) {
            openUrl(update.sourceUrl)
            return
        }

        isUpdateFlowActive = true
        binding.updateButton.isEnabled = false
        binding.updateButton.setText(R.string.downloading_update)
        binding.updateStatus.text = getString(R.string.downloading_update)

        lifecycleScope.launch {
            val downloadResult = withContext(Dispatchers.IO) {
                InAppUpdateManager.downloadApk(applicationContext, update) { percent ->
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        val statusText = if (percent != null) {
                            getString(R.string.downloading_update_progress, percent)
                        } else {
                            getString(R.string.downloading_update)
                        }
                        binding.updateStatus.text = statusText
                        binding.updateButton.text = statusText
                    }
                }
            }

            if (isDestroyed || isFinishing) {
                isUpdateFlowActive = false
                return@launch
            }

            if (downloadResult is DownloadUpdateResult.Failed) {
                isUpdateFlowActive = false
                resetUpdateButtonUi(update)
                showUpdateDownloadErrorDialog(update, downloadResult.reason)
                return@launch
            }

            val apkFile = (downloadResult as DownloadUpdateResult.Success).apkFile
            pendingDownloadedApkFile = apkFile

            val method = withContext(Dispatchers.IO) {
                InAppUpdateManager.selectInstallMethod(applicationContext)
            }
            if (isDestroyed || isFinishing) {
                isUpdateFlowActive = false
                return@launch
            }

            if (method == InstallMethod.SHIZUKU) {
                binding.updateStatus.text = getString(R.string.installing_update_shizuku)
                binding.updateButton.setText(R.string.installing_update_shizuku)
                val installResult = withContext(Dispatchers.IO) {
                    InAppUpdateManager.installViaShizukuBlocking(apkFile)
                }
                isUpdateFlowActive = false
                if (isDestroyed || isFinishing) return@launch
                when (installResult) {
                    UpdateInstallResult.InstalledViaShizuku -> {
                        binding.updateStatus.text = getString(R.string.update_installed_shizuku)
                        binding.updateButton.isEnabled = true
                        binding.updateButton.setText(R.string.install_update)
                    }
                    is UpdateInstallResult.Failed -> {
                        resetUpdateButtonUi(update)
                        showShizukuInstallErrorDialog(update, installResult.reason)
                    }
                    else -> resetUpdateButtonUi(update)
                }
            } else {
                isUpdateFlowActive = false
                launchAndroidInstallerWithPendingApk(update)
            }
        }
    }

    private fun launchAndroidInstallerWithPendingApk(update: UpdateInfo) {
        val apkFile = pendingDownloadedApkFile
        if (apkFile == null || !apkFile.exists()) {
            startInAppUpdate(update)
            return
        }

        binding.updateStatus.text = getString(R.string.opening_android_installer)
        when (val result = InAppUpdateManager.launchAndroidInstaller(this, apkFile)) {
            UpdateInstallResult.LaunchedAndroidInstaller -> {
                resetUpdateButtonUi(update)
            }
            UpdateInstallResult.NeedsUnknownSourcesPermission -> {
                resetUpdateButtonUi(update)
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.update_unknown_sources_title)
                    .setMessage(R.string.update_unknown_sources_message)
                    .setPositiveButton(R.string.open_settings) { _, _ ->
                        waitingForUnknownSourcesPermission = true
                        runCatching {
                            unknownSourcesLauncher.launch(InAppUpdateManager.buildUnknownSourcesIntent(this))
                        }.onFailure {
                            waitingForUnknownSourcesPermission = false
                            Toast.makeText(this, R.string.unable_to_open_settings, Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            is UpdateInstallResult.Failed -> {
                resetUpdateButtonUi(update)
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.update_install_failed_title)
                    .setMessage(result.reason)
                    .setPositiveButton(R.string.update_retry) { _, _ ->
                        launchAndroidInstallerWithPendingApk(update)
                    }
                    .setNeutralButton(R.string.update_open_release_page) { _, _ ->
                        openUrl(update.sourceUrl)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            UpdateInstallResult.InstalledViaShizuku -> resetUpdateButtonUi(update)
        }
    }

    private fun resetUpdateButtonUi(update: UpdateInfo) {
        binding.updateStatus.text = getString(R.string.update_available, update.versionName)
        binding.updateButton.setText(
            if (update.apkDownloadUrl != null) R.string.install_update else R.string.open_update
        )
        binding.updateButton.isEnabled = true
    }

    private fun showUpdateDownloadErrorDialog(update: UpdateInfo, reason: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_download_failed_title)
            .setMessage(reason)
            .setPositiveButton(R.string.update_retry) { _, _ ->
                startInAppUpdate(update)
            }
            .setNeutralButton(R.string.update_open_release_page) { _, _ ->
                openUrl(update.sourceUrl)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showShizukuInstallErrorDialog(update: UpdateInfo, reason: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_install_failed_title)
            .setMessage(reason)
            .setPositiveButton(R.string.update_use_android_installer) { _, _ ->
                launchAndroidInstallerWithPendingApk(update)
            }
            .setNeutralButton(R.string.update_open_release_page) { _, _ ->
                openUrl(update.sourceUrl)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun getVersionText(): String {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }

        val versionName = packageInfo.versionName.orEmpty()
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode
        }

        return getString(R.string.version_label, versionName, versionCode)
    }

    private fun showLanguageSelectionDialog() {
        val options = arrayOf(
            getString(R.string.language_system_default),
            getString(R.string.language_english),
            getString(R.string.language_chinese_simplified),
            getString(R.string.language_spanish),
            getString(R.string.language_french),
            getString(R.string.language_japanese)
        )
        
        val tags = arrayOf("", "en", "zh-CN", "es", "fr", "ja")
        
        val currentLocales = AppCompatDelegate.getApplicationLocales()
        val currentLocaleTag = if (currentLocales.isEmpty) "" else currentLocales.get(0)?.toLanguageTag() ?: ""
        
        val checkedItem = tags.indexOf(currentLocaleTag).takeIf { it >= 0 } ?: 0

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.language_section_title)
            .setSingleChoiceItems(options, checkedItem) { dialog, which ->
                val selectedTag = tags[which]
                val appLocale = if (selectedTag.isEmpty()) {
                    LocaleListCompat.getEmptyLocaleList()
                } else {
                    LocaleListCompat.forLanguageTags(selectedTag)
                }
                AppCompatDelegate.setApplicationLocales(appLocale)
                if (ForegroundService.isRunning() && PermissionUtils.hasNotificationPermission(this)) {
                    ForegroundService.repostNotification(this)
                }
                UpdateNotificationManager.refreshIfShowing(this)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        const val EXTRA_START_IN_APP_UPDATE = "extra_start_in_app_update"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 5104
        private const val GITHUB_URL = "https://github.com/adikul1023/SecureScreen"
        private const val BUY_ME_A_COFFEE_URL = "https://buymeacoffee.com/adikul1023"
    }
}
