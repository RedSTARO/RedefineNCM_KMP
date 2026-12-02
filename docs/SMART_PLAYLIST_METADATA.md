# 智能编排能从网易云拿到什么？

## 可核对的接口

本项目原生传输的参考为 [api-enhanced `4a7d557`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/tree/4a7d557326d16d2f1e5172ee69c9471eb3a50173)，另对照了上游默认分支 `23d9e9d` 的百科、音质及智能播放模块。模块大多直接转发网易云响应；模块的请求参数不是响应字段契约。

| 公开入口 | 能拿来做什么 | 不能据此认定 |
|---|---|---|
| [`/song/detail`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/blob/4a7d557326d16d2f1e5172ee69c9471eb3a50173/module/song_detail.js)、[`/playlist/track/all`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/blob/4a7d557326d16d2f1e5172ee69c9471eb3a50173/module/playlist_track_all.js) | `songs[].id/name/ar/al`、`dt`（毫秒）等目录信息；确定曲目及其原始位置、时长和专辑。 | 音质/时长/曲风或专辑相同，不等于可对拍。未发现有契约的头尾拍点。 |
| [`/song/wiki/summary?id=…`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/blob/23d9e9d7ee5dfeccfc3b15916ccd9da1f76d3ea4/module/song_wiki_summary.js) | 单曲请求 `songId`，转发 `/api/song/play/about/block/page`。[网易云公开说明](https://m.163.com/dy/article/HBOVG61F05178FFG.html)确认音乐百科包含曲风、乐器及 BPM（每分钟拍数）等内容。应用已解析 `data.blocks[].creatives[]` 的百科展示块：`uiElement.mainTitle.title` 是栏目名，栏目值来自自身 `uiElement` 和 `resources[].uiElement`。 | 不是保证返回固定 `bpm` 字段的批量音频特征接口。标题与内容、覆盖率、登录态均可能变化。全曲一个 BPM 没有头尾拍相位、可靠拍号或可重叠窗口；本功能没有按文本猜测调性。 |
| [`/song/music/detail`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/blob/23d9e9d7ee5dfeccfc3b15916ccd9da1f76d3ea4/module/song_music_detail.js)、[`/song/url/v1`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/blob/4a7d557326d16d2f1e5172ee69c9471eb3a50173/module/song_url_v1.js) | 音质档位细节、可播放音源；实际能获得哪一种取决于服务和权限。 | 不用码率当 BPM，不用试听片段代替原曲尾，也不绕过音源权限。 |
| [`/song/chorus`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/blob/23d9e9d7ee5dfeccfc3b15916ccd9da1f76d3ea4/module/song_chorus.js) | 模块标注“副歌时间”，把单个 `id` 放入 `ids` 调用 `/api/song/chorus`。 | 副歌段不等于下拍或安全的换轨点。未得到可依赖的响应、单位与覆盖率契约，不接入编排。 |
| [`/playmode/intelligence/list`](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced/blob/23d9e9d7ee5dfeccfc3b15916ccd9da1f76d3ea4/module/playmode_intelligence_list.js) | 接受种子曲 `id`、歌单 `pid`、起始曲 `sid`、数量 `count` 的智能推荐请求；客户端现有响应包含 `data[].id/alg/recommended/songInfo`。 | “智能播放”/心动模式不是按过渡兼容性重排当前歌单的契约，也不保证原条目各出现一次。 |

匿名、无 Cookie、只读请求[网易云公开响应样本 `songId=185868`](https://music.163.com/api/song/play/about/block/page?songId=185868)，HTTP 200、`code=200`。在 `showType=SONG_PLAY_ABOUT_TAB_SONG_BASIC` 下实见 `creativeType="bpm"`，`uiElement.mainTitle.title="BPM"`，`uiElement.textLinks[0].text="71"`。同一响应有曲风、推荐标签和语种区块，不见可用的节拍网格、拍号或站方调性契约。该样本证明结构存在，不代表每首歌都有这个字段。本次核查未使用用户账号或第三方公共代理。应用沿用现有网易云客户端的服务与会话配置，不新增代理；在线无字段或请求失败均按缺数据处理。

## 智能编排的证据和限制

- 优先复用设备内存中已有的音频分析；每次最多额外尝试分析 24 首不同歌曲，复用播放器分析器，先下载文件、后标准音质音源。不会为预览等待神经模型下载。全部已加载的播放槽位都会保留，含重复曲目；首曲不变。不会替用户修改远程或本地原歌单。
- 音频确认的边逐对按「前曲尾 → 后曲头」由实际播放的过渡规划器验证。拍点、重拍、调速范围、拍号、完整时窗、调性和专辑连续边界都比单曲 BPM 更重要。无可用神经模型时，可用从音频中测得的稳定强拍；节奏不明确时仍可普通淡化，而不是猜拍点。
- [百科适配器](../shared/src/commonMain/kotlin/com/leejlredstar/redefinencm/kmp/data/NeteasePlaylistHints.kt)只取明确 BPM 栏目中无歧义、合理范围的值。缺失或冲突就当未知。百科估计是排序的次级证据，不能增加「按音频确认」计数，不能建立网格或造出高级过渡。实际播出结果仍由双播放器和音源决定。
- 先预览重排、实测兼容对数及仅 BPM 估计数，再决定是否播放。确认才替换播放队列、关闭随机并开启可在设置中关闭的智能过渡。未找到分数更好的顺序则保序。

离线复现和模拟器结果见[过渡实播 QA](../tools/automix-model/android-playback-qa.md)。
