# TachiMeowmi Design System

Canonical visual and interaction specification for TachiMeowmi (Stage 2 onward). Applies to the Compose theme (`MeowmiEditorialColorScheme`), shared presentation components, and the interactive blueprint at [docs/design-preview.html](docs/design-preview.html).

## Identity and Principles

- **Editorial readability first.** Manga cover art and reading pages are the visual hero. Chrome stays quiet, flat-toned, and low-chroma.
- **Warm neutral ink and paper, icon-red accent.** Charcoal Dark (`#111318`) with cream ink (`#F5F0E6`) and the icon red lifted for dark surfaces (`#F45D58`) is the default dark experience; Warm Paper Light (`#FAF7F2`) with deep charcoal ink (`#191B22`) and deep icon red (`#C01A1E`) is the default light experience. The seal itself is always drawn in its own red (`#D32426`); the icon blue (`#2D80C1`) appears only as the launcher tile and as the quiet `secondary` family. Amber is reserved for warnings.
- **Minimalist copy, zero handholding.** Controls name their action. Do not add subtitles that repeat a heading, captions under self-explanatory buttons, or verbose status banners. Use single-glyph icons for state (download check, lock shield, source dot) rather than wordy text pills.
- **Strict text containment.** Every card, cover tile, list row, and flex/grid child enforces `min-w-0` / weighted constraints, clipping, and ellipsis or `maxLines` truncation so long titles never overflow or collide.
- **The reading cat is the brand.** The seal (black cat reading a book inside a red ring; `ic_launcher_foreground.xml`, `ic_meowmi_mark.xml`, composable `MeowmiSeal`) is the same artwork on Android and PC, regenerated from `tools/brand/`. It appears ONLY in:
  1. App launcher icon, themed (monochrome) icon, shortcuts, PC window, taskbar, tray and browser tab icons. Notifications use the cat-head glyph (`ic_meowmi_notification.xml`).
  2. Startup: the cat blinks, then turns a page (`vd_meowmi_splash.xml`, about 0.6 s, the one authored motion moment).
  3. Brand mark in the More header, the Vault lock header and the PC sidebar.
  4. First-run setup header (72dp seal above the welcome title).
  5. Empty and loading states (72dp seal above one short line).
  Do not place cat motifs, paw icons, or mascots on manga covers, navigation tabs, source rows, or reader chrome.

## Color Tokens

All color values match the Stage 2 editorial contract verbatim across `DESIGN.md`, `docs/design-preview.html`, and `MeowmiEditorialColorScheme.kt`.

### Charcoal Dark (Default Dark)

| Role | Hex | Usage |
| --- | --- | --- |
| `background` | `#111318` | App canvas |
| `surface` | `#111318` | Base surface |
| `surfaceContainerLowest` | `#0C0E12` | Recessed troughs, reader backdrop, wells |
| `surfaceContainerLow` | `#161920` | Bottom navigation bar, subtle strips |
| `surfaceContainer` | `#1B1F28` | Standard cards, grouped lists, rails |
| `surfaceContainerHigh` | `#222733` | Modals, bottom sheets, active controls |
| `surfaceContainerHighest` | `#2B3140` | Pressed states, chips, elevated toggles |
| `onBackground` | `#F5F0E6` | Primary text on canvas |
| `onSurface` | `#F5F0E6` | Primary text on surfaces |
| `onSurfaceVariant` | `#A5ABB8` | Secondary metadata, inactive icons |
| `primary` | `#F45D58` | Active tab indicator, primary CTAs, progress bar |
| `onPrimary` | `#2B0706` | Text/icons on primary fills |
| `primaryContainer` | `#4A1415` | Selected chips, highlighted pill fills |
| `onPrimaryContainer` | `#FFDAD6` | Text/icons on primary container |
| `secondary` | `#86B6DE` | Neutral secondary accents |
| `onSecondary` | `#0B2238` | Text/icons on secondary fills |
| `secondaryContainer` | `#1D3248` | Tonal secondary buttons, badges |
| `onSecondaryContainer` | `#D3E6F8` | Text/icons on secondary container |
| `tertiary` | `#6DC49A` | Healthy state, completed/downloaded accents |
| `onTertiary` | `#092619` | Text/icons on tertiary fills |
| `tertiaryContainer` | `#183A2B` | Healthy badge fill |
| `onTertiaryContainer` | `#BCEFD4` | Text/icons on tertiary container |
| `error` | `#FF8FB1` | Dead source, destructive actions, errors |
| `onError` | `#3D0A1E` | Text/icons on error fills |
| `errorContainer` | `#4D1830` | Error badge fill, destructive container |
| `onErrorContainer` | `#FFD9E3` | Text/icons on error container |
| `outline` | `#394052` | Focused borders, active dividers |
| `outlineVariant` | `#262B38` | Hairline separators (1dp) |

### OLED True-Black (`isAmoled = true`)

Preserves all ink, `primary`, `secondary`, `tertiary`, `error`, and `outline` accents from Charcoal Dark while dropping base surfaces to true black and stepping containers down for power efficiency and zero haloing.

| Role | Hex |
| --- | --- |
| `background` | `#000000` |
| `surface` | `#000000` |
| `onBackground` | `#F5F0E6` |
| `onSurface` | `#F5F0E6` |
| `surfaceContainerLowest` | `#08090C` |
| `surfaceContainerLow` | `#0E1015` |
| `surfaceContainer` | `#13161D` |
| `surfaceContainerHigh` | `#1A1E27` |
| `surfaceContainerHighest` | `#232834` |

### Warm Paper Light (Default Light)

| Role | Hex | Usage |
| --- | --- | --- |
| `background` | `#FAF7F2` | App canvas |
| `surface` | `#FAF7F2` | Base surface |
| `surfaceContainerLowest` | `#FFFFFF` | Cover backplates, high-contrast inputs |
| `surfaceContainerLow` | `#F4EFE7` | Bottom navigation bar, subtle strips |
| `surfaceContainer` | `#EDE6DC` | Standard cards, grouped lists, rails |
| `surfaceContainerHigh` | `#E4DCD0` | Modals, bottom sheets, active controls |
| `surfaceContainerHighest` | `#DBD1C3` | Pressed states, chips, elevated toggles |
| `onBackground` | `#191B22` | Primary text on canvas |
| `onSurface` | `#191B22` | Primary text on surfaces |
| `onSurfaceVariant` | `#5B606E` | Secondary metadata, inactive icons |
| `primary` | `#C01A1E` | Active tab indicator, primary CTAs, progress bar |
| `onPrimary` | `#FFFFFF` | Text/icons on primary fills |
| `primaryContainer` | `#FFDAD6` | Selected chips, highlighted pill fills |
| `onPrimaryContainer` | `#410003` | Text/icons on primary container |
| `secondary` | `#27659C` | Neutral secondary accents |
| `onSecondary` | `#FFFFFF` | Text/icons on secondary fills |
| `secondaryContainer` | `#D5E6F6` | Tonal secondary buttons, badges |
| `onSecondaryContainer` | `#0C2740` | Text/icons on secondary container |
| `tertiary` | `#287A56` | Healthy state, completed/downloaded accents |
| `onTertiary` | `#FFFFFF` | Text/icons on tertiary fills |
| `tertiaryContainer` | `#C4EED7` | Healthy badge fill |
| `onTertiaryContainer` | `#08291A` | Text/icons on tertiary container |
| `error` | `#9E1146` | Dead source, destructive actions, errors |
| `onError` | `#FFFFFF` | Text/icons on error fills |
| `errorContainer` | `#FFD9E2` | Error badge fill, destructive container |
| `onErrorContainer` | `#3F0018` | Text/icons on error container |
| `outline` | `#8B847A` | Focused borders, active dividers |
| `outlineVariant` | `#D8CFC2` | Hairline separators (1dp) |

### Semantic Source Health Badges

Used in the Multi-Source Sources panel, Updates retry chips, and Browse / Extensions health views. Always pair the colored dot/glyph with concise status text so color is never the sole indicator.

| State | Dark / OLED | Light | Meaning |
| --- | --- | --- | --- |
| Healthy | `#6DC49A` | `#287A56` | Normal latency and HTTP 2xx responses |
| Cloudflare / Warning | `#E0A458` | `#96590F` | Challenge gate or update available |
| Throttled / Slow | `#E88D4F` | `#C25E1A` | HTTP 429 or degraded transfer speed |
| Dead / Error | `#FF8FB1` | `#9E1146` | Likely dead (404/DNS/repeated failure) or removed from store |

## Elevation and Surface Ladder

TachiMeowmi communicates depth through tonal surface steps and hairline borders (`1dp outlineVariant`) rather than heavy drop shadows.

- **Level 0 (`background`):** Screen canvas, grid gutters.
- **Level 1 (`surfaceContainerLow`):** Bottom navigation bar, navigation rail, section strips.
- **Level 2 (`surfaceContainer`):** Content cards, Source priority rows, grouped settings lists.
- **Level 3 (`surfaceContainerHigh`):** Modal bottom sheets, dialogs, floating reader HUD pills.
- **Level 4 (`surfaceContainerHighest`):** Pressed ripples, selected segment track, high-emphasis tooltips.
- **Borders:** Use `1dp` `outlineVariant` hairlines only where two adjacent surfaces share similar tone. Do not place colored `border-left` / `border-right` accent bars above `1dp` on cards or list items.
- **Shadows:** Reserve soft offset shadows for floating overlays (bottom sheets, reader auto-scroll bar, transient popovers, modals) and cover thumbnails resting above the canvas.

## Typography

Use crisp system/platform grotesk sans for UI chrome, tabular numerals for all changing or aligned numbers (chapter numbers, unread counts, speeds, timestamps, match counts), and restrained editorial serif accents strictly inside cover art or display moments where needed.

| Role | Size / Line Height | Weight | Tracking | Usage |
| --- | --- | --- | --- | --- |
| Display Small | `28sp / 34sp` | 600 | `-0.02em` | Vault header, empty state title |
| Headline Small | `22sp / 28sp` | 600 | `-0.015em` | Manga detail title, modal titles |
| Title Large | `19sp / 24sp` | 600 | `-0.01em` | Top app bar screen titles |
| Title Medium | `16sp / 22sp` | 600 | `-0.005em` | Section headings, card titles |
| Title Small | `14sp / 20sp` | 600 | `0` | Chapter row titles, source names |
| Body Medium | `14sp / 20sp` | 400 | `0` | Standard body text, list content |
| Body Small | `12sp / 16sp` | 400 | `0.01em` | Secondary metadata, timestamps |
| Label Large | `13sp / 18sp` | 600 | `0.01em` | Primary buttons, segmented toggles |
| Label Medium | `12sp / 16sp` | 600 | `0.02em` | Shelf pills, source chips |
| Label Small | `11sp / 14sp` | 600 | `0.02em` | Unread counts, health tags |

Rules:
- Enable `fontFeatureSettings = "tnum"` (CSS `font-variant-numeric: tabular-nums`) on chapter lists, unread badges, transfer speeds, probe latencies, progress counters, and reader page scrubbers.
- Maintain contrast of at least `4.5:1` for body/placeholder text and `3:1` for large text and non-text UI indicators across Charcoal Dark, OLED Black, and Warm Paper Light.
- Reserve monospace strictly for measured technical telemetry (transfer speeds, latencies, byte ratios, `FLAG_SECURE` flag tag).

## Shapes

Aligned with Material 3 `Shapes`:

| Token | Radius | Usage |
| --- | --- | --- |
| `extraSmall` | `6.dp` | Compact badges, unread count pills, mini thumbnails |
| `small` | `10.dp` | Library grid covers, chapter source pills, buttons |
| `medium` | `14.dp` | Hero Continue Reading cover, Manga detail cover, cards |
| `large` | `20.dp` | Dialogs, Vault PIN pad container, floating HUD bars |
| `extraLarge` | `28.dp` | Full-pill toggles, search field, FABs |
| Sheet top corners | `24.dp` | Modal bottom sheets (Quick Controls, Bookmarks, Migrate) |

## Spacing Grid

All spacing, padding, and hit targets align to a `4dp` base grid:

- `4dp` — Tight intra-badge gap, icon-to-dot spacing.
- `8dp` — Tight group gap (cover to title, chip to chip, row internal gaps).
- `12dp` — Card internal padding, grid column gutters (phone).
- `16dp` — Screen horizontal margins (phone), section item gaps.
- `20dp` — Card padding on hero/modal surfaces, tablet grid gutters.
- `24dp` — Major section separation (more space above a heading than below it).
- `32dp` — Empty-state vertical breathing room, tablet rail-to-content padding.
- Minimum touch target: `48dp × 48dp` for primary icon actions, tab targets, reorder arrows, and PIN keys.

## Motion

- **Primary curve:** Exponential ease-out / emphasized decelerate (`cubic-bezier(0.22, 1, 0.36, 1)`).
- **Durations:**
  - Micro state swaps (chips, tabs, toggles): `160ms`.
  - HUD / sheet / drawer transitions: `240ms`.
  - Screen crossfades and reorder shifts: `260ms`.
  - Modal entry: `280ms` fade + slight vertical translate (`12dp -> 0`).
- **Restraint:** Avoid continuous decorative loops and uniform section-by-section entrances. Animate only user-triggered state changes (HUD toggle, sheet open, update check progress, source probe, source reorder, auto-scroll).
- Respect system reduced-motion settings (`prefers-reduced-motion` on web preview; animator duration scale on Android).

## Navigation and Adaptive Layout

TachiMeowmi uses a 4-tab primary navigation structure: **Home**, **Updates** (Updates + History), **Browse** (Extensions, Sources, Migrate), and **More** (Downloads, Shelves & Vault, Reading Stats, Sync, Settings).

| Breakpoint | Width | Navigation | Library Grid | Manga Detail | Updates / Browse | Reader |
| --- | --- | --- | --- | --- | --- | --- |
| Phone (Compact) | `< 600dp` | Bottom Navigation Bar (`4` tabs) | `3` columns (narrow `2` col) | Single stacked scroll | Single column | Single page / Webtoon |
| Tablet Landscape (Expanded) | `>= 840dp` | Left Navigation Rail (`80dp`) | `5–6` columns | Two-pane (Cover + Sources left, Chapters right) | Two-pane or max-width centered list | Single page or Double-Page Spread |

Cover aspect ratio is locked to `2:3` across grids and hero cards so covers crop predictably without distortion.

## Core Screen Rules

### 1. Home (Smart Home + Status Shelves)
- Clean top bar: screen title, search trigger, discrete Vault lock trigger, profile/more access.
- **Continue Reading** hero strip shows active reading progress (`Ch. X · Y%`), thin primary progress bar, and direct `Resume` action.
- Status Shelf pills (`Reading`, `Plan to Read`, `Completed`, `On Hold`) and Custom Collections filter the cover grid in place.
- Cover tiles carry at most two minimal corner glyphs: unread count pill (top-left) and compact downloaded check icon (top-right). Zero `"Offline"` or `"Synced"` text banners.
- **Cover badges are ink, not accent**: both glyphs sit on a dark ink pill (`#111318` at about 90%) with cream content in every theme, because they sit on artwork of any colour. The unread pill is a small red dot plus the count; the downloaded mark is a plain check. No solid red or green badges (Android `LibraryBadges.kt`, PC `.badge-unread` / `.badge-downloaded`).
- Empty state uses the reading-cat seal, concise title, and one primary action.

### 2. Hidden NSFW Vault
- Entered from the discrete Vault icon or More -> Shelves & Vault.
- Locked state displays `FLAG_SECURE` shield badge, brand mark, PIN keypad, and biometric unlock trigger.
- Auto-relocks immediately when the app enters the background.
- Unlocked titles are strictly isolated from Home, Continue Reading, Search, Updates, and History.

### 3. Unified Multi-Source Manga Page
- One manga header unifying multiple ranked extension sources stored in `meowmi_work` / `meowmi_work_source`.
- Interactive **Sources** panel shows `#1`, `#2`, `#3` rank, source health badge, transfer speed, and up/down priority controls.
- Download mode switch toggles between **Priority + Auto-Failover** (default) and **Spread / Anti-Throttle**.
- **Header on the canvas**: cover (`112dp` wide on phones), title, author line and one plain facts line (status, source). No chips, no card behind the header. On PC the facts line reads `Source · Status · N chapters`.
- **One primary action**: a single filled **Start** or **Resume** button with the library heart beside it. Tracking, WebView and the fetch interval are quiet text actions on the next line. PC keeps **Start Reading** and the library button as the only filled or outlined buttons; Categories, Refresh and Download Unread are ghost buttons.
- **Synopsis is page text**: never inside a card. Collapsed by default with a fade and a caret strip below the text (the caret never sits over a line of text). On PC the Read more and Fetch Synopsis actions sit under the text as ghost buttons.
- **Floating read button**: on phones it appears only after the header has scrolled away; tablets and PC never show it because the header button stays visible.
- **Tracking and chapters (PC)**: each is a quiet label above its card. The chapter filter chips, sort and Mark All Read sit on the label row; the chapter list is the only card.
- Unified chapter list keeps existing local downloads intact across mixed sources (e.g. `Ch. 112 · MangaDex`, `Ch. 111 · Mangahere`, `Ch. 110.5 · Extra`) with compact DL glyphs and a clickable per-chapter source pill.

### 4. Updates + History
- Top segmented toggle switches cleanly between `Updates` and `History`.
- Scope chips (`Reading`, `All Active`, `Everything`), primary **Check Updates** button, transparent progress bar (`Checking X/Y · Z new`), and compact last-checked timestamp.
- Explicit **Needs Cloudflare (N)** warning chip provides one-tap retry.
- History groups read activity by day with progress fraction and direct resume trigger.
- **One card per day**: Updates and History both use the label-above-card pattern from rule 7. The day is the quiet label; that day's rows share one card with inset dividers. Never one bordered card per row (Android `MeowmiGroupLabel` + `MeowmiGroupSegment`; PC a day label above one `.settings-group` of `.update-row` rows).
- **Row anatomy**: cover, title, one facts line (unread dot, chapter, progress), then the row action (download glyph, **Read** or **Resume**). Read rows dim to about 60%; they are never greyed out below readable contrast.
- **Empty states**: the cat mark and a title only (`No recent updates`, `No reading history yet`).

### 5. Browse & Dead Extension Health
- Lists extensions with semantic status badges: **Healthy**, **Needs Cloudflare**, **Update Available**, **Likely Dead**, **Removed from Store**.
- On-demand **Check Installed Sources** probe runs rate-limited health checks and updates statuses in place.
- **Grouped lists**: Sources and Extensions use the label-above-card pattern from rule 7. Sources are grouped by language name (never a raw code); the per-row language line is hidden inside a language group. Rows carry a `40dp` icon and an inset divider.
- **Actions live in the group label**: **Check sources** sits on the Installed label and **Update all** on the Updates label. There is no separate action row, no store pill row and no sort explainer above the list.
- **One facts line per extension**: `Store • Language • Version`, then status pills. PC uses `Language · Version`.
- **Extension info**: left-aligned header (`72dp` icon, name, version and language, package name with a middle ellipsis), then **Uninstall** (error colour) and **App info** as equal outlined buttons, a **General** group and a **Sources** group. Each source is one row with a switch.
- **Filter chips**: every filter or sort chip uses `meowmiFilterChipColors()`: quiet at rest, `primaryContainer` when selected. No green or tertiary chip states.
- **PC Browse**: global search sits on the canvas, not in a card. The source filter appears only with eight or more sources. Extension stores are one group whose last row is the add-store form. Lists are capped at `920px` wide.
- **Batch Migrate Dead Source** modal previews side-by-side covers and chapter-count matches (`112 / 112 ch`) before lossless promotion to the new primary source.

### 6. Upgraded Reader HUD
- Full-bleed page canvas; tapping center toggles minimal top and bottom chrome.
- **Quick Controls sheet** (`24dp` top radius): brightness, live warm night-paper tint overlay, reading mode (`LTR`, `RTL`, `Webtoon`), and double-page spread toggle.
- **Quick Controls layout**: choices first as labelled segmented controls or chips (reading mode, tap zones; on PC page source, reading mode and fit mode), then one card holding the sliders, the switches and the link to full reader settings, split by inset dividers. A switch or slider never gets a card of its own.
- **Sliders**: one thin `4dp` rounded track, filled in the accent up to a plain round thumb. No tick marks, no gaps, no bar-shaped handle. Android uses `meowmiSliderColors()`, `MeowmiSliderThumb` and `MeowmiSliderTrack` from `tachiyomi.presentation.core.components.material` (the shared `Slider` wrapper applies them by default); PC styles every `input[type="range"]` and paints the fill through `store.paintRange`.
- **Reader bars**: the source indicator is a quiet outlined chip with a status dot, never a filled badge. Previous and next chapter are ghost buttons beside the page slider.
- **Slide-over Chapter Drawer**: rapid navigation showing mixed sources and local download glyphs.
- **Hands-Free Webtoon Auto-Scroll**: floating bar with play/pause and speed slider.
- **Panel Bookmarks**: one-tap panel snapshot action plus gallery sheet of saved crops.

### 7. More and Settings (Android and PC)
- **App card first**: the cat seal, the app name, the installed version and the update action share one card at the top of More. There is no separate centred logo header and no separate update card.
- **Mode tiles**: Downloaded only and Incognito are two side-by-side toggle tiles, not list rows. A tile fills with `primaryContainer` while its mode is on. They stack only when the width cannot hold two (PC under `460px`).
- **Labelled groups**: the rest of More is grouped as **Library**, **Sync and backup** and **App**. A group is a quiet label (`labelMedium`, `onSurfaceVariant`) above one card (`14dp` to `16dp` radius, `surfaceContainerLow`, `1dp` `outlineVariant` border) whose rows are split by inset dividers. Never put a card inside a group card.
- **PC layout**: Library and Sync and backup sit in two columns on wide windows and collapse to one column under `1100px`. Links to Settings, Statistics and Panel bookmarks appear on More only when the side rail is hidden (`<= 820px`), because the rail already carries them. Theme is chosen in Settings only.
- **Settings**: search is a full-width field at the top of the list, not an app bar icon. Categories are grouped cards with tinted icon chips. On PC the settings panel is a plain column of group cards with a `920px` maximum width.
- **Controls**: on/off settings use a switch on both platforms, never a bare checkbox (a checkbox is kept only for consent and multi-select). The theme mode is a three-part segmented selector (System, Light, Dark). PC dropdowns use the themed select with the drawn chevron.
- **Shared building blocks**: Android `MeowmiSectionGroup`, `MeowmiRowDivider`, `MeowmiModeTile`, `MeowmiThemeModeSelector` in `eu.kanade.presentation.components`; PC `.more-layout`, `.mode-tile`, `.switch`, `.settings-group`, `.settings-select` in `desktop-webui/styles.css`.
- **List building blocks (lazy lists)**: Android `MeowmiGroupLabel` (label with an optional trailing action) and `MeowmiGroupSegment` (one row of a group card inside a `LazyColumn`; pass `isFirst` and `isLast`) in `MeowmiGroup.kt`, and `meowmiFilterChipColors()` in `MeowmiChips.kt`; PC `.browse-groups`, `.browse-group`, `.browse-group-head`, `.browse-row`, `.browse-filter-row`, `.detail-section`.

## Compatibility and Contract Invariants

- Do not remove or rename any existing `AppTheme` enum entry in `AppTheme.kt`; `.tachibk` backups referencing legacy themes must restore without error.
- Every `AppTheme` entry resolves to `MeowmiEditorialColorScheme` in `TachiyomiTheme.kt`; the inherited Mihon colour themes and the colour-theme picker are gone. Users choose only Light, Dark or System, plus true black.
- `UiPreferences.appTheme` defaults to `AppTheme.DEFAULT` so fresh installs render TachiMeowmi Editorial immediately.
- Keep all existing public composable signatures in `presentation-core` and `eu/kanade/presentation/components` backwards-compatible.
- All extension-host rules in [docs/CONTRACT.md](docs/CONTRACT.md) apply unchanged; theme and UI work never touches `source-api/**`, `network/**`, `extension/**`, `injekt/**`, `app/proguard-rules.pro`, or extension-ABI dependencies in `gradle/libs.versions.toml`.

## Interactive Visual Blueprint

Open [docs/design-preview.html](docs/design-preview.html) in a modern browser to switch live between **Charcoal Dark**, **OLED Black**, and **Warm Light**, toggle **Phone** and **Tablet Landscape**, and click through all 6 core screens plus the More tab, Vault lock/unlock flow, source reordering, update simulation, extension probe, batch migration modal, reader quick controls, chapter drawer, auto-scroll bar, and panel bookmarks.
