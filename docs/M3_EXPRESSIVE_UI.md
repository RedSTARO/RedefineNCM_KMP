# Material 3 Expressive UI

The shared Compose route stack serves Android, iOS, Desktop, and Web. This redesign makes the
music or task the visual focus rather than tinting each entire page. It does not add a route,
change a provider capability, or change how playback, downloads, or sign-in work.

## From Material 3

- The content pane is `surface`; the navigation region is `surfaceContainer` at every width.
  `secondaryContainer`/`onSecondaryContainer` mark the selected destination; primary roles mark
  the most important action; error feedback uses the error role pair. A tested artwork palette
  is used when a surface explicitly represents a track, album or other collection.
- Use both typography sets. For example, the small app bar uses `titleLarge`; in-content page
  headings use `headlineLargeEmphasized`. The emphasized role changes weight and tracking, not
  size. Both sets carry the same platform font and locale mapping.
- Segmented lists use 16 dp outside corners, 4 dp at inner joints, and a 2 dp gap (Compose List
  tokens). Compact content gutters are 16 dp and wider gutters are 24 dp. Keep normal Material
  control sizes and a 48 dp minimum target. Use Material’s native shape morphs where practical.
- Use spatial springs for geometry and effects springs for color/opacity. Routine tabs use an
  effects-only transition, pushed screens travel a short distance, and the Home search pill
  connects to its editor with a container transform. Use Multi-browse Carousel when the visual
  content supports masked peeks, with a way to browse every item without a swipe. Status is not
  conveyed by tint alone.

## App decisions

The app starts neutral, can follow the cover currently playing, and still supports Android’s
optional wallpaper color. The player keeps its artwork-led presentation, shapes and type;
real window constraints determine how much room the artwork gets.
The 32 dp Material radius is assigned to feature panels, not to every surface. Art may tint a detail
header or the immersive player; most list rows do not extract their own background color. Body
pane widths, when a supporting pane enters, and the travel distances and use of snap under
reduced motion are product choices, not Material component requirements. Widths are measured
inside the available pane after navigation and safe edges. An occluding hinge still takes
precedence over every layout choice.

| Routes | Focus / narrow-to-wide behavior |
| --- | --- |
| For You | A two-part record jacket pairs an illustrated pressing with one main action: Play All when Daily Picks has tracks, Identify a Song otherwise. Loaded cover art replaces the printed insert; with no image the illustration is complete, not a loading tile. In a narrow pane the print sits above the label, on a wide one they share a spread. The playlist gallery uses Material's multi-browse keylines: printed covers open and narrow with the gesture. Title and plays sit on a solid index label rather than over the image. A spine keeps its number; the whole visible sleeve opens the playlist. Reduced motion uses equally sized sleeves and direct paging. Its companion track list previews the first three picks in order; Browse opens the whole list. These sections sit beside each other only when both are readable. Account recovery and cached results never block search or recognition. |
| Search | When the Home pill is visible, switching between Home and Search connects it to the pinned editor with a container transform. Only the pill or an explicit search shortcut requests the keyboard. The editable field itself is laid out at its final bounds; the IME resizes only the scrollable body. |
| Me | Keep cached identity and level visible, bound the profile wallpaper, and place device shortcuts before playlist groups. |
| Daily Picks, playlist, album, artist | Give cover art, metadata and primary actions an adaptive header, with a smaller presentation in short windows. The playlist split button keeps Play All primary and opens Download All and Save as Local Playlist where available. |
| Local library, local playlist | Make creation/import discoverable; show local tracks in the same segmented list language as online tracks. |
| Now Playing, lyrics | Wide Now Playing pairs the square cover and persistent transport at left with the existing AMLL lyric viewport at right on the shared artwork backdrop. The desktop rail is hidden here. Portrait and constrained windows keep the Expressive player; measure its controls before sizing the cover. The lyrics shortcut opens the same renderer in the dedicated view with its 3.6-second control island. |
| Downloads, recognition | Surface current work first. Use status chips in wide downloads and a status selector in narrow panes. Recognition keeps the listen, cancel and retry controls next to their state. |
| Settings, Accounts, Login, Licenses | Keep navigation stable; offer a settings category picker or a supporting index, reflow account configuration and login forms in place, and show license text in a bounded reading pane. |

The mobile floating toolbar or measured compact dock and the wide rails share navigation
roles, not a fixed footprint. The desktop playback strip, mini player and playback sheets
share player emphasis. Web boot and in-page lyrics use compatible neutral surfaces; the iOS
Live Activity and the desktop lyric window remain native companions, not alternate app routes.

## For You preview

The [compact dark edition](previews/home/compact-dark-records.png) and the
[wide light edition](previews/home/wide-light-records.png) show the actual Compose feed,
not a mockup. They use fictional records, original offline cover images and no account.
The [gallery drag and snap](previews/home/gallery-swipe.gif) is a slowed crop from the same
running UI. Watch the flower cover open into a readable index card while its neighbour narrows.
Regenerate the frames with `./gradlew :shared:jvmTest --tests '*HomeFeedRenderTest'`, then
`python scripts/render_gallery_motion.py` (Pillow) for the GIF. Additional frames cover
guest mode, no cover at 160% text, account failure and a short Japanese window.

## Verification checklist

- Walk each tab and pushed route, including loading, cached, empty and failure states. From
  Home, record the search field's container transform and its return. Check that the editor lands
  once and stays at the same bounds with the IME up or down. The draft, cursor and manual IME
  dismissal should survive resizing; a Home search opens the IME, a plain tab switch does not.
- On Home, hold the primary action and check the record's response, then repeat with reduced
  motion and a missing cover. Drag the playlist gallery partway: the very same sleeve should
  widen, not just move. Its paper label adapts to the aperture without losing the accessible
  name or touching its neighbour. Try desktop arrows, Shift-wheel and the complete vertical
  list; with reduced motion the sleeves move directly at a fixed width. Open any opening track or the full daily
  list. Scroll the feature behind the status bar and back: artwork bleeds through but controls
  stay clear. `HomeFeedRenderTest` renders the actual feed with offline fixtures and saves its
  review frames to `shared/build/reports/home-design/`.
- Use compact portrait, wide, short and narrow split-screen, and (on Android) a fold or hinge.
  Look for cut-off actions and double player entrances. Try light, dark, larger fonts and
  English, Chinese and Japanese. Keep a playlist, queue or editor open through a resize.
- Exercise the primary action and the secondary menu on catalog and download lists; verify a
  playing row still identifies itself without color. Open lyrics and check seek and collapse
  separately. See [Android adaptive QA](ANDROID_ADAPTIVE_QA.md) for the full fold matrix.
- Run common/JVM and Android host tests, build Android/Desktop/WASM, and run the Web boot tests.
  An iOS build and Dynamic Island/Lock Screen visual check need macOS/Xcode and compatible hardware.

Design references: [Building with M3 Expressive](https://m3.material.io/blog/building-with-m3-expressive),
[Material carousels](https://m3.material.io/components/carousel/guidelines), [Material layout](https://m3.material.io/foundations/layout/overview),
[lists](https://m3.material.io/components/lists/overview),
[typography](https://m3.material.io/styles/typography/overview), and
[motion](https://m3.material.io/styles/motion/overview).
