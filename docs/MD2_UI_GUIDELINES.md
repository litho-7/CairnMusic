# CairnMusic Material Design 2 (MD2) UI 与动效规范

> 本文档依据 [Material Design 2 官方规范 (m2.material.io)](https://m2.material.io/) 整理，作为本项目所有 UI、XML 布局、主题、组件与动效开发的**强制约束**。任何突破 MD2 规范的改动（如 MD3 药丸指示器、iOS 大标题、磁贴卡片等）必须先获得用户明确允许。

---

## 1. 色彩与可读性（Color & Contrast）
- **完整角色**：`themes.xml`（浅色 & 深色）必须声明完整 MD2 角色：`colorPrimary`、`colorPrimaryVariant`、`colorOnPrimary`、`colorSecondary`、`colorSecondaryVariant`、`colorOnSecondary`、`android:colorBackground`、`colorOnBackground`、`colorSurface`、`colorOnSurface`、`colorError`、`colorOnError`。
- **主辅色区分**：浅色与深色模式下，`colorPrimary` 与 `colorSecondary` 应保持视觉区分，禁止深色模式退化为同一色值。
- **对比度红线（WCAG AA）**：
  - 正文与小字（`< 18sp`）对比度必须 **≥ 4.5:1**；大字（`≥ 18sp` 或 `14sp Bold`）与图标 **≥ 3:1**。
  - **禁止**把浅色模式下对比度不足 4.5:1 的高明度辅色（如 `#2A9D8F`，白底对比度仅 `3.32:1`）直接用于小号文字；文字强调色需选用深色变体（如 `cairn_secondary_variant` 或专门的文字强调色）保证 ≥ 4.5:1。
- **禁用态透明度**：MD2 禁用控件统一使用 `alpha = 0.38f`（禁用 `0.35f` / `0.5f` 等随意值）。

## 2. 层级、阴影与深色海拔提亮（Elevation & Dark Theme）
- **核心层级表**：
  - 静止列表 / Banner / Outlined 按钮与卡片：`0dp`
  - 常规内容卡片 / Contained 按钮：`2dp`（`1dp`–`2dp`）
  - `TabLayout`：`2dp`（与 `AppBarLayout` 衔接时）
  - `AppBarLayout`：`4dp`
  - `miniPlayerCard` / `FloatingActionButton` / `Snackbar`：`6dp`
  - `BottomNavigationView` / `PopupMenu`：`8dp`
  - `BottomSheetDialog`：`16dp`
  - `MaterialAlertDialog`：`24dp`
- **禁止破坏深色模式 Elevation Overlay**：
  - 深色模式下阴影辨识度低，MD2 依赖 `MaterialShapeDrawable` 在 `colorSurface` 上叠加半透明白层表达海拔（`2dp=7%` / `4dp=9%` / `6dp=11%` / `8dp=12%` / `16dp=15%`）。
  - 深色模式 `cairn_surface` 必须保持 `0dp` 基准深色（`#121416`，与 `cairn_background` 一致），**禁止**预先手动调亮 `cairn_surface` 导致与 `elevationOverlay` 产生双重提亮发灰。
  - **严禁**给 `AppBarLayout`、`BottomNavigationView`、`TabLayout`、`BottomSheetDialog` 内容根布局直接设置 `android:background="@color/cairn_surface"`（普通 `ColorDrawable` 会覆盖 `MaterialShapeDrawable` 导致深色提亮彻底失效）。
  - 正确做法：`AppBarLayout` 使用 `style="@style/Widget.MaterialComponents.AppBarLayout.Surface"`；`BottomNavigationView` / `TabLayout` 使用 `app:backgroundTint="@color/cairn_surface"` 或主题默认 Surface 样式；`BottomSheetDialog` 内容根布局保持透明背景由弹窗自身 `MaterialShapeDrawable` 承载表面与圆角。
- **卡片二选一原则**：`MaterialCardView` 要么是**阴影卡片**（`cardElevation="2dp"` + `strokeWidth="0dp"`），要么是**描边卡片**（`cardElevation="0dp"` + `strokeWidth="1dp"`），**严禁同时设置阴影和描边**；BottomSheet 内部条目禁止再嵌套高海拔阴影卡片。

## 3. 形状系统（Shape）
- 统一继承主题 `shapeAppearanceSmallComponent`（`4dp`）与 `shapeAppearanceMediumComponent`（`4dp` 或 `8dp`，全项目统一），**禁止**出现 `3dp`、`6dp` 等非 4dp 网格的硬编码圆角。
- 封面图统一使用 `ShapeableImageView`（`4dp` 圆角列表封面 / `8dp` 播放页大封面），避免加载前后圆角与直角跳变。

## 4. 排版字阶（Typography）
- 必须优先使用 MD2 主题字阶属性（`?attr/textAppearance*`），**禁止**随意硬编码 `11sp`、`13sp`、`14.5sp`、`15sp`、`17sp` 等非标准字号：
  - 页面主标题 / 弹窗与 Sheet 标题：`?attr/textAppearanceHeadline6`（`20sp` Medium）
  - 列表主标题 / 卡片标题：`?attr/textAppearanceSubtitle1`（`16sp` Regular）
  - 分组小标题 / 区块标题：`?attr/textAppearanceSubtitle2`（`14sp` Medium）
  - 列表副标题 / 正文：`?attr/textAppearanceBody2`（`14sp` Regular）
  - 按钮文字：`?attr/textAppearanceButton`（`14sp` Medium，禁止压成 `12sp`）
  - 辅助说明 / 时长 / 脚注：`?attr/textAppearanceCaption`（`12sp` Regular，可读说明文字下限为 `12sp`）
  - 角标 / 标签：`?attr/textAppearanceOverline`（`10sp`）
- 标题与按钮优先使用 `sans-serif-medium`（500），避免滥用 `textStyle="bold"`（700）。

## 5. 布局网格与关键线（8dp Grid & Keylines）
- 所有内外边距、组件高度必须落在 **8dp 主网格**（紧凑元素允许 **4dp 子网格**），禁止使用 `1dp`（分割线与描边除外）、`2.5dp`、`3dp`、`5dp`、`6dp`、`10dp`、`14dp`、`22dp`、`38dp`、`42dp`、`44dp`、`60dp` 等杂散尺寸。
- 移动端页面左右关键线统一为 **`16dp`**；带 `24dp` 前置图标的列表文字起点对齐 **`72dp`** 关键线（`16dp` 边距 + `24dp` 图标 + `32dp` 间距）。

## 6. 触控热区、涟漪与无障碍（Touch Targets, Ripples & A11y）
- **最小触控热区**：所有可点击控件（`ImageButton`、`MaterialButton`、Tab、可点文本）必须 **≥ `48dp × 48dp`**。
  - `MaterialButton` 保持 `layout_height="wrap_content"`（自动提供 `36dp` 视觉高度 + 上下各 `6dp` inset = `48dp` 触控热区），**禁止**硬写 `layout_height="36dp"` 破坏触控热区。
  - 图标按钮统一 `48dp × 48dp`（图标本身 `24dp` 居中）。
- **边界涟漪**：
  - 严禁在紧凑图标按钮、Tab、BottomNav 上使用无边界 `?attr/selectableItemBackgroundBorderless`，统一使用 `@drawable/ripple_circle_bounded` 或 `@drawable/ripple_tab_bounded`。
  - 任何绑定了 `setOnClickListener` 的卡片/容器/文字（如 `miniPlayerCard`、`coverCard`）都必须具备可见的按压涟漪反馈（`clickable="true"` + `focusable="true"` + 涟漪前景/背景）。
- **无障碍**：所有可交互按钮必须提供有意义的 `android:contentDescription`（仅纯装饰 `ImageView` 可设 `@null`）。

## 7. 核心组件规范（MD2 Components）
| 组件 | MD2 强制规范 |
| --- | --- |
| **Tabs** | 文本 Tab 栏固定高 `48dp`，底部指示器高 `2dp`，激活态文字与指示器**同色**（`colorPrimary`），关闭无边界涟漪。 |
| **Buttons** | Contained（主动作，主色填充，`2dp` 阴影）、Outlined（次动作，`1dp` 描边，`0dp` 阴影）、TextButton（低强调）；图标 `18dp` + `iconPadding="8dp"`；避免单行塞入 3 个等宽实心/描边按钮；禁止用裸 `TextView` 假冒按钮。 |
| **FAB** | 默认使用 `colorSecondary` 背景 + `colorOnSecondary` 图标，`6dp` 海拔。 |
| **Lists** | 单行带图标 `56dp`；双行带图标/封面 `72dp`（封面 `40dp` 或 `56dp` + `16dp` 文字间距）；设置页采用全宽分组列表（分类小标题 + 组间 `1dp` 分割线），不包整页大卡片。 |
| **Banners** | `0dp` 海拔、`colorSurface` 背景 + 底部 `1dp` `cairn_divider` 分割线。 |
| **Sliders** | 进度拖动优先使用 MD2 `com.google.android.material.slider.Slider`。 |
| **Progress Indicators** | 优先使用 MD2 `LinearProgressIndicator`（标准 `4dp` 轨道，MiniPlayer 贴边细条可特例 `2dp`）与 `CircularProgressIndicator`，避免旧版框架 `ProgressBar`。 |
| **Chips** | 单选筛选/选择 Chip 必须显式指定 `Widget.MaterialComponents.Chip.Choice` 或 `Filter` 样式，禁止用默认 `Chip(context)` 充当可选 Chip。 |
| **Dialogs & Text Fields** | 输入弹窗必须使用 `TextInputLayout`（Filled / Outlined）+ `TextInputEditText`，水平内边距 `24dp`，多输入框间留 `16dp` 间距；单选弹窗统一 `setSingleChoiceItems` 回显当前状态并带取消按钮。 |
| **Menus** | 必须使用 `androidx.appcompat.widget.PopupMenu`，禁止使用原生 `android.widget.PopupMenu`。 |
| **System Bars** | **每个 Activity** 都必须调用 `enableSeamlessEdgeToEdge()`，且同时正确处理顶部状态栏与底部导航栏 Insets（不遮挡可滚动内容底部）。 |

## 8. MD2 动效规范（Motion）
- 遵循 [MD2 Motion System](https://m2.material.io/design/motion/the-motion-system.html) 四种核心模式，时长控制在 `150ms–300ms`，避免拖沓与过度弹跳：
  - **Fade Through**：底栏顶级 Tab 切换、封面 ↔ 歌词切换、搜索历史 ↔ 结果切换。
  - **Shared Axis**：同层级关联页面切换（如我的 → 设置、主页 → 搜索）。
  - **Container Transform / Modal Slide**：MiniPlayer → 全屏播放页。
  - **Fade**：对话框、菜单、局部状态控件显隐（如 MiniPlayer 出现/收起）。
- 动效必须轻量、基于硬件加速属性（`alpha` / `translationY` / `scaleX` / `scaleY`）且在 `onDestroyView` / `onDestroy` 清理，严守冷启动与 `< 50MB` 后台内存约束。

## 9. 提交前自检清单（AI 每次改 UI 必查）
1. 新增/修改的所有可点击控件热区是否均 `≥ 48dp × 48dp` 且有边界涟漪与 `contentDescription`？
2. 是否误用了 `android:background="@color/cairn_surface"` 覆盖了 `AppBarLayout` / `BottomNavigationView` / `TabLayout` / `BottomSheet` 的深色海拔提亮？
3. 是否引入了非 4dp/8dp 网格间距、非标准字号（11/13/15/17sp）或对比度 `< 4.5:1` 的文本色？
4. 是否同时编译验证了 `store` 和 `full` 两个 Flavor？
