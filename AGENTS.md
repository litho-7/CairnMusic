# Cairn Agent Guide (`AGENTS.md`)

This document outlines the architecture, conventions, and verification commands for AI agents working in the CairnMusic repository.

## 1. Strict UI & MD2 Discipline (Read Carefully)
- **Mandatory Pre-Read**: Before creating or modifying **any** XML layout, drawable, theme, color, UI component, or animation, you **MUST** read and follow [docs/MD2_UI_GUIDELINES.md](docs/MD2_UI_GUIDELINES.md).
- **Strictly follow Material Design 2 (MD2, https://m2.material.io/) specifications**:
  - **Hierarchy via Shadows (`elevation`) & Dark Theme Elevation Overlays**: MD2 distinguishes surface hierarchy using elevation shadows (`AppBarLayout` `4dp`, `TabLayout` `2dp`, elevated cards/contained buttons `2dp`, `miniPlayerCard`/`FAB`/`Snackbar` `6dp`, `BottomNavigationView`/`PopupMenu` `8dp`, `BottomSheet` `16dp`, `Dialog` `24dp`). Do **not** flatten elevated surfaces arbitrarily, and **never** overwrite `AppBarLayout`, `BottomNavigationView`, `TabLayout`, or `BottomSheet` root backgrounds with raw `android:background="@color/cairn_surface"` (which destroys `MaterialShapeDrawable` dark-mode elevation overlays); use Material Surface styles (`Widget.MaterialComponents.AppBarLayout.Surface`) or `app:backgroundTint`. Never mix `cardElevation > 0dp` with `strokeWidth > 0dp` on the same `MaterialCardView`.
  - **No Unauthorized Out-of-Bounds / Non-MD2 UI**: Do not introduce MD3, iOS-style large titles, oversized magnetic tiles, or custom unrequested UI styles. Any UI design that goes beyond MD2 guidelines is allowed **only when the user explicitly permits it**.
  - **Touch Targets, Grid, Typography & Contrast**: Every interactive control must have a touch target of **at least `48dp × 48dp`** (never clamp `MaterialButton` height to `36dp`), non-decorative buttons must set `contentDescription`, spacing/radii must align to the **4dp/8dp grid** (`16dp` edge / `72dp` list text keylines), text must use MD2 `?attr/textAppearance*` scale (avoid `11/13/15/17sp`), and normal text contrast must meet **WCAG AA ≥ 4.5:1** in both Light and Dark themes.
  - **Standard MD2 Components**: Use `48dp` Tabs with `2dp` indicator matching active tab text color, `colorSecondary` FABs, `TextInputLayout` inside dialogs (`24dp` horizontal padding), `Widget.MaterialComponents.Chip.Choice`/`Filter` for checkable chips, `androidx.appcompat.widget.PopupMenu`, and MD2 `Slider` / `LinearProgressIndicator` / `CircularProgressIndicator`.
  - **Seamless System Bars**: **Every** Activity (including `PlayerActivity`) must call `enableSeamlessEdgeToEdge()` (`SystemBarStyle.auto(TRANSPARENT, TRANSPARENT)` + `isStatusBarContrastEnforced = false`), handle both top and bottom system bar insets, and keep `MaterialToolbar` background `@android:color/transparent` inside `AppBarLayout` so status bar and toolbar share the exact same elevation surface.
  - **Bounded Ripples & Selection States**: Never use unbounded `?attr/selectableItemBackgroundBorderless` on icon buttons, `TabLayout`, or `BottomNavigationView` items. Match ripple masks strictly to control bounds (`ripple_circle_bounded.xml`, `ripple_tab_bounded.xml`), ensure every clickable card/container has visible ripple feedback, and use `ColorStateList` (`selector_bottom_nav.xml`) for bottom navigation tinting.
- **Runtime Dynamic Theming (`CairnTheme`)**: Cairn recolors every window in place without recreating Activities (`ViewRetinter` + circular reveal). All new UI must stay compatible:
  - Never hardcode `#hex` colors in XML layouts or drawables; always reference `@color/cairn_*` tokens so `ViewRetinter` can remap them.
  - In Kotlin code, always resolve `cairn_*` tokens via `CairnTheme.color(ctx, R.color.cairn_*)` / `CairnTheme.colorStateList(...)` instead of raw `ContextCompat.getColor` / `getColorStateList`.
  - Always create dialogs with `CairnAlertDialogBuilder(ctx)` and bottom sheets with `BottomSheetDialog(ctx).cairnThemed()` so dialog windows attach to `CairnTheme`.
  - New non-player Activities must call `CairnTheme.markAmbientHost(rootView)` after `setContentView(...)` to receive the subtle top ambient wash when dynamic theming is active; popup surfaces should use `CairnTheme.elevatedSurfaceColor(ctx, elevationPx)` when non-brand palettes are active.
  - Custom-drawn Views using palette colors must implement `CairnThemeAware` (or register/unregister `CairnTheme.addListener` / `removeListener`), and fixed-color preview/swatch Views that must not be remapped should call `setTag(R.id.cairn_theme_skip, true)`.
- **Tag / Chip, Form Control & Dialog Theming Rules (Lessons Learned)**:
  - **High-Contrast Chips/Tags & Smooth Ripple Transitions**: Do not rely on default `Widget.MaterialComponents.Chip.Choice`/`Filter` state colors (which often render low-contrast gray fills or untinted icons/checkmarks). Always style selectable Chips via `CairnThemeControls.applyChoiceChipStyle(...)`: **unchecked = outlined (`1dp` `cairn_divider`, transparent fill)**, **checked = solid `cairn_primary` fill with `cairn_on_primary` text/icon**. When toggling preset/tag Chips, animate fill/stroke/text via `CairnThemeControls.animateTagChipStyle(...)` without replacing `rippleColor` so touch ripple feedback plays smoothly alongside the color transition.
  - **No Flat Outlined AI-Template Cards**: Summary and status cards on secondary pages must use authentic **MD2 elevated cards** (`app:cardElevation="2dp"`, `app:strokeWidth="0dp"`, **do not** override `cardBackgroundColor` with a flat color so dark-theme `MaterialShapeDrawable` elevation overlays render properly). Avoid generic filler headings/subtitles (e.g., `"诊断状态"`, redundant preset captions) and show concise metrics directly.
  - **Dynamic Controls Must Explicitly Bind `CairnTheme` & Never Bare-Construct `TextInputLayout`**: Every `TextInputLayout` (box stroke, hint, helper, error, cursor), `Slider` (active/inactive track, thumb, halo), `MaterialButton` (`OutlinedButton`/`ContainedButton` stroke, text, icon tint, ripple), dynamically inflated list row icon, and `Chip` must be styled with `CairnThemeControls` / `CairnTheme.colorStateList(...)` and refreshed inside a `CairnTheme.Listener`. `ViewRetinter` alone is not a substitute for styling dynamically created widgets. **NEVER** instantiate `TextInputLayout(context)` in Kotlin without an outlined style — doing so strips `Widget.MaterialComponents.TextInputLayout.OutlinedBox` theme attributes and renders broken/mismatched boxes in dialogs. Always inflate a dedicated XML layout using `style="@style/Widget.MaterialComponents.TextInputLayout.OutlinedBox"` (or pass `com.google.android.material.R.attr.textInputOutlinedStyle`) and call `CairnThemeControls.applyTextInputStyle(...)` inside `onShow` as well.
  - **Dark mode in dialog and sheet inputs**. Follow `PluginManagerActivity.showAddRepoDialog` (添加音乐源汇总仓库). Apply `CairnThemeControls.applyTextInputStyle(inputLayout, editText, hostContext)` during setup and again in the existing `setOnShowListener` after Material installs its children. Keep validation in the same listener. Use the actual `TextInputLayout` returned by `TrackActionsHelper.createOutlinedInputView` or ViewBinding. Material inserts an internal frame around the editor, so casting `editText.parent` can silently disable validation. The shared helper owns the field's colors, skips generic retinting, and registers a theme listener only while attached. Check 挂接本地歌曲 and 导入平台歌单 in light and dark mode, including switching the palette while open. Inspect idle and focused outlines, typed text, hint, placeholder, helper, error, cursor and clear icon.
  - **Prevent `ViewRetinter.chip()` Overwriting Custom-Styled Chips**: Any `Chip` explicitly styled via `CairnThemeControls.applyTagChipStyle(...)` or `applyChoiceChipStyle(...)` is tagged with `R.id.cairn_theme_skip` so `ViewRetinter.chip()` does not overwrite untouched chips with default filled gray backgrounds on dynamic theme sync.
  - **Dialog & BottomSheet Surface**: `CairnBottomSheetDialog` and `CairnAlertDialogBuilder` must keep their root `MaterialShapeDrawable` fill synchronized to `CairnTheme.elevatedSurfaceColor(ctx, elevationPx)` so dialog/sheet backgrounds match the active dynamic theme in both light and dark modes.
  - **Form Layout & Multi-Value Input UX**: Never place an `OutlinedButton`/`MaterialButton` side-by-side with a `TextInputLayout` (causes mismatched heights and cramped width); place action buttons (`应用`/`保存`) on their **own row aligned to the end** (`layout_gravity="end"`). For multi-value text inputs (e.g., excluded keywords), always show a clear `helperText` specifying allowed delimiters (e.g., `,` / `，` / newline), and use preset chips below the input as one-tap append/remove toggles rather than separate hidden state lists.

## 2. Core Principles
- **Fast Cold Start**: Keep `CairnApplication.onCreate()` minimal (only lightweight theme preference application). All services in `CairnServiceLocator` must remain strictly lazy (`by lazy`).
- **Low Background Memory (< 50MB)**: Trim bitmap caches and release idle QuickJS runtimes in `onUiBackgrounded()`. Avoid heavy reflection or bloated runtime frameworks.
- **Physical Flavor Isolation (`store` vs `full`)**:
  - `store`: Zero networking libraries, zero JS engine, and zero `INTERNET` permission in manifest.
  - `full`: Includes QuickJS + OkHttp via `"fullImplementation"` and `app/src/full/`.
  - **UI Parity**: Both flavors display the application name as **Cairn**. `full` is the default flavor (`com.litho.cairn`), while `store` adds the `.store` `applicationId` suffix (`com.litho.cairn.store`, `versionNameSuffix = "-store"`). They also differ in optional plugin-backed UI sections (charts, source footer, plugin settings) that appear only when `FlavorCapabilities.isOnlineEnabled` is true and plugins are active.

## 3. Navigation & Screen Structure
- **Stack**: Kotlin + XML Views + ViewBinding + Material Components (`Theme.MaterialComponents.DayNight.NoActionBar`). Do not introduce Compose unless explicitly requested.
- **Bottom Navigation (3 Tabs)**:
  - `nav_home` (`HomeFragment`): Daily music edition with a greeting and issue number, featured track actions, personalized picks, optional listening history, album and chart sections, and a footer for local shuffle and enabled sources.
  - `nav_library` (`LibraryFragment`): 4-tab local library (Songs, Albums, Artists, Folders).
  - `nav_me` (`MeFragment`): Vertical playlists list (favorites pinned at top, custom playlists below, persisted scroll position) + Settings entry card at the bottom (anchored to viewport bottom when content fits, or following after playlists when scrollable) leading to `SettingsActivity` (standard MD2 full-bleed grouped settings list).
- **Toolbar & Search**:
  - Toolbar title displays **Cairn** on Home, **曲库** on Library, and **我的** on Me (no subtitle).
  - Toolbar actions adapt per tab (Sleep Timer on Home, Sort & Scan on Library, Create Playlist on Me) while keeping `action_search` pinned on the right, launching `SearchActivity`.

## 4. Key Directories
- `app/src/main/java/com/litho/cairn/core/` — `CairnServiceLocator`
- `app/src/main/java/com/litho/cairn/data/` — SQLite WAL DB (`CairnDatabaseHelper`), `LocalMediaScanner`, `MusicRepository`, models
- `app/src/main/java/com/litho/cairn/flavor/` — `FlavorCapabilities` & `OnlineSourceEngine` interfaces
- `app/src/main/java/com/litho/cairn/theme/` — Runtime dynamic theme engine (`CairnTheme`, `CairnPalette`, `PaletteGenerator`, `CairnColorMath`, `ViewRetinter`, `CairnDialogs`)
- `app/src/main/java/com/litho/cairn/ui/` — `home/`, `library/`, `me/`, `playlists/`, `search/`, `settings/`, `player/`, `common/`
- `app/src/full/` & `app/src/store/` — Flavor-specific providers and plugin runtime

## 5. Verification Commands (Windows PowerShell)
```powershell
# Compile both flavors and run unit tests
.\gradlew.bat testFullDebugUnitTest testStoreDebugUnitTest

# Assemble debug APKs for both flavors (full is the default flavor)
.\gradlew.bat assembleFullDebug assembleStoreDebug
```

## 6. Keep Documentation & README Up to Date
- Whenever a change alters user-facing features, navigation/screens, build requirements, product flavor defaults/package IDs/permissions, supported lyric formats, metadata service APIs, or JS script `ctx` capabilities, update [README.md](README.md) in the same task so it stays accurate and free of outdated claims.
- Keep README claims grounded in actual implemented behavior; avoid unmeasured performance numbers or obsolete checklists.

## 7. Update In-App Changelog After User Confirmation
- After a code/feature/fix task is completed **and the user confirms they are satisfied**, add a concise, user-facing entry to the latest version in [app/src/main/assets/changelog.json](app/src/main/assets/changelog.json) under the matching section (`added` / `improved` / `fixed` / `other`).
- Do **not** add entries during intermediate iterations, pure Q&A, or unconfirmed drafts; avoid duplicating existing items or pasting raw internal commit jargon.
- Keep `highlights` concise (up to 4 key points) for upgrade previews, and never change the top entry's `versionName` / `versionCode` independently of [version.properties](version.properties) (enforced by `:app:verifyVersionConfig`).
