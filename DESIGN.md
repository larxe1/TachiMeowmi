# TachiMeowmi Design System

Canonical visual and interaction specification for TachiMeowmi (Stage 2 onward). Applies to the Compose theme (`MeowmiEditorialColorScheme`), shared presentation components, and the interactive blueprint at [docs/design-preview.html](docs/design-preview.html).

## Identity and Principles

- **Editorial readability first.** Manga cover art and reading pages are the visual hero. Chrome stays quiet, flat-toned, and low-chroma.
- **Warm neutral ink and paper.** Charcoal Dark (`#111318`) with cream ink (`#F5F0E6`) and muted amber-gold (`#E0A458`) is the default dark experience; Warm Paper Light (`#FAF7F2`) with deep charcoal ink (`#191B22`) and darkened amber (`#B87424`) is the default light experience.
- **Minimalist copy, zero handholding.** Controls name their action. Do not add subtitles that repeat a heading, captions under self-explanatory buttons, or verbose status banners. Use single-glyph icons for state (download check, lock shield, source dot) rather than wordy text pills.
- **Strict text containment.** Every card, cover tile, list row, and flex/grid child enforces `min-w-0` / weighted constraints, clipping, and ellipsis or `maxLines` truncation so long titles never overflow or collide.
- **Subtle Meowmi charm.** The cat-ear open-book mark (see `app/src/main/res/drawable/ic_launcher_foreground.xml`) appears ONLY in:
  1. App launcher icon and monochrome icon.
  2. Brand mark in compact top-level headers and the Vault lock header.
  3. Empty-state line-art illustrations.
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
| `primary` | `#E0A458` | Active tab indicator, primary CTAs, progress bar |
| `onPrimary` | `#231807` | Text/icons on primary fills |
| `primaryContainer` | `#3B2B14` | Selected chips, highlighted pill fills |
| `onPrimaryContainer` | `#FCE0B6` | Text/icons on primary container |
| `secondary` | `#8E9CB8` | Neutral secondary accents |
| `onSecondary` | `#151B27` | Text/icons on secondary fills |
| `secondaryContainer` | `#252D3D` | Tonal secondary buttons, badges |
| `onSecondaryContainer` | `#D6DFF2` | Text/icons on secondary container |
| `tertiary` | `#6DC49A` | Healthy state, completed/downloaded accents |
| `onTertiary` | `#092619` | Text/icons on tertiary fills |
| `tertiaryContainer` | `#183A2B` | Healthy badge fill |
| `onTertiaryContainer` | `#BCEFD4` | Text/icons on tertiary container |
| `error` | `#EF6B6B` | Dead source, destructive actions, errors |
| `onError` | `#2F0B0B` | Text/icons on error fills |
| `errorContainer` | `#4A191B` | Error badge fill, destructive container |
| `onErrorContainer` | `#FFDAD6` | Text/icons on error container |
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
| `primary` | `#B87424` | Active tab indicator, primary CTAs, progress bar |
| `onPrimary` | `#FFFFFF` | Text/icons on primary fills |
| `primaryContainer` | `#F8DFBA` | Selected chips, highlighted pill fills |
| `onPrimaryContainer` | `#382003` | Text/icons on primary container |
| `secondary` | `#4D5B78` | Neutral secondary accents |
| `onSecondary` | `#FFFFFF` | Text/icons on secondary fills |
| `secondaryContainer` | `#DCE3F2` | Tonal secondary buttons, badges |
| `onSecondaryContainer` | `#182236` | Text/icons on secondary container |
| `tertiary` | `#287A56` | Healthy state, completed/downloaded accents |
| `onTertiary` | `#FFFFFF` | Text/icons on tertiary fills |
| `tertiaryContainer` | `#C4EED7` | Healthy badge fill |
| `onTertiaryContainer` | `#08291A` | Text/icons on tertiary container |
| `error` | `#C43E3E` | Dead source, destructive actions, errors |
| `onError` | `#FFFFFF` | Text/icons on error fills |
| `errorContainer` | `#FFDAD6` | Error badge fill, destructive container |
| `onErrorContainer` | `#410002` | Text/icons on error container |
| `outline` | `#8B847A` | Focused borders, active dividers |
| `outlineVariant` | `#D8CFC2` | Hairline separators (1dp) |

### Semantic Source Health Badges

Used in the Multi-Source Sources panel, Updates retry chips, and Browse / Extensions health views. Always pair the colored dot/glyph with concise status text so color is never the sole indicator.

| State | Dark / OLED | Light | Meaning |
| --- | --- | --- | --- |
| Healthy | `#6DC49A` | `#287A56` | Normal latency and HTTP 2xx responses |
| Cloudflare / Warning | `#E0A458` | `#B87424` | Challenge gate or update available |
| Throttled / Slow | `#E88D4F` | `#C25E1A` | HTTP 429 or degraded transfer speed |
| Dead / Error | `#EF6B6B` | `#C43E3E` | Likely dead (404/DNS/repeated failure) or removed from store |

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
- Empty state uses the minimalist cat-ear open-book SVG illustration, concise title, and one primary action.

### 2. Hidden NSFW Vault
- Entered from the discrete Vault icon or More -> Shelves & Vault.
- Locked state displays `FLAG_SECURE` shield badge, brand mark, PIN keypad, and biometric unlock trigger.
- Auto-relocks immediately when the app enters the background.
- Unlocked titles are strictly isolated from Home, Continue Reading, Search, Updates, and History.

### 3. Unified Multi-Source Manga Page
- One manga header unifying multiple ranked extension sources stored in `meowmi_work` / `meowmi_work_source`.
- Interactive **Sources** panel shows `#1`, `#2`, `#3` rank, source health badge, transfer speed, and up/down priority controls.
- Download mode switch toggles between **Priority + Auto-Failover** (default) and **Spread / Anti-Throttle**.
- Unified chapter list keeps existing local downloads intact across mixed sources (e.g. `Ch. 112 · MangaDex`, `Ch. 111 · Mangahere`, `Ch. 110.5 · Extra`) with compact DL glyphs and a clickable per-chapter source pill.

### 4. Updates + History
- Top segmented toggle switches cleanly between `Updates` and `History`.
- Scope chips (`Reading`, `All Active`, `Everything`), primary **Check Updates** button, transparent progress bar (`Checking X/Y · Z new`), and compact last-checked timestamp.
- Explicit **Needs Cloudflare (N)** warning chip provides one-tap retry.
- History groups read activity by day with progress fraction and direct resume trigger.

### 5. Browse & Dead Extension Health
- Lists extensions with semantic status badges: **Healthy**, **Needs Cloudflare**, **Update Available**, **Likely Dead**, **Removed from Store**.
- On-demand **Check Installed Sources** probe runs rate-limited health checks and updates statuses in place.
- **Batch Migrate Dead Source** modal previews side-by-side covers and chapter-count matches (`112 / 112 ch`) before lossless promotion to the new primary source.

### 6. Upgraded Reader HUD
- Full-bleed page canvas; tapping center toggles minimal top and bottom chrome.
- **Quick Controls sheet** (`24dp` top radius): brightness, live warm night-paper tint overlay, reading mode (`LTR`, `RTL`, `Webtoon`), and double-page spread toggle.
- **Slide-over Chapter Drawer**: rapid navigation showing mixed sources and local download glyphs.
- **Hands-Free Webtoon Auto-Scroll**: floating bar with play/pause and speed slider.
- **Panel Bookmarks**: one-tap panel snapshot action plus gallery sheet of saved crops.

## Compatibility and Contract Invariants

- Do not remove or rename any existing `AppTheme` enum entry in `AppTheme.kt`; `.tachibk` backups referencing legacy themes must restore without error.
- `AppTheme.DEFAULT` maps to `MeowmiEditorialColorScheme` in `TachiyomiTheme.kt`.
- `UiPreferences.appTheme` defaults to `AppTheme.DEFAULT` so fresh installs render TachiMeowmi Editorial immediately.
- Keep all existing public composable signatures in `presentation-core` and `eu/kanade/presentation/components` backwards-compatible.
- All extension-host rules in [docs/CONTRACT.md](docs/CONTRACT.md) apply unchanged; theme and UI work never touches `source-api/**`, `network/**`, `extension/**`, `injekt/**`, `app/proguard-rules.pro`, or extension-ABI dependencies in `gradle/libs.versions.toml`.

## Interactive Visual Blueprint

Open [docs/design-preview.html](docs/design-preview.html) in a modern browser to switch live between **Charcoal Dark**, **OLED Black**, and **Warm Light**, toggle **Phone** and **Tablet Landscape**, and click through all 6 core screens plus the More tab, Vault lock/unlock flow, source reordering, update simulation, extension probe, batch migration modal, reader quick controls, chapter drawer, auto-scroll bar, and panel bookmarks.
