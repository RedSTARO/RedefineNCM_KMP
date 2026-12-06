# AMLL 原生 Compose 移植来源映射（宿主侧）

全屏播放页只有一条渲染路径：原生 Compose。Legacy WebView 渲染器、`player.html`
宿主页、`amllAssets/` 打包资产和 `androidApp/amll-builder/` Node 构建器已于
2026-09-06 删除。

歌词引擎本身（解析、优化器、弹簧、时间线、布局、字级遮罩与强调、分词、减少动态效果、
封面背景）已抽出到独立仓库 AMLL_Jetpack_Compose（本仓库的同名 git 子模块；Gradle 坐标
`com.leejlredstar.amll:amll-compose`）。逐符号的 TypeScript / CSS → Kotlin 映射表，
以及有意保留的平台 API 差异清单，以该仓库的 `docs/AMLL_NATIVE_TRANSLATION.md` 为准，
本文件不再重复，只记录仍留在本仓库的宿主侧部分。

## 固定的来源快照

### AMLL npm 包

| 包 | 版本 | 许可证 |
|---|---:|---|
| `@applemusic-like-lyrics/core` | `0.5.2` | `AGPL-3.0-only` |
| `@applemusic-like-lyrics/lyric` | `1.0.2` | `AGPL-3.0-only` |
| `@applemusic-like-lyrics/ttml` | `1.0.1` | `AGPL-3.0-only` |

上游仓库：<https://github.com/amll-dev/applemusic-like-lyrics>

### RedefineNCM AMLL WebView 宿主

原生实现替换掉的 HTML/JS 宿主，基准固定在 Git 提交
`d3cfaf168d5f605d5bcea265055d84fedf691e6d`：

| 文件 | Git blob |
|---|---|
| `shared/src/commonMain/amllAssets/amll/player.html` | `1aa535041c73522f8b5e435ca1a6854ade91a253` |
| `shared/src/commonMain/amllAssets/amll/style.css` | `427b30db03b20fa596a8683bd3935e86c092948e` |
| `androidApp/amll-builder/entry.js` | `16a704321d594f6e1de5989431c4d98a15c2fe49` |

这些文件已从工作区删除；审计时用
`git show d3cfaf168d5f605d5bcea265055d84fedf691e6d:<path>` 恢复对应内容。

## 宿主页面到本仓库 Compose 的映射

| 旧宿主来源 | Kotlin 位置 | 映射说明 |
|---|---|---|
| `player.html`：`#desktop-back`、`#wiki-info` | `ui/amll/NativeAmllScreen.kt`：`AmllTopActions`；`SongWikiDetailsButton` | 返回和歌曲详情入口直接进入同一公共 Compose 树。 |
| `player.html`：`#wiki-overlay`、`#wiki-dialog`、`.wiki-*` selector 与 `renderSongWiki` | `ui/component/SongWikiDetails.kt`：`SongWikiDetailsSheet`、`WikiDialogContent`、`WikiHero`、`WikiMetadata`、`WikiStatePanel`、`WikiSectionCard` | 颜色 token、桌面/移动/低高度断点、加载/空/错误/内容状态、焦点与关闭交互；`.wiki-hero` 的 `linear-gradient(135deg, …)` 按 CSS magic-corner 投影轴计算，没有用盒子对角线近似。 |
| `player.html`：`setSongDetails`、`setSongWiki*`、media-id guard | `NativeAmllScreen` 的 `SongWikiUiState.scopedTo` 及 `NowPlayingViewModel` 的歌曲详情状态 | 不再经过 JavaScript bridge；仍以当前媒体 ID 丢弃过期结果，切歌关闭详情。 |
| `player.html`：`#bg` | `ui/amll/AmllArtworkBackdrop.kt` | 横屏内嵌歌词与独立歌词页共用封面背景。保留 Material Color Utilities 的 Celebi、Score 和 HCT：最多五个封面色生成暗底和五块小一些的柔边色块；单色封面用同色深浅，不补互补色。播放时各色块沿平滑的随机路径漂移，不按固定路线循环。有可靠 BPM 时只调漂移速度，不逐拍闪动；无数据沿用原速。暂停、离开页面或启用减少动态效果时停止漂移。 |
| `player.html`：`#dynamic-bg` 的视频元素 | `ui/amll/AmllBackdropVideo.kt`、`ui/component/NativeDynamicCoverLayer.kt` 及各平台 actual | 已开启动态封面且当前曲目有可用视频时，独立歌词页在首帧就绪后显示视频，否则保留取色背景。沿用库的 http(s) 判定与遮罩。Android 用 Media3 + `TextureView`，iOS 用位于 Compose 下方的 `AVPlayerLayer` / `UIKitView`（不使用 Compose 模糊），Desktop 用 FFmpeg 解码为 `ImageBitmap`，Web 用 `HTMLVideoElement`。 |
| `player.html`：`#desktop-console` 与全部 `console-*` 元素 | `ui/component/AutoHideMiniPlayerController.kt` | 桌面端曾把播放控制做进 WebView 页内，因为 Compose 层无法盖住 WebView2 子 HWND。现在四端统一使用 Android 的控制岛：标题/艺人、进度与拖动、上一首/播放暂停/下一首、收藏、随机、队列、评论，另有折叠态与歌词详情展开；桌面端的展开态还有一个独占的输出音量滑块（手机端音量由硬件键与系统面板负责）。点击歌词行只跳转，不展开控制岛；点击行间空白或按键才展开。自动收起延时四端统一为 `3600 ms`（Android 基准），桌面端的 30 秒特例已随页内控制台一同删除。 |
| `entry.js`：`LyricPlayer` 初始化、`setCurrentTime`、`setPlaying` | `NativeAmllScreen` 与库的 `AmllPlayerEngine` | Compose 生命周期和 `withFrameNanos` 替代脚本加载、`requestAnimationFrame` 与 bridge 初始化。 |
| `player.html`：`loadEngine`、`signalReady`、`showError`、`setStatus`、`#loading` | `lyric/LyricStateOverlay.kt` | bundle 加载状态不再存在；剩下的加载 / 空 / 错误 / 重试状态由公共 Compose overlay 呈现。 |
| `player.html`：`applyViewportSize()` | `NativeAmllScreen` 的 `BoxWithConstraints` | DOM 显式尺寸写入由 Compose 约束替代。 |
| `player.html`：`@JavascriptInterface`、WebView2 bind、`AmllPage` 全局对象 | — | 宿主通信层整体删除，由 state flow、Compose 状态和直接 Kotlin 回调替代。 |

## 背景随曲目切换

- 横屏与独立歌词页按当前播放项取封面和 BPM。切歌时可保留上一首的颜色直到新封面就绪，再淡入新颜色；旧请求的结果不再改变新歌的背景。补存或替换本地封面会重新取色，即使 URI 不变；本地封面读不到时可回退远程封面，不把远程配色记在本地 URI 下。启用减少动态效果时不做颜色过渡。
- 优先复用已有的音频节拍分析；Android 和桌面可从已下载音频的前 24 秒尝试估计 BPM，否则可使用网易云歌曲百科明确提供的 BPM。缺少可靠数据时仍按默认速度，不另开音频流、不下载节拍模型。
- 只在前台有可见取色背景且歌曲播放时查节拍；同一首歌重新进入可复用短期缓存，下载文件变化后不复用旧文件的本地估计。这个 BPM 只用于漂移，不改变音频播放速度。

### 定向回归

已具备工具链和依赖缓存的环境可先运行离线 JVM 测试：

```sh
./gradlew --offline :shared:jvmTest --tests '*Backdrop*Test' --tests '*PlaybackTempoSourceTest' \
  --tests '*LocalTrackIntroDecoderTest' --tests '*OnsetBeatGridTest' \
  --tests '*DynamicCoverUiStateTest' --tests '*DownloadedSongIndexTest'
```

Android 播放验证用下载目录中的 72 BPM、150 BPM 和无节拍 WAV，分别打开横屏和独立歌词页。
检查快歌比慢歌漂移快、无节拍保持默认速度、暂停或开启减少动态效果时不漂移；再试 A → B → A、
队列中相邻的同一首歌及播放中补存封面。检查旧封面、旧 BPM 或迟到的视频首帧不会接管背景。

## 许可证

本仓库中从 AMLL 翻译或改编而来的 Kotlin 文件带有
`SPDX-License-Identifier: AGPL-3.0-only` 标记。版权与修改说明见
[`THIRD_PARTY_NOTICES.md`](../THIRD_PARTY_NOTICES.md)，完整许可证文本见
[`LICENSES/AGPL-3.0-only.txt`](../LICENSES/AGPL-3.0-only.txt)。Desktop 发布包会把
完整 [`LICENSES/`](../LICENSES/) 目录与该 notice 一并写入应用资源。
