# Cairn 自定义元数据服务开发与配置指南

本文档面向 **Cairn `full`（完整扩展版）**，说明如何编写、部署与导入自定义元数据服务。

> **架构隔离说明**
> - `store`（纯本地版）不包含任何网络权限、OkHttp 或 QuickJS 运行时，本指南仅适用于 `full` 版。
> - Cairn 本身**不内置、不提供、也不分发**任何第三方音乐平台的私有接口、密钥、Cookie 或音源脚本；所有在线元数据均由用户在「设置 → 在线音源 → 自定义元数据服务」中自行配置。
> - **职责分工**：元数据服务负责**曲目搜索、歌词获取、榜单、歌单导入以及原唱标识等元信息**；实际音频播放直链由用户另行导入的 **LX 2.0 `.js` 音源插件**解析。

---

## 1. 两种接入模式

每张「元数据服务」卡片支持以下两种接入方式之一（若同时填写 `script` 与 `baseUrl`，优先执行 `script`）：

| 模式 | 适用场景 | 必填字段 |
| --- | --- | --- |
| **标准 REST HTTP 服务** | 已有自建或合法授权的后端聚合接口 | `baseUrl`（`http://` 或 `https://`） |
| **沙箱化 JS 解析脚本（QuickJS）** | 无独立后端，直接在客户端沙箱内请求并转换数据 | `script`（非空 JS 脚本） |

---

## 2. 配置 JSON 导入与导出格式

在「自定义元数据服务」页面可通过粘贴 JSON 或选择 `.json` 文件一键导入，支持以下三种顶层格式：

1. 单张服务卡片对象：`{ "id": "...", "name": "...", ... }`
2. 卡片数组：`[ { ... }, { ... } ]`
3. 包装对象：`{ "services": [ ... ] }`（同时兼容 `providers`、`configs`、`data` 键名）

### 2.1 卡片字段说明

```json
{
  "services": [
    {
      "id": "demo-service",
      "name": "示例元数据服务",
      "provider": "custom",
      "baseUrl": "https://api.example.com/music",
      "headers": {
        "Authorization": "Bearer your-token",
        "Referer": "https://example.com/"
      },
      "script": "",
      "enabled": true
    }
  ]
}
```

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `id` | `string` | 否 | 卡片唯一标识；留空时自动生成 UUID。 |
| `name` | `string` | 否 | 显示名称；留空时自动取 `baseUrl` 域名或默认「自定义脚本服务」。 |
| `provider` | `string` | 否 | 平台标识（如 `wy`、`tx`、`kw`、`kg`、`mg`、`custom`，默认 `custom`）。用于搜索筛选以及歌词、榜单详情、歌单导入的优先路由匹配。 |
| `baseUrl` | `string` | 条件必填 | REST 服务根地址（自动去除末尾 `/`），仅允许 `http://` 或 `https://` 并受 `NetworkUrlValidator` 安全校验。与 `script` 至少填一项。 |
| `headers` | `object` | 否 | 卡片级默认请求头键值对（如 `Cookie`、`Referer`、`Authorization`）；兼容顶层快捷字段 `cookie`。仅保存在本机并**仅注入当前卡片**发起的请求。 |
| `script` | `string` | 条件必填 | 运行在 QuickJS 沙箱中的解析脚本。与 `baseUrl` 至少填一项。 |
| `enabled` | `boolean` | 否 | 是否启用，默认 `true`。 |

---

## 3. 标准 REST 接口规范（相对 `baseUrl`）

当卡片未填写 `script` 时，Cairn 会向 `baseUrl` 发起标准 `GET` 请求（默认附带 `Accept: application/json` 与卡片 `headers`）：

| 能力 | 路径与查询参数 | 方法 | 返回结构 |
| --- | --- | --- | --- |
| 曲目搜索 | `/search?q={keyword}&page={page}&limit={limit}[&platform={platform}]` | `GET` | `{ "tracks": [TrackItem] }` 或 `[TrackItem]` |
| 获取歌词 | `/lyrics?platform={platform}&id={id}` | `GET` | `LyricResult` 或 `{ "data": LyricResult }` |
| 榜单列表 | `/charts` | `GET` | `{ "charts": [ChartItem] }` 或 `[ChartItem]` |
| 榜单详情 | `/charts/{chartId}[?platform={platform}]` | `GET` | `{ "tracks": [TrackItem] }` 或 `[TrackItem]` |
| 导入歌单 | `/playlist?url={urlOrId}[&platform={platform}]` | `GET` | `PlaylistResult` 或 `{ "playlist": PlaylistResult }` |

> 列表返回体同样兼容 `list`、`data`、`data.tracks`、`data.list` 等常见包装字段。

---

## 4. 数据模型与字段协议

无论是 REST 接口还是 JS 脚本返回值，Cairn 都按以下统一字段解析。

### 4.1 曲目对象（`TrackItem`）

```json
{
  "id": "track_1001",
  "songId": "track_1001",
  "platform": "demo",
  "title": "海边散步",
  "artist": "Cairn",
  "album": "Demo EP",
  "albumId": "album_01",
  "durationMs": 215000,
  "artworkUrl": "https://example.com/cover.jpg",
  "qualities": ["128k", "320k", "flac"],
  "isOriginal": true
}
```

| 字段 | 类型 | 兼容别名 | 说明 |
| --- | --- | --- | --- |
| `id` | `string` | `songmid`、`songId` | **必填**，平台内歌曲唯一 ID。 |
| `title` | `string` | `name` | **必填**，歌曲名。 |
| `platform` | `string` | `source` | 平台代码；缺省时回退到卡片的 `provider`。 |
| `artist` | `string` | `singer` | 歌手名称（多歌手建议以 ` / ` 分隔）。 |
| `album` | `string` | `albumName` | 专辑名称。 |
| `albumId` | `string` | — | 专辑 ID。 |
| `durationMs` | `number` | `duration` | 时长（毫秒）；若 `duration` 落在 `1..10000` 区间，客户端会自动按秒乘以 `1000` 转换。 |
| `artworkUrl` | `string` | `cover`、`img`、`picUrl`、`coverUrl`、`coverImgUrl` | 封面图地址（`http://` 会自动规范为 `https://`，并经安全校验）。 |
| `songId` | `string` | — | 透传给 LX 音源 `musicInfo` 的辅助歌曲 ID（缺省同 `id`）。 |
| `strMediaMid` | `string` | — | 透传给 LX 音源 `musicInfo` 的媒体标识（可选）。 |
| `hash` | `string` | — | 透传给 LX 音源 `musicInfo` 的文件哈希（可选）。 |
| `copyrightId` | `string` | — | 透传给 LX 音源 `musicInfo` 的版权 ID（可选）。 |
| `qualities` | `string[]` | — | 可用音质列表（如 `128k`、`320k`、`flac`、`flac24bit`），缺省为 `["128k", "320k", "flac"]`。 |
| `isOriginal` | `boolean` | `original` | **原唱标记**，详见下方 4.2 节。 |
| `isCover` | `boolean` | — | 翻唱标记；为 `true` 时视为非原唱。 |
| `originCoverType` | `number` | — | 原曲/翻唱枚举：`1` 表示原唱，`2` 表示翻唱，`0` 表示未知。 |
| `originSongSimpleData` | `object` | — | 原曲引用信息；非空对象时视为翻唱曲目。 |

### 4.2 原唱（`原唱` 标签）元数据规范

Cairn 客户端**不在本地写死原唱关键词猜测逻辑**，搜索列表中的「原唱」标签完全由元数据服务返回的数据驱动：

1. **解析优先级**：
   - `isOriginal`（显式布尔值 `true` / `false`）
   - `original`（显式布尔值 `true` / `false`）
   - `isCover === true` → 判定为 `false`
   - `originCoverType === 1` → `true`；`originCoverType === 2` → `false`
   - `originSongSimpleData` 为非空对象 → `false`
   - 上述字段均未提供时，不显示「原唱」标签。
2. **下载与本地挂接透传**：
   - 当下载或手动挂接一首携带原唱元数据的在线歌曲时，Cairn 会将 `isOriginal` 一并保存在本地文件的 `CairnOnlineMarker` 配对元数据中，确保合并搜索结果与离线检索时原唱标识保持一致。
3. **脚本编写建议**：
   - 若上游接口原生提供原唱/翻唱枚举（例如 `originCoverType`），直接透传 `originCoverType` 或映射为布尔值 `isOriginal` 即可。
   - 若上游接口未提供显式枚举，可在脚本内部按对应平台的数据字段（如版本字段、副标题、分组数组等）判断是否输出 `isOriginal`。

### 4.3 歌词对象（`LyricResult`）

```json
{
  "lrc": "[00:00.00]标准逐行歌词...",
  "tlyric": "[00:00.00]双语译文歌词...",
  "verbatim": "[0,3200](0,400)逐(400,400)字..."
}
```

| 字段 | 兼容别名 | 说明 |
| --- | --- | --- |
| `lrc` | `lyric` | 标准 LRC 歌词文本。 |
| `tlyric` | `translation`、`trans` | 翻译歌词文本。 |
| `verbatim` | `yrc`、`qrc`、`elrc` | 逐字时间戳歌词文本。 |

### 4.4 榜单对象（`ChartItem`）与歌单对象（`PlaylistResult`）

- **`ChartItem`**：`id`（必填）、`title`（兼容 `name`，必填）、`platform`、`platformName`、`description`、可选榜单封面 `coverUrl`（也支持曲目封面字段）与可选内联 `tracks`。每首歌的封面取自对应的 `TrackItem`。
- **`PlaylistResult`**：`id`、`title`（兼容 `name`，必填）、`platform`、`platformName`、`coverUrl`（兼容 `cover`）、`creator`、`description`、`tracks`（`TrackItem[]`）。

---

## 5. 沙箱化解析脚本规范（QuickJS）

在卡片的 `script` 中，可通过 `module.exports`、`globalThis.cairnMetadata` 或全局函数导出任意子集的同步/异步方法（未导出的方法会自动跳过并返回空结果）：

| 方法签名 | 说明与入参 |
| --- | --- |
| `async search(keyword, page, limit, ctx)` | 曲目搜索；返回 `TrackItem[]` 或 `{ tracks: TrackItem[] }`。 |
| `async getLyrics(track, ctx)` | 歌词获取；`track` 包含 `{ id, trackId, platform, title, artist, album, durationMs, artworkUrl }`，返回 `LyricResult \| null`。 |
| `async getCharts(ctx)` | 榜单列表；返回 `ChartItem[]` 或 `{ charts: ChartItem[] }`。 |
| `async getChartDetail(chart, ctx)` | 榜单曲目；`chart` 包含 `{ id, title, platform, platformName, description }`，返回 `TrackItem[]`。 |
| `async importPlaylist(input, ctx)` | 歌单导入；`input` 为用户粘贴的歌单链接或 ID，返回 `PlaylistResult \| null`。 |

### 5.1 注入上下文 `ctx` 能力

- **卡片元信息**：`ctx.name`、`ctx.provider`、`ctx.baseUrl`、`ctx.headers`
- **网络请求**：`await ctx.fetch(url, options)`
  - `options` 可选：`{ method, headers, body }`
  - 支持方法：`GET`、`POST`、`PUT`、`PATCH`、`DELETE`、`HEAD`
  - 请求头自动合并当前卡片 `headers`（请求内显式传入的同名头优先）
  - 返回对象：`{ ok: boolean, status: number, headers: Record<string, string>, body: string, error?: string }`
- **加密与压缩工具（`ctx.crypto`）**：
  - `ctx.crypto.hash(algo, hex)`
  - `ctx.crypto.aes(encrypt, mode, padding, keyHex, ivHex, dataHex)`
  - `ctx.crypto.rsaEncryptHex(dataHex, pubKey, padding)`
  - `ctx.crypto.randomBytesHex(size)`
  - `ctx.crypto.zlibInflateHex(hex)` / `ctx.crypto.zlibDeflateHex(hex)`
- **日志**：`console.log` / `console.warn` / `console.error` 输出到应用诊断日志，并自动经 `LogSanitizer` 脱敏。

### 5.2 最小脚本示例

```js
module.exports = {
  async search(keyword, page, limit, ctx) {
    const base = ctx.baseUrl || 'https://api.example.com/music';
    const url = `${base}/search?q=${encodeURIComponent(keyword)}&page=${page}&limit=${limit}`;
    const res = await ctx.fetch(url);
    if (!res.ok) return [];
    const data = JSON.parse(res.body);
    return (data.tracks || []).map(item => ({
      id: String(item.id),
      platform: ctx.provider || 'custom',
      title: String(item.title || '').trim(),
      artist: String(item.artist || '').trim(),
      album: String(item.album || '').trim(),
      durationMs: Number(item.durationMs || 0),
      artworkUrl: String(item.artworkUrl || ''),
      qualities: item.qualities || ['128k', '320k', 'flac'],
      isOriginal: typeof item.isOriginal === 'boolean' ? item.isOriginal : undefined
    }));
  },

  async getLyrics(track, ctx) {
    const base = ctx.baseUrl || 'https://api.example.com/music';
    const res = await ctx.fetch(`${base}/lyrics?id=${encodeURIComponent(track.id)}`);
    if (!res.ok) return null;
    const data = JSON.parse(res.body);
    return data && (data.lrc || data.tlyric || data.verbatim) ? data : null;
  },

  async getCharts(ctx) {
    const base = ctx.baseUrl || 'https://api.example.com/music';
    const res = await ctx.fetch(`${base}/charts`);
    return res.ok ? JSON.parse(res.body) : [];
  },

  async getChartDetail(chart, ctx) {
    const base = ctx.baseUrl || 'https://api.example.com/music';
    const res = await ctx.fetch(`${base}/charts/${encodeURIComponent(chart.id)}`);
    return res.ok ? JSON.parse(res.body) : [];
  },

  async importPlaylist(input, ctx) {
    const base = ctx.baseUrl || 'https://api.example.com/music';
    const res = await ctx.fetch(`${base}/playlist?url=${encodeURIComponent(input)}`);
    return res.ok ? JSON.parse(res.body) : null;
  }
};
```

---

## 6. 路由策略、运行限制与备份

- **多服务调度**：
  - 搜索时按选定 `platform` 过滤对应 `provider` 卡片并发查询，未指定平台时并发查询所有已启用卡片并交错合并结果。
  - 获取歌词、榜单详情、导入歌单时优先尝试 `provider` 匹配的卡片，失败后依次回退至其余已启用卡片。
- **超时与大小限制**：
  - 元数据脚本单次执行超时：**15 秒**（单卡片搜索整体超时 **16 秒**）。
  - 元数据请求单次响应体上限：**4 MB**（LX 音源插件 HTTP 响应上限为 **2 MB**）。
  - URL 均经过 `NetworkUrlValidator` 校验，拦截非法协议与私网/回环等不安全目标。
- **配置备份与迁移**：
  - 可在「自定义元数据服务」页面单独导出单张或全部卡片 JSON；
  - 也可在「设置 → 备份与恢复」中勾选「元数据服务」随全量配置 ZIP 一并备份或选择性恢复。
