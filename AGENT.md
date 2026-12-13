# Cairn Agent Guide (`AGENT.md`)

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

## 2. Core Principles
- **Fast Cold Start**: Keep `CairnApplication.onCreate()` minimal (only lightweight theme preference application). All services in `CairnServiceLocator` must remain strictly lazy (`by lazy`).
- **Low Background Memory (< 50MB)**: Trim bitmap caches and release idle QuickJS runtimes in `onUiBackgrounded()`. Avoid heavy reflection or bloated runtime frameworks.
- **Physical Flavor Isolation (`store` vs `full`)**:
  - `store`: Zero networking libraries, zero JS engine, and zero `INTERNET` permission in manifest.
  - `full`: Includes QuickJS + OkHttp via `"fullImplementation"` and `app/src/full/`.
  - **UI Parity**: Both flavors display the application name as **Cairn**. `store` and `full` only differ in `applicationId` (`.full` suffix) and optional plugin-backed UI sections (charts, source footer, plugin settings) that appear only when `FlavorCapabilities.isOnlineEnabled` is true and plugins are active.

## 3. Navigation & Screen Structure
- **Stack**: Kotlin + XML Views + ViewBinding + Material Components (`Theme.MaterialComponents.DayNight.NoActionBar`). Do not introduce Compose unless explicitly requested.
- **Bottom Navigation (3 Tabs)**:
  - `nav_home` (`HomeFragment`): Greeting in content area, MD2 Outlined quick action buttons (Favorites, Shuffle All), local "For You" recommendations, optional plugin charts, and centered plugin source footer.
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
.\gradlew.bat testStoreDebugUnitTest testFullDebugUnitTest

# Assemble debug APKs for both flavors
.\gradlew.bat assembleStoreDebug assembleFullDebug
```
