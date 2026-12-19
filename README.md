# Cairn

一款基于 **Kotlin + XML Views + Material Design 2** 打造的轻量级 Android 音乐播放器，追求**极速冷启动**与**极低后台内存占用（< 50MB）**。

## 界面与功能结构

- **底栏三板块**：
  - **主页**：时间问候语（仅主页展示）、快捷入口（我喜欢的 / 全部随机）、本地「为你推荐」、插件榜单（若插件支持）以及底部居中音源标注（启用插件时展示）。
  - **曲库**：四维度本地音乐管理（歌曲 / 专辑 / 艺术家 / 文件夹），支持排序与本地媒体扫描。
  - **我的**：竖向歌单列表（置顶「我喜欢的」，支持新建、重命名、删除并自动记住滚动位置）；底部提供设置入口（未满屏时吸底，满屏后随列表滚动），点击进入独立的设置界面（音源插件管理、状态栏歌词、本地扫描、深色模式、缓存清理、关于）。
- **顶栏与独立搜索**：
  - 顶栏标题在主页显示 **Cairn**，曲库/我的页面分别显示当前页面名称；右侧固定搜索按钮并随当前页面切换高频工具（定时关闭 / 排序与扫描 / 新建歌单）。
  - 点击搜索进入独立搜索界面：顶栏为搜索输入框，未输入时展示历史搜索记录，输入时展示本地与插件聚合搜索结果。

## 版本规划

Cairn 通过 Gradle Product Flavors 提供两个物理隔离的构建版本（应用名称与主界面结构保持一致，仅包名与在线插件能力区分）：

### `store` 版（应用市场版）
纯粹、零广告、**零联网权限（无 `INTERNET` 权限）** 的发烧级本地音乐播放器：
- 完善的本地音乐库管理（标签、文件夹、专辑、艺术家）
- 内嵌歌词与外挂歌词解析显示
- 状态栏歌词支持
- 极简 Material Design 2 界面与流畅交互

### `full` 版（GitHub 完整版）
在完整本地播放能力基础上扩展在线音源生态：
- 集成轻量级 JS 引擎（QuickJS），按需懒加载、空闲自动释放内存
- 兼容开源 JS 音源插件体系
- 支持多源聚合搜索与在线播放
- 在线歌曲与本地歌曲无缝纳入统一歌单体系

## 核心设计目标

- **极速冷启动**：纯原生 XML Views + 精简初始化链路，拒绝启动期非必要依赖
- **极低后台占用**：后台播放目标内存 `< 50MB`，UI 退后台主动回收图片与运行时缓存
- **物理级版本隔离**：`store` 版不打包任何网络库、JS 引擎或联网权限

## 构建与测试

```bash
# 运行双版本单元测试
./gradlew testStoreDebugUnitTest testFullDebugUnitTest

# 构建商店版（零联网权限）
./gradlew assembleStoreDebug

# 构建 GitHub 完整版（含 JS 插件支持）
./gradlew assembleFullDebug
```

## 开发进度

- [x] 项目初始化
- [x] `store` / `full` 双 Flavor 隔离骨架与零联网权限校验
- [x] 统一曲目/歌单 SQLite(WAL) 数据模型与本地音乐扫描
- [x] Media3 播放核心（`ResolvingDataSource` 动态解析在线直链）与前台播放服务
- [x] MD2 主界面重构（主页 / 曲库 / 我的三 Tab、独立搜索页、有界水波纹与状态着色修复）
- [x] 外挂 `.lrc` / 内嵌标签（ID3v2 USLT & FLAC Vorbis）歌词解析与状态栏歌词（Flyme 协议）
- [x] `full` 版 QuickJS 轻量插件引擎、插件管理与自定义元数据服务接入

## 自定义元数据服务接口（`full` 版可选）

`full` 版不内置任何第三方音乐平台接口、密钥、Cookie 或热门榜单。如需使用在线搜索、歌词、榜单或歌单导入，可在「在线音源 -> 自定义元数据服务」中填写你自行部署或合法授权的服务 Base URL（默认留空）：

| 接口 | 方法 | 说明与返回格式 |
| --- | --- | --- |
| `/search?q={keyword}&page={page}&limit={limit}[&platform={platform}]` | `GET` | 返回 `{ "tracks": [TrackItem] }` 或 `[TrackItem]` |
| `/lyrics?platform={platform}&id={id}` | `GET` | 返回 `{ "lrc": "...", "tlyric": "...", "verbatim": "..." }` |
| `/charts` | `GET` | 返回 `{ "charts": [{ "id", "title", "platform", "description" }] }` |
| `/charts/{chartId}[?platform={platform}]` | `GET` | 返回 `{ "tracks": [TrackItem] }` |
| `/playlist?url={urlOrId}[&platform={platform}]` | `GET` | 返回 `{ "id", "name", "platform", "tracks": [TrackItem] }` |

`TrackItem` 字段示例：`{ "id": "track_1", "platform": "demo", "title": "...", "artist": "...", "album": "...", "durationMs": 215000, "artworkUrl": "https://..." }`。

每张服务商卡片还支持直接配置 `headers`（如 `Cookie` / `Referer` / `Token`，仅保存在本机并仅注入对应卡片的请求）与沙箱化解析 `script`（JS，可导出 `search(keyword, page, limit, ctx)`、`getLyrics(track, ctx)`、`getCharts(ctx)`、`getChartDetail(chart, ctx)`、`importPlaylist(input, ctx)`，通过 `ctx.fetch` 发起受 `NetworkUrlValidator` 保护的网络请求），并支持单对象 / 数组 / `{ "services": [...] }` 一键 JSON 导入。

## 免责声明与许可

- Cairn 仅作为本地音乐播放器框架与技术学习项目开源，**不内置、不提供、也不分发任何受版权保护的音频、歌词、第三方平台接口或音源脚本**。
- 用户自行配置的元数据服务地址与外部插件脚本均由用户自行负责，请务必遵守相关服务条款、著作权法及所在地法律法规。
- 本项目基于 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 开源。
