# AGENTS.md — RedefineNCM KMP (Kotlin Multiplatform)

Guidance for AI coding agents working in this repository. **This document is the
authoritative target specification.** It describes the architecture the project is
converging toward, the decisions that have been locked in, and — in one bounded section
near the end (["Current divergence from this spec"](#current-divergence-from-this-spec)) —
the ways the code on disk does not yet match it.

> **Read this first, then read [`../RedefineNCM/AGENTS.md`](../RedefineNCM/AGENTS.md).**
> The original Android app is the reference implementation for feature behavior.

> ⚠️ **This document distinguishes _decision_ from _fact_.** Architecture decisions (which
> targets, which source-set names, which library replaces which) are made here and are
> binding. External facts that this environment cannot verify — chiefly "what is the latest
> published version of library X" — are **never asserted**. Where a version must be chosen,
> the doc says so and defers to a verification pass. The previous version of this file
> asserted aspiration as fact (claimed dependencies, versions, and SQLDelight that do not
> exist); that is the failure mode this rewrite exists to prevent. Do not reintroduce it.

## 实操约束（Git）

- **直接提交并推送到 `main`。** 常规改动不要新建分支、不要开 PR——本仓库的既定流程就是所有提交
  直接落在 `main` 上。这条**优先于**"在默认分支上要先开分支"的通用助手习惯：在这个仓库里不适用。
- 遇到分支同步/提交历史冲突时，优先使用 `git rebase` 处理冲突，不允许默认走 `git merge` 方式。未明确要求保留合并提交时，统一走 rebase 方案。

---

## What this is

RedefineNCM KMP is a Kotlin Multiplatform port of the original Android-only
[RedefineNCM](https://github.com/RedSTARO/RedefineNCM) — a third-party **NetEase Cloud Music
(网易云音乐)** client. The original Android codebase is in the sibling `../RedefineNCM`
directory and is the reference for feature behavior, API encoding, and UI/interaction design.

Targets, in priority order:

| Target | Priority | Distinguishing platform feature |
|---|---|---|
| **Android** | P0 | Live-update **notification** lyric (`MediaStyle` / custom notification) |
| **iOS** | P0 | **Live Activities → 灵动岛 (Dynamic Island)** + Lock Screen lyric |
| **Desktop / JVM** | P0 | **Floating always-on-top desktop-lyrics window** + **Windows SMTC** (System Media Transport Controls); MPRIS on Linux, MPNowPlayingInfoCenter on macOS |
| **Web / WASM** | P3 (enabled) | Browser audio + Media Session, OPFS offline downloads, in-page/system lyric surface |

**NetEase transport decision (2026-11-13, supersedes the older server assumptions below):**
Android, iOS and Desktop/JVM use a Kotlin/KMP protocol port of
[NeteaseCloudMusicApiEnhanced/api-enhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced)
at `4a7d557326d16d2f1e5172ee69c9471eb3a50173`, through the existing Ktor platform engines. No Node,
JavaScript engine, WebView, HTTP listener or separate NetEase API server is used on native targets.
`NativeNcmEngine` is an in-process adapter preserving `NCMApi`'s methods/DTOs; its
`native-ncm.invalid` address is a routing label and is never resolved over the network. Native
accounts have no server editor and ignore (but do not delete) the legacy `server` preference.
Web/WASM alone retains the configurable NetEase HTTP API server because of browser CORS and
forbidden-header restrictions. QQ Music still uses its separate gateway, including cleartext
LAN/localhost access. The native scope is the app's endpoint allowlist, not every upstream route.
Implementation, security boundaries and verification instructions: [docs/NATIVE_NETEASE_API.md](docs/NATIVE_NETEASE_API.md).

### Active goals driving current work

1. Keep all four enabled targets behaviorally aligned as common features evolve.
2. Per-platform "now playing" surfaces: Android notification → **iOS Dynamic Island**,
   **desktop floating lyric window**, **Windows media protocol (SMTC)**.
3. **Material 3 Expressive** UI, applied consistently here **and** kept aligned in the
   original Android repo.
4. **Upgrade all dependencies to latest** — see [Dependency management](#dependency-management).
   This is a *verified* pass (check Maven Central / release notes); it must also **converge
   the two repos' shared versions** (Kotlin, coroutines, serialization, AGP), which are
   currently skewed.
5. **Aggregate multiple music providers** (NetEase first, QQ Music second) — see
   [D6](#d6--multiple-music-providers-keyed-by-provider--planned-recorded-2026-08-20).
   Start with the provider-neutral domain model; it is worth doing before any second provider
   exists.

---

## Locked architecture decisions

These were ambiguous or contradicted by the prior doc. They are now decided. Do not
re-litigate without recording a new decision here.

### D1 — Desktop source set is `jvmMain` (not `desktopMain`)

`shared/build.gradle.kts` declares the desktop target as a **bare `jvm()`**, so the Kotlin
Gradle plugin names the source set **`jvmMain`** (and `jvmTest`). The `desktopMain/` and
`desktopTest/` directories present on disk are **dead, byte-identical duplicates** and must
be deleted. All desktop-specific code lives in `jvmMain/`. (If a future change switches to
`jvm("desktop")`, do the rename in one commit and update this decision — do not leave both.)

### D2 — `wasmJs` browser target is enabled — **DONE (updated 2026-07-11)**

`shared/build.gradle.kts` declares `wasmJs { browser(); binaries.executable() }` and compiles
`wasmJsMain/` as the fourth production target. Web uses the same common Compose screens,
navigation, repository, queue invariant, settings and download orchestration as the native
targets. Platform actuals provide `HTMLAudioElement` playback, Media Session transport controls,
browser-history back handling, browser-storage-backed SQLDelight queries, OPFS downloads and
offline playback, palette extraction, settings import/export, and a visible lyric surface. Web
also bundles Noto Sans SC and preloads it before exposing the Compose canvas, because CanvasKit
cannot rely on host CJK fonts for dynamic Chinese song titles and lyrics.

The boot page in `wasmJsMain/resources/index.html` owns the time before the app draws. It warms
the font cache with a 30-second stall limit; a failed warm-up is logged and never blocks the start,
because the app loads the font again itself. Until the bundle's own code runs, any error or
unhandled rejection means the bundle or its WebAssembly did not load, and the page shows a reload
button (a `WebAssembly.CompileError` says the browser cannot run the app). After that only an
exception thrown by the app's start or an uncaught exception counts. Showing the app wins over a
failure already on screen, except an exception thrown by the app's own start, which is final: the
app behind it would be half built. The processed `index.html` loads `redefinencm.js?v=<commit>`,
so a browser holding an older entry script cannot ask for WebAssembly files a new deployment
removed; `index.html` itself should still be served with `Cache-Control: no-cache`.
`WebBootPageTest` runs the page's own script through `shared/karma.config.d/web-boot.js`.

The in-page lyric pill (`WebLyricSurface`) stays off the Now Playing and lyric pages, which show
the same thing full size, sits at the bottom above the navigation and the mini player below 600
px, and is hidden from screen readers (decided 2026-10-21): the page and the tab title already
carry the track, and announcing every line talked over everything else.

Page lifecycle is a locked behavior: `pagehide` and `beforeunload` pause playback, and pausing
invalidates an in-flight stream-URL lookup, otherwise a late response can start audio after the
page has been left. A tab that is only hidden keeps playing: pausing on `visibilitychange` stopped
the music whenever the user switched tabs or minimised the browser, and the owner chose background
playback on 2026-09-19 (docs/UI_UX_AUDIT.md M1). Mobile browsers may still suspend a hidden page.

### D3 — Local cache is SQLDelight — **DONE (updated 2026-07-13)**

The original caches via Room (cache-then-network). The KMP replacement is **SQLDelight**, now
fully wired: plugin + 12 `.sq` tables under `shared/src/commonMain/sqldelight/` (user detail /
user level / user playlist / playlist detail / playlist tracks / recommend ×2 / lyric / comment /
**PlayerStatus** / **DownloadQueue** / **LocalLibrary**) + `DatabaseDriverFactory` expect/actuals
(android/native/sqlite/browser storage). `Repository`
implements cache-then-network for all cached endpoints and persists/restores the play queue
via the `PlayerStatus` table. Schema version 5 includes formal `1.sqm` to `4.sqm` migrations
for the playlist detail/tracks, comment, player-status, user-level, download-queue and local-library
tables; platform drivers must use `AppDatabase.Schema` migrations rather than ad-hoc `onOpen` table
creation. The browser driver accepts only single-key JSON tables and lists every statement it
supports, so a new table must be registered there as well.

Android differs from the platform defaults in two ways. A database SQLite reports corrupt is not
deleted: `SetAsideOnCorruption` renames it the way the desktop's start-over does
(`<name>.<yyyyMMdd-HHmmss>[-n].bak`, `putDatabaseAside` in `javaIoMain`) and copies the local
library into the next database when it can still be read from the old file. Rows are read through
32 MiB cursor windows instead of 2 MiB, because the local library and the saved queue are one row
each; below API 28, which ignores the driver's window size, the process-wide size is set instead.

The Home/user-playlist profile hero follows the same cache-then-network contract: cached user
detail and level data render immediately in the status surface below the avatar, remain visible
while the network refresh runs, and are replaced only by a valid network response.

Disposable JSON responses in the nine `Cached*` tables share `MetadataCache`: a default 128 MiB
UTF-8 payload budget (64/128/256/512 MiB selectable in Settings) and a 4096-entry cap. Access order
is tracked within the process; legacy rows have no access timestamps. Oversized responses still
render but are not cached. Settings reports the payload size and can clear those tables, never
`LocalLibrary`, `PlayerStatus`, `DownloadQueue`, or downloaded audio. Clearing reuses SQLite pages
without promising that the database file shrinks; the browser's storage quota may be lower.
All cache writes must pass through this manager. Cache maintenance queries add no schema tables.

### D4 — The lyric surface is a capability interface; the transport surface is not shared — **(updated 2026-09-08)**

The two surfaces are wired differently, and the old wording here described both as "one common
contract, four platform actuals". That was true of neither.

**Lyric display — `notification/LyricSurface`.** `commonMain` owns three interfaces, and a
target implements the one matching what it can do:

- `LyricSurface` — `updateLyric(...)`, `clearFocus()`, `reset()`. Every target.
- `OptionalLyricSurface` — adds `settingLabel` and `setEnabled()`, for a surface Settings can
  switch off. Android's extra notification and the desktop window.
- `WindowedLyricSurface` — adds `setLocked()` and `setAlignment()`, for a surface that is a
  window of its own. Desktop only.

`expect val lyricSurface: LyricSurface` is the entry point; Settings tests it with `as?`. This
replaced an `expect object` carrying every capability, which forced three targets to declare
stub members for what they cannot do. **Do not add a capability to `LyricSurface` that only one
target has** — that is how the stubs came back last time. Add an interface.

Each target's own extras stay off the interfaces and on its object: `DesktopLyricWindow` owns
the window's visibility, lock and alignment flows, `AndroidLyricNotification` owns `init()`, and
`IosLiveActivity` owns `liveActivityData` and its observer.

**Transport controls — not one contract.** Android, iOS and the browser drive the OS transport
from inside their own players, because that is where the playback state is first-hand: ExoPlayer
keeps its `MediaSession`, `IosAVPlayer` writes `MPNowPlayingInfoCenter` and installs
`MPRemoteCommandCenter` targets, and `WebPlatformPlayer` writes the Media Session and installs
its action handlers. Only the desktop needs a channel, because its JVM player has no OS
transport: `jvmMain/smtc/MediaControlsIntegrator` holds `MediaControlMetadata` and
`DesktopMediaControls` picks the host's backend to observe it.

`commonMain/smtc/MediaControlsSink` and `expect val osMediaControls` express that: the desktop's
is the integrator, and `nonDesktopMain`'s does nothing. The view model calls it unconditionally
and only the desktop acts on it.

| Platform | Lyric surface | Transport surface |
|---|---|---|
| Android | `AndroidLyricNotification` — live-update `Notification` on a channel (`OptionalLyricSurface`) | Media3 `MediaSession`, inside `ExoPlayerPlatformPlayer` |
| iOS | `IosLiveActivity` — ActivityKit Live Activity → Dynamic Island + Lock Screen (`LyricSurface`) | `MPNowPlayingInfoCenter` / `MPRemoteCommandCenter`, inside `IosAVPlayer` |
| Desktop (JVM) | `DesktopLyricWindow` — frameless, always-on-top Compose window (`WindowedLyricSurface`) | Windows SMTC (JNA/COM), MPRIS (D-Bus), macOS now-playing — all observing `MediaControlsIntegrator` |
| Web (WASM) | `WebLyricSurface` — in-page lyric element (`LyricSurface`) | Browser Media Session metadata/actions, inside `WebPlatformPlayer` |

**iOS bridge pattern (updated decision, 2026-07-10):** Kotlin does **not** call ActivityKit
directly. `IosLiveActivity` exposes `LiveActivityData` to the Swift main-app bridge, which
serially starts/updates/ends the ActivityKit activity. The `LyricWidget` extension renders the
resulting `ContentState`. Its `LyricActivityAttributes` lives in `iosApp/LiveActivityShared/`,
a synchronized folder in **both** Xcode targets — the app and the extension must agree on
`ContentState` field for field, and it used to be hand-mirrored in two files. Text does not
require an App Group. An App Group is only needed if artwork is later shared with the extension
through a file cache.

**Live Activity lifetime (decided 2026-10-21).** One the person swipes away is not started again
until another track plays. One the system ended (its eight-hour limit) is replaced at the next
update while playing in the foreground, or when the app comes back to the foreground. Updates go
out when the line, the play state or the track changes, after a seek, and once a minute while
playing: the widget moves the progress bar itself from the update's start time. An update sent
while playing goes stale after 90 seconds, and the widget shows a stale activity as paused, so
one left behind by an app that died does not claim to play; the app ends its activities when it
is closed while it runs. `ContentState` fields added later are optional, so an activity started
by an older build keeps decoding after an update.

### D5 — Full-screen AMLL is one route with one native Compose renderer — **DONE (updated 2026-09-06)**

`AmllPlayerScreen` is the only full-screen navigation route and it renders `NativeAmllScreen` on
every target. **There is no WebView anywhere in this project.** The Legacy AMLL WebView renderer
— Android System WebView, Windows x64 WebView2 (`WebviewJna`), iOS `WKWebView` — the
`amllAssets/amll/player.html` bundle it drove, the `AmllBridge.*` argument encoding, the
`androidApp/amll-builder/` Node builder, the `useNativeAmllRenderer` setting and its backup
field were all removed on 2026-09-06. Do not reintroduce a WebView, an HTML lyric host, a
renderer preference, or a second *lyric* destination. The pre-migration `FullLyricScreen` and
`NowPlayingScreen` stay removed; the Now Playing entry page below is a new surface, not their
return.

The lyric engine lives in a **separate repository**,
[`RedSTARO/AMLL_Jetpack_Compose`](https://github.com/RedSTARO/AMLL_Jetpack_Compose), vendored as
the git submodule `AMLL_Jetpack_Compose/` and consumed as a Gradle composite build:
`settings.gradle.kts` calls `includeBuild("AMLL_Jetpack_Compose")` and `:shared` depends on the
`com.leejlredstar.amll:amll-compose` coordinate, which Gradle substitutes with the local project.
A fresh clone needs `git submodule update --init`; the settings script fails with that hint when
the directory is empty. Changes to the engine are made *inside* the submodule, committed and
pushed there, and then the new submodule pointer is committed here — never edit the engine
through this repository's history.
`TYPESAFE_PROJECT_ACCESSORS` does not generate accessors for included builds, so that coordinate
— not a `projects.*` accessor — is the dependency notation. Kotlin, Compose Multiplatform, AGP
and the target set must stay identical in both catalogs: an included build only substitutes when
both sides publish the same Kotlin target variants.

The library owns the lyric model and the renderer: LRC/YRC/TTML parsing (`LyricParser`,
`TtmlLyricParser`), AMLL's optimizer and grouping, the spring/timeline/layout engine, the
word-level mask/emphasis/ruby renderer, platform word and grapheme segmentation, the
reduced-motion system read, the browser DOM event bridge, and the artwork background stack.
This repository owns everything app-shaped: `NativeAmllScreen` as the composition root,
`NowPlayingViewModel` wiring, the song-details surface, the control island, and
`NativeDynamicCoverLayer`. Two host couplings are deliberately inverted — `AmllBackground` takes
an `AmllDynamicCoverLayer` slot instead of importing the app's video leaf, and the viewport uses
the library's own `amllComposeWheelDeltaMode` expect/actual instead of the app's `getPlatform()`.
Do not re-couple them.

The renderer consumes media-ID-scoped `NowPlayingViewModel` state, lyric source policy and
favorite state. Late state must stay scoped to the current media ID.

The playback control island (`AutoHideMiniPlayerController`) is one common Compose surface on all
four targets, and the Android presentation is the baseline: the same 3.6-second auto-hide on
every platform. Its one desktop-only element is the output volume row of the expanded island,
a slider dedicated to volume between the playback card and the action pill: phones leave
volume to the hardware keys and the system panel, while the full-screen lyric page covers the
desktop main window's volume strip. Clicking a lyric line seeks and nothing else; the island
expands on a click or tap between lines, on keyboard input, and from its own collapsed bar.
On Android, the artwork remains edge to edge and synced and untimed lyrics can scroll behind the
visible, transparent status bar. The close button and control island stay in their safe panes;
lyrics still avoid cutouts, window captions, the bottom gesture/navigation area, and opaque hinges.
Portrait Android windows cap the synced lyric base font at 36 dp so an unfolded inner screen does
not get oversized type; landscape keeps AMLL's defaults. A system-cancelled touch never seeks to a
lyric line.
Desktop's former 30-second timeout belonged to the in-page `#desktop-console`,
which existed only because Compose could not draw above the WebView2 child HWND; it went with
the page. `DesktopOverlayWindow` was that same workaround and is removed — desktop uses normal
Compose transitions, the in-scene snackbar host, and `ModalWideNavigationRail`.

Dynamic video is the only intentionally narrow platform leaf:
`NativeDynamicCoverLayer` is an expect/actual composable inside the shared artwork slot.
Android uses Media3 with a `TextureView`, iOS uses `AVPlayerLayer` inside `UIKitView`,
Desktop/JVM decodes FFmpeg frames into Compose `ImageBitmap`, and Web/WASM hosts an
`HTMLVideoElement` beneath the CanvasKit scene. Dynamic-cover capability must never decide
renderer availability, renderer selection, Desktop overlay ownership, or navigation routing.

### D6 — Multiple music providers, keyed by provider — **IN PROGRESS (recorded 2026-08-20, updated 2026-09-24)**

The app aggregates more than one music service. NetEase Cloud Music is the first; QQ Music is
the second. The decisions below are settled; the work is not started.

**Identity.** A track, playlist, album or user is identified by a `(provider, rawId)` pair,
serialized as `"ncm:123456"`. `MediaInfo.id` is already a `String`, so the player and the
`placeholderUri` → `StreamUrlResolver` indirection carry composite ids unchanged — the player
never sees a real stream URL and must not learn what a provider is. Roughly fifty call sites
currently assume a numeric id (`toLongOrNull()`, `songId: Long`); those are the migration
surface, not the design.

**Credentials are keyed by provider, not by account.** One signed-in account per provider.
`SettingKeys.COOKIE` / `SettingKeys.SERVER` become per-provider entries. Multiple accounts of
the *same* provider are explicitly out of scope; do not add an account dimension to the
credential store to "future-proof" it.

**Both library views ship, and the choice is a setting.** A unified library that merges every
provider, and per-provider tabs. Neither is the default-and-only view. This means the domain
model must carry provider identity all the way to the UI, because rows in the merged view have
to say where they came from.

**The UI must not bind to a provider's DTOs.** As of 2026-09-23 fourteen files under `ui/` and
`viewmodel/` import `data.api.dto` directly and read NetEase-shaped fields such as `song.al.picUrl`
(the count was eight when this was written; the artist, album and daily-songs pages added to it). A
provider-neutral domain model (`Track`, `Playlist`, `Album`, `UserProfile`) is mapped at the
`Repository` boundary, and provider clients sit behind one interface. This is worth doing on its
own merits and does not depend on QQ Music shipping.

**Cached tables are keyed by provider.** Every `song_id INTEGER` cache table gains a provider
column and a composite key over a text id; two providers' id spaces would otherwise collide
silently. Existing rows migrate to `provider = 'ncm'`. This and the credential move are the only
steps in the plan that can destroy real user data, and they carry over a year of it.

**Three existing contracts become provider-conditional and must not be quietly broken:**

- The shuffle / queue ordering invariant below still holds for a queue mixing providers.
- The lyric source-mode privacy gate is currently a closed policy over two sources, where
  `BACKEND_ONLY` must never *read or request* the other. Extending it to N providers is a
  redesign of that policy, not a new enum entry.
- The playback reporting contract is NetEase-specific. It must not fire for another provider's
  tracks.

**Backend.** QQ Music has no public API, so it needs a self-hosted service, the same shape as
the NeteaseCloudMusicApi server this app already points at. Surveyed 2026-08-20 and again on
2026-09-22:

| Project | Stars | Last push | Shape | License |
| --- | --- | --- | --- | --- |
| `L-1124/QQMusicApi` | 489 | 2026-09 (v0.7.3) | Python library + FastAPI gateway under `web/` | GPL-3.0 |
| `Rain120/qq-music-api` | 1082 | 2026-09 | Koa2 HTTP server (TS) | MIT |
| `jsososo/QQMusicApi` | 1625 | 2024-06 | Express HTTP server | GPL-3.0 |

`Rain120/qq-music-api` was the first pick (2026-08-20) and was replaced on 2026-09-22 by the
`L-1124/QQMusicApi` web gateway. Rain120 could not take a per-request credential without a fork,
sent a hardcoded `sign`, and its 2026 pushes were README and search fixes. The L-1124 gateway
reads the caller's account from request cookies ("Cookie 中显式传入的登录凭证始终优先"), computes
the real `zzc` sign, decrypts QRC, logs in by QR code for QQ and WeChat, renews credentials, and
runs natively on Windows. `jsososo/QQMusicApi` has the most stars but has not been pushed to in
over two years.

The backend runs as a separate process reached over HTTP, so its GPL does not reach this
AGPL-3.0-only app. Its Python source is a protocol reference only; nothing is ported from it.

Two limits are properties of the services, not of this design: these APIs are unofficial and
break without notice, and paid tracks cannot be streamed without an entitled account. Neither is
a reason to change the plan; both are reasons not to promise coverage.

**The gateway is deployed locally (2026-09-22).** `L-1124/QQMusicApi` is cloned at
`E:\Repo\QQMusicApi` and runs natively on Windows (Python 3.14, `uv sync --group web --no-dev`,
`uv run --no-sync web/run.py`) on `127.0.0.1:8080`, which is the app's default QQ backend address.
It answers on the IPv4 loopback, so the IPv6-only trap of the earlier WSL deployment is gone. An
Android device reaches it over `adb reverse tcp:8080 tcp:8080`. Deployment, the routes the app
uses and the credential form are written up in
[docs/qq-music-gateway.md](docs/qq-music-gateway.md). The earlier Rain120 deployment in WSL on
port 3200 is no longer used; an install that saved `http://localhost:3200` explicitly needs the
address changed.

Measured against the live gateway on 2026-09-22, signed out:

| Capability | Route | Anonymous result |
| --- | --- | --- |
| Search | `/search/search_by_type?keyword=&search_type=0` | works |
| Playlist detail | `/songlist/{id}/detail?num=200&page=` | works, paged, `hasmore` flags the rest |
| Lyrics | `/song/{mid}/lyric?trans=true&roma=true` | works — LRC plus `trans`/`roma`; `qrc=true` gives word timing |
| Stream URL | `/song/{mid}/url?file_type=13` | a VIP-tagged track (`pay_month=1`) resolved at MP3 128 |
| Stream URL | `/song/{mid}/url?file_type=7` | an indie upload answered `result 104003`, no path at any tier |

The gateway returns a bare CDN path (`purl`); the client prefixes
`https://dl.stream.qqmusic.qq.com/`, the one host that answered it with `206 audio/mpeg` (the
SDK's `isure.stream` fallback and every `sip` host from `/song/get_cdn_dispatch` answered 403).
What an account unlocks above 128 has not been measured, and a non-VIP account is not expected to
lift the VIP wall.

**The credential is held by the app and sent per request, and the gateway honours it.** The app
stores the QQ account beside the NetEase cookie under `qqCookie`, in the gateway's own cookie form
(`musicid=…; musickey=…; refresh_token=…; refresh_key=…; …`), and sends it as a `Cookie` header on
every QQ request. The gateway reads exactly those names (`web/src/core/auth.py`): `musicid` and
`musickey` are required together, the rest let it renew the key. That is the right architecture
rather than installing a credential into the gateway: one gateway serves several clients, and it
is the only way the Android build can sign in at all. The gateway does not read the cookie names
`y.qq.com` sets in a browser, so `QQCredential` translates a pasted browser cookie (`uin`,
`qm_keyst`, the `psrf_*` and `wx*` pairs) and the gateway's `Credential` JSON into the stored form.

The gateway keeps alive only the accounts installed in its own pool, so an account sent per
request is the caller's to renew. `QQCredentialRenewer` asks `/login/check_expired` once per stored
credential (not once per process) before the first QQ call that uses it, and renews once per
credential when the gateway refuses a signed-in request with 401, which is then sent again. The
answer of `/login/refresh_credential` is written with the slot's compare-and-write against the
value the renewal started from, so a renewal that raced a sign-out or an account switch is dropped.
Web/WASM cannot set a `Cookie` header from `fetch`, and the gateway takes the credential nowhere
else, so the Web build stays anonymous towards QQ: it offers no QQ sign-in, says why on the accounts
page, and never sends the header. The stored form also carries the account's encrypted UIN under
`encrypt_uin`, a name the gateway ignores, so the accounts page can name the account from
`/user/{euin}/homepage`.

Shape notes for the client: every answer is `{code, msg, data}` with `code == 0` on success and
`401 {"code": -1}` for an account-only route; enumerated parameters are integers (`search_type=0`,
`file_type` 7 FLAC / 12 MP3 320 / 13 MP3 128 / 15 AAC 96); search and playlist rows share one
`Song` shape whose `album.mid` may be empty with the cover under `album.pmid` instead.

The gateway's boolean routes encode true as `code:0, data:null` and false as HTTP 200 with
`code:-1, data:null`. The expiry check must interpret that route-specific convention and reject
missing codes or transport failures. Credential responses use `encrypt_uin` and `login_type`
(`response_model_by_alias=False`); accept camelCase aliases for pasted SDK JSON too. Anonymous
transports must never check or refresh credentials against the gateway's default account.

**Order of work.** The neutral domain model comes first — it is the keystone, it is useful with
or without QQ Music, and it removes an existing coupling. Provider abstraction follows, then the
schema and credential migrations, then aggregation UX, then the QQ Music client itself.

**Shipped so far (2026-08-27, backend switched 2026-09-22, extended 2026-09-23).** `ProviderItemId`,
`MusicProvider` and `MusicProviderRegistry`, a `NeteaseProvider` adapter over the untouched
`Repository`, a `QQProvider` over the L-1124 gateway, provider dispatch in all four platform stream
resolvers, provider-neutral search end to end, a login page per provider, and — from the
2026-09-23 decisions below — provider capabilities, one registration per provider, an accounts page,
QQ lyrics, per-provider search paging, a same-song merge, a provider-neutral local library, and
user-confirmed source switching.

**Capabilities (2026-09-23).** `MusicProvider.capabilities` is a set of `ProviderCapability`
(lyric, like, comments, song wiki, credits, dynamic cover, download, share link, playback
reporting). `NowPlayingViewModel` asks `MusicProviderRegistry.capabilitiesOf(mediaId)` before each
NetEase-era feature and parses a NetEase song id in one helper; an unsupported feature gets its own
`Unsupported` state (lyrics, song details) or a disabled control (comments, credits), never an
English internal error. While the local account is switched on the heart works for every track: a
provider without account likes keeps it in the local favourites; switched off, that provider's heart
is disabled like its comments (decision 10 below). `NowPlayingUiState.providerBadge` names a non-NetEase track's provider
on the now-playing page, the lyric-page island, the desktop bar and the queue.

**Why a track did not play (2026-09-23).** `MusicProvider.resolveStream` answers a
`StreamResolution` with a `StreamFailureReason` (provider disabled, unreachable, no source). The
players still see a URL or null; `MusicProviderRegistry.streamFailures` is a side channel the
now-playing view model reads, and the app shows the reason in a snackbar. That snackbar offers
换源 as decided below.

**Login sources are plugins in two halves (2026-09-22).** The logic half lives in `data/auth`: a
`LoginMethod` implements one shape — `QrLoginMethod` (issue a code, poll it into the one
`QrLoginPoll` vocabulary), `PhoneCodeLoginMethod` (send a code, verify it) or
`CredentialTextLoginMethod` (validate pasted text into the stored form) — and `LoginMethodRegistry`
lists them. The UI half lives in `ui/login`: a `LoginMethodPresenter` draws every method of one
shape and owns its on-screen state (`QrLoginFlow` and `PhoneCodeLoginFlow` are the Compose-free
state machines it drives), and `LoginPresenterRegistry` lists presenters in section order.
`LoginScreen(provider)` is only a host: it groups the provider's methods into sections by presenter
(a chooser where a section holds several methods), and hands each presenter the `LoginHost` —
`LoginViewModel` — for persistence and "done". Persisting goes through the provider's
`ProviderCredentialSlot` in `CredentialStore`, which owns that provider's change rules (NetEase's
clears the UID binding and restarts account work; QQ's just writes), publishes its value
(`credentialUpdates`), and owns the one definition of "signed in" (`isSignedIn`). What a page says
about a provider — introduction, account label, sign-out warning, backend address with its check,
on/off switch, why this platform cannot sign in — is a `ProviderLoginDescriptor`; who the account
is comes from its `AccountIdentitySource`. The accounts page (`AccountsScreen` + `AccountsViewModel`)
holds every provider's account, switch, backend address and pasted credential, the multi-provider
view choices, and the local account with its switch; the settings page keeps one summary row that opens it. No page
holds a provider branch.

Registered today: NetEase QR and cookie; QQ Music QR by QQ and by WeChat, SMS code, and pasted
credential. Each provider is one `ProviderRegistration` in `Modules.kt` — its `MusicProvider`,
credential slot, descriptor, login methods and identity source — and `ProviderRegistrations`
derives the registries from that list, rejecting a part filed under another provider. The cost of
extending: a method of an existing shape is one class plus a line in its provider's
`loginMethods`; a new shape is a method interface, a presenter, and their two registrations; a new
provider is a `ProviderRegistration`, the `MusicProviderId` entry, its setting keys, and its
fields in `SettingsBackupData`, which stay explicit per provider. `PushedDest.Login(provider)` carries the provider through navigation
(saved as `login` for NetEase, `login:<key>` otherwise). The QQ SMS method is unverified against
a real phone; the gateway answers event 1 when QQ wants a slider captcha first, which the app
cannot show, so that answer ends the attempt and points at the QR methods.

Credentials stay additive: `qqEnabled` / `qqServer` / `qqCookie` sit beside the existing
`cookie` / `server` keys rather than renaming them, so nothing migrates and no user data is at
risk. `qqCookie` is excluded from the settings backup for the same reason `cookie` is — a shared
export must never carry a credential — while `qqEnabled`, `qqServer`, the aggregation choice, the
same-song merge switch, the local account's name, switch and library travel with a backup. Fields added
for multiple providers are nullable, so importing an older backup keeps the current choice.

Backend URL user-info is also removed on export; the host, port and base path remain. Invalid
legacy base addresses, including query-bearing URLs, are omitted rather than copied into an
unimportable shared file. Export never writes those sanitized values back to live settings.

`MediaInfo.id` keeps NetEase ids bare and prefixes only foreign providers. A bare id still parses
back to NetEase, so dispatch is unaffected. The sites that reach NetEase-only features no longer
read the id as a number on their own: they ask for the provider's capabilities, and the NetEase
song id is parsed once where a NetEase endpoint needs it.

**Still open, in the order they matter.** QQ results are uncached, because the provider column on
the eleven cache tables is the data-destroying step and belongs in its own change. The library
and playlist screens still bind to NetEase DTOs, so the aggregation setting currently only reaches
search — the per-provider tabs the setting promises are not built, and the signed-in QQ account's
own playlists (`/user/{euin}/fav/songs`, `/user/{uin}/created_songlists`) are not fetched; a QQ
playlist can be copied into a local playlist from its link. QQ tracks cannot be downloaded, since
the download queue is keyed by a numeric song id. QQ account likes, comments and song details are
not wired (the gateway has `/songlist/add_songs`, unverified against a signed-in account). What a
signed-in account unlocks above MP3 128 is unmeasured.

**Decisions of 2026-09-23 (delegated; implemented the same day).** After the review in
[docs/MULTI_PROVIDER_REVIEW.md](docs/MULTI_PROVIDER_REVIEW.md) the user asked for every item to be
changed and delegated the open choices. These bind until a later decision here replaces them:

1. **Capabilities are declared by the provider.** `MusicProvider.capabilities` says which
   NetEase-era features — lyrics, like, comments, song wiki, credits, download, share link, playback
   reporting — its tracks support, and screens and view models ask the registry for the current
   media id's capabilities instead of parsing the id. An unsupported feature is its own state and
   never an error; "not signed in" stays a separate state from "not supported".
2. **Providers register once.** Each provider is one `ProviderRegistration` (provider, credential
   slot, login descriptor, login methods, account identity source); the registries are derived from
   that list.
3. **NetEase cannot be switched off.** Home, library, daily songs and reporting are NetEase-bound, so
   a switch would only hide it from search. Search reports and retries a failing provider on its
   own instead. The startup rule changes with it: the NetEase login page opens at launch only when
   no provider holds a signed-in account (it used to open whenever the NetEase cookie was blank).
4. **Web does not offer QQ sign-in.** A browser cannot send the `Cookie` header the gateway reads, so
   the QQ card on Web says QQ is reached anonymously, and `QQMusicApi` never attaches the header there.
5. **The local account owns a provider-neutral library.** Local playlists and local favourites are one
   JSON document in a new `LocalLibrary` table (schema 5, `4.sqm`); every track in it is keyed by
   `(provider, rawId)`. The decision first said relational tables keyed that way; the browser driver
   keeps only single-key JSON tables, the reason `PlayerStatus` and `DownloadQueue` are stored the same
   way. The library does not wait for the eleven cache tables' provider column — a deliberate
   reordering of the "Order of work" above, allowed because a new table needs no destructive step. The
   local account's name and library travel with the settings backup; importing replaces playlists
   with the same id, keeps the rest, and joins favourites from another device into these.
6. **Switching source (换源) is user-confirmed only.** When a track cannot be played, the app may offer
   the same song from another provider, matched strictly on normalised title, primary artist and
   duration within 3 seconds; it never switches on its own. The replacement goes through the players'
   ordinary `setQueue`, so it is offered only while shuffle is off — setting the queue again under
   shuffle would re-shuffle the rest. The replacement is an ordinary queue item of its provider, so a
   NetEase replacement is reported like any other NetEase track.
7. **A provider's own lyrics are the "backend" source for its tracks.** QQ tracks read QQ lyrics from
   the gateway, QRC converted to YRC for word timing, and are never cached. AMLL TTML is NetEase-only,
   so under `TTML_ONLY` a QQ track has no lyrics and makes no request. Cross-provider lyric fallback
   is not done: it would apply fuzzy matches automatically and needs the privacy gate redesigned.
8. **Merged search may queue several providers.** Playing from the merged view keeps the mixed queue;
   capabilities and a provider badge make the mix visible. The merged view folds the same song from
   several providers into one row by the 换源 rule; a switch on the accounts page turns that off.
   Search pages each provider on its own cursor, so a failed page is asked for again and an exhausted
   provider is not.
9. **One account per provider stays locked**, as above.
10. **The local account can be switched off (2026-09-24, at the user's request).** Its switch
    (`localAccountEnabled`, on by default because the account existed before it could be turned off)
    heads its group on the accounts page, the way QQ's heads QQ's. Off hides every way into its
    library: the 我的 page's 本地歌单 shortcut, the song menus' 添加到本地歌单, the playlist page's
    save-as-local button, and the hearts of providers without account likes. It deletes nothing: the
    library stays stored, still travels with the settings backup, and returns unchanged when the
    account is switched on again. Pages of the local library left in the back stack are passed over
    by back rather than removed when the switch flips, because removing them would move the pages
    above to another depth; only a value read from settings may drop a page. `LocalAccount` is the
    switch's only writer, and a backup import reaches it through `AccountsViewModel.reload()`. The
    NetEase-startup rule of decision 3 does not count the local account either way.

### D7 — Copy lives in per-language resource files — **DONE (recorded 2026-09-23)**

The app ships in Simplified Chinese, English and Japanese. Every piece of copy it shows comes from
`shared/src/commonMain/i18n/{zh,en,ja}.xml`; production Kotlin holds none. `:shared:generateI18nStrings`
turns the three files into the `AppStrings` interface and one object per language (`ZhStrings`,
`EnStrings`, `JaStrings`) under `shared/build/generated/i18n/`, and fails the build when a key or a
`{placeholder}` is missing from any of them. Keys are lowerCamelCase and `zh.xml` sets their order. A
string with placeholders becomes a function whose parameters are named after them. English plurals are
`<plural by="count">` with `<one>` and `<other>`; Chinese and Japanese write the same key as a plain
`<string>`, and the counted parameter is a `Number` in every language.

**New copy goes into all three files in the same change.** `NoHardcodedCopyTest` (jvmTest) fails on a
string literal in production Kotlin that holds kana, CJK ideographs, or CJK or full-width punctuation.
Its allowlist is the server's own names the app matches against (`音乐百科`, `私人雷达`, `喜欢的音乐`,
never shown as the app's words), the `、` an artist line is split on, and `i18n/I18n.kt`, which holds
the languages' own names and each language's count units (`compactCount`: 万/亿, 万/億, K/M/B). Terms follow the Chinese copy conventions: 服务器 is "server" in English and サーバー in
Japanese (never backend or gateway), and the providers are "NetEase Cloud Music" and "QQ Music" in both.

**Choosing a language.** Settings → General has a language row: follow the system (the default),
简体中文, English, 日本語, each language named in itself. The choice is stored under `appLanguage` and
travels with the settings backup; an older backup without it keeps the current choice. Following the
system takes the first of the system's preferred languages the app has copy for. Any Chinese script or
region (zh-Hant, TW, HK) gets Simplified Chinese, and a system with none of the three gets English.
Android re-reads the system languages on a configuration change and Web on `languagechange`; iOS
restarts apps when the system language changes, and the desktop reads it at launch.

**Runtime.** `I18n` holds the language as snapshot state, so a composable reading `strings`, or a getter
such as an enum's `displayName`, recomposes on a switch without a restart. View models keep a message
that stays on screen as a `UiText` — what to say, not the words — and the UI renders it with `.text`;
two `UiText`s are equal when they read the same in all three languages. `remember` blocks that build copy
take `I18n.language` as a key. Code outside composition reads the language when it builds a message or
observes `I18n.languageFlow`; the Android notification channels rename themselves on a switch. Transient
text (snackbars, the login and recognition status lines, playback-reporting diagnostics), failure
reasons produced below the view models (the lyric providers, the beat-model loaders) and text written to
the database (a download task's error) are worded once, in the language current at the time.

**Per platform.** Typography carries the language's locale list, so native targets draw Japanese glyph
forms for Japanese and Simplified Chinese forms for Chinese. The Web boot page
(`wasmJsMain/resources/index.html`) shows its loading text from its own three-language table, read from
the stored choice or `navigator.languages`, before Kotlin runs, and the document's `lang` follows the app.
The OPFS JavaScript throws `redefinencm:` codes, which `webStorageMessage()` turns into copy. Not
localized, by decision: the iOS `Info.plist` strings (the microphone usage description), a Japanese font
for Web (the bundled Noto Sans SC covers every character in `ja.xml` but draws kanji in Chinese forms),
and the documentation.

**Tests.** A test that asserts Chinese copy pins it with `I18n.apply(LanguageSetting.ZH)` in
`@BeforeTest` and restores `LanguageSetting.SYSTEM` in `@AfterTest`, so it passes whatever the machine's
language is and leaves no language behind for the next class.

---

## Toolchain

Versions below are the **actual current state** of `gradle/libs.versions.toml` and
`gradle.properties` — not a recommendation and not necessarily "latest" (goal #4 is a
separate, verified upgrade pass; see [Dependency management](#dependency-management)).

| Component | Current value | Source of truth |
|---|---|---|
| AGP | `9.0.1` | `libs.versions.toml: agp` — see note: 9.2.0 deferred |
| Kotlin | `2.4.0` | `libs.versions.toml: kotlin` — bumped + build-verified 2026-06-11 |
| Compose Multiplatform | `1.11.1` | `libs.versions.toml: composeMultiplatform` |
| Compose Material3 (JB) | `1.11.0-alpha07` | `libs.versions.toml: material3` (pinned independently; Expressive APIs) |
| kotlinx-coroutines | `1.11.0` | `libs.versions.toml: kotlinx-coroutines` |
| Android compileSdk / minSdk / targetSdk | `36` / `24` / `36` | `libs.versions.toml: android-*` |
| Gradle (wrapper) | `9.1.0` | `gradle/wrapper/gradle-wrapper.properties` |
| JDK | 17+ | — |

### Application versioning

App version metadata is Git-derived from `gradle/app-version.gradle.kts`. The required base
tag format is `v<major>.<minor>.<patch>`; the current base tag is `v0.0.4`. Full app version
names are `baseTag.shortCommitHash`, e.g. `v0.0.2.cf6cea74`. Build numbers are
`git rev-list --count HEAD`.

The full `tag.hash` value is the **only product version**. Every runtime and every CI artifact
uses it. Native installer fields that reject letters or additional components are numeric
transport metadata derived from the same Git revision; they must never be presented as a second
product version.

Platform mapping:

- Android: `versionName = full app version`, `versionCode = commit count`.
  Release APKs are split by ABI (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`), with the ABI
  appended to each filename; there is no universal release APK. All share the same Git-derived
  version code so they can update the previous universal build. Debug keeps one universal APK.
  Main and tag pushes sign every ABI's R8/resource-shrunk release output. GitHub Releases publish
  all four APKs; Telegram on ordinary `main` pushes sends only `arm64-v8a`.
- Shared runtime (Android/iOS/Desktop/Web): generated common `BuildInfo.VERSION_NAME` is the full
  product version. It also exposes the tag components, build number, and native package adapter;
  the standard Web distribution additionally carries the same data in its generated `version.json`.
- Desktop DMG/MSI/DEB: CI artifact filenames use the full product version and name the
  architecture each package runs on, because each bundles its build host's runtime, Skiko and
  FFmpeg natives: `-macos-arm64.dmg` (macos-latest), `-macos-x64.dmg` (macos-15-intel, added
  2026-10-21), `-windows-x64.msi` and `-linux-amd64.deb`. The packages bundle the JDK 21 that CI's
  setup-java installs (`DESKTOP_RUNTIME_JAVA_HOME`), not the Gradle daemon's pinned Corretto, and
  CI checks the packaged runtime's version and modules (`scripts/check_packaged_runtime.sh`). The
  `.deb` installs an application-menu entry. They are not signed or notarized; the release notes
  say how to open them. Their internal
  `packageVersion` / `msiPackageVersion` use
  `<base major + 1>.<base minor>.<commit count + base patch>`. The positive major fixes the macOS
  `CFBundleVersion` constraint and reserves package major 1 above the historical `1.0.0` installer;
  the stable Windows `upgradeUuid` remains unchanged.
- iOS app + LyricWidget: `CFBundleShortVersionString = base semantic version`,
  `CFBundleVersion = commit count`, and `RedefineNCMVersionName = full product version`.
  `iosApp/Scripts/stamp-version.sh` **must run before `xcodebuild`** — it writes
  `iosApp/Configuration/Version.xcconfig` (git-ignored), which `Config.xcconfig` pulls in with
  `#include?`, and `ProcessInfoPlistFile` substitutes those settings into both Info.plists. Do
  **not** turn this back into a build phase that rewrites the built plist: the app target has an
  AppIcon asset catalog, so actool emits a partial plist and Xcode schedules `ProcessInfoPlistFile`
  after every build phase — the script would never see the file, and declaring the plist as a phase
  input produces a dependency cycle. CI passes the same version inputs resolved once by
  Gradle, and the script fails if the supplied full version differs from `tag.hash`.
- CI resolves the version once in the test job, passes the same tag/hash/build inputs to every
  platform job, and names APK/DEB/MSI/DMG/Web artifacts with the full product version.

**Licensing and releases (decided 2026-10-03).** The project is `AGPL-3.0-only`. `LICENSE` is the
same text as `LICENSES/AGPL-3.0-only.txt`, and CI fails if they differ. Pushing a
`v<major>.<minor>.<patch>` tag builds every platform and publishes the GitHub Release; there is no
approval step. The release notes link the tagged commit as the complete source, so the
`AMLL_Jetpack_Compose` commit that tag pins must already be pushed to the submodule's repository.

> **Convergence status (goal #4):** Kotlin is now `2.4.0` in BOTH repos (converged + verified).
> **AGP stays at `9.0.1` here** while the original is `9.2.0`: bumping the KMP repo to AGP 9.2.0
> requires Gradle ≥ 9.4.1, and after that it fails to resolve `aapt2:9.2.0` and breaks
> configuration-cache serialization (empirically tested 2026-06-11). Not worth breaking the green
> build for AGP parity — revisit when those AGP-9.2 issues are resolved or config-cache is off.

> **Build IS verifiable here (Android + Desktop), corrected 2026-06-11.** The Android SDK is
> present and the JVM toolchain works. **Verified green:** `:shared:compileKotlinJvm`,
> `:desktopApp:compileKotlin`, `:shared:jvmTest` (PlayQueueTest passes), `:shared:compileAndroidMain`,
> `:androidApp:compileDebugKotlin`, full `:androidApp:assembleDebug` (APK). **Only iOS can't build
> here** (Windows, no Xcode — `iosSimulatorArm64Test` is auto-disabled). **After editing, run the
> relevant compile/test task** — reasoning alone missed real errors the build caught (a `/*` in a
> KDoc, `parameter()` not on `defaultRequest`, missing platform color extraction actuals, etc.). Do NOT
> run GUI tasks (`:desktopApp:run`/`hotRun`) non-interactively — they hang.

### Version-coupling rules (when editing versions)

- Kotlin, Compose Multiplatform, and the Compose Compiler plugin are tightly coupled. The
  Compose Compiler plugin (`org.jetbrains.kotlin.plugin.compose`) version **is** the `kotlin`
  version ref. Compose Multiplatform and the JB `material3` artifact are pinned separately.
- AGP ↔ Kotlin compatibility: check Google's
  [AGP/Kotlin support table](https://developer.android.com/build/kotlin-support).
- CMP ↔ Kotlin compatibility: check
  [Compose Multiplatform releases](https://github.com/JetBrains/compose-multiplatform/releases).
- KSP is **not** used. Do not add it unless a specific annotation processor requires it.
- If SQLDelight is added (D3), its Gradle plugin version and runtime version MUST match.

---

## Module & source-set layout

```
RedefineNCM_KMP/
├── shared/                              # KMP shared module — business logic + shared Compose UI
│   ├── build.gradle.kts                 # KMP plugin config, source sets, dependencies
│   └── src/
│       ├── skiaMain/                    # JVM + iOS + Web: anything needing only a Skia bitmap
│       ├── nonDesktopMain/              # Android + iOS + Web: no app-owned window, no route picker
│       ├── commonMain/i18n/             # zh.xml, en.xml, ja.xml — every piece of copy (D7)
│       ├── commonMain/kotlin/com/leejlredstar/redefinencm/kmp/
│       │   ├── App.kt                   # Root composable + hand-rolled back-stack nav
│       │   ├── Platform.kt              # expect fun getPlatform(): Platform
│       │   ├── data/
│       │   │   ├── Repository.kt        # Cache-then-network SQLDelight repository + write Results
│       │   │   ├── api/
│       │   │   │   ├── HttpClientFactory.kt   # Ktor client factory + safeApiCall<T>()
│       │   │   │   ├── NCMApi.kt              # NeteaseCloudMusicApi client (Ktor)
│       │   │   │   ├── QQMusicApi.kt          # L-1124/QQMusicApi web-gateway client + DTOs
│       │   │   │   └── dto/Models.kt          # @Serializable DTOs
│       │   │   ├── auth/                    # Login sources, credential slots, account identity, QQ renewal
│       │   │   ├── local/                   # The local account and its provider-neutral library
│       │   │   └── provider/                # MusicProvider, capabilities, registration, ids, adapters
│       │   ├── di/Modules.kt            # Koin sharedModule + expect fun platformModule()
│       │   ├── i18n/I18n.kt             # Language choice and resolution, UiText, compactCount (D7)
│       │   ├── player/
│       │   │   ├── PlatformPlayer.kt    # interface + PlayerState enum + MediaInfo + StreamUrlResolver
│       │   │   ├── BasePlatformPlayer.kt # PlayQueue-backed state shared by the four players
│       │   │   ├── PlayQueue.kt         # immutable play-order queue (shuffle invariant)
│       │   │   └── PlaybackReportingCoordinator.kt # NetEase playback reporting
│       │   ├── notification/
│       │   │   └── LyricNotificationController.kt   # LyricSurface interfaces + expect val
│       │   ├── recognition/
│       │   │   ├── AudioFingerprint.kt   # Pure-Kotlin fingerprint extractor + codec
│       │   │   ├── MicrophoneRecorder.kt # common capture contract
│       │   │   └── PcmResampler.kt       # platform PCM → 8 kHz mono
│       │   ├── smtc/
│       │   │   └── MediaControls.kt      # MediaControlsSink + expect val osMediaControls (D4)
│       │   ├── util/
│       │   │   ├── CoilImageTheme.kt      # expect fun themeColorFromCoilImage — album-art accent
│       │   │   │                          #   (one skiaMain actual covers JVM/iOS/Web)
│       │   │   └── Settings.kt           # expect class PlatformSettings + SettingKeys; the
│       │   │                             #   suspending getters are commonMain extensions
│       │   ├── viewmodel/
│       │   │   ├── LoginViewModel.kt
│       │   │   ├── MainViewModel.kt
│       │   │   ├── NowPlayingViewModel.kt # holds shuffle invariant (rebuildPlaylistFromTimeline)
│       │   │   └── SongRecognitionViewModel.kt
│       │   └── ui/
│       │       ├── amll/NativeAmllScreen.kt    # the only full-player renderer, all four targets
│       │       ├── component/AutoHideMiniPlayerController.kt # the playback control island
│       │       ├── component/NativeDynamicCoverLayer.kt # narrow platform video leaf
│       │       ├── component/SongWikiDetails.kt  # shared responsive song-details surface
│       │       ├── screen/SongRecognitionScreen.kt
│       │       ├── component/Expressive.kt      # connected-list shapes
│       │       └── theme/{Color,Type,Theme}.kt  # real M3 Expressive theme + image-derived palettes
│       ├── androidMain/  …/Platform.android.kt, notification/AndroidNotificationController.kt,
│       │                  di/AndroidPlatformModule.kt, util/AndroidSettings.kt,
│       │                  recognition/AndroidMicrophoneRecorder.kt,
│       │                  ui/component/NativeDynamicCoverLayer.android.kt (Media3 video leaf),
│       │                  player/ExoPlayerPlatformPlayer.kt (Media3/ExoPlayer PlatformPlayer impl),
│       │                  player/RedirectingDataSource.kt (placeholder URI → CDN URL resolver)
│       ├── iosMain/      …/Platform.ios.kt, MainViewController.kt,
│       │                  notification/IosLiveActivityController.kt (Live Activity data bridge),
│       │                  di/IosPlatformModule.kt, util/IosSettings.kt,
│       │                  recognition/IosMicrophoneRecorder.kt
│       ├── jvmMain/      …/Platform.jvm.kt, notification/DesktopFloatingWindowController.kt,
│       │                  smtc/WindowsMediaControls.kt (native WinRT SMTC binding),
│       │                  di/JvmPlatformModule.kt, util/JvmSettings.kt,
│       │                  recognition/JvmMicrophoneRecorder.kt
│       ├── wasmJsMain/   …/main.kt, Platform.wasm.kt, player/WebPlatformPlayer.kt,
│       │                  notification/, data/db/BrowserStorageSqlDriver.kt,
│       │                  di/WasmPlatformModule.kt, util/{WasmSettings,WebDownloadStorage}.kt,
│       │                  recognition/WasmMicrophoneRecorder.kt
│       ├── commonTest/   Shared business, API, player, recognition and UI regression tests
│       └── jvmTest/      JVM database, media-control and platform integration tests
├── AMLL_Jetpack_Compose/   # git submodule — the AMLL lyric engine + renderer (own Gradle build, includeBuild)
├── androidApp/    AGP application; MainActivity; PlaybackService (MediaSessionService);
│                  RedefineNCMApp; depends on :shared + media3 directly
├── desktopApp/    Compose Desktop app; main.kt; depends on :shared
├── iosApp/        Xcode project (SwiftUI shell + ComposeUIViewController). NOT a Gradle module.
├── gradle/libs.versions.toml   # single source of truth for ALL versions
├── build.gradle.kts            # root — applies plugins with `apply false`
├── settings.gradle.kts         # includes :shared, :androidApp, :desktopApp
└── gradle.properties
```

### Key structural points

- **`:shared` is an Android *library*** via `com.android.kotlin.multiplatform.library`
  (it produces an AAR for the Android target). Android-only deps (Media3, Palette, DataStore)
  are scoped to `androidMain`.
- **`iosApp` is not a Gradle module** — it's an Xcode project consuming the `Shared`
  framework. Do not add `include(":iosApp")` to `settings.gradle.kts`.
- The package is `com.leejlredstar.redefinencm.kmp` (the original Android app used
  `com.redstar.redefinencm`). All new KMP code goes under the new package.

## Logged-in startup actions

On a process start that resolves an already logged-in account, the app calls
`/vip/growthpoint/getall` once to claim all completed VIP task rewards. This action uses the
startup credential snapshot, runs independently from account-page loading, is not repeated by
account-data retries or an in-process login, and is cancelled if the account is cleared or switched.

The account lookup (`/user/account`) has three outcomes besides an account, and the pages treat
them differently (`classifyAccountLookup`): no stored credential is signed out; an answer with no
account, or code 301, is an expired session, which asks the user to sign in again; a request that
failed or any other code is unreachable, which offers a retry and keeps the credential.

## Desktop process and data directory

The desktop app keeps what it stores itself in `~/.redefinencm/`:

| Path | What it is |
|---|---|
| `redefinencm.db` | The SQLDelight database: caches, the saved queue, download tasks, the local library |
| `redefinencm.db.<yyyyMMdd-HHmmss>[-n].bak` | A database put aside by "rename and start over" (below); never deleted by the app |
| `logs/redefinencm.log`, `logs/redefinencm.previous.log` | Standard output and error, 2 MB each, one rotation kept |
| `instance.lock`, `instance.port` | The single-instance lock, and the port and token of the running app |
| `models/` | The beat model, downloaded on first use |

- **One instance per user.** The first process holds an exclusive lock on `instance.lock` and
  listens on a loopback port written to `instance.port` with a random token; the file is readable
  by its owner only. A later launch sends `show <token>`, the running app raises its window, and
  the later process exits. The answer is `ok` only once a window took the request; a running app
  with no window yet (still starting, perhaps behind its local-data dialog, which it brings to the
  front) answers `busy`, and the later launch says the app is running but not answering. A request
  is at most 96 bytes read within 1.5 s. macOS never starts a
  second process: a Dock click is an app-reopen event, which the app answers the same way. A
  development run beside an installed app passes `-Dredefinencm.allowMultipleInstances=true`.
- **The log file is for bug reports**, so it holds less than the console: each line is written
  once complete, with a timestamp, and every URL loses its query (stream tokens, the QQ account
  number, search text, account ids, QR keys). The HTTP client logs one line per request and per
  answer, never headers or bodies. Lines exceeding 16 KiB are replaced by a fixed omission notice;
  no continuation is logged until the newline. If rotation fails, file output is dropped until
  rotation succeeds rather than growing beyond the limit; console output is unaffected.
- **Startup failures are dialogs, not silent exits.** The database is opened before Koin starts.
  A file from a newer schema, or one that cannot be read, gets a dialog that offers to put it
  aside under a `.bak` name and start with empty data, or to quit. A failure an empty file cannot
  fix (SQLite's native library not loading; no permission, read-only, locked, disk full, I/O) is
  explained with Quit only, and a database file that does not exist is never reported as kept.
  Any other startup failure, and
  any exception a window throws while composing or drawing, is logged and shown, and the app quits
  rather than leaving a window that can no longer draw in the tray.
- **Closing the window keeps the app in the tray only where there is a tray.** GNOME without an
  AppIndicator extension has none (`isTraySupported` is false): closing quits there, and Settings
  does not offer the switch.
- **Window places.** The main and lyric windows reopen where they were left, fitted to the usable
  area of the screen they land on; a minimized or full-screen place is never saved. Dragging the
  custom title strip of a maximized window restores it to its floating size under the pointer.
- **Packages** bundle `jdk.accessibility` (the Java Access Bridge for Windows screen readers), and
  the `.deb` registers an application-menu entry. They carry no icon of their own yet: the app has
  none (Android and iOS still show their templates' icons), and the owner will provide one
  (2026-10-21).

---

## How playback & lyrics work (ported contract)

1. A queue is a `List<MediaInfo>` whose `placeholderUri` is
   `redefinencm://playbackPlaceHolder?id=<songId>` — **not** a real audio URL.
2. Each platform's `PlatformPlayer` resolves the placeholder to a real CDN stream URL at play
   time through its `StreamUrlResolver`, which hands the id to the track's provider
   (`NCMApi.songUrlV1()` for NetEase, the QQ gateway for QQ Music). Stream URLs are **never
   persisted** — they expire and are fetched fresh per session.
3. `NowPlayingViewModel` mirrors `PlatformPlayer`'s `StateFlow`s (state, position, duration,
   currentMedia, queue, currentIndex, shuffleEnabled) to the UI.
4. Lyric pipeline: `PlatformPlayer.currentMedia` → `LyricResolver` applies the persisted source
   policy → common timed lines → `PlatformPlayer.position` matches the current line → UI scroll **and**
   `lyricSurface.updateLyric(...)` (notification / Dynamic Island / floating
   window).

### Lyric source contract

A track's "backend" source is its own provider's lyrics: NetEase's backend for a NetEase track,
the QQ gateway for a QQ track (QRC converted to YRC, never cached). AMLL TTML is looked up only for
NetEase tracks, so under `TTML_ONLY` another provider's track shows why it has no lyrics and makes
no request. There is no cross-provider lyric fallback.

The persisted source policy has four stable values: AMLL TTML first with backend fallback
(default), backend first with TTML fallback, TTML only, and backend only. `TTML_ONLY` and
`BACKEND_ONLY` must never read or request the other source. A source counts as found only when it
parses to a non-empty primary timed line list; translation/romanization alone is not a hit. Missing
settings use the documented TTML-first default, while an unrecognized persisted wire value fails
closed to backend-only.

AMLL TTML lookup uses the current positive NCM song ID: exact
`amll-ttml-db.stevexmh.net/ncm/<id>` first, then the Bikonoo exact-ID search result with an
NCM-ID membership check. Do not automatically apply fuzzy title matches. The Bikonoo search API is
unversioned, so failure or schema drift must fall through according to the selected policy.

Public AMLL DB traffic uses a dedicated Ktor client with no NCM Cookie, `realIP`, timestamp or NCM
base URL. Do not reuse the authenticated NCM `HttpClient`. Lookup is bounded so a third-party
timeout cannot indefinitely delay the backend fallback: response bodies are byte-bounded, each
network hop has a timeout, and the complete lookup has a 12-second ceiling. The backend provider
keeps the pre-existing four-attempt retry only when its cache/network flow emits no value; an
explicit no-lyric response is not retried. Track changes and source changes cancel the previous
work; writes back to `NowPlayingViewModel` are scoped to both media ID and request generation.

`CachedLyric.json` is a versioned bundle that can hold the NCM backend DTO and AMLL TTML
independently while lazily reading the previous raw-`Lyric` JSON shape. Keep those two entries
independent when changing cache code. A valid external TTML entry is fresh for 24 hours; an expired
entry remains displayable while a bounded refresh runs. Every target feeds the original TTML through
the common `TtmlLyricParser`, whose event parser and AMLL conversion preserve the behavior of
`@applemusic-like-lyrics/ttml` 1.0.1 for the shared Compose page, notifications, and other surfaces.

NetEase LRC also accepts `MM:SS:cc`: `[00:07:60]` is 7.60 seconds, not eight minutes.
Use that dialect for the primary LRC, translation and romanization from NetEase, including
cached responses and local sidecars. The player renders the supplements already attached to
the parsed lines; cache and sidecar writes keep the original text.

### Downloaded media sidecar contract

Downloaded audio remains `<songId>.<extension>`. Lyrics use multi-segment sidecars beside it so
no platform audio scanner can mistake them for songs:

- AMLL source: `<id>.lyric.ttml` stores the upstream TTML verbatim.
- Backend source: YRC is `<id>.lyric.yrc`; line LRC is `<id>.lyric.lrc`, or
  `<id>.lyric.line.lrc` when YRC is the primary format; translations and romanizations are
  `<id>.lyric.translation.lrc` and `<id>.lyric.romanization.lrc`.
- App-downloaded artwork is `<id>.cover.<detected-extension>` and keeps the validated upstream
  bytes. Android stores artwork under app-specific external-files storage behind a restricted
  `FileProvider` URI, with an internal-files fallback and `.nomedia` marker; it must never publish
  artwork as an `image/*` row in shared `MediaStore` or place it beside public audio. Inspection
  and local playback migrate and remove historical public Android cover sidecars. Other targets
  retain the adjacent-sidecar layout.

Derived TTML line text must never be persisted as if it were an original backend LRC. Local
playback applies the same four-state source policy as network playback: within each selected
source, a valid local sidecar is preferred only when the song audio is locally present; an
opposite-source sidecar cannot bypass `TTML_ONLY` or `BACKEND_ONLY`. A damaged or unparseable
sidecar falls through to the selected online provider.

Audio publication is the download success boundary. As soon as audio is published it enters
`DownloadedSongsCache`; lyric and artwork saves run independently and may fail without rolling
back or marking the audio failed. Completed/download-imported rows expose separate lyric and
artwork backfill actions. Queue status is reconciled against actual sidecars rather than the
SQLDelight lyric cache. Deleting a downloaded song also deletes its sidecars.

The current task must accept `onReadyToPublish` before its final audio becomes visible.
Cancellation may clean only that task's staging files; it must never remove already published
audio by song ID or file name. In particular, iOS background-session cancellation callbacks can
arrive after a later download, so they do not own the final path. A relaunched background transfer
keeps an existing complete file instead of replacing it with an older transfer's contents.

Platform storage uses Android MediaStore `content:` URIs for public audio/lyrics and restricted
app `FileProvider` `content:` URIs for artwork, JVM/iOS `file:` URIs, and Web OPFS keys resolved
to temporary `blob:` URLs. Runtime URIs are never persisted in `PlayerStatus` or the download
queue, and Web blob URLs must be revoked when no longer active.
Native Compose surfaces consume only app-managed, path-validated artwork URIs returned by
`LocalMediaAssets`; platform image loaders must not broaden that contract to arbitrary `content:`
or cross-directory `file:` paths.
Pending/backup files stay hidden and are excluded from scans. Web audio discovery accepts only
the single-extension audio shape and explicitly excludes `.lyric.*` and `.cover.*`.

On iOS the download folder, `Documents/RedefineNCM`, is visible in the Files app under the app's
name (`UIFileSharingEnabled` and `LSSupportsOpeningDocumentsInPlace`, decided 2026-10-21), so a
download can be copied out; the database is in `Library/Application Support/databases` and is not.

**Device backups carry everything (decided 2026-10-21).** An Android or iOS device backup and a
transfer to a new device are intended to carry the app's data: settings including the NetEase and QQ
credentials, the database with its caches, and downloads. Nothing is excluded by the app; the
credentials stay in the settings store rather than moving to the Keychain. Android opts in with
`allowBackup`; transport quotas, device policy and the OS's handling of public MediaStore files still
apply. This policy does not apply to the app's shareable settings exports, which omit credentials.

Playback has two stacked full-screen surfaces and one lyric renderer. `MiniNowPlayingBar`, the
Desktop rail's now-playing action, and OS/deep-link now-playing requests open
`PushedDest.NowPlaying` → `ui/screen/NowPlayingScreen.kt`. Portrait and constrained windows
keep the expressive artwork, wavy seek track and floating toolbar. Wide landscape uses an
edge-to-edge artwork palette, a permanent transport deck on the left and the existing AMLL
viewport on the right. On Android the inline lyric column runs behind the transparent status and
navigation bars, while the deck, footer actions and top-left collapse arrow stay in safe panes.
The inline pane and the dedicated lyric page share the renderer, the
same media-scoped lyric and playback inputs, and the landscape-derived artwork backdrop. It
uses Material Color Utilities' Celebi quantizer and Score to rank up to five cover seeds. Dark,
muted HCT shades form the background and five soft-edged patches. A cover with fewer seeds uses
tonal variants of its dominant hue rather than generated complementary colors. The patches drift
along independent, smoothly changing random paths only while playing on the visible route. A
reliable cached beat grid, bounded local intro, or explicit song-wiki BPM can change their drift
speed, never audio playback; missing evidence leaves the default speed. Resolve the active cover,
video readiness, and BPM against both the track and its playback occurrence, so a late result
cannot affect a later selection of the same song. With reduced motion the background stays still
and palette changes snap. The dedicated lyric route
keeps opted-in video covers above this palette once a frame is available; the inline pane does not
start a second video or request lyrics separately.
The lyrics shortcut pushes `PushedDest.FullLyric` → `AmllPlayerScreen` → `NativeAmllScreen`.
Back returns from lyrics to Now Playing and from Now Playing to the app. Both are `focusOrPush` destinations that hide
the mini player, rise over the tabs and cross-fade between each other (`isPlayerSurface` in
`App.kt`). The desktop rail is out of view in landscape Now Playing. On Android, the player is
a separate full-window layer; it projects the fold from the safe insets before the first draw,
independent of the sheet's visual offset. There is no renderer preference to resolve. The desktop
player bar's quotation-mark shortcut opens the lyric page over Now Playing so Back still
returns to Now Playing.

Song details open from the Info button in portrait or the track's ellipsis menu in landscape into
`SongWikiDetailsSheet` (the lyric page has had no details button since 8c7ec2e). They request
`/song/wiki/summary` through `Repository` for the current song and render only the
`SONG_PLAY_ABOUT_TAB_SONG_BASIC` display fields; recommendation and playlist blocks are
excluded. Requests and rendered state are media-ID scoped, and changing tracks must close the
surface and prevent a late response from replacing the new track's state.

Now-playing favorite controls query `/song/like/check` with the current song ID only after the
current account UID is available. A successful response containing that ID renders the filled
heart/accent state; an absent ID, logged-out state, failed check, track change, or account change
renders the outlined state. A successful existing `/like` action promotes the same current-song
state to liked immediately. Late checks and actions must be scoped to both media ID and account UID.

### Playback reporting contract

`PlaybackReportingCoordinator` is a process-wide common singleton initialized by playback
restoration after stored settings have loaded. Platform players do
not call reporting endpoints directly; they publish a monotonic `playbackOccurrence` whenever a
real item selection occurs. Queue replacement, manual/natural track transitions, and replay after
`ENDED` advance it exactly once. Pause/resume, seek within the current item, shuffle changes, and
queue append do not.

Desktop transitions distinguish decoder occurrences even when adjacent entries have the same
media ID. The frame clock, future plans and prefetch deduplication carry a per-session deck
sequence; a content ID alone cannot identify a hand-over. The coordinator also includes the
queue index in its inputs. A plan for the newly audible track can be armed while the previous
track is still fading out. Prepared decoders transfer ownership atomically. A running playback
worker closes its own mixer in `finally`; stop/pause callers do not wait on native decoder
cleanup. Old playback generations cannot open URLs or publish positions for the new session.

For each actually playing selection, the coordinator generates one 12-character uppercase
alphanumeric relay session ID and calls `/relay/play/state/submit` at start, on changed
pause/mode/final state, and every 30 seconds while playing. `playMode` is `random` under shuffle
and otherwise `list_loop`; `type` is `song`. Relay has a bounded latest-state queue, while each
one-shot account action dispatches independently, so a 60-second relay timeout cannot block
recent-play or half-play reporting or create an unbounded telemetry queue. Structured relay results remain available
to coordinator diagnostics but are not rendered on the Home/user-playlist page;
an unmistakable HTML route 404 is cached as unsupported, while JSON 404 and other server bodies
remain server rejections rather than permanently disabling the route.

As soon as a selection is stably and actually `PLAYING`, the coordinator sends one `startplay`
action through `POST /weblog` so it enters the account's recent plays. Pause/resume, seek and
shuffle changes do not repeat it; a new `playbackOccurrence` does. Playlist `sourceId` is used when
it is a positive integer, otherwise the song ID is the source fallback. Only this action-bound
Cookie snapshot derives `os=osx`; settings are never rewritten. This is a dedicated start event,
not a fallback from `/scrobble/v1`, and a failed or ambiguous request is not retried.

`/scrobble/v1` is attempted at most once per playback session after verified position progress
reaches half of the known whole-second duration; unknown duration uses 30 seconds. Position
progress is bounded by monotonic elapsed time so seeks, buffering, stalled playback, and system
sleep do not manufacture listening time. A failed or ambiguous scrobble is not retried because
the backend can partially accept PLV before PLD fails and exposes no idempotency key. Scrobble uses
only `/scrobble/v1`; an HTML route 404 is reported as unsupported and does not trigger another
reporting endpoint. The upstream route also emits PLV before PLD, so it may advance the same song's
recent-play timestamp again at half-play; current backend behavior still needs a real-account
verification. Playlist items carry and persist `sourceId`; `source` remains the backend default `list`.

Reporting actions bind the cleaned Cookie snapshot from session creation, then re-check the current
account before dispatch and after every readback. Status is credential-scoped and carries a monotonic
reporting generation, so a previous account or an older replay of the same song cannot overwrite the
current result. Accepted scrobbles trigger bounded before/after reads of `/user/record`,
`/record/recent/song`, and `/user/level`; the refreshed level replaces both the SQLDelight cache and
the current account UI snapshot. Only target-song record appearance/play-count growth or target-song
recent-play movement proves account-side accounting. Level count and record score are supplemental
diagnostics, not standalone proof. The current public backend exposes relay submit but no relay pull;
history endpoints do not contain `progress`, `sessionId`, or `playMode`, so precise inbound playback
roaming must remain unavailable rather than being inferred from recent history. `NOT_REFLECTED` is a
conservative bounded-window result, not proof that an asynchronously processed report will never land.

### Intelligence playback contract

The current account's own `specialType == 5` playlist is its liked-music playlist; both that
playlist and the legacy standard-Chinese-name fallback must have `creator.userId` equal to the
current UID. Its trailing heart is an independent action, while clicking the rest of the row
continues to open playlist detail. The action selects a random positive song ID from `/likelist`,
then calls `/playmode/intelligence/list` with that ID and the liked playlist ID. `sid` is omitted
because the backend already defaults `startMusicId` to `id`.

Intelligence responses are dynamic and are not persisted in SQLDelight. Valid `songInfo` entries
keep server order, are de-duplicated by song ID, carry the liked playlist ID as `sourceId`, and
replace the current queue at index zero. Ordinary shuffle must be disabled before queue replacement:
the server has already ordered the recommendations, and a second shuffle would corrupt that order
and misreport the relay mode as `random`. Empty/failed responses must leave the existing queue
unchanged. Account refresh or switching cancels the in-flight request.

### Song recognition contract

The Home “音乐工具” card opens the shared Compose `SongRecognitionScreen`. Recognition is
implemented in Kotlin source on every target: Android `AudioRecord`, iOS `AVAudioEngine`, JVM
Java Sound, and Web `getUserMedia` / `MediaRecorder` / Web Audio through typed Kotlin/Wasm
`external` declarations. The recognition path adds no handwritten JavaScript or TypeScript.

Each attempt produces exactly three seconds of mono PCM for common processing.
`prepareRecognitionSamples()` resamples it to 24,000 Float32 samples at 8 kHz, then
`AudioFingerprint` generates the native fingerprint. The algorithm is derived from Open Orpheus;
preserve the attribution and MIT notice in `THIRD_PARTY_NOTICES.md`.

`NCMApi.audioMatch()` sends `POST /audio/match` with query parameters `duration=3` and
`audioFP=<base64 fingerprint>` to the configured backend. `data.type == 1` carries matched
`result` entries; `data.type == 0` is a valid no-match response. Missing `data`, unknown types,
or empty matched results are protocol errors. Matched songs use the legacy fields `artists`,
`album`, and `duration`. `audioFP` is microphone-derived sensitive data and must remain redacted
from HTTP logs.

### Shuffle / queue ordering invariant (FROM ORIGINAL — DO NOT BREAK)

The visible queue (`playList`), the ordering it implies, and the current-item highlight
(`currentMediaIndexInList`) **must always be rebuilt together** from the player's current
state, via a single `rebuildPlaylistFromTimeline()` path. Every track transition, shuffle
toggle, and timeline change goes through that one function. Never read one value from cache
and another from live state — that is the original shuffle-misalignment bug.

The pure, unit-tested model of this now lives in **`player/PlayQueue.kt`** (immutable;
`currentItem == itemsInPlayOrder[positionInPlayOrder]` holds by construction) with a full
regression suite in **`commonTest/.../player/PlayQueueTest.kt`**. The iOS, desktop and Web players
delegate ordering to `PlayQueue`. ExoPlayer keeps its own timeline, so Android installs
`CurrentFirstShuffleOrder`, which applies the same rules: the current or chosen item first, added
items last, removals and moves keeping the rest in order. Every player publishes one
`queueSnapshot`; `NowPlayingViewModel`
rebuilds the visible queue and highlight from that snapshot in `rebuildPlaylistFromTimeline()`
and must not re-derive the order.

---

## Dependency management

`gradle/libs.versions.toml` is the **single source of truth**. Never hardcode versions in
`build.gradle.kts`; reference via `libs.<alias>`.

### Declared dependency set (matches what the code imports)

As of the 2026-06-11 build-fix pass, `libs.versions.toml` + `shared/build.gradle.kts` declare
exactly what the source imports — verified by grepping every third-party `import` in
`shared/src`. The table records the current declarations; claims that any version is still the
latest require the live verification pass described under Goal #4.

| Area | Library (version) | Where |
|---|---|---|
| HTTP | Ktor `3.5.0`: client-core, content-negotiation, logging, serialization-kotlinx-json | commonMain |
| HTTP engines | okhttp (androidMain + jvmMain), darwin (iosMain), JS (wasmJsMain) | per-platform |
| Serialization | `kotlinx-serialization-json 1.11.0` + `kotlin.plugin.serialization` (@kotlin) | commonMain / plugins |
| XML | xmlutil core `0.91.3` (streaming TTML validation/common fallback parsing) | commonMain |
| Concurrency | `kotlinx-coroutines-core 1.11.0` | commonMain |
| DI | Koin `4.2.1`: koin-core, koin-compose | commonMain |
| Images | Coil `3.5.0`: coil-compose (group `io.coil-kt.coil3`) | commonMain |
| AMLL artwork color | `com.materialkolor:material-color-utilities` `4.1.1` (newer stable AARs require compileSdk 37) | commonMain |
| Web runtime | `kotlinx-browser 0.5.0` + Ktor JS engine `3.5.0` | wasmJsMain |
| Desktop native APIs | JNA `5.14.0` + dbus-java `5.2.0` | jvmMain |
| Desktop audio + dynamic video | JavaCV `1.5.13` + FFmpeg `8.0.1-1.5.13` (host classifier only) — decodes playback audio and dynamic-cover frames; output stays `javax.sound.sampled` | jvmMain |
| Android settings | `androidx.datastore:datastore-preferences 1.2.0` | androidMain |
| Android audio | `media3-exoplayer 1.10.1` + `media3-session 1.10.1` | androidMain + :androidApp |

**Status update (2026-07-04):**
- **`multiplatform-settings`** — still deliberately NOT a dependency; `PlatformSettings` is a
  hand-rolled `expect class` (DataStore / `NSUserDefaults` / JVM prefs / `localStorage`).
- **Voyager / any navigation lib** — still not a dependency; `App.kt` uses a hand-rolled
  tab + push-stack navigation (3 tabs, NavigationRail on ≥600dp) — this is the decided approach.
- **SQLDelight `2.3.2`** — now present (see D3).
- **`androidx.palette:palette-ktx 1.0.0`** — now present in `androidMain`; drives
  `themeColorFromCoilImage()` (muted → vibrant → dominant, same as the original ImageParser).
- **`coil-network-ktor3`** — now present; remote album art loads via the Ktor stack
  (`RedefineNCMApp` registers `KtorNetworkFetcherFactory`).

### Goal #4 — "upgrade all dependencies to latest" (a *verified* pass)

This is its own task and **must not be done from memory**:

1. For every version, check the **current latest** on Maven Central / the library's release
   notes (use WebSearch/WebFetch). Do not assert "latest" without checking — versions in this
   file may already be post-cutoff for any given agent.
2. Respect the coupling rules above (Kotlin ↔ CMP ↔ Compose Compiler; AGP ↔ Kotlin).
3. **Keep shared versions converged across both repos** (Kotlin, coroutines, serialization, AGP
   where compatible). Kotlin `2.4.0` is already converged. AGP parity remains deferred by the
   empirically recorded KMP build failures above; do not force it merely for version equality.
4. Validate in a **real toolchain** (Android SDK + JDK 17 + macOS/Xcode for iOS). A bump that
   only "looks right" here is unverified.

---

## Conventions

- **Commit messages:** When creating commits or rewriting existing commit messages, use the
  Conventional Commit style below. Header is required. Body and Footer are optional. Commit
  message prose MUST be English.
- Header format MUST be `<type>(<scope>): <subject>`, or `<type>: <subject>` when scope is
  omitted.
  - `type` is required and MUST be one of: `feat`, `fix`, `docs`, `style`, `refactor`,
    `perf`, `test`, `chore`, or `revert`.
  - `scope` is optional and names the affected module or feature.
  - `subject` is required, should be concise, and should usually stay within 50 characters.
- If Body is present, separate it from the Header with one blank line. Use it to explain the
  motivation, concrete changes, and behavior differences from the previous version.
- If Footer is present, separate it from the Body, or from the Header when Body is omitted,
  with one blank line. Use it for Breaking Changes and closed issue references such as
  `Closes #123`.
- Do not treat Body or Footer as mandatory. Do not reinterpret "English" as "ASCII-only"
  unless the user explicitly asks for that stricter rule.
- Example:
  ```text
  feat(user): add user registration

  Implement registration by email and phone number.
  Tighten user data validation.

  Closes #456
  ```
- If asked to fix non-compliant commit messages, rewrite only the messages that violate this
  rule and preserve the committed file trees.
- **Kotlin official style** (`kotlin.code.style=official`).
- **Compose Multiplatform UI for all platforms.** No SwiftUI/native UI except platform chrome
  (Live Activity widget, floating window, notifications). iOS entry is
  `ComposeUIViewController { App() }` — the UI is Compose, not SwiftUI.
- **`org.jetbrains.compose.*` only in `commonMain`** — never `androidx.compose.*` directly,
  and never `LocalContext`/`LocalLifecycleOwner`/other `androidx.compose.ui.platform.Local*`
  (they don't exist off-Android). Use expect/actual wrappers.
- **State down via `StateFlow`/`collectAsState`, events up via lambdas.** No two-way binding.
- **DI: Koin.** Platform singletons (Ktor engine, `PlatformPlayer`, `PlatformSettings`) come
  from `platformModule()` actuals. `initKoin` loads `platformModule()` after `sharedModule`, so
  its bindings override the shared defaults (the in-memory player among them); keep that order.
- **HTTP: wrap every call in `safeApiCall { }`** (returns `T?`, swallows exceptions → `null`).
- **Serialization: kotlinx.serialization** with `ignoreUnknownKeys = true`, `isLenient = true`,
  `coerceInputValues = true`; `@SerialName` for divergent JSON keys (`ar`, `al`, …).
- **Do NOT reference** Room, Retrofit, OkHttp-as-API, Hilt, or Gson in shared code — they are
  Android-only and replaced by SQLDelight / Ktor / Koin / kotlinx.serialization. (OkHttp may
  appear only as a Ktor *engine* in `androidMain`.)
- **Preserve inline Chinese comments** — they carry porting intent from the original.
- **Copy goes in `shared/src/commonMain/i18n/{zh,en,ja}.xml`, all three at once** — read it through
  `strings`, and hold on-screen messages in view models as `UiText` (D7).

---

## UI design requirements (Material 3 Expressive)

Applies to all platforms, and the original Android repo is kept aligned (goal #3).

- **Color and containment:** browse pages use `surface`; navigation uses `surfaceContainer`
  at every size. Ordinary tracks and preference rows stay quiet; color marks only selected,
  playing, important or error states. Local artwork colors remain on features and artwork-led
  detail headers, and Now Playing and full-screen lyrics keep their immersive backdrops.
  Artwork accent extraction is off the UI thread and request-keyed. The app has no fixed brand
  hue: it starts neutral, follows played artwork, or follows Android wallpaper when enabled.
- **Shape and spacing:** follow the Material corner scale and segmented list geometry (16dp
  outer, 4dp inner, 2dp gaps; `connectedListItemShape()` in `ui/component/Expressive.kt`).
  The browse pane paints edge to edge but its content follows 16dp compact / 24dp wider gutters;
  measure the usable pane after the rail and side obstructions. `FeatureCorner` uses the 32dp
  Material step for the app's contained feature panels, not for every list or form.
- **Typography:** use both Material role sets with the same platform font and language-specific
  locales. Emphasized siblings have the same type size and line height; use them selectively
  for page/section headings, important actions and selection, and baseline roles for reading.
- **Surface hierarchy:** each page chooses a focus before it chooses an effect. The feature
  on Discover is Daily Picks (recognition when signed out); the immersive music moment is
  Now Playing and its lyric destination. Forms, preferences, licensing and tools use small
  app bars or quiet in-content headings. See [the page matrix](docs/M3_EXPRESSIVE_UI.md).
- **Shape morphing is the signature interaction.** Material morphs `ButtonGroup`,
  `ToggleButton` and `SplitButton` natively — prefer those over plain buttons/chips.
  `ui/component/ExpressiveShapeMotion.kt` supplies the same behaviour for surfaces the app
  draws itself: a `Morph`-backed `Shape`, named `MaterialShapes` pairs, and a press-driven
  progress bound to the theme motion scheme. `ExpressiveArtwork` takes the enclosing row's
  `interactionSource` to morph a cover while it is held.
- **Progress:** wavy indicators for prominent, full-width progress (downloads, recognition,
  user level, desktop mini strip). Do **not** make thin decorative bars wavy — anything under
  roughly 4dp has no room for wave amplitude and renders as a smudge.
- **Navigation chrome:** tall phone windows use a `HorizontalFloatingToolbar` of `ToggleButton`
  items. On Android, short/narrow windows use one measured compact dock with a direct player
  entry, not a second floating player. Wide, tall windows keep the navigation rail. Choose chrome
  from the usable window before IME padding; the dock and mini player stay out of the keyboard.
  A non-occluding fold does not split browsing. Keep Android page backgrounds edge to edge;
  apply cutout and window-caption insets to the content and controls, not around the painted page.
  Reapply the page's system-bar icon contrast after an Android configuration change. See
  [Android adaptive QA](docs/ANDROID_ADAPTIVE_QA.md).
- **Use the real Expressive APIs** (`MaterialExpressiveTheme`, motion scheme) provided by the
  pinned `material3` version; custom shapes and page palettes extend that theme rather than
  replacing it.
- **Playback:** `PlaybackPresentationTheme` scopes roomier shapes and heavier type without
  changing the inherited scheme or browse pages. Keep the circular mini player, the portrait
  Now Playing lyrics FAB and the full-screen AMLL island's 3.6-second timeout. Wide Now Playing
  takes its silhouette from the Apple Music reference: nearly square-edged artwork, slim seek
  and app-volume rails, unboxed transport glyphs, and an inline lyric column. Both layouts keep
  transport controls reachable through safe fold panes and scrolling.
- **Details and tools:** the playlist header confines the local gradient and gives primary
  Play All the leading part of a `SplitButtonLayout`; secondary actions live in its menu. Show
  the current track with a state marker as well as local color. Keep download actions next to
  status. The Settings gradient belongs to its bounded header, separate from preference groups
  and the category index.
- **Desktop floating window** (`DesktopLyricWindow`, since e82ebc0): frameless, transparent
  and always on top, with no toggle. It shows the current and next line in white with a shadow,
  left, centred or right; a hover toolbar has previous, next, text size, lock and close. Locked,
  it cannot be dragged or resized and lets clicks through on Windows. Bounds, alignment and text
  size persist. It never takes the keyboard from the main window, and on Windows it has no taskbar
  button or Alt+Tab entry; closing it from the system (taskbar, Alt+F4) switches it off like its own
  close button.
- **iOS Live Activity:** Lock Screen + Dynamic Island — title, current and next line, progress
  and a play/pause glyph, synced to position. Artwork (which needs an App Group to reach the
  extension) and the artist are not shown yet.

---

## Build & run

Prereqs: JDK 17, Android SDK (compileSdk 36 / build-tools / minSdk 24), Xcode 16+ (iOS,
macOS only), IntelliJ IDEA / Android Studio with the KMP plugin. Web browser tests require a
locally available Chrome/Chromium-compatible headless browser. Edge works as `CHROME_BIN`:
`shared/karma.config.d/edge-headless.js` stops msedge.exe relaunching itself, which made Karma
report a failed start, retry, and run the suite in several tabs over the same OPFS at once.

```sh
# First clone only: fetch the AMLL renderer submodule
git submodule update --init
# Android
./gradlew :androidApp:assembleDebug
# Desktop
./gradlew :desktopApp:run
./gradlew :shared:jvmTest
# iOS (macOS only) — then open iosApp/iosApp.xcodeproj in Xcode
./gradlew :shared:iosSimulatorArm64Test
# iOS device build: generate the version xcconfig first, and keep DerivedData off any
# iCloud-synced folder (iCloud stamps com.apple.FinderInfo, which codesign rejects).
# Signing comes from iosApp/Configuration/Local.xcconfig (git-ignored): TEAM_ID=<your team>,
# and APP_BUNDLE_ID=<id> when that team cannot register the default. The widget is
# $(APP_BUNDLE_ID).LyricWidget; the project file names no team.
sh iosApp/Scripts/stamp-version.sh
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug \
  -sdk iphoneos -destination 'generic/platform=iOS' \
  -derivedDataPath "$HOME/Library/Developer/Xcode/DerivedData/RedefineNCM_KMP-ios" \
  -allowProvisioningUpdates build
# Web development server
./gradlew :shared:wasmJsBrowserDevelopmentRun
# Web browser tests + production static distribution
./gradlew :shared:wasmJsBrowserTest :shared:wasmJsBrowserDistribution
# All tests
./gradlew :shared:allTests
```

`usesCleartextTraffic="true"` must be set in `androidApp`'s manifest (self-hosted HTTP API).

Release builds rename their symbols. R8 writes `androidApp/build/outputs/mapping/release/mapping.txt`
and the desktop ProGuard pass writes `desktopApp/build/proguard/mapping.txt` (it keeps line numbers);
CI uploads both as `symbol-map-*` artifacts beside the packages, and a tag's release attaches them
as `RedefineNCM_KMP-<version>-<platform>-mapping.txt` (decided 2026-10-21): workflow artifacts
expire after 90 days while the packages stay downloadable. A stack trace from an installed build is
readable only with the map of that exact build.

The Web production distribution is emitted at
`shared/build/dist/wasmJs/productionExecutable/`. Deploy it as a static site with the correct
`.wasm` MIME type. Browser networking requires CORS from the configured API/audio/image hosts;
an HTTPS page cannot call HTTP resources. Fetch cannot set a `Cookie` header, so Web sends the
cleaned cookie through the API's `cookie` query parameter. OPFS downloads require HTTPS or
`localhost` plus browser OPFS support. Browser autoplay, Media Session and Notification support
remain browser policy/capability boundaries; rejected autoplay leaves the player paused, and
lyrics remain visible in-page even when system notification support is unavailable.
Web microphone access for song recognition requires HTTPS or `localhost` plus site microphone
permission. An HTTPS deployment also cannot call an HTTP `/audio/match` backend; the backend must
use HTTPS and allow the Web origin through CORS.

---

## Current divergence from this spec

This is the **only** section describing what's broken/missing. Treat it as the work queue.
Everything above describes the target; everything here is a gap to close.

### Feature-parity pass vs the original app — DONE + BUILD-VERIFIED (2026-07-04)
Full file-by-file audit against `../RedefineNCM` (frozen 2026-06-12), then closed every common
feature gap; platform integrations use target-specific actuals:
- **fetchUID** now really calls `/user/account` and caches the UID (was a stub that never
  fetched); `refreshAccount()` clears it on account switch.
- **QR login fix**: the QR PNG bytes were never assigned → image never showed; now decoded
  from base64 locally.
- **Shuffle invariant restored**: `ExoPlayerPlatformPlayer.rebuildQueue()` walks the timeline
  in *play order* (`getFirstWindowIndex`/`getNextWindowIndex`), `skipToIndex` maps play-order →
  window index, and transitions/shuffle-toggles/timeline changes all trigger the single rebuild
  path; `NowPlayingViewModel` now collects `queue`/`currentIndex` live.
- **Player-status persistence**: `PlayerStatus.sq` + `Repository.get/savePlayerStatus` +
  `PlatformPlayer.restoreQueue` (no autoplay) + save on `MainActivity.onPause`.
- **Download manager**: `SongDownloadManager` owns the common queue/state model. The Downloads
  page remains as an internal route (pause/resume/cancel/retry/clear/delete local files). The
  common tab/sidebar entry is removed; Desktop alone exposes the route as a tool in its modal wide
  navigation rail, while Android keeps the `AndroidDownloadService` foreground notification as its
  entry point. The service stores
  the actual downloaded quality from
  `/song/url/v1`'s returned `level`. After publishing audio, it immediately registers the local
  snapshot, then independently saves original-format lyric and artwork sidecars; either sidecar
  may fail without changing the successful audio result. The ordered queue is persisted in
  SQLDelight before Android starts the foreground
  service; interrupted active states restore as queued work on the next process launch. Android
  keeps resumable partial files in app-private storage, validates HTTP byte ranges with strong ETag
  or Last-Modified `If-Range`, and publishes to MediaStore only after the complete file is present;
  a missing validator, changed entity, or server that ignores Range restarts safely from byte zero.
  Local-library sync is snapshot-based, not ID-only: platform scans return
  `DownloadedSongSnapshot` (song ID, file name, URI, size, modified time), `DownloadedSongsCache`
  caches that snapshot for O(1) row indicators, and `SongDownloadManager.syncWithLocalLibrary()`
  reconciles queued tasks with real files while importing disk-only downloads as Completed rows
  with best-effort `/song/detail` metadata. `SongDownloader` actuals only stream files to the
  platform download folder. Android writes `Downloads/RedefineNCM/` through `MediaStore` instead of
  the system `DownloadManager`; JVM writes `~/Music/RedefineNCM/`; iOS streams into
  `Documents/RedefineNCM/` and uses an NSURLSession background transfer for durable downloads.
  Disk-only imports recover sidecar status, Completed rows can backfill lyrics or artwork without
  redownloading audio, and local playback prefers valid same-source lyrics and local artwork.
- **Playlist behaviors**: `replacePlaylist` setting honored on song click,
  `playlistUpdatePlaycount` reported, no auto-jump to the full-screen player (original behavior).
- **Album-art theme color**: `themeColorFromCoilImage()` expect/actual (Android Palette; JVM,
  iOS and Web share the `skiaMain` RGB555 quantizer) wired into MiniNowPlayingBar (with luminance-adaptive content
  color + spring animation), PlaylistDetail hero, and both full-screen AMLL renderers.
- **Search container transform:** Home's search pill connects visually to the anchored Search
  editor. Animate the shared visual, not the editable field's layout; IME changes only resize
  the results viewport. A shortcut or a plain tab switch need not have a Home origin.
- **Responsive nav**: iOS and Web use NavigationRail on ≥600dp. Android uses one compact dock
  in short/narrow windows, and its player pages avoid separating folds reported by AndroidX
  WindowManager. An effective playback or navigation reflow uses a short spatial settle inside
  the new pane or slot. Keep the page background and editor stable, remove the old player entry
  immediately, and keep every moving control inside the current safe area. System reduced motion
  makes reflow immediate. Unchanged layouts and continuous split-divider drags do not animate.
  See [Android adaptive QA](docs/ANDROID_ADAPTIVE_QA.md). Desktop uses a collapsed modal wide navigation
  rail when there is room; expansion overlays content instead of resizing it. Full-screen lyrics
  remain one `AmllPlayerScreen` destination regardless of window size or dynamic-cover capability.
  Startup routes to NetEase login only when no switched-on provider holds an account.
- **Settings**: server availability check (`/inner/version/`, now on the accounts page beside the
  QQ gateway's check); the legacy-persisted
  `adaptOriginalAndroidLyric` value now controls the optional Android Live Update notification
  and Desktop floating-lyrics window (default off, immediate enable/disable); iOS Live Activity
  and Web lyrics remain independent. There is no AMLL renderer switch: the removed
  `useNativeAmllRenderer` key must not come back, and `SettingsBackupData` deliberately no longer
  declares it — `backupJson` sets `ignoreUnknownKeys`, so older exports still import.
  The lyric-source dropdown persists the four-state TTML/backend policy
  and discloses the third-party ID lookup. A source change applies to the current process
  immediately after the settings write so backend-only cancels an in-flight external lookup;
  durable-write failure rolls the process snapshot and current-song load back. The live-update
  notification uses the lyric as its title.
- **Update check on launch** (checkUpdate setting → GitHub releases/latest → Snackbar).
- Skipped intentionally: `HiddenTestActivity`, `serverMocker` (dev tools), `dailysignin`
  (declared but never called in the original either).

### WebView removal and renderer extraction — DONE (updated 2026-09-06)
- [x] Every WebView is gone: the four `LyricScreen.*` hosts, `WebviewJna`, `AmllWebBridge`,
      `AmllHostState`, `AmllSongDetails`, `AmllRendererSupport.*`, `amllAssets/`,
      `androidApp/amll-builder/`, the `webview-java` dependency and its JitPack repository, the
      ProGuard keep rules, and the `compose.layers.type=COMPONENT` startup workaround.
- [x] `DesktopOverlayWindow` and its `ProvideDesktopOverlayOwner` owner went with it; every call
      site was gated on the Legacy renderer being active.
- [x] The lyric engine and lyric model live in the `AMLL_Jetpack_Compose` submodule
      (github.com/RedSTARO/AMLL_Jetpack_Compose) and are consumed through `includeBuild`.
- [x] `AmllPlayerScreen` renders `NativeAmllScreen` on all four targets. The pre-migration
      `FullLyricScreen` / `NowPlayingScreen` remain removed.
- [x] `ui/screen/NowPlayingScreen.kt` (added 2026-09-06) is the Now Playing entry page every
      player entry point opens; its quotation-mark toolbar action opens the lyric page.
- [x] `USE_NATIVE_AMLL_RENDERER` is dropped from `SettingKeys`, the Settings UI and the backup
      schema; backups written while the setting existed still import.
- [x] The control island is one common surface on all four targets with Android's 3.6-second
      auto-hide everywhere; desktop adds a dedicated output volume slider to the expanded island.
- [x] The desktop lyric window has its own settings: show or hide, lock (no drag or resize, and
      click-through on Windows), and left, centre or right alignment of its two lines.
- [x] This branch passes `:shared:jvmTest`, `:desktopApp:compileKotlin`,
      `:shared:compileAndroidMain`, `:androidApp:assembleDebug`,
      `:shared:compileKotlinWasmJs`, `:shared:wasmJsBrowserTest`, and
      `:shared:wasmJsBrowserDistribution` on Windows. The iOS Kotlin source also passes
      `:shared:compileKotlinIosSimulatorArm64` on Windows; framework linking, the Xcode app,
      simulator tests, and runtime verification remain macOS/Xcode-gated.

### Build catalog — DONE + BUILD-VERIFIED (Android + Desktop + Web + iOS source, updated 2026-07-27)
- [x] `libs.versions.toml` + `shared/build.gradle.kts` declare every dependency the code imports
      (Ktor 3.5.0, kotlinx-serialization-json 1.11.0 + plugin, kotlinx-coroutines-core 1.11.0,
      Koin 4.2.1 + koin-android, Coil 3.5.0 coil-compose, datastore + androidx.core on androidMain,
      `compose.material3` on :desktopApp, and the Web browser dependencies). Engines are scoped
      per source set (OkHttp on Android/JVM, Darwin on iOS, JS/Fetch on Web).
- [x] kotlinx-serialization Gradle plugin applied (root `apply false` + `:shared`).
- [x] Dead `shared/src/desktopMain/` deleted (D1).
- [x] **VERIFIED GREEN:** `:shared:compileKotlinJvm`, `:desktopApp:compileKotlin`,
      `:shared:jvmTest` (PlayQueueTest passes), `:shared:compileAndroidMain`,
      `:androidApp:compileDebugKotlin`, `:androidApp:assembleDebug` (APK), and
      `:shared:compileKotlinIosSimulatorArm64`. Windows still cannot link or run the Xcode app.
      The build caught several issues reading had missed — all fixed:
      KDoc `/*`, `defaultRequest` lacking `parameter()` (use `url.parameters.append`), missing
      platform color extraction actuals, desktopApp missing material3, androidx.core too old for
      `setRequestPromotedOngoing`, and a `PlayQueueTest` `List<String>`/`List<String?>` inference.
- [x] **Web verified locally:** `:shared:compileKotlinWasmJs`,
      `:shared:wasmJsBrowserTest`, and `:shared:wasmJsBrowserDistribution` pass on Windows;
      Chrome Headless covers SQL persistence, page-exit lifecycle, and a real OPFS
      download/scan/blob-URL/delete round trip. The same tasks are enforced by `build-web` CI.
- [x] Deprecated `compose.materialIconsExtended` removed; shared self-drawn Material Symbols are
      used instead (2026-07-04).

### Goal #4 toolchain convergence — Kotlin DONE+verified; AGP deferred
- [x] **Kotlin `2.3.21 → 2.4.0`** (+ CMP `1.11.0 → 1.11.1`) — bumped and **build-verified** on
      Android + Desktop (with AGP 9.0.1 / Gradle 9.1.0). Kotlin is now converged with the original.
- [ ] **AGP `9.0.1 → 9.2.0` deferred.** Empirically (2026-06-11): AGP 9.2.0 needs Gradle ≥ 9.4.1;
      after bumping the wrapper, it then fails to resolve `com.android.tools.build:aapt2:9.2.0` and
      breaks configuration-cache serialization of `MergeResources`. Reverted to the green
      9.0.1/9.1.0. Revisit when those AGP-9.2 issues clear (or disable config cache to retry).

### Dead / leftover code
- [x] **`Greeting.kt` / `GreetingUtil.kt` + `compose-multiplatform.xml` deleted** (2026-06-13) — template stubs removed; no references existed.
- [x] **Unused `ImageColorExtractor` expect/actual chain, template tests, duplicate YRC/download
      reconciliation code, and tracked runtime artifacts removed** (2026-07-10).
- [x] **`wasmJsMain/` enabled and completed** (2026-07-11) — target, entry point, dependencies,
      real browser player, Media Session, local persistence, OPFS download/offline playback,
      platform actuals, browser tests and production distribution are wired. Leaving the page
      pauses playback and cancels pending stream resolution; a hidden tab keeps playing (D2).

### Latent runtime gaps (compile fine; will surface when exercised)
- [x] **HttpClient base URL / cookie wired** (updated 2026-07-11) — every `platformModule()` now builds
      its client via `HttpClientFactory.create(baseUrl, realIP, cookieProvider, engine)`, sourcing
      `baseUrl` (SettingKeys.SERVER, default `https://ncm.tryagain.icu/`) and `cookie`
      (SettingKeys.COOKIE) from `PlatformSettings`. `HttpClientFactory.create` was completed to
      port the original's interceptor (base URL + `realIP` 192.168.1.1 + `timestamp` cache-buster
      via Ktor `getTimeMillis()` + cleaned cookie). The base URL is fixed when the Koin singleton
      is created, so changing the server takes effect next launch; the cookie provider is read on
      every request, so login/logout applies immediately. Native targets send the cookie header;
      Web uses the API-compatible `cookie` query parameter because Fetch forbids that header.
      A non-empty cookie is attached to login paths too, matching the existing port behavior.
- [x] **`kotlinx-coroutines-swing` added to `shared/jvmMain`** (2026-06-13) — `Dispatchers.Main` now resolvable in `jvmTest` and `DesktopFloatingWindowController`; still present in `desktopApp` (harmless duplicate).
- [x] **Coil network fetcher added** (`coil-network-ktor3`) — remote album art loads;
      `RedefineNCMApp` registers `KtorNetworkFetcherFactory`.
- [x] **`Platform` form-factor flags reconciled** — `isDesktop`/`isMobile` have common defaults;
      all enabled targets, including Web, compile against the same interface.

### Misplaced / misnamed
- [x] **Media controls split by D4** (2026-09-08) — `commonMain/smtc/MediaControls.kt` holds only
      `MediaControlsSink` and `expect val osMediaControls`; `MediaControlsIntegrator` is desktop-only
      in `jvmMain/smtc/MediaControlsIntegrator.kt`, and `jvmMain/smtc/WindowsMediaControls.kt` is the
      Windows binding. The misnamed `WindowsSmtcIntegration.kt` was deleted on 2026-06-11.

### Platform integration status
- [x] **App, DI and real players are wired on all enabled targets.** `initKoin()` runs from every
      entry point; Android binds `ExoPlayerPlatformPlayer`, Desktop binds `JvmMediaPlayer`, iOS
      binds `IosAVPlayer`, and Web binds `WebPlatformPlayer`. All four are build-verified; iOS was
      link- and device-verified on 2026-08-21 (`:shared:iosSimulatorArm64Test` = 374 passing, signed
      `.app` installed on an iPad). Actual audio output on an iOS device is still unverified.
- [x] **Song recognition is wired on all enabled targets** (2026-07-12). Shared fingerprint,
      resampler, DTO and ViewModel tests pass in `:shared:jvmTest`; Desktop compilation, Android
      assembly, and Wasm compilation/browser tests/distribution are green. A recorded audio sample
      generated by the Kotlin fingerprint path matched through the live LAN `/audio/match` backend.
      **Verification boundary:** these checks do not exercise live microphone capture on real
      Android, iOS, Desktop, or Web devices. iOS remains source-only here because Windows has no
      Xcode.
- [x] **Playback record reporting + account readback — IMPLEMENTED; START ROUTE NOT LIVE-VERIFIED** (2026-07-13).
      The configured backend was upgraded to `4.36.2`; route probes confirm `/scrobble/v1` and
      `/relay/play/state/submit` are registered. Upstream source implements `/weblog`; stable
      playback now sends its dedicated `startplay` action immediately, while half-play accounting
      uses `/scrobble/v1` exclusively. The same startplay request shape previously succeeded as the
      first stage of a controlled two-stage old-backend check, but was not isolated there.
      Structured result state, bounded account readback, credential/generation isolation, SQLDelight
      level-cache refresh, and current-account UI refresh are covered by common/JVM tests. A direct
      real-account check of the combined startplay + NCBL behavior on the upgraded backend is still pending.
- [ ] **Precise inbound playback roaming remains externally gated** (2026-07-13). The deployed relay
      route supports submit, but no pull/get contract is available, and record/recent endpoints omit
      progress, session ID, play mode, revision, and remote queue state. Exact two-way progress/queue
      restoration needs a new server API. Windows cannot validate the iOS runtime path.
- [x] **Android audio backend — ExoPlayer + MediaSession, BUILD-VERIFIED** (2026-06-13).
      `media3-exoplayer 1.10.1` + `media3-session` added to `androidMain` (and to `:androidApp`
      directly for `PlaybackService`).
      - `shared/src/androidMain/player/RedirectingDataSourceFactory` intercepts
        `redefinencm://playbackPlaceHolder?id=xxx` URIs and resolves to real CDN URLs via
        `Repository.getSongUrl()` (runBlocking on ExoPlayer's IO thread — same as original).
      - `shared/src/androidMain/player/ExoPlayerPlatformPlayer` is a Koin singleton (created on
        the main thread in `androidContext()`); implements all `PlatformPlayer` StateFlows via
        `Player.Listener`; position synced every 200 ms while playing.
      - `AndroidPlatformModule.platformModule()` now overrides the shared `InMemoryPlatformPlayer`
        binding with `ExoPlayerPlatformPlayer`.
      - `androidApp/PlaybackService` is a `MediaSessionService`; wraps the same Koin-singleton
        ExoPlayer in a `MediaSession` for OS media controls; registered in `AndroidManifest.xml`
        with `foregroundServiceType="mediaPlayback"` + required foreground-service permissions.
      - Lyric sync added to `NowPlayingViewModel.initLyricSync()` — combines `currentPosition` +
        `lyricMap` → `lyricIndex` + calls `lyricSurface.updateLyric(...)`.
      - **Build-verified:** `:shared:compileAndroidMain`, `:androidApp:compileDebugKotlin`,
        `:androidApp:assembleDebug` (APK), `:shared:compileKotlinJvm`, `:shared:jvmTest` all green.
- [x] **Desktop native media controls are implemented.** Windows SMTC uses direct JNA/COM WinRT
      interop without a helper DLL; Linux uses MPRIS. Both consume the shared metadata and player
      command pipeline. Windows has a real-HWND native regression test; JNA `Structure` types used
      across the module boundary must not be private because JDK 21 blocks reflective field access.
      Keep all Windows session creation, metadata/timeline updates, and release on the dedicated
      SMTC MTA thread so `RoInitialize` and `RoUninitialize` stay paired on one thread.
- [x] **iOS Live Activity source and Xcode target are wired, and the app now builds and installs
      on a real device** (2026-08-21, macOS 26 / Xcode 26.5). Kotlin publishes serial
      `LiveActivityData`; Swift drives ActivityKit and the LyricWidget extension renders Lock Screen
      and Dynamic Island content. `LyricWidget.appex` is embedded, signed, and installs. **Still
      unverified:** ActivityKit behaviour at runtime — the Live Activity is only observable on a
      device by hand, and the Dynamic Island layout needs Dynamic-Island-capable hardware.
- [x] **Desktop floating window is wired and Expressive** (updated 2026-07-12) —
      `desktopApp/main.kt` opens a frameless, transparent, always-on-top Compose window that
      renders `DesktopFloatingWindowController`'s `floatingLyricData` (see the UI requirements
      above for its toolbar, lock and alignment; the artwork palette and the always-on-top toggle
      went with e82ebc0).
- [x] **The shared UI uses real Material 3 Expressive** (updated 2026-07-12) —
      `MaterialExpressiveTheme`, `MotionScheme.expressive()`, the complete typography scale,
      shared page/state/motion primitives, and visible-image-driven local palettes are applied
      across the KMP pages. Palette foreground roles are contrast-checked; Android uses Palette
      while JVM/iOS/Web share the RGB555 quantizer.

### Not started
- [x] **SQLDelight cache** (D3) — DONE (plugin + 12 tables + drivers + cache-then-network +
      PlayerStatus playback persistence + DownloadQueue task persistence; build-verified 2026-07-13).
- [x] **`PlayQueue` + `PlayQueueTest`** (shuffle regression suite) — DONE (2026-06-11), pure
      Kotlin and build-verified. All four players publish queue/index/current media from a
      single rebuilt play-order snapshot; do not reintroduce parallel ordering paths.
- [ ] Provider-neutral domain model (DTO → domain mapping) — decided in D6 as the keystone; the
      library and playlist screens still read NetEase DTOs.
- [x] Navigation: decided — the hand-rolled tab + push stack in `App.kt`; Voyager is not used.
- [ ] Goal #4 verified dependency upgrade + cross-repo version convergence.
- [x] CI pipeline covers common tests, Android, all three Desktop packages, iOS compile/Xcode
      checks, Web browser tests + production distribution, artifacts, tag releases and aggregate
      Telegram status.

> **When in doubt, the source on disk is the truth about _what exists_; this document is the
> truth about _what it should become_.** If they conflict on a fact (e.g., a version number),
> trust the file and fix this doc; if they conflict on a decision (e.g., source-set naming),
> trust this doc and fix the code.
