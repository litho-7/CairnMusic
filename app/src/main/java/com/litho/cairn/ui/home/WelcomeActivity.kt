package com.litho.cairn.ui.home

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.transition.Transition
import androidx.transition.TransitionListenerAdapter
import androidx.transition.TransitionManager
import com.google.android.material.transition.MaterialSharedAxis
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.settings.BackupSection
import com.litho.cairn.data.settings.BackupSectionPreview
import com.litho.cairn.data.settings.CairnConfigBackupManager
import com.litho.cairn.data.settings.ConfigBackupBundle
import com.litho.cairn.databinding.ActivityWelcomeBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.settings.BackupSelectionDialog
import com.litho.cairn.ui.welcome.OnboardingFlowController
import com.litho.cairn.ui.welcome.OnboardingHost
import com.litho.cairn.ui.welcome.OnboardingPermissionCatalog
import com.litho.cairn.ui.welcome.OnboardingStep
import com.litho.cairn.ui.welcome.WelcomeHeroFragment
import com.litho.cairn.ui.welcome.WelcomeImportFragment
import com.litho.cairn.ui.welcome.WelcomeLibraryFilterFragment
import com.litho.cairn.ui.welcome.WelcomePermissionsFragment
import com.litho.cairn.ui.welcome.WelcomePreferencesFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * Multi-step onboarding host guiding users through CairnMusic's project introduction,
 * essential permissions, optional backup restore, library scan filters, and quick preferences.
 */
class WelcomeActivity : AppCompatActivity(), OnboardingHost {

    private lateinit var binding: ActivityWelcomeBinding
    override lateinit var locator: CairnServiceLocator
        private set

    private lateinit var flow: OnboardingFlowController

    override var isReplayMode: Boolean = false
        private set

    override var importedSummary: String? = null
        private set

    override var hasAppliedImport: Boolean = false
        private set

    override var hasPromptedAudioPermission: Boolean = false
        private set

    private var scanRulesDirty: Boolean = false
    private var isReadingBackup: Boolean = false
    private var isImeAnimating: Boolean = false
    private var topBarBaseTopPad: Int = 0
    private var bottomBarBaseBottomPad: Int = 0

    private val themeListener = CairnTheme.Listener {
        styleChrome()
    }

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val audioPerm = requiredAudioPermission()
        if (results.containsKey(audioPerm)) {
            hasPromptedAudioPermission = true
        }
        val audioNowGranted = hasAudioPermission()
        if (results.containsKey(audioPerm) && !audioNowGranted) {
            showOnboardingFeedback(getString(R.string.welcome_perm_audio_denied_hint))
        }
        refreshCurrentStepAndChrome()
    }

    private val lyricFolderTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val ok = locator.localLyricStorage.addAuthorizedTreeUri(uri)
        if (ok) {
            val name = locator.localLyricStorage.describeAuthorizedTree(uri)
            showOnboardingFeedback("已授权歌词目录：$name")
        } else {
            showOnboardingFeedback("未能获取目录读取权限")
        }
        refreshCurrentStepAndChrome()
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        importBackupFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isReplayMode = intent?.getBooleanExtra(EXTRA_REPLAY_MODE, false) == true
        enableSeamlessEdgeToEdge()
        if (isReplayMode) {
            CairnMotion.configureSlidePageTarget(this)
        }
        binding = ActivityWelcomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootWelcome)

        locator = CairnServiceLocator.get(this)
        flow = OnboardingFlowController()

        if (savedInstanceState != null) {
            flow.jumpTo(savedInstanceState.getString(STATE_STEP_ID))
            importedSummary = savedInstanceState.getString(STATE_IMPORTED_SUMMARY)
            hasAppliedImport = savedInstanceState.getBoolean(STATE_HAS_IMPORTED, false)
            hasPromptedAudioPermission = savedInstanceState.getBoolean(STATE_PROMPTED_AUDIO, false)
            scanRulesDirty = savedInstanceState.getBoolean(STATE_SCAN_RULES_DIRTY, false)
        }

        topBarBaseTopPad = binding.topBar.paddingTop
        bottomBarBaseBottomPad = binding.bottomActionBar.paddingBottom
        applyEdgeToEdgeInsets()
        bindChromeActions()
        registerBackNavigation()

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.stepContainer, createFragmentFor(flow.currentStep), flow.currentStep.id)
                .commitNow()
        }

        CairnTheme.addListener(themeListener)
        CairnTypography.applyToHierarchy(binding.root)
        refreshChrome()
    }

    override fun onResume() {
        super.onResume()
        refreshCurrentStepAndChrome()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_STEP_ID, flow.currentStep.id)
        outState.putString(STATE_IMPORTED_SUMMARY, importedSummary)
        outState.putBoolean(STATE_HAS_IMPORTED, hasAppliedImport)
        outState.putBoolean(STATE_PROMPTED_AUDIO, hasPromptedAudioPermission)
        outState.putBoolean(STATE_SCAN_RULES_DIRTY, scanRulesDirty)
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootWelcome) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.rootWelcome.updatePadding(left = safe.left, right = safe.right)
            binding.topBar.updatePadding(top = topBarBaseTopPad + safe.top)
            if (!isImeAnimating) {
                binding.bottomActionBar.updatePadding(
                    bottom = bottomBarBaseBottomPad + max(safe.bottom, ime.bottom)
                )
            }
            insets
        }
        ViewCompat.setWindowInsetsAnimationCallback(
            binding.rootWelcome,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        isImeAnimating = true
                    }
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    val safe = insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                    )
                    val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                    binding.bottomActionBar.updatePadding(
                        bottom = bottomBarBaseBottomPad + max(safe.bottom, ime.bottom)
                    )
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        isImeAnimating = false
                        ViewCompat.requestApplyInsets(binding.rootWelcome)
                    }
                }
            }
        )
    }

    private fun bindChromeActions() {
        binding.btnSkipAll.setOnClickListener { skipOnboarding() }
        binding.btnBack.setOnClickListener { goBackStep() }
        binding.btnSecondaryStep.setOnClickListener {
            if (flow.currentStep == OnboardingStep.PERMISSIONS) {
                advanceStep()
            }
        }
        binding.btnPrimaryStep.setOnClickListener { handlePrimaryAction() }
    }

    private fun registerBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (flow.canGoBack) {
                        goBackStep()
                    } else {
                        skipOnboarding()
                    }
                }
            }
        )
    }

    private fun handlePrimaryAction() {
        when (flow.currentStep) {
            OnboardingStep.WELCOME -> advanceStep()
            OnboardingStep.PERMISSIONS -> {
                if (!hasAudioPermission()) {
                    requestEssentialRuntimePermissions()
                } else {
                    advanceStep()
                }
            }

            OnboardingStep.DATA_IMPORT -> advanceStep()
            OnboardingStep.LIBRARY_FILTER -> advanceStep()
            OnboardingStep.QUICK_PREFERENCES -> completeOnboarding()
        }
    }

    override fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, requiredAudioPermission()) == PackageManager.PERMISSION_GRANTED

    override fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun shouldOfferAudioAppSettings(): Boolean {
        if (hasAudioPermission() || !hasPromptedAudioPermission) return false
        return !ActivityCompat.shouldShowRequestPermissionRationale(this, requiredAudioPermission())
    }

    override fun requestEssentialRuntimePermissions() {
        val perms = OnboardingPermissionCatalog.runtimePermissionsToRequest(
            sdkInt = Build.VERSION.SDK_INT,
            audioGranted = hasAudioPermission(),
            notificationsGranted = hasNotificationPermission()
        )
        if (perms.isEmpty()) {
            refreshCurrentStepAndChrome()
            return
        }
        if (shouldOfferAudioAppSettings() && perms.size == 1 && perms.first() == requiredAudioPermission()) {
            openAppDetailsSettings()
            return
        }
        runtimePermissionLauncher.launch(perms.toTypedArray())
    }

    override fun requestAudioPermissionOnly() {
        runtimePermissionLauncher.launch(arrayOf(requiredAudioPermission()))
    }

    override fun requestNotificationPermissionOnly() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        runtimePermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    override fun openAppDetailsSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        runCatching { startActivity(intent) }
    }

    override fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val pkgIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(pkgIntent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    override fun launchLyricFolderPicker() {
        try {
            lyricFolderTreeLauncher.launch(null)
        } catch (err: ActivityNotFoundException) {
            showOnboardingFeedback("未找到可用的目录选择器", longDuration = true)
        }
    }

    override fun launchBackupImportPicker() {
        if (isReadingBackup) return
        try {
            importBackupLauncher.launch(arrayOf("application/zip", "application/json", "*/*"))
        } catch (err: ActivityNotFoundException) {
            showOnboardingFeedback(
                getString(R.string.settings_config_import_failed, err.message ?: "无可用的文件选择器"),
                longDuration = true
            )
        }
    }

    override fun markScanRulesModified() {
        scanRulesDirty = true
    }

    override fun advanceStep() {
        val next = flow.moveNext()
        if (next == null) {
            completeOnboarding()
            return
        }
        transitionToStep(next, forward = true)
    }

    override fun goBackStep() {
        val prev = flow.movePrevious() ?: return
        transitionToStep(prev, forward = false)
    }

    override fun skipOnboarding() {
        finishWithResult(completed = false)
    }

    override fun completeOnboarding() {
        finishWithResult(completed = true)
    }

    override fun refreshChrome() {
        binding.tvStepIndicator.text = flow.formatStepCounter()
        binding.stepProgress.setProgressCompat(flow.progressPercent, CairnMotion.areAnimatorsEnabled(this))
        binding.btnSkipAll.isVisible = !flow.isLastStep
        binding.btnBack.isVisible = flow.canGoBack

        val step = flow.currentStep
        val showSecondary = step == OnboardingStep.PERMISSIONS && !hasAudioPermission()
        binding.btnSecondaryStep.isVisible = showSecondary

        val primaryLabelRes = when (step) {
            OnboardingStep.WELCOME -> R.string.welcome_start_setup
            OnboardingStep.PERMISSIONS -> {
                if (!hasAudioPermission()) {
                    R.string.welcome_perm_grant_essential
                } else {
                    R.string.welcome_step_next
                }
            }

            OnboardingStep.DATA_IMPORT -> {
                if (hasAppliedImport) R.string.welcome_step_next else R.string.welcome_import_skip_next
            }

            OnboardingStep.LIBRARY_FILTER -> R.string.welcome_step_next
            OnboardingStep.QUICK_PREFERENCES -> when {
                isReplayMode -> R.string.welcome_finish_replay
                hasAudioPermission() -> R.string.welcome_finish_and_scan
                else -> R.string.welcome_finish_enter
            }
        }
        val label = getString(primaryLabelRes)
        binding.btnPrimaryStep.text = label
        binding.btnPrimaryStep.contentDescription = label

        styleChrome()
    }

    override fun showOnboardingFeedback(message: CharSequence, longDuration: Boolean) {
        if (isFinishing || isDestroyed) return
        CairnFeedback.show(this, message, longDuration = longDuration)
    }

    private fun transitionToStep(target: OnboardingStep, forward: Boolean) {
        val currentFragment = supportFragmentManager.findFragmentById(R.id.stepContainer)
        val nextFragment = createFragmentFor(target)
        if (CairnMotion.areAnimatorsEnabled(this)) {
            currentFragment?.exitTransition = createStepAxisTransition(forward) { currentFragment.view }
            nextFragment.enterTransition = createStepAxisTransition(forward) { nextFragment.view }
        } else {
            currentFragment?.exitTransition = null
            nextFragment.enterTransition = null
        }

        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.stepContainer, nextFragment, target.id)
            .commit()

        refreshChrome()
    }

    private fun createStepAxisTransition(
        forward: Boolean,
        targetViewProvider: () -> View?
    ): MaterialSharedAxis =
        MaterialSharedAxis(MaterialSharedAxis.X, forward).apply {
            duration = STEP_TRANSITION_MS
            addListener(object : TransitionListenerAdapter() {
                private var layeredView: View? = null

                override fun onTransitionStart(transition: Transition) {
                    val view = targetViewProvider() ?: return
                    if (view.isAttachedToWindow && view.layerType == View.LAYER_TYPE_NONE) {
                        view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        layeredView = view
                    }
                }

                override fun onTransitionEnd(transition: Transition) = clearLayer()

                override fun onTransitionCancel(transition: Transition) = clearLayer()

                private fun clearLayer() {
                    layeredView?.let { v ->
                        if (v.layerType == View.LAYER_TYPE_HARDWARE) {
                            v.setLayerType(View.LAYER_TYPE_NONE, null)
                        }
                    }
                    layeredView = null
                }
            })
        }

    private fun createFragmentFor(step: OnboardingStep): Fragment = when (step) {
        OnboardingStep.WELCOME -> WelcomeHeroFragment()
        OnboardingStep.PERMISSIONS -> WelcomePermissionsFragment()
        OnboardingStep.DATA_IMPORT -> WelcomeImportFragment()
        OnboardingStep.LIBRARY_FILTER -> WelcomeLibraryFilterFragment()
        OnboardingStep.QUICK_PREFERENCES -> WelcomePreferencesFragment()
    }

    private fun refreshCurrentStepAndChrome() {
        when (val current = supportFragmentManager.findFragmentById(R.id.stepContainer)) {
            is WelcomePermissionsFragment -> current.refreshPermissionStates()
            is WelcomeImportFragment -> current.refreshImportState()
        }
        refreshChrome()
    }

    private fun styleChrome() {
        val primary = CairnTheme.color(this, R.color.cairn_primary)
        val divider = CairnTheme.color(this, R.color.cairn_divider)
        val textSecondary = CairnTheme.color(this, R.color.cairn_text_secondary)
        val ripple = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x24))

        binding.tvStepIndicator.setTextColor(textSecondary)
        binding.stepProgress.setIndicatorColor(primary)
        binding.stepProgress.trackColor = divider
        binding.bottomBarDivider.setBackgroundColor(divider)

        listOf(binding.btnSkipAll, binding.btnBack, binding.btnSecondaryStep).forEach { btn ->
            btn.setTextColor(textSecondary)
            btn.rippleColor = ripple
        }
        CairnThemeControls.applyContainedButtonStyle(binding.btnPrimaryStep, this)
    }

    private fun importBackupFromUri(uri: Uri) {
        if (isReadingBackup) return
        isReadingBackup = true
        lifecycleScope.launch {
            val readResult = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = contentResolver.openInputStream(uri)?.use { input ->
                            val data = input.readBytes()
                            if (data.size > MAX_CONFIG_BACKUP_BYTES) {
                                throw IllegalArgumentException("备份文件过大")
                            }
                            data
                        } ?: error("无法读取所选文件")
                        CairnConfigBackupManager.decodeBackupBytes(bytes).getOrThrow()
                    }
                }
            } finally {
                isReadingBackup = false
            }
            if (isFinishing || isDestroyed) return@launch

            readResult.onSuccess { bundle ->
                val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
                val previews = CairnConfigBackupManager.inspectBundle(bundle, onlineEnabled)
                val importableCount = previews.count { it.hasData && it.availableInCurrentEdition }
                if (importableCount == 0) {
                    val skippedOnlineOnly = previews.any { it.hasData && !it.availableInCurrentEdition }
                    showOnboardingFeedback(
                        if (skippedOnlineOnly) "本地版不支持导入在线配置" else "无可导入项",
                        longDuration = true
                    )
                    return@onSuccess
                }
                BackupSelectionDialog.showImport(
                    context = this@WelcomeActivity,
                    bundle = bundle,
                    onlineEnabled = onlineEnabled
                ) { selectedSections ->
                    applySelectedImport(bundle, selectedSections, previews)
                }
            }.onFailure { err ->
                showOnboardingFeedback(
                    getString(R.string.settings_config_import_failed, err.message ?: "文件无效"),
                    longDuration = true
                )
            }
        }
    }

    private fun applySelectedImport(
        bundle: ConfigBackupBundle,
        selectedSections: Set<BackupSection>,
        previews: List<BackupSectionPreview>
    ) {
        // Record provisional summary before applyBundle in case night mode change triggers recreation.
        val provisionalLabels = previews
            .filter { it.section in selectedSections && it.hasData && it.availableInCurrentEdition }
            .map { it.title }
        if (provisionalLabels.isNotEmpty()) {
            hasAppliedImport = true
            importedSummary = "已导入：${provisionalLabels.joinToString("、")}"
        }
        if (BackupSection.SCAN_RULES in selectedSections) {
            scanRulesDirty = true
        }

        lifecycleScope.launch {
            val applied = withContext(NonCancellable) {
                CairnConfigBackupManager.applyBundle(
                    context = applicationContext,
                    locator = locator,
                    bundle = bundle,
                    selectedSections = selectedSections
                )
            }
            val message = buildString {
                if (applied.appliedSections.isEmpty()) {
                    append("无可导入项")
                } else {
                    append("已导入：").append(applied.appliedSections.joinToString("、"))
                }
                if (applied.skippedOnlineSection) {
                    append("（已跳过在线配置）")
                }
            }
            if (applied.appliedSections.isNotEmpty()) {
                hasAppliedImport = true
                importedSummary = message
            }
            if (!isFinishing && !isDestroyed) {
                refreshCurrentStepAndChrome()
                showOnboardingFeedback(message, longDuration = true)
            }
        }
    }

    private fun finishWithResult(completed: Boolean) {
        val shouldScan = hasAudioPermission()
        if (isReplayMode && scanRulesDirty && shouldScan) {
            scanRulesDirty = false
            val repo = locator.repository
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { repo.scanLocalLibrary() }
            }
        }
        val data = Intent()
            .putExtra(RESULT_EXTRA_SHOULD_SCAN, shouldScan)
            .putExtra(RESULT_EXTRA_IMPORTED, hasAppliedImport)
            .putExtra(RESULT_EXTRA_SCAN_RULES_DIRTY, scanRulesDirty)
        setResult(if (completed) RESULT_OK else RESULT_CANCELED, data)
        finish()
    }

    override fun finish() {
        super.finish()
        if (isReplayMode) {
            CairnMotion.finishSlidePage(this)
        }
    }

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        if (::binding.isInitialized) {
            TransitionManager.endTransitions(binding.stepContainer)
            for (i in 0 until binding.stepContainer.childCount) {
                val child = binding.stepContainer.getChildAt(i)
                if (child.layerType == View.LAYER_TYPE_HARDWARE) {
                    child.setLayerType(View.LAYER_TYPE_NONE, null)
                }
            }
        }
        super.onDestroy()
    }

    private fun requiredAudioPermission(): String =
        OnboardingPermissionCatalog.requiredAudioPermissionName(Build.VERSION.SDK_INT)

    companion object {
        const val EXTRA_REPLAY_MODE = "extra_replay_mode"
        const val RESULT_EXTRA_SHOULD_SCAN = "result_extra_should_scan"
        const val RESULT_EXTRA_IMPORTED = "result_extra_imported"
        const val RESULT_EXTRA_SCAN_RULES_DIRTY = "result_extra_scan_rules_dirty"

        private const val STATE_STEP_ID = "state_step_id"
        private const val STATE_IMPORTED_SUMMARY = "state_imported_summary"
        private const val STATE_HAS_IMPORTED = "state_has_imported"
        private const val STATE_PROMPTED_AUDIO = "state_prompted_audio"
        private const val STATE_SCAN_RULES_DIRTY = "state_scan_rules_dirty"
        private const val STEP_TRANSITION_MS = 300L
        private const val MAX_CONFIG_BACKUP_BYTES = 12 * 1024 * 1024

        fun createIntent(context: Context, replayMode: Boolean = false): Intent =
            Intent(context, WelcomeActivity::class.java)
                .putExtra(EXTRA_REPLAY_MODE, replayMode)
    }
}
