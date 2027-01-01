package com.litho.cairn.ui.welcome

import java.util.Locale

/**
 * Ordered onboarding destinations. New quick-setup steps can be inserted into
 * [OnboardingFlowController.defaultSteps] without rewriting host navigation logic.
 */
enum class OnboardingStep(val id: String) {
    WELCOME("welcome"),
    PERMISSIONS("permissions"),
    DATA_IMPORT("data_import"),
    LIBRARY_FILTER("library_filter"),
    QUICK_PREFERENCES("quick_preferences");

    companion object {
        fun fromId(id: String?): OnboardingStep? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Pure state machine managing step order, linear progress, and back/forward transitions.
 */
class OnboardingFlowController(
    val steps: List<OnboardingStep> = defaultSteps(),
    initialIndex: Int = 0
) {
    init {
        require(steps.isNotEmpty()) { "Onboarding flow must contain at least one step" }
    }

    var currentIndex: Int = initialIndex.coerceIn(0, steps.lastIndex)
        private set

    val currentStep: OnboardingStep
        get() = steps[currentIndex]

    val stepCount: Int
        get() = steps.size

    val isFirstStep: Boolean
        get() = currentIndex == 0

    val isLastStep: Boolean
        get() = currentIndex == steps.lastIndex

    val canGoBack: Boolean
        get() = currentIndex > 0

    val progressPercent: Int
        get() = (((currentIndex + 1) * 100f) / steps.size).toInt().coerceIn(1, 100)

    fun formatStepCounter(): String =
        String.format(Locale.US, "%02d / %02d", currentIndex + 1, steps.size)

    fun formatStepNumber(step: OnboardingStep = currentStep): String {
        val index = steps.indexOf(step).coerceAtLeast(0)
        return String.format(Locale.US, "%02d", index + 1)
    }

    fun moveNext(): OnboardingStep? {
        if (isLastStep) return null
        currentIndex++
        return currentStep
    }

    fun movePrevious(): OnboardingStep? {
        if (isFirstStep) return null
        currentIndex--
        return currentStep
    }

    fun jumpTo(stepId: String?): Boolean {
        val idx = steps.indexOfFirst { it.id == stepId }
        if (idx < 0) return false
        currentIndex = idx
        return true
    }

    companion object {
        fun defaultSteps(): List<OnboardingStep> = listOf(
            OnboardingStep.WELCOME,
            OnboardingStep.PERMISSIONS,
            OnboardingStep.DATA_IMPORT,
            OnboardingStep.LIBRARY_FILTER,
            OnboardingStep.QUICK_PREFERENCES
        )
    }
}

enum class PermissionRequirement {
    REQUIRED,
    RECOMMENDED,
    OPTIONAL
}

enum class OnboardingPermissionKind {
    AUDIO,
    NOTIFICATIONS,
    LYRIC_FILES
}

data class OnboardingPermissionSpec(
    val kind: OnboardingPermissionKind,
    val requirement: PermissionRequirement,
    val usesAllFilesAccess: Boolean = false
)

/**
 * Pure API-level and flavor-aware permission specification builder for onboarding.
 */
object OnboardingPermissionCatalog {
    const val API_ANDROID_11 = 30
    const val API_ANDROID_13 = 33
    const val PERM_READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
    const val PERM_READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    const val PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

    fun requiredAudioPermissionName(sdkInt: Int): String =
        if (sdkInt >= API_ANDROID_13) PERM_READ_MEDIA_AUDIO else PERM_READ_EXTERNAL_STORAGE

    fun buildPermissionSpecs(sdkInt: Int, isFullEdition: Boolean): List<OnboardingPermissionSpec> = buildList {
        add(
            OnboardingPermissionSpec(
                kind = OnboardingPermissionKind.AUDIO,
                requirement = PermissionRequirement.REQUIRED
            )
        )
        if (sdkInt >= API_ANDROID_13) {
            add(
                OnboardingPermissionSpec(
                    kind = OnboardingPermissionKind.NOTIFICATIONS,
                    requirement = PermissionRequirement.RECOMMENDED
                )
            )
        }
        if (sdkInt >= API_ANDROID_11) {
            add(
                OnboardingPermissionSpec(
                    kind = OnboardingPermissionKind.LYRIC_FILES,
                    requirement = PermissionRequirement.OPTIONAL,
                    usesAllFilesAccess = isFullEdition
                )
            )
        }
    }

    /**
     * Returns the runtime permissions that should be requested in one batch when the user
     * taps the primary authorization CTA on the permissions step.
     */
    fun runtimePermissionsToRequest(
        sdkInt: Int,
        audioGranted: Boolean,
        notificationsGranted: Boolean
    ): List<String> = buildList {
        if (!audioGranted) {
            add(requiredAudioPermissionName(sdkInt))
        }
        if (sdkInt >= API_ANDROID_13 && !notificationsGranted) {
            add(PERM_POST_NOTIFICATIONS)
        }
    }
}

data class DurationFilterPreset(
    val seconds: Int,
    val label: String
)

object OnboardingFilterPresets {
    val DURATION_PRESETS: List<DurationFilterPreset> = listOf(
        DurationFilterPreset(0, "不限"),
        DurationFilterPreset(10, "10 秒"),
        DurationFilterPreset(30, "30 秒"),
        DurationFilterPreset(60, "60 秒")
    )
}

enum class QuickPreferenceGroup(val id: String) {
    APPEARANCE("appearance"),
    EXPERIENCE("experience")
}
