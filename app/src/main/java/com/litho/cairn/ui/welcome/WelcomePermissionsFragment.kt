package com.litho.cairn.ui.welcome

import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.databinding.FragmentWelcomePermissionsBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnThemeControls

/**
 * Step 2: Permission authorization page covering required audio read access,
 * recommended notification permission (Android 13+), and optional external lyrics access.
 */
class WelcomePermissionsFragment : Fragment() {

    private var _binding: FragmentWelcomePermissionsBinding? = null
    private val binding get() = _binding!!

    private val host: OnboardingHost?
        get() = activity as? OnboardingHost

    private var lastStateSignature: String? = null

    private val themeListener = CairnTheme.Listener {
        if (_binding != null) {
            lastStateSignature = null
            renderPermissionCards()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWelcomePermissionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        CairnTypography.markRole(binding.tvPermTitle, CairnTypography.Role.SERIF_DISPLAY)
        ViewCompat.setAccessibilityHeading(binding.tvPermTitle, true)

        CairnTheme.addListener(themeListener)
        renderPermissionCards()
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            val sig = computeStateSignature()
            if (sig != lastStateSignature) {
                renderPermissionCards()
            }
        }
    }

    fun refreshPermissionStates() {
        if (_binding != null) {
            val sig = computeStateSignature()
            if (sig != lastStateSignature) {
                renderPermissionCards()
            }
        }
    }

    private fun computeStateSignature(): String? {
        val onboardingHost = host ?: return null
        val storage = onboardingHost.locator.localLyricStorage
        return "${onboardingHost.hasAudioPermission()}|" +
            "${onboardingHost.shouldOfferAudioAppSettings()}|" +
            "${onboardingHost.hasNotificationPermission()}|" +
            "${storage.hasAllFilesAccess()}|" +
            "${storage.getAuthorizedTreeUris().size}"
    }

    private fun renderPermissionCards() {
        val ctx = context ?: return
        val onboardingHost = host ?: return
        lastStateSignature = computeStateSignature()

        val container = binding.permissionCardsContainer
        container.removeAllViews()

        val primaryColor = CairnTheme.color(ctx, R.color.cairn_primary)
        val primaryCsl = CairnTheme.colorStateList(ctx, R.color.cairn_primary)
        val secondaryAccent = CairnTheme.color(ctx, R.color.cairn_secondary_text)
        val secondaryAccentCsl = CairnTheme.colorStateList(ctx, R.color.cairn_secondary_text)
        val textPrimary = CairnTheme.color(ctx, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(ctx, R.color.cairn_text_secondary)
        val rippleCsl = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primaryColor, 0x24))

        binding.tvPermTitle.setTextColor(textPrimary)

        val specs = OnboardingPermissionCatalog.buildPermissionSpecs(
            sdkInt = Build.VERSION.SDK_INT,
            isFullEdition = BuildConfig.IS_FULL
        )
        val inflater = LayoutInflater.from(ctx)

        for (spec in specs) {
            val card = inflater.inflate(R.layout.item_onboarding_permission_card, container, false)
            val iconView = card.findViewById<ImageView>(R.id.imgPermIcon)
            val titleView = card.findViewById<TextView>(R.id.tvPermItemTitle)
            val badgeView = card.findViewById<TextView>(R.id.tvPermBadge)
            val descView = card.findViewById<TextView>(R.id.tvPermItemDesc)
            val grantedRow = card.findViewById<View>(R.id.permGrantedRow)
            val grantedIcon = card.findViewById<ImageView>(R.id.imgPermGranted)
            val grantedText = card.findViewById<TextView>(R.id.tvPermGrantedStatus)
            val primaryBtn = card.findViewById<MaterialButton>(R.id.btnPermPrimaryAction)
            val secondaryBtn = card.findViewById<MaterialButton>(R.id.btnPermSecondaryAction)

            iconView.imageTintList = primaryCsl
            titleView.setTextColor(textPrimary)
            descView.setTextColor(textSecondary)
            grantedIcon.imageTintList = secondaryAccentCsl
            grantedText.setTextColor(secondaryAccent)

            badgeView.setText(
                when (spec.requirement) {
                    PermissionRequirement.REQUIRED -> R.string.welcome_perm_badge_required
                    PermissionRequirement.RECOMMENDED -> R.string.welcome_perm_badge_recommended
                    PermissionRequirement.OPTIONAL -> R.string.welcome_perm_badge_optional
                }
            )
            badgeView.setTextColor(
                if (spec.requirement == PermissionRequirement.REQUIRED) secondaryAccent else textSecondary
            )

            CairnThemeControls.applyOutlinedButtonStyle(primaryBtn, ctx)
            secondaryBtn.setTextColor(primaryColor)
            secondaryBtn.rippleColor = rippleCsl

            when (spec.kind) {
                OnboardingPermissionKind.AUDIO -> {
                    iconView.setImageResource(R.drawable.ic_library_music)
                    titleView.setText(R.string.welcome_perm_audio_title)
                    descView.setText(R.string.welcome_perm_audio_desc)

                    val granted = onboardingHost.hasAudioPermission()
                    grantedRow.isVisible = granted
                    grantedText.setText(R.string.welcome_perm_granted)
                    if (granted) {
                        primaryBtn.isVisible = false
                        secondaryBtn.isVisible = false
                    } else if (onboardingHost.shouldOfferAudioAppSettings()) {
                        secondaryBtn.isVisible = true
                        secondaryBtn.setText(R.string.welcome_perm_grant)
                        secondaryBtn.contentDescription = getString(R.string.welcome_perm_grant)
                        secondaryBtn.setOnClickListener { onboardingHost.requestAudioPermissionOnly() }

                        primaryBtn.isVisible = true
                        primaryBtn.setText(R.string.welcome_perm_open_settings)
                        primaryBtn.contentDescription = getString(R.string.welcome_perm_open_settings)
                        primaryBtn.setOnClickListener { onboardingHost.openAppDetailsSettings() }
                    } else {
                        secondaryBtn.isVisible = false
                        primaryBtn.isVisible = true
                        primaryBtn.setText(R.string.welcome_perm_grant)
                        primaryBtn.contentDescription = getString(R.string.welcome_perm_grant)
                        primaryBtn.setOnClickListener { onboardingHost.requestAudioPermissionOnly() }
                    }
                }

                OnboardingPermissionKind.NOTIFICATIONS -> {
                    iconView.setImageResource(R.drawable.ic_notifications)
                    titleView.setText(R.string.welcome_perm_notif_title)
                    descView.setText(R.string.welcome_perm_notif_desc)

                    val granted = onboardingHost.hasNotificationPermission()
                    grantedRow.isVisible = granted
                    grantedText.setText(R.string.welcome_perm_granted)
                    secondaryBtn.isVisible = false
                    primaryBtn.isVisible = !granted
                    if (!granted) {
                        primaryBtn.setText(R.string.welcome_perm_grant)
                        primaryBtn.contentDescription = getString(R.string.welcome_perm_grant)
                        primaryBtn.setOnClickListener { onboardingHost.requestNotificationPermissionOnly() }
                    }
                }

                OnboardingPermissionKind.LYRIC_FILES -> {
                    iconView.setImageResource(R.drawable.ic_folder)
                    val lyricStorage = onboardingHost.locator.localLyricStorage
                    val hasAllFiles = lyricStorage.hasAllFilesAccess()
                    val authorizedDirs = lyricStorage.getAuthorizedTreeUris()

                    if (spec.usesAllFilesAccess) {
                        titleView.setText(R.string.welcome_perm_lyrics_full_title)
                        descView.setText(R.string.welcome_perm_lyrics_full_desc)
                        when {
                            hasAllFiles -> {
                                grantedRow.isVisible = true
                                grantedText.setText(R.string.welcome_perm_lyrics_granted_all)
                                secondaryBtn.isVisible = false
                                primaryBtn.isVisible = false
                            }

                            authorizedDirs.isNotEmpty() -> {
                                grantedRow.isVisible = true
                                grantedText.text = getString(
                                    R.string.welcome_perm_lyrics_granted_dirs,
                                    authorizedDirs.size
                                )
                                secondaryBtn.isVisible = false
                                primaryBtn.isVisible = true
                                primaryBtn.setText(R.string.welcome_perm_lyrics_all_files)
                                primaryBtn.contentDescription = getString(R.string.welcome_perm_lyrics_all_files)
                                primaryBtn.setOnClickListener { onboardingHost.openAllFilesAccessSettings() }
                            }

                            else -> {
                                grantedRow.isVisible = false
                                secondaryBtn.isVisible = true
                                secondaryBtn.setText(R.string.welcome_perm_lyrics_pick_dir)
                                secondaryBtn.contentDescription = getString(R.string.welcome_perm_lyrics_pick_dir)
                                secondaryBtn.setOnClickListener { onboardingHost.launchLyricFolderPicker() }

                                primaryBtn.isVisible = true
                                primaryBtn.setText(R.string.welcome_perm_lyrics_all_files)
                                primaryBtn.contentDescription = getString(R.string.welcome_perm_lyrics_all_files)
                                primaryBtn.setOnClickListener { onboardingHost.openAllFilesAccessSettings() }
                            }
                        }
                    } else {
                        titleView.setText(R.string.welcome_perm_lyrics_store_title)
                        descView.setText(R.string.welcome_perm_lyrics_store_desc)
                        secondaryBtn.isVisible = false
                        grantedRow.isVisible = authorizedDirs.isNotEmpty()
                        if (authorizedDirs.isNotEmpty()) {
                            grantedText.text = getString(
                                R.string.welcome_perm_lyrics_granted_dirs,
                                authorizedDirs.size
                            )
                        }
                        primaryBtn.isVisible = true
                        primaryBtn.setText(R.string.welcome_perm_lyrics_pick_dir)
                        primaryBtn.contentDescription = getString(R.string.welcome_perm_lyrics_pick_dir)
                        primaryBtn.setOnClickListener { onboardingHost.launchLyricFolderPicker() }
                    }
                }
            }

            CairnTypography.applyToHierarchy(card)
            container.addView(card)
        }
    }

    override fun onDestroyView() {
        CairnTheme.removeListener(themeListener)
        lastStateSignature = null
        _binding = null
        super.onDestroyView()
    }
}
