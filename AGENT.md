# Cairn Agent Guide (`AGENT.md`)

This document outlines the architecture, conventions, and verification commands for AI agents working in the CairnMusic repository.

## 1. Strict UI & MD2 Discipline (Read Carefully)
- **Strictly follow Material Design 2 (MD2) specifications**:
  - **Hierarchy via Shadows (`elevation`)**: MD2 distinguishes surface hierarchy using elevation shadows (`AppBarLayout` `4dp`, `TabLayout` `2dp`, content cards/elevated buttons `2dp`, `miniPlayerCard` `6dp`, `BottomNavigationView` `8dp`). Do **not** flatten surfaces to `0dp` elevation with `1dp` borders/dividers unless explicitly requested.
  - **No Unauthorized Out-of-Bounds / Non-MD2 UI**: Do not introduce MD3, iOS-style large titles, oversized magnetic tiles, or custom unrequested UI styles. Any UI design that goes beyond MD2 guidelines is allowed **only when the user explicitly permits it**.
  - **Seamless System Bars**: Use `enableSeamlessEdgeToEdge()` (`SystemBarStyle.auto(TRANSPARENT, TRANSPARENT)` + `isStatusBarContrastEnforced = false`) and keep `MaterialToolbar` background `@android:color/transparent` inside `AppBarLayout` (`cairn_surface`) so the status bar and toolbar share the exact same elevation surface without color mismatch.
  - **Bounded Ripples & Selection States**: Never use unbounded `?attr/selectableItemBackgroundBorderless` on icon buttons, `TabLayout`, or `BottomNavigationView` items where it causes oversized circular ripples. Match ripple masks strictly to control bounds (`ripple_circle_bounded.xml`, `ripple_tab_bounded.xml`) and use `ColorStateList` (`selector_bottom_nav.xml`) for bottom navigation tinting.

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
  - `nav_home` (`HomeFragment`): Greeting in content area, MD2 elevated quick action buttons (Favorites, Shuffle All), local "For You" recommendations, optional plugin charts, and centered plugin source footer.
  - `nav_library` (`LibraryFragment`): 4-tab local library (Songs, Albums, Artists, Folders).
  - `nav_me` (`MeFragment`): Vertical playlists list (favorites pinned at top, custom playlists below, persisted scroll position) + Settings entry card at the bottom (anchored to viewport bottom when content fits, or following after playlists when scrollable) leading to `SettingsActivity`.
- **Toolbar & Search**:
  - Toolbar title displays **Cairn** on Home, **曲库** on Library, and **我的** on Me (no subtitle).
  - Toolbar actions adapt per tab (Sleep Timer on Home, Sort & Scan on Library, Create Playlist on Me) while keeping `action_search` pinned on the right, launching `SearchActivity`.

## 4. Key Directories
- `app/src/main/java/com/litho/cairn/core/` — `CairnServiceLocator`
- `app/src/main/java/com/litho/cairn/data/` — SQLite WAL DB (`CairnDatabaseHelper`), `LocalMediaScanner`, `MusicRepository`, models
- `app/src/main/java/com/litho/cairn/flavor/` — `FlavorCapabilities` & `OnlineSourceEngine` interfaces
- `app/src/main/java/com/litho/cairn/ui/` — `home/`, `library/`, `me/`, `playlists/`, `search/`, `settings/`, `player/`, `common/`
- `app/src/full/` & `app/src/store/` — Flavor-specific providers and plugin runtime

## 5. Verification Commands (Windows PowerShell)
```powershell
# Compile both flavors and run unit tests
.\gradlew.bat testStoreDebugUnitTest testFullDebugUnitTest

# Assemble debug APKs for both flavors
.\gradlew.bat assembleStoreDebug assembleFullDebug
```
