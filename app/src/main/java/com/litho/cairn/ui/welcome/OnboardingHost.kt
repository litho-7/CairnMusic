package com.litho.cairn.ui.welcome

import com.litho.cairn.core.CairnServiceLocator

/**
 * Contract exposed by [com.litho.cairn.ui.home.WelcomeActivity] to step fragments so each
 * onboarding page stays focused on its own presentation and user interaction.
 */
interface OnboardingHost {
    val locator: CairnServiceLocator
    val isReplayMode: Boolean
    val importedSummary: String?
    val hasAppliedImport: Boolean
    val hasPromptedAudioPermission: Boolean

    fun hasAudioPermission(): Boolean
    fun hasNotificationPermission(): Boolean
    fun shouldOfferAudioAppSettings(): Boolean
    fun requestEssentialRuntimePermissions()
    fun requestAudioPermissionOnly()
    fun requestNotificationPermissionOnly()
    fun openAppDetailsSettings()
    fun openAllFilesAccessSettings()
    fun launchLyricFolderPicker()
    fun launchBackupImportPicker()
    fun markScanRulesModified()
    fun advanceStep()
    fun goBackStep()
    fun skipOnboarding()
    fun completeOnboarding()
    fun refreshChrome()
    fun showOnboardingFeedback(message: CharSequence, longDuration: Boolean = false)
}
