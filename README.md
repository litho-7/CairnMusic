<img title="" src="docs/cairn_icon.svg" alt="Cairn Logo" width="88" height="88" data-align="center" />

# Cairn

一款基于 **Kotlin + XML Views + Material Design 2** 的轻量级 Android 音乐播放器

![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?logo=android&logoColor=white)
![Stack](https://img.shields.io/badge/Kotlin-XML%20Views%20%7C%20MD2-7F52FF?logo=kotlin&logoColor=white)
![Media3](https://img.shields.io/badge/Media3-ExoPlayer-4285F4)
![License](https://img.shields.io/badge/License-GPL--3.0-blue)

Cairn 专注于流畅的本地听歌体验与克制的 Material Design 2 视觉秩序，同时通过 Gradle Product Flavors 提供**物理隔离**的纯本地商店版（`store`）与可扩展在线音源版（`full`）。

> **维护说明**：由于学业原因，作者通常仅在**周末及节假日**有空处理 Issue、修复问题与推进新功能开发。欢迎随时反馈问题或提交建议，回复与更新可能稍有延迟，感谢理解。

## 界面预览

<p align="center">
  <img src="docs/screenshots/home.jpg" width="24%" alt="主页" />
  <img src="docs/screenshots/player.jpg" width="24%" alt="播放页" />
  <img src="docs/screenshots/lyrics.jpg" width="24%" alt="歌词页" />
  <img src="docs/screenshots/theme.jpg" width="24%" alt="个性化设置" />
</p>

## 核心亮点

### 界面与动态主题

- **标准 MD2 结构**：底栏三板块（主页 / 曲库 / 我的）、顶栏随页切换工具按钮、独立搜索页，统一无缝透明状态栏与有界水波纹反馈。
- **零重建动态主题**：无需重启 Activity 即可实时换色，支持品牌色、系统取色、自定义色轮，以及基于 **CIE-LAB 聚类**的全应用封面取色与圆形扩散过渡。
- **一体化个性化设置**：在顶部实时手机预览下统一调整「外观 / 播放页 / 歌词」，所见即所得。

### 播放体验与歌词

- **播放页交互**：基于 Media3 ExoPlayer 的前台播放服务，支持封面滑动切歌、弧线展开/收起转场、下拉关闭、封面渐变背景、底部对称律动频谱、音质角标以及播放设备/音量面板。
- **个性化随机引擎**：切换到随机播放后长按模式按钮，可在二维偏好面板中调整「风格相似 ↔ 风格跳跃」与「极少听 ↔ 经常听」权重。
- **多格式歌词与逐字动效**：
  - 外挂歌词：`.yrc` / `.qrc` / `.krc` / `.elrc` / `.lrcx` / `.ttml` / `.lrc` / `.tlyric` / `.trans.lrc`（自动识别 UTF-8 / UTF-16 / GB18030 编码，支持 SAF 目录授权与手动导入）。
  - 内嵌歌词：ID3v2（`USLT` / `SYLT` / `TXXX`）、FLAC Vorbis Comments、Ogg Vorbis/Opus、MP4/M4A（`©lyr` 与 `----`）。
  - 支持双语译文、长间奏三点倒计时、点击跳转、时间偏移、单句复制/分享，以及 Flyme 协议状态栏歌词。

### 本地曲库与搜索

- **四维度管理**：SQLite（WAL）统一曲目与歌单模型，支持歌曲 / 专辑 / 艺术家 / 文件夹浏览、排序、曲目移入可复原回收站（支持撤销还原或彻底删除）与本地媒体扫描（曲库工具栏与设置页均提供独立「曲库扫描规则」页面，支持滑块/自定义最短音频时长阈值及排除文件夹/关键词）；置顶「我喜欢的」，歌单支持新建、重命名、删除并记住滚动位置。
- **配置备份、诊断与关于**：设置页支持将外观主题、播放页与歌词偏好、曲库扫描规则、听歌统计、收藏/歌单、在线音质/元数据服务、汇总仓库链接及已安装音源脚本导出为 ZIP 备份包并一键导入恢复；「运行日志与崩溃诊断」「关于 Cairn」与「更新日志」（支持版本升级后弹窗预览亮点并跳转完整记录）均为独立页面。
- **拼音搜索与筛选**：内置零依赖 ICU 拼音本地搜索，支持历史搜索记录与来源筛选面板。

### 轻量架构与崩溃诊断

- **按需懒加载**：保持 `Application.onCreate()` 精简，核心服务延迟初始化；UI 退后台时主动回收图片缓存与闲置 JS 运行时。
- **独立崩溃诊断**：内置运行在 `:crash` 进程的异常报告页，并支持在下次启动时自动检测上次未进崩溃页的 Native/ANR 等静默异常退出并归档提示；自动脱敏日志并支持导出/分享包含堆栈、日志、操作轨迹与设备环境的 ZIP 诊断包。

## 版本对比（`full` 默认版 vs `store` 纯本地版）

两个版本共享同一套应用名称（**Cairn**）与主界面结构，默认以 **`full`** 版作为主构建，仅在包名与在线扩展能力上物理隔离：

| 对比项       | `full`（默认 / 完整扩展版）                              | `store`（纯本地版）                       |
| ------------ | -------------------------------------------------------- | ----------------------------------------- |
| 应用包名     | `com.litho.cairn`                                        | `com.litho.cairn.store`                   |
| 定位         | 本地播放 + 可选在线音源与元数据扩展                      | 纯净零联网的本地音乐播放器                |
| 额外依赖     | OkHttp、QuickJS（仅 `fullImplementation`）               | 无                                        |
| 网络权限     | `INTERNET`、`ACCESS_NETWORK_STATE`                       | 无（Manifest 强制 `tools:node="remove"`） |
| 外挂歌词权限 | 另含 `MANAGE_EXTERNAL_STORAGE`                           | 媒体权限 + SAF 目录授权                   |
| 在线音源插件 | 兼容 **LX 2.0** `.js` 脚本（汇总仓库 / 直链 / 本地导入） | 不包含                                    |
| 元数据与缓存 | 自定义元数据服务、在线榜单/导入歌单、音频磁盘缓存        | 仅本地                                    |

## 快速构建与测试

### 环境要求

- Android Studio / Gradle `9.6.0`（AGP `9.5.3`）
- JDK `17+`（字节码兼容目标 `Java 11`）
- `minSdk 24`（Android 7.0+） / `compileSdk 37` / `targetSdk 37`

### 常用命令

**Windows PowerShell：**

```powershell
# 运行双版本单元测试（preBuild 会自动执行 verifyVersionConfig 校验 version.properties 与 changelog.json）
.\gradlew.bat testFullDebugUnitTest testStoreDebugUnitTest

# 查看当前由 version.properties 计算出的版本号与渠道
.\gradlew.bat :app:printVersionInfo

# 构建默认完整扩展版（full）
.\gradlew.bat assembleFullDebug

# 构建纯本地版（store，包名后缀 .store）
.\gradlew.bat assembleStoreDebug
```

**macOS / Linux：**

```bash
./gradlew testFullDebugUnitTest testStoreDebugUnitTest
./gradlew assembleFullDebug assembleStoreDebug
```

参与 UI 改动前，请先阅读 [docs/MD2_UI_GUIDELINES.md](docs/MD2_UI_GUIDELINES.md) 与 [AGENTS.md](AGENTS.md)。

## 自定义元数据服务（`full` 版可选）

`full` 版**不内置**任何第三方音乐平台接口、密钥、Cookie 或榜单。如需在线搜索、歌词、榜单或歌单导入，可在「设置 → 在线音源 → 自定义元数据服务」中填写你自行部署或合法授权的服务配置（默认留空）。

<details>
<summary>展开查看 REST 接口规范、JSON 导入格式与 JS 解析脚本 <code>ctx</code> 能力</summary>

### 1. 标准 REST 接口（相对 `baseUrl`）

| 接口                                                                  | 方法  | 说明与返回格式                                                                   |
| --------------------------------------------------------------------- | ----- | -------------------------------------------------------------------------------- |
| `/search?q={keyword}&page={page}&limit={limit}[&platform={platform}]` | `GET` | 返回 `{ "tracks": [TrackItem] }` 或 `[TrackItem]`（也兼容 `list` / `data` 字段） |
| `/lyrics?platform={platform}&id={id}`                                 | `GET` | 返回 `{ "lrc": "...", "tlyric": "...", "verbatim": "..." }`                      |
| `/charts`                                                             | `GET` | 返回 `{ "charts": [{ "id", "title", "platform", "description" }] }`              |
| `/charts/{chartId}[?platform={platform}]`                             | `GET` | 返回 `{ "tracks": [TrackItem] }`                                                 |
| `/playlist?url={urlOrId}[&platform={platform}]`                       | `GET` | 返回 `{ "id", "name", "platform", "tracks": [TrackItem] }`                       |

`TrackItem` 示例：

```json
{
  "id": "track_1",
  "platform": "demo",
  "title": "海边散步",
  "artist": "Cairn",
  "album": "Demo",
  "durationMs": 215000,
  "artworkUrl": "https://example.com/cover.jpg"
}
```

### 2. 请求头与配置导入导出

- 每张服务商卡片支持单独配置 `headers`（如 `Cookie` / `Referer` / `Token`），仅保存在本机并仅注入对应卡片自己的请求中。
- 支持单对象、数组或 `{ "services": [...] }` 格式的 JSON 一键导入与导出。

### 3. 沙箱化解析脚本（QuickJS）

在卡片中填写 `script` 时，可通过 `module.exports`、`globalThis.cairnMetadata` 或全局函数导出以下异步/同步方法：

- `search(keyword, page, limit, ctx)`
- `getLyrics(track, ctx)`
- `getCharts(ctx)`
- `getChartDetail(chart, ctx)`
- `importPlaylist(input, ctx)`

运行时注入的 `ctx` 对象包含：

- 元信息：`ctx.name`、`ctx.provider`、`ctx.baseUrl`、`ctx.headers`
- 网络请求：`ctx.fetch(url, options)` — 受 `NetworkUrlValidator` 安全校验保护，自动注入当前卡片 `headers`；支持 `GET` / `POST` / `PUT` / `PATCH` / `DELETE` / `HEAD`，返回 `{ ok, status, headers, body }`（失败时含 `error`），元数据脚本单次响应上限 **4 MB**（LX 音源插件 HTTP 响应上限为 **2 MB**）。
- 加密与压缩：`ctx.crypto.hash`、`ctx.crypto.aes`、`ctx.crypto.rsaEncryptHex`、`ctx.crypto.randomBytesHex`、`ctx.crypto.zlibInflateHex`、`ctx.crypto.zlibDeflateHex`。

安全与限制：元数据脚本单次执行超时 **15 秒**（LX 音源插件初始化超时 **15 秒**、单次请求超时 **18 秒**），且 `console` 日志输出会经过 `LogSanitizer` 脱敏处理。

</details>

## 常见问题（FAQ）

**Q：`full` 版和 `store` 版可以同时安装在手机上吗？**
可以。`full` 为默认包名（`com.litho.cairn`），`store` 版带有 `.store` 后缀（`com.litho.cairn.store`），两者数据互相独立。

**Q：安装 `full` 版后为什么搜索不到在线歌曲？**
`full` 版默认不内置任何音源或元数据接口。需在「在线音源」中导入你自己的 LX 2.0 `.js` 音源插件，并按需配置自定义元数据服务后才会启用在线搜索与榜单。

**Q：本地同目录的 `.lrc` / `.yrc` 歌词没有识别到怎么办？**
请确认歌词文件与音频同名（或检查编码是否为 UTF-8 / UTF-16 / GB18030），并在「个性化 → 歌词 → 本地歌词目录授权」中授权音乐所在文件夹；`full` 版也可通过所有文件访问权限直接读取。

**Q：状态栏歌词开启后没有显示？**
当前状态栏歌词基于 Flyme 协议实现，需要系统/第三方模块支持对应协议，并已向 Cairn 授予通知权限。

**Q：遇到闪退或异常怎么提交反馈？**
崩溃时应用会自动拉起独立的异常报告页，也可随时在「设置 → 运行日志与崩溃诊断」中导出脱敏后的 ZIP 诊断包，便于定位问题。

## 未来计划

- **播放页横屏适配**：针对平板与横屏手机重新设计双栏布局，优化封面与歌词的同屏阅读与操作体验。
- **字体排版升级**：引入思源衬线（Noto Serif SC）与思源无衬线（Noto Sans SC）组合设计界面与歌词排版层次，并在设置中提供切换回系统字体的选项。
- **首次启动欢迎页**：新增轻量引导流程，帮助新用户快速了解版本特性、完成基础权限配置与个性化偏好设置。

## 支持与反馈

本项目作者已入驻 [爱发电](https://ifdian.net/a/litho_7)，欢迎关注或支持项目持续维护；使用中遇到问题或有功能建议，欢迎在本仓库提交 Issue。

## 免责声明与许可

- Cairn 仅作为本地音乐播放器框架与技术学习项目开源，**不内置、不提供、也不分发任何受版权保护的音频、歌词、第三方平台接口或音源脚本**。
- 用户自行配置的元数据服务地址与外部插件脚本均由用户自行负责，请务必遵守相关服务条款、著作权法及所在地法律法规。
- 本项目基于 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 开源。

---

<p align="center">Made with ❤️ Gemini</p>
