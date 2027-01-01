package com.litho.cairn.ui.welcome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingFlowTest {

    @Test
    fun defaultFlowFollowsRequestedSequenceAndProgress() {
        val flow = OnboardingFlowController()

        assertEquals(
            listOf(
                OnboardingStep.WELCOME,
                OnboardingStep.PERMISSIONS,
                OnboardingStep.DATA_IMPORT,
                OnboardingStep.LIBRARY_FILTER,
                OnboardingStep.QUICK_PREFERENCES
            ),
            flow.steps
        )
        assertEquals(OnboardingStep.WELCOME, flow.currentStep)
        assertTrue(flow.isFirstStep)
        assertFalse(flow.canGoBack)
        assertFalse(flow.isLastStep)
        assertEquals(20, flow.progressPercent)
        assertEquals("01 / 05", flow.formatStepCounter())

        assertEquals(OnboardingStep.PERMISSIONS, flow.moveNext())
        assertEquals(40, flow.progressPercent)
        assertTrue(flow.canGoBack)
        assertEquals("02 / 05", flow.formatStepCounter())

        assertEquals(OnboardingStep.DATA_IMPORT, flow.moveNext())
        assertEquals(OnboardingStep.LIBRARY_FILTER, flow.moveNext())
        assertEquals(OnboardingStep.QUICK_PREFERENCES, flow.moveNext())
        assertTrue(flow.isLastStep)
        assertEquals(100, flow.progressPercent)
        assertNull(flow.moveNext())

        assertEquals(OnboardingStep.LIBRARY_FILTER, flow.movePrevious())
        assertEquals(80, flow.progressPercent)
    }

    @Test
    fun jumpToRestoresSavedStepAndRejectsUnknownId() {
        val flow = OnboardingFlowController()

        assertTrue(flow.jumpTo(OnboardingStep.LIBRARY_FILTER.id))
        assertEquals(OnboardingStep.LIBRARY_FILTER, flow.currentStep)
        assertEquals("04", flow.formatStepNumber())

        assertFalse(flow.jumpTo("nonexistent_step"))
        assertEquals(OnboardingStep.LIBRARY_FILTER, flow.currentStep)
    }

    @Test
    fun permissionCatalogAdaptsToApiLevelAndEdition() {
        // Android 10 (API 29): only legacy storage permission is needed
        val api29Specs = OnboardingPermissionCatalog.buildPermissionSpecs(sdkInt = 29, isFullEdition = true)
        assertEquals(listOf(OnboardingPermissionKind.AUDIO), api29Specs.map { it.kind })
        assertEquals(
            OnboardingPermissionCatalog.PERM_READ_EXTERNAL_STORAGE,
            OnboardingPermissionCatalog.requiredAudioPermissionName(29)
        )

        // Android 11 (API 30): adds optional lyric sidecar permission differentiated by flavor
        val api30Full = OnboardingPermissionCatalog.buildPermissionSpecs(sdkInt = 30, isFullEdition = true)
        assertEquals(
            listOf(OnboardingPermissionKind.AUDIO, OnboardingPermissionKind.LYRIC_FILES),
            api30Full.map { it.kind }
        )
        assertTrue(api30Full.last().usesAllFilesAccess)

        val api30Store = OnboardingPermissionCatalog.buildPermissionSpecs(sdkInt = 30, isFullEdition = false)
        assertFalse(api30Store.last().usesAllFilesAccess)

        // Android 13+ (API 33): includes READ_MEDIA_AUDIO, POST_NOTIFICATIONS, and lyric files
        val api33Full = OnboardingPermissionCatalog.buildPermissionSpecs(sdkInt = 33, isFullEdition = true)
        assertEquals(
            listOf(
                OnboardingPermissionKind.AUDIO,
                OnboardingPermissionKind.NOTIFICATIONS,
                OnboardingPermissionKind.LYRIC_FILES
            ),
            api33Full.map { it.kind }
        )
        assertEquals(
            OnboardingPermissionCatalog.PERM_READ_MEDIA_AUDIO,
            OnboardingPermissionCatalog.requiredAudioPermissionName(33)
        )
    }

    @Test
    fun runtimePermissionsToRequestOnlyIncludesUngrantedPermissions() {
        assertEquals(
            listOf(
                OnboardingPermissionCatalog.PERM_READ_MEDIA_AUDIO,
                OnboardingPermissionCatalog.PERM_POST_NOTIFICATIONS
            ),
            OnboardingPermissionCatalog.runtimePermissionsToRequest(
                sdkInt = 34,
                audioGranted = false,
                notificationsGranted = false
            )
        )
        assertEquals(
            listOf(OnboardingPermissionCatalog.PERM_POST_NOTIFICATIONS),
            OnboardingPermissionCatalog.runtimePermissionsToRequest(
                sdkInt = 34,
                audioGranted = true,
                notificationsGranted = false
            )
        )
        assertEquals(
            listOf(OnboardingPermissionCatalog.PERM_READ_EXTERNAL_STORAGE),
            OnboardingPermissionCatalog.runtimePermissionsToRequest(
                sdkInt = 32,
                audioGranted = false,
                notificationsGranted = false
            )
        )
        assertTrue(
            OnboardingPermissionCatalog.runtimePermissionsToRequest(
                sdkInt = 34,
                audioGranted = true,
                notificationsGranted = true
            ).isEmpty()
        )
    }

    @Test
    fun quickPreferencesRegistryHasUniqueIdsAndNonEmptyGroups() {
        val options = OnboardingQuickPreferences.SWITCH_OPTIONS
        val uniqueIds = options.map { it.id }.toSet()
        assertEquals(options.size, uniqueIds.size)
        assertTrue(OnboardingQuickPreferences.optionsFor(QuickPreferenceGroup.APPEARANCE).isNotEmpty())
        assertTrue(OnboardingQuickPreferences.optionsFor(QuickPreferenceGroup.EXPERIENCE).isNotEmpty())
        assertEquals(
            listOf(0, 10, 30, 60),
            OnboardingFilterPresets.DURATION_PRESETS.map { it.seconds }
        )
    }
}
