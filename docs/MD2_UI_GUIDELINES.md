# CairnMusic Material Design 2 (MD2) UI 与动效规范

> 本文档严格依据 [Material Design 2 官方规范 (m2.material.io)](https://m2.material.io/) 核对重写，作为 CairnMusic 所有 UI、XML 布局、主题、组件、菜单与动效开发的**强制约束**。任何突破 MD2 规范的设计（如 MD3 药丸指示器、iOS 大标题、磁贴卡片、非标准自定义切页动画等）必须先获得用户明确允许。

---

## 1. 色彩、深色主题与可读性（Color, Dark Theme & Legibility）

依据 [Material Color System](https://m2.material.io/design/color/the-color-system.html)、[Dark Theme](https://m2.material.io/design/color/dark-theme.html) 与 [Text Legibility](https://m2.material.io/design/color/text-legibility.html)：

- **完整主题角色**：浅色与深色 `themes.xml` 必须声明完整 12 项 MD2 色彩角色：
  `colorPrimary`、`colorPrimaryVariant`、`colorOnPrimary`、`colorSecondary`、`colorSecondaryVariant`、`colorOnSecondary`、`android:colorBackground`、`colorOnBackground`、`colorSurface`、`colorOnSurface`、`colorError`、`colorOnError`。
- **主辅色区分**：浅色与深色模式下，`colorPrimary` 与 `colorSecondary` 必须保持清晰视觉区分；深色模式采用低饱和度（200 色阶）主辅色，严禁退化为同一色值。
- **文本透明度层级（Text Emphasis）**：
  - 高强调（Primary / 正文主标题）：`87%` 不透明度（深色模式可使用高对比主文字色）
  - 中强调（Secondary / 副标题、辅助说明、提示占位符）：`60%` 不透明度
  - 禁用态（Disabled）：统一 `38%`（`alpha = 0.38f`），禁止使用 `0.35f` / `0.5f` 等随意值
- **对比度红线（WCAG AA）**：
  - 正文与小字（`< 18sp`）对比度必须 **≥ 4.5:1**；大字（`≥ 18sp` 或 `14sp Bold`）与图标 **≥ 3:1**。
  - 禁止把浅色模式下对比度不足 4.5:1 的高明度辅色（如 `#2A9D8F`）直接用于小号文字；文字强调色需选用深色变体（如 `cairn_secondary_text` / `cairn_secondary_variant`）确保 ≥ 4.5:1。

### 1.1 运行时动态主题约束（`CairnTheme`）

项目采用**不重建 Activity 的原地换色引擎**（支持默认品牌色、Android 12+ 系统取色、自定义颜色与全局封面取色，配合圆形扩散/淡入过渡）。后续所有界面与组件开发必须遵守以下约定：

- **XML 严禁硬编码 `#hex` 色值**：布局与 Drawable 必须引用 `@color/cairn_*` 语义色标（或主题属性），确保 `ViewRetinter` 可在运行时原地重着色。
- **Kotlin 代码统一走 `CairnTheme`**：获取 `cairn_*` 颜色一律使用 `CairnTheme.color(ctx, R.color.cairn_*)` 与 `CairnTheme.colorStateList(...)`，禁止直接使用 `ContextCompat.getColor` / `getColorStateList` 读取 `cairn_*` 颜色。
- **弹窗与 Sheet 必须接入主题窗口同步**：对话框统一使用 `CairnAlertDialogBuilder(ctx)`，底部抽屉统一使用 `BottomSheetDialog(ctx).cairnThemed()`；自建浮层表面在非品牌主题下需使用 `CairnTheme.elevatedSurfaceColor(ctx, elevationPx)` 保留 MD2 深色海拔提亮。
- **非播放页氛围背景挂载**：新建非播放页 Activity 应在 `setContentView` 后对根容器调用 `CairnTheme.markAmbientHost(rootView)`，使页面在动态主题下获得克制的顶部微染过渡；同时保持中性底色低彩度、正文/次要文本对比度 **≥ 4.5:1**，且深色模式下 `0dp` `SURFACE == BACKGROUND`。
- **自定义 View 与固定色块声明**：依赖主题色的自绘 View 需实现 `CairnThemeAware`（或在生命周期内成对调用 `CairnTheme.addListener` / `removeListener`）；色板预览圆点等不应被重映射的固定色控件必须设置 `setTag(R.id.cairn_theme_skip, true)`。

---

## 2. 海拔层级、阴影与深色海拔提亮（Elevation & Dark Theme Overlays）

依据 [Environment — Elevation](https://m2.material.io/design/environment/elevation.html) 与 [Dark Theme — Elevation Overlays](https://m2.material.io/design/color/dark-theme.html)：

### 2.1 标准 MD2 海拔层级表（Elevation + Dark Overlay）

| 组件 / 表面 | 标准海拔（dp） | 深色模式白色 Overlay 透明度 | 说明 |
| --- | --- | --- | --- |
| 背景 / 静止列表 / Banner / Outlined 控件 | `0dp` | `0%` | 基准表面（深色基准推荐 `#121212` / `#121416`） |
| `Switch` 滑块 / 静止 `Card` | `1dp` | `5%` | 常规内容卡片可取 `1dp`–`2dp` |
| Contained Button（静止）/ `TabLayout`（衔接 AppBar） | `2dp` | `7%` | Contained Button 按下升至 `8dp` |
| 刷新指示器 / 独立搜索栏（静止） | `3dp` | `8%` | — |
| **Top App Bar（`AppBarLayout` 滚动态）** | `4dp` | `9%` | 本项目统一 `4dp` 表面海拔 |
| **FAB（静止）/ Snackbar / `miniPlayerCard`** | `6dp` | `11%` | FAB 按下升至 `12dp` |
| **Bottom Navigation / Bottom App Bar / Menus & Sub-menus / 拖拽卡片** | `8dp` | `12%` | 子菜单每嵌套一层 `+1dp`（`9dp` 起） |
| **Navigation Drawer / Modal Bottom Sheet** | `16dp` | `15%` | `BottomSheetDialog` 标准海拔 |
| **Dialog（`MaterialAlertDialog`）** | `24dp` | `16%` | 始终位于应用内容最顶层 |

### 2.2 深色模式 Elevation Overlay 强制约束
- 深色模式 `cairn_surface` 必须保持 `0dp` 基准深色（`#121416`，与 `cairn_background` 一致），**禁止**预先手动调亮 `cairn_surface`，避免与 `MaterialShapeDrawable` 的半透明白色 Overlay 叠加后发灰。
- **严禁**给 `AppBarLayout`、`BottomNavigationView`、`TabLayout`、`BottomSheetDialog` 内容根布局直接设置 `android:background="@color/cairn_surface"`（普通 `ColorDrawable` 会覆盖 `MaterialShapeDrawable`，导致深色海拔提亮失效）。
- 正确做法：`AppBarLayout` 使用 `style="@style/Widget.MaterialComponents.AppBarLayout.Surface"`；`BottomNavigationView` / `TabLayout` 使用 `app:backgroundTint="@color/cairn_surface"` 或主题默认 Surface 样式；`BottomSheetDialog` 内容根布局保持透明背景由弹窗自身 `MaterialShapeDrawable` 承载表面与圆角。
- **卡片二选一原则**：`MaterialCardView` 要么是**阴影卡片**（`cardElevation="1dp"`–`"2dp"` + `strokeWidth="0dp"`），要么是**描边卡片**（`cardElevation="0dp"` + `strokeWidth="1dp"`），严禁同时设置阴影与描边；`BottomSheet` 内部条目禁止嵌套高海拔阴影卡片。

---

## 3. 形状系统（Shape）

依据 [Material Shape System](https://m2.material.io/design/shape/about-shape.html)：

- 统一按组件尺寸分类继承主题属性，所有圆角落在 **4dp 网格**内，禁止出现 `3dp`、`6dp` 等非 4dp 网格的硬编码圆角：
  - `shapeAppearanceSmallComponent`：**`4dp`**（Button、Chip、TextField、Menu、Snackbar）
  - `shapeAppearanceMediumComponent`：**`4dp`**（Card、Dialog、小型容器，全项目统一）
  - `shapeAppearanceLargeComponent`：**`0dp`**（全屏容器 / Drawer / 标准 Sheet；模态 BottomSheet 顶部可使用主题默认大圆角）
- 封面图统一使用 `ShapeableImageView`（列表小封面 `4dp` 圆角 / 播放页大封面 `8dp` 圆角），避免加载前后圆角与直角跳变。

---

## 4. 排版字阶（Typography — MD2 13 阶 Type Scale）

依据 [The Type System](https://m2.material.io/design/typography/the-type-system.html)：

必须优先使用 MD2 主题字阶属性（`?attr/textAppearance*`），禁止随意硬编码 `11sp`、`13sp`、`14.5sp`、`15sp`、`17sp` 等非标准字号：

| MD2 角色 | 主题属性 | 默认字号与字重 | 典型用途 |
| --- | --- | --- | --- |
| **Headline 1** | `?attr/textAppearanceHeadline1` | `96sp` Light | 超大展示数字 / 主视觉 |
| **Headline 2** | `?attr/textAppearanceHeadline2` | `60sp` Light | 次级大展示标题 |
| **Headline 3** | `?attr/textAppearanceHeadline3` | `48sp` Regular | 三级展示标题 |
| **Headline 4** | `?attr/textAppearanceHeadline4` | `34sp` Regular | 四级大标题 |
| **Headline 5** | `?attr/textAppearanceHeadline5` | `24sp` Regular | 独立醒目区块 / 页头标题 |
| **Headline 6** | `?attr/textAppearanceHeadline6` | `20sp` Medium | Top App Bar 标题、弹窗与 Sheet 标题、播放页歌名 |
| **Subtitle 1** | `?attr/textAppearanceSubtitle1` | `16sp` Regular | 列表主标题、卡片标题 |
| **Subtitle 2** | `?attr/textAppearanceSubtitle2` | `14sp` Medium | 分组小标题、区块标题、紧凑次级标题 |
| **Body 1** | `?attr/textAppearanceBody1` | `16sp` Regular | 长文正文、搜索输入框文字 |
| **Body 2** | `?attr/textAppearanceBody2` | `14sp` Regular | 列表副标题、说明正文、紧凑信息 |
| **Button** | `?attr/textAppearanceButton` | `14sp` Medium | 按钮文字（禁止压成 `12sp`） |
| **Caption** | `?attr/textAppearanceCaption` | `12sp` Regular | 辅助说明、时长、时间戳、脚注（可读文案下限 `12sp`） |
| **Overline** | `?attr/textAppearanceOverline` | `10sp` Regular | 徽标 / 短标签（如「在线」Badge） |

- 标题与按钮优先使用 `sans-serif-medium`（500），避免滥用 `textStyle="bold"`（700）。

---

## 5. 布局网格与关键线（8dp Grid & Keylines）

依据 [Layout — Spacing methods](https://m2.material.io/design/layout/spacing-methods.html)：

- **8dp 主网格 / 4dp 子网格**：所有内外边距、组件高度与间距必须落在 **8dp 网格**（图标、文字、紧凑元素允许 **4dp 子网格**），禁止使用 `1dp`（分割线与描边除外）、`2.5dp`、`3dp`、`5dp`、`6dp`、`10dp`、`14dp`、`22dp`、`38dp`、`42dp`、`44dp`、`60dp` 等杂散尺寸。
- **移动端关键线（Keylines）**：
  - 页面左右边距关键线统一为 **`16dp`**；
  - 带 `24dp` 前置图标的列表文字起点对齐 **`72dp`** 关键线（`16dp` 边距 + `24dp` 图标 + `32dp` 间距）。

---

## 6. 触控热区、涟漪与无障碍（Touch Targets, Ripples & A11y）

- **最小触控热区**：所有可点击控件（`ImageButton`、`MaterialButton`、Tab、可点文本）必须 **≥ `48dp × 48dp`**。
  - `MaterialButton` 保持 `layout_height="wrap_content"`（提供 `36dp` 视觉高度 + 上下各 `6dp` inset = `48dp` 热区），禁止硬写 `layout_height="36dp"`。
  - 图标按钮统一 `48dp × 48dp`（图标本身 `24dp` 居中）。
- **边界涟漪**：
  - 严禁在紧凑图标按钮、Tab、`BottomNavigationView` 上使用无边界 `?attr/selectableItemBackgroundBorderless`，统一使用 `@drawable/ripple_circle_bounded` 或 `@drawable/ripple_tab_bounded`。
  - 任何绑定了 `setOnClickListener` 的卡片/容器/文字都必须具备可见的按压涟漪反馈（`clickable="true"` + `focusable="true"`）。
- **无障碍**：所有可交互按钮必须提供有意义的 `android:contentDescription`（仅纯装饰 `ImageView` 可设 `@null`）。

---

## 7. 核心组件与菜单规范（MD2 Components & Menus）

| 组件 | MD2 强制规范（依据 m2.material.io/components） |
| --- | --- |
| **Menus（含三点 `...` 溢出菜单）** | 必须使用 `androidx.appcompat.widget.PopupMenu`，禁止原生 `android.widget.PopupMenu`。标准海拔 **`8dp`**、容器上下内边距 **`8dp`**、靠近屏幕边缘自动防裁剪避让。**MD2 溢出菜单遮盖锚点原则**：点击工具栏、列表行或播放页上的三点 `...`（`ic_more_vert`）按钮展开菜单时，必须设置 **`overlapAnchor="true"`**（使用 `Widget.MaterialComponents.PopupMenu.Overflow` / `actionOverflowMenuStyle` 与 `Gravity.END`），使弹出的菜单表面直接**覆盖/遮住**触发它的 `...` 按钮，而非悬在其下方。 |
| **Top App Bar** | 标准高度 `?attr/actionBarSize`（`56dp`），位于 `4dp` 海拔 `AppBarLayout` 内（`Widget.MaterialComponents.AppBarLayout.Surface`），背景透明以共享海拔表面；右侧操作区最多放核心操作，其余收进三点溢出菜单。 |
| **Bottom Navigation** | 3–5 个顶级目的地，`8dp` 海拔，`itemIconTint` / `itemTextColor` 使用 `ColorStateList`，禁止出现 MD3 药丸选中背景。 |
| **Tabs** | 文本 Tab 栏高 `48dp`，底部指示器高 `2dp`，激活态文字与指示器**同色**（`colorPrimary`），关闭无边界涟漪，配合 `ViewPager2` 支持水平滑动切页。 |
| **Buttons** | Contained（主动作，`2dp` 阴影）、Outlined（次动作，`1dp` 描边，`0dp` 阴影）、TextButton（低强调）；图标 `18dp` + `iconPadding="8dp"`；避免单行塞入 3 个等宽实心/描边按钮；禁止用裸 `TextView` 假冒按钮。 |
| **FAB** | 默认使用 `colorSecondary` 背景 + `colorOnSecondary` 图标，`6dp` 静止海拔（按下 `12dp`）。 |
| **Lists** | 单行带图标 `56dp`；双行带图标/封面 `72dp`（封面 `40dp` 或 `56dp` + `16dp` 间距）；设置页采用全宽分组列表（分类小标题 + 组间 `1dp` 分割线）。 |
| **Banners** | `0dp` 海拔、`colorSurface` 背景 + 底部 `1dp` `cairn_divider` 分割线。 |
| **Sliders & Progress** | 进度拖动使用 MD2 `Slider`；加载使用 MD2 `LinearProgressIndicator`（标准 `4dp` 轨道，MiniPlayer 贴边细条可特例 `2dp`）与 `CircularProgressIndicator`。 |
| **Chips** | 单选筛选 Chip 必须显式指定 `Widget.MaterialComponents.Chip.Choice` 或 `Filter` 样式，禁止用默认 `Chip(context)` 充当可选 Chip。 |
| **Dialogs & Text Fields** | 输入弹窗使用 `TextInputLayout`（Outlined / Filled）+ `TextInputEditText`，水平内边距 `24dp`，多输入框间距 `16dp`；单选弹窗统一 `setSingleChoiceItems` 回显当前状态并带取消按钮。 |
| **System Bars** | **每个 Activity** 都必须调用 `enableSeamlessEdgeToEdge()`，并正确处理顶部状态栏与底部导航栏 Insets（不遮挡可滚动内容底部）。 |

---

## 8. MD2 动效与切页系统（The Motion System）

严格依据 [MD2 Motion System](https://m2.material.io/design/motion/the-motion-system.html)、[Motion Speed](https://m2.material.io/design/motion/speed.html) 与 [MDC-Android Motion](https://m2.material.io/develop/android/theming/motion) 规范：

### 8.1 标准缓动曲线（Easing）与时长（Duration）

| 类型 | Cubic-Bezier | Android Interpolator | 适用场景与标准时长 |
| --- | --- | --- | --- |
| **Standard（标准缓动）** | `(0.4, 0.0, 0.2, 1)` | `FastOutSlowInInterpolator` | 屏幕内位移、容器变形、共享轴、Fade Through（常用 `250ms–300ms`） |
| **Decelerated（减速入场）** | `(0.0, 0.0, 0.2, 1)` | `LinearOutSlowInInterpolator` | 进入视口的元素（入场通常比退场略从容，如 `150ms–250ms`） |
| **Accelerated（加速退场）** | `(0.4, 0.0, 1.0, 1)` | `FastOutLinearInInterpolator` | 离开视口的元素（退场更快以保持响应感，如 `75ms–200ms`） |

### 8.2 四大核心转场模式与 Android 标准实现

程序内**所有切页与视图切换**必须直接使用 Material Components for Android 标准转场类（Activity/Window 级使用 `com.google.android.material.transition.platform.*`，Fragment/View 级使用 `com.google.android.material.transition.*`），**严禁**使用自定义 `ValueAnimator` 模拟整页滑入滑出、`windowIsTranslucent=true` 假模态切页或错误方向的轴向动画：

1. **全屏播放页（`PlayerActivity`）进退、封面切换与页内动效（用户显式约束）**
   - **进入与退出**：`PlayerActivity` 背景与非封面控件采用底部整页上移入场（`screenHeight → 0`，`400ms`）与向下移出退场（`0 → screenHeight`，`380ms`），使用 `cubic-bezier(0.30, 0.45, 0.25, 1.0)`；打开时封面从来源封面（`miniCover` / 列表封面）连续飞行至播放页封面，关闭返回时无论来源何处，封面一律连续飞行并精确落回宿主界面的 `miniCover`（`4dp ↔ 8dp` 视觉圆角实时按缩放反算补偿，避免突发大圆角跳变）。可选下拉手势关闭（设置中默认关闭）。
   - **页面内动效与视觉增强**：保留封面 ↔ 歌词切换时的**封面/标题连续移动形变动画**（同样按缩放反算实时补偿视觉圆角 `8dp ↔ 4dp`）；允许歌词高亮（灰/次要色 ↔ 高亮主色平滑渐变 + 加粗 + 逐字进度推进）、歌词底部控制区展开/压缩的连续过渡动画，以及底部背景层柔和模糊音波可视化（`WaveformView`，中间高两边低包络，颜色跟随封面取色，显示位置可配置）。
   - **进度条与底栏规范**：播放页进度条使用紧凑型 `Slider`（缩窄轨道与小尺寸滑块圆点）并保留足够触控热区；所有按钮继续严守 `48dp × 48dp` 最小触控热区、4dp/8dp 网格与 WCAG AA 对比度规范，所有 `...` 溢出菜单保持 `overlapAnchor="true"`。

2. **Shared Axis / 水平视差推拉切页（`MaterialSharedAxis` / Android 视差推拉）**
   - **规范**：用于具有空间或导航方向关系的页面切换，进入使用 `cubic-bezier(0.30, 0.40, 0.20, 1.0)`（`400ms`）、返回使用 `cubic-bezier(0.30, 0.60, 0.30, 1.0)`（`380ms`），避免全应用滥用缩放“飞入飞出”：
     - **X 轴视差推拉切页（Push / Pop）**：进入子页面时原页面在底层轻柔左移并微暗（`0 → -25%p`，`alpha 1.0 → 0.72`）、新页面在顶层从右边滑至中间（`100%p → 0`）；返回时当前页面在顶层向右滑出（`0 → 100%p`）、原页面从左滑回并提亮（`-25%p → 0`，`alpha 0.72 → 1.0`）；`TabLayout + ViewPager2` 同步使用标准水平滑动。
   - **项目映射**：
     - `MainActivity` → `SearchActivity`：水平推拉切页（原页左移 + 新页右入，返回反向）
     - `MeFragment` / `PlayerActivity` → `SettingsActivity`：水平推拉切页（原页左移 + 新页右入，返回反向）
     - `SettingsActivity` → `PluginManagerActivity`：水平推拉切页（原页左移 + 新页右入，返回反向）

3. **Fade Through（淡出淡入 — `MaterialFadeThrough`）**
   - **规范**：用于**无直接空间/层级关联**的同级目的地或独立模式切换（标准时长 **`300ms`**）：旧内容在前 `35%`（`105ms`）淡出，新内容在后 `65%`（`195ms`）淡入并伴随 `92% → 100%` 轻微缩放。
   - **项目映射**：
     - `MainActivity` 底栏顶级 Tab 切换（`HomeFragment` ↔ `LibraryFragment` ↔ `MeFragment`）+ Toolbar 标题/菜单切换
     - `SearchActivity` 搜索历史 ↔ 搜索结果面板切换

4. **Fade（淡入淡出 — `MaterialFade`）**
   - **规范**：用于屏幕边界内的局部元素显隐（对话框、菜单、FAB、状态条）。
   - **标准时长**：入场 **`150ms`**，退场 **`75ms`**。
   - **项目映射**：搜索清除按钮、进度条、权限 Banner、榜单区块等局部控件显隐，以及 BottomBar / MiniPlayer 等轻量显隐。

### 8.3 性能与内存约束
- 所有动效优先操作硬件加速属性（`alpha` / `translation` / `scale`），严守冷启动与 `< 50MB` 后台内存约束；在 `onDestroyView` / `onDestroy` 取消未完成动画并调用 `TransitionManager.endTransitions`。

---

## 9. 提交前自检清单（AI 每次改 UI 必查）

1. 新增/修改的所有可点击控件热区是否均 `≥ 48dp × 48dp` 且有边界涟漪与 `contentDescription`？
2. 是否误用了 `android:background="@color/cairn_surface"` 覆盖了 `AppBarLayout` / `BottomNavigationView` / `TabLayout` / `BottomSheet` 的深色海拔提亮？
3. 是否引入了非 4dp/8dp 网格间距、非标准字号（11/13/15/17sp）或对比度 `< 4.5:1` 的文本色？
4. 所有三点 `...` 溢出菜单是否通过 `PopupMenu` + `Widget.MaterialComponents.PopupMenu.Overflow`（`overlapAnchor=true`）在点击时遮住 `...` 按钮？
5. 所有切页动画是否严格使用了标准 MD2 转场（`MaterialContainerTransform`、`MaterialSharedAxis`、`MaterialFadeThrough`、`MaterialFade`）及标准时长/缓动，且无全屏滥用缩放飞入飞出？
6. 是否同时编译并测试验证了 `store` 和 `full` 两个 Flavor？
7. 新增/修改的 UI 是否兼容运行时换色（XML 无硬编码 `#hex`、Kotlin 用 `CairnTheme.color`/`colorStateList`、弹窗用 `CairnAlertDialogBuilder`/`cairnThemed()`、非播放页根容器调用 `CairnTheme.markAmbientHost(...)`、自绘 View 实现 `CairnThemeAware`）？
