<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/cairn_icon_dark.svg" />
    <source media="(prefers-color-scheme: light)" srcset="docs/cairn_icon_light.svg" />
    <img src="docs/cairn_icon_light.svg" alt="Cairn Logo" width="88" height="88" />
  </picture>
</p>

<h1 align="center">Cairn</h1>

<p align="center">
  一款基于 <strong>Kotlin + XML Views + Material Design 2</strong> 的轻量 Android 音乐播放器
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?logo=android&logoColor=white" alt="Android 7.0+" />
  <img src="https://img.shields.io/badge/Kotlin-XML%20Views%20%7C%20MD2-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin XML Views MD2" />
  <img src="https://img.shields.io/badge/Media3-ExoPlayer-4285F4" alt="Media3 ExoPlayer" />
  <img src="https://img.shields.io/badge/License-GPL--3.0-blue" alt="GPL-3.0" />
</p>

Cairn 围绕本地听歌体验与干净克制的 Material Design 2 界面展开设计。项目通过 Gradle Flavors 拆分为两个彼此隔离的版本：零联网的纯本地版（`store`），以及支持自定义在线音源与元数据服务的完整版（`full`）。

> **维护说明**：受学业安排限制，作者通常仅在**周末与节假日**处理 Issue、修复问题与推进开发。欢迎提交反馈或建议，回复与更新可能略有延迟，敬请理解。

## 界面预览

<p align="center">
  <img src="docs/screenshots/home.jpg" width="31%" alt="主页" />
  <img src="docs/screenshots/player.jpg" width="31%" alt="播放页" />
  <img src="docs/screenshots/lyrics.jpg" width="31%" alt="歌词页" />
</p>
<p align="center">
  <img src="docs/screenshots/eq.jpg" width="31%" alt="音效" />
  <img src="docs/screenshots/theme.jpg" width="31%" alt="个性化设置" />
  <img src="docs/screenshots/stats.jpg" width="31%" alt="听歌统计" />
</p>

## 主要特性

### 界面与主题

- **每日音乐报刊**：主页按本地日期自动换期，从首次打开当天的 **NO. 001** 起逐日递增。每期包含一首「头版单曲」与最多 8 首「今日选曲」，支持播放整期或刷新换一批；向下滚动还可浏览「旧日回响」、本地「唱片专栏」，以及 `full` 版接入元数据服务后呈现的「乐坛快讯」。
- **动态主题与字体混排**：支持无需重启页面的实时换色，涵盖品牌色、系统取色、自定义色轮与基于 **CIE-LAB 聚类**的全应用封面取色。内置经过度量校准的**思源宋体 + 思源黑体**混排层级，并可在外观设置中随时切回系统字体。
- **实时预览个性化**：外观、播放页与歌词相关选项统一收拢在「个性化」页面中，配合顶部实时预览窗口，调整效果即时可见。
- **分步首次启动引导**：新安装时依次呈现项目特色欢迎页、必要权限授权、旧备份选择性导入、曲库扫描筛选与常用体验偏好微调，也可随时在「设置 → 欢迎引导」中重新进入。

### 播放、音效与歌词

- **播放体验与听歌统计**：基于 Media3 ExoPlayer 构建前台播放服务，支持滑动封面切歌、弧线展开/收起转场、下拉关闭、底部对称频谱与音质角标。应用会自动记录播放次数、累计时长与每首歌的初听时间，并在听歌统计页中集中呈现。
- **独立音频 DSP 引擎**：内置 64-bit 双精度 10 段参数均衡器（支持预设管理与自定义方案）、0–150% 独立音乐音量，以及三层响度统一（ReplayGain 标签 / 本地缓存 / 实时 ITU-R BS.1770-4 响度测量与防削波软限幅）。关闭音效时音频流零拷贝直通。
- **可调权重的随机播放**：切换至随机模式后长按按钮，可在二维偏好面板中自由调节「风格相似 ↔ 风格跳跃」与「极少听 ↔ 经常听」权重。
- **多格式歌词与逐字动效**：
  - 外挂歌词：支持 `.yrc` / `.qrc` / `.krc` / `.elrc` / `.lrcx` / `.ttml` / `.lrc` / `.tlyric` / `.trans.lrc`，自动识别 UTF-8 / UTF-16 / GB18030 编码，支持 SAF 目录授权与手动导入。
  - 内嵌歌词：支持 ID3v2（`USLT` / `SYLT` / `TXXX`）、FLAC Vorbis Comments、Ogg Vorbis/Opus、MP4/M4A（`©lyr` 与 `----`）。
  - 支持双语译文、可独立开关的透明度歌词景深、逐字渐变扫光与连续波浪 Y 轴上浮、长间奏三点倒计时、点击跳转、时间偏移、单句复制/分享，以及 Flyme 协议状态栏歌词。

### 曲库、搜索与维护工具

- **本地曲库与歌单**：底层采用 SQLite（WAL）统一管理曲目与歌单，支持按歌曲、专辑、艺术家、文件夹浏览与排序；提供独立的曲库扫描规则（最短时长过滤、排除目录与关键词）及可复原回收站。同一首曲目可加入多个歌单，暂时缺失的本地文件会标记为「暂不可用」并在播放时自动跳过，重新扫到后自动恢复。
- **离线拼音搜索**：内置零依赖 ICU 拼音搜索，支持拼音首字母检索、历史记录与来源筛选。
- **备份与崩溃诊断**：支持将外观设置、扫描规则、听歌统计、歌单与音源配置打包导出为 ZIP 并一键还原。应用退至后台时主动回收闲置图片缓存与 JS 运行时；发生异常时由独立 `:crash` 进程承接并记录（包括下次启动时检出的 Native / ANR 静默退出），支持导出自动脱敏的 ZIP 诊断包。

## 版本对比（`full` vs `store`）

两个版本共用同一套应用名称（**Cairn**）与界面结构，默认构建 `full` 版，仅在包名与在线扩展能力上保持隔离：

| 对比项 | `full`（默认 / 完整扩展版） | `store`（纯本地版） |
| --- | --- | --- |
| 应用包名 | `com.litho.cairn` | `com.litho.cairn.store` |
| 定位 | 本地播放 + 可选在线音源与元数据扩展 | 零联网的纯本地音乐播放器 |
| 额外依赖 | OkHttp、QuickJS（仅 `fullImplementation`） | 无 |
| 网络权限 | `INTERNET`、`ACCESS_NETWORK_STATE` | 无（Manifest 强制 `tools:node="remove"`） |
| 外挂歌词权限 | 另含 `MANAGE_EXTERNAL_STORAGE` | 媒体权限 + SAF 目录授权 |
| 在线音源插件 | 兼容 **LX 2.0** `.js` 脚本（汇总仓库 / 直链 / 本地导入） | 不包含 |
| 元数据与缓存 | 自定义元数据服务、在线榜单/导入歌单、音频磁盘缓存 | 仅本地 |

## 构建与测试

### 环境要求

- Android Studio / Gradle `9.6.0`（AGP `9.5.3`）
- JDK `17+`（字节码兼容目标 `Java 11`）
- `minSdk 24`（Android 7.0+） / `compileSdk 37` / `targetSdk 37`

### 常用命令

**Windows PowerShell：**

```powershell
# 运行双版本单元测试（preBuild 会自动校验 version.properties 与 changelog.json）
.\gradlew.bat testFullDebugUnitTest testStoreDebugUnitTest

# 查看由 version.properties 计算出的版本号与渠道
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

参与开发前，建议先阅读 [docs/MD2_UI_GUIDELINES.md](docs/MD2_UI_GUIDELINES.md)、[docs/METADATA_SERVICE.md](docs/METADATA_SERVICE.md) 与 [AGENTS.md](AGENTS.md)。

## 自定义元数据服务（`full` 版可选）

`full` 版**不内置**任何第三方音乐平台接口、密钥、Cookie 或榜单。如需在线搜索、歌词、榜单、歌单导入以及歌曲「原唱」标识，可在「设置 → 在线音源 → 自定义元数据服务」中填写自行部署或合法授权的服务配置（默认留空）。

完整协议、JSON 导入格式、原唱字段（`isOriginal` / `originCoverType`）与 QuickJS 解析脚本说明，请参阅 **[自定义元数据服务文档（docs/METADATA_SERVICE.md）](docs/METADATA_SERVICE.md)**。

<details>
<summary>速览：REST 接口端点、TrackItem 字段与 JS 脚本方法</summary>

### 1. 标准 REST 接口（相对 `baseUrl`）

| 接口 | 方法 | 说明与返回格式 |
| --- | --- | --- |
| `/search?q={keyword}&page={page}&limit={limit}[&platform={platform}]` | `GET` | 返回 `{ "tracks": [TrackItem] }` 或 `[TrackItem]`（兼容 `list` / `data`） |
| `/lyrics?platform={platform}&id={id}` | `GET` | 返回 `{ "lrc": "...", "tlyric": "...", "verbatim": "..." }` |
| `/charts` | `GET` | 返回 `{ "charts": [{ "id", "title", "platform", "description", "coverUrl" }] }` |
| `/charts/{chartId}[?platform={platform}]` | `GET` | 返回 `{ "tracks": [TrackItem] }` |
| `/playlist?url={urlOrId}[&platform={platform}]` | `GET` | 返回 `{ "id", "name", "platform", "tracks": [TrackItem] }` |

`TrackItem` 示例（通过 `isOriginal` / `originCoverType` 控制首页、搜索、歌单及播放队列的「原唱」标签）：

```json
{
  "id": "track_1",
  "platform": "demo",
  "title": "海边散步",
  "artist": "Cairn",
  "album": "Demo",
  "durationMs": 215000,
  "artworkUrl": "https://example.com/cover.jpg",
  "qualities": ["128k", "320k", "flac"],
  "isOriginal": true
}
```

### 2. 沙箱化解析脚本（QuickJS）

在卡片中填写 `script` 时，可通过 `module.exports`、`globalThis.cairnMetadata` 或全局函数导出：

- `search(keyword, page, limit, ctx)`
- `getLyrics(track, ctx)`
- `getCharts(ctx)`
- `getChartDetail(chart, ctx)`
- `importPlaylist(input, ctx)`

更多字段别名、卡片级 `headers` 隔离、`ctx.fetch` / `ctx.crypto` 签名与完整脚本模板见 [docs/METADATA_SERVICE.md](docs/METADATA_SERVICE.md)。

</details>

## 常见问题

**Q：`full` 版和 `store` 版可以同时安装吗？**
可以。`full` 版包名为 `com.litho.cairn`，`store` 版为 `com.litho.cairn.store`，两者数据相互独立。

**Q：安装 `full` 版后为什么搜不到在线歌曲？**
`full` 版默认不内置任何音源或元数据接口。需在「在线音源」中导入 LX 2.0 `.js` 音源插件，并按需配置自定义元数据服务后，在线搜索与榜单才会启用。

**Q：本地同目录的 `.lrc` / `.yrc` 歌词未识别怎么办？**
请确认歌词文件与音频同名（编码支持 UTF-8 / UTF-16 / GB18030），并在「个性化 → 歌词 → 本地歌词目录授权」中授权对应文件夹；`full` 版也可通过所有文件访问权限直接读取。

**Q：开启状态栏歌词后没有显示？**
当前状态栏歌词基于 Flyme 协议实现，需要系统或第三方模块支持对应协议，并已授予 Cairn 通知权限。

**Q：遇到闪退或异常如何反馈？**
崩溃时应用会自动拉起独立的异常报告页，也可随时在「设置 → 运行日志与崩溃诊断」中导出脱敏后的 ZIP 诊断包，在提交 Issue 时附上即可。

## 后续计划

- **播放页横屏适配**：针对平板与横屏手机设计双栏布局，优化封面与歌词的同屏浏览与操作体验。

## 支持与反馈

作者已入驻 [爱发电](https://ifdian.net/a/litho_7)，欢迎关注或支持项目持续维护；使用中遇到问题或有功能建议，欢迎在本仓库提交 Issue。

## 免责声明与许可

- Cairn 仅作为本地音乐播放器框架与技术学习项目开源，**不内置、不提供、也不分发任何受版权保护的音频、歌词、第三方平台接口或音源脚本**。
- 用户自行配置的元数据服务地址与外部插件脚本均由用户自行负责，请务必遵守相关服务条款、著作权法及所在地法律法规。
- 本项目基于 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 开源。

---

<p align="center">Made with ❤️ Gemini <del>&amp; ChatGPT</del></p>
