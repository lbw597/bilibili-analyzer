# Bilibili Analyzer Design System

The product is a native creator content lab for Bilibili video comments and danmaku. Its visual identity combines restrained analytical blue with pink brand emphasis, readable metrics and a clear mobile task flow.

- **Platform:** Android, Jetpack Compose and Material 3.
- **Color source:** [BilibiliUiTheme.kt](../../android/app/src/main/java/com/lbw597/bilibilianalyzer/BilibiliUiTheme.kt).
- **Native page specification:** [pages/android-native.md](pages/android-native.md). That file refines screen composition; it uses the same product palette and accessibility rules as this master.
- **Machine-readable source:** [tokens.json](tokens.json), with complete light and dark color groups.

## Visual direction

Use one navy analytical hero as the memorable element. It introduces the content-analysis task; the remaining surfaces stay quiet so video titles, collected samples and trends carry the page. Decorative hero lines are an illustration, never fabricated metrics.

Use pink for the principal action and selected navigation, blue for data comparisons, and teal for completed-state feedback. Labels distinguish success, partial sampling, unknown coverage and failure. Task completion and comment coverage remain separate concepts throughout the interface.

The generic enterprise gateway, blue-and-amber palette, sales calls to action and uniform tall card stacks are superseded. Do not copy web hover, CSS shadow or GSAP examples into the native app.

## Color system

The following values exactly mirror the explicit Material 3 ColorScheme roles. Keep component colors semantic: resolve them through MaterialTheme.colorScheme rather than defining screen-local hex values.

| Role | Light | Dark | Purpose |
| --- | --- | --- | --- |
| `primary` | `#B51F50` | `#FF8EAA` | Brand emphasis; main action and selected navigation |
| `on-primary` | `#FFFFFF` | `#4B1025` | Text and icons on the primary fill |
| `primary-container` | `#FFDCE7` | `#70243F` | Quiet brand selection container |
| `on-primary-container` | `#490B24` | `#FFDCE7` | Content on the brand container |
| `secondary` | `#246C9E` | `#8FCBF0` | Data blue; secondary comparisons |
| `on-secondary` | `#FFFFFF` | `#073652` | Text and icons on the secondary fill |
| `secondary-container` | `#D8EEFF` | `#214C68` | Partial-sample badge and data selection container |
| `on-secondary-container` | `#083452` | `#D8EEFF` | Content on the data container |
| `tertiary` | `#14776F` | `#7DD9C8` | Success teal; completed state with a text label |
| `on-tertiary` | `#FFFFFF` | `#003A33` | Text and icons on the success fill |
| `tertiary-container` | `#C8F1E8` | `#17534B` | Completed-state badge container |
| `on-tertiary-container` | `#063B37` | `#C8F1E8` | Completed-state badge content |
| `error` | `#B42318` | `#FFB4AB` | Failure and destructive actions |
| `on-error` | `#FFFFFF` | `#690005` | Text and icons on the error fill |
| `error-container` | `#FFDAD6` | `#93000A` | Persistent failure container |
| `on-error-container` | `#410E0B` | `#FFDAD6` | Readable error explanation |
| `background` | `#F4F6FA` | `#10151E` | App canvas |
| `on-background` | `#17212B` | `#E2E8F0` | Main content on the canvas |
| `surface` | `#FFFFFF` | `#171E29` | Grouped controls and analytical panels |
| `on-surface` | `#17212B` | `#E2E8F0` | Panel title, metric values and body content |
| `surface-variant` | `#E9EEF4` | `#252F3D` | Quiet inset surface and neutral status container |
| `on-surface-variant` | `#465667` | `#C3CDD9` | Supporting text and neutral status content |
| `outline` | `#748397` | `#91A0B1` | Control boundaries requiring non-text contrast |
| `outline-variant` | `#CFD8E3` | `#3D4A59` | Decorative separators and quiet panel boundaries |
| `surface-tint` | `#B51F50` | `#FF8EAA` | Material tonal elevation tint; keeps derived surfaces in the native palette |
| `surface-dim` | `#DCE2EA` | `#10151E` | Dim surface for lower-emphasis surface treatment |
| `surface-bright` | `#FFFFFF` | `#343E4D` | Bright surface for foreground emphasis |
| `surface-container-lowest` | `#FFFFFF` | `#0B1018` | Lowest-emphasis container layer |
| `surface-container-low` | `#F0F3F8` | `#171E29` | Low-emphasis container layer |
| `surface-container` | `#EBEFF5` | `#1C2532` | Default Material 3 grouped container layer |
| `surface-container-high` | `#E5EAF1` | `#263140` | High-emphasis container layer for raised UI |
| `surface-container-highest` | `#DFE5ED` | `#303C4D` | Highest-emphasis container layer for raised UI |

- Dark mode uses the complete dark role group. It is not a color inversion or an opacity adjustment of the light theme.
- Compatibility aliases retain familiar names: accent maps to primary, foreground to on-background, card to surface, muted to surface-variant, destructive to error and ring to primary. There is no separate orange CTA accent.
- Material 3 surfaceTint, surfaceDim, surfaceBright and all surfaceContainer levels are explicit in both modes. Navigation, sheets and derived containers must resolve these roles rather than falling back to default purple-gray surfaces.
- outline is for a control boundary that needs contrast; outline-variant is a quiet separator. A decorative separator is never the only indication that a control exists.
- Use the matching on-* foreground for each fill. Normal text needs at least 4.5:1 contrast; meaningful icons and control boundaries need at least 3:1. Both themes require separate checks.
- Hero content uses a contrast-checked dark analytical surface and white text. Any pink hero label is secondary and must remain legible; the hero illustration never carries essential information alone.

### Token mode contract

The theme.light.color and theme.dark.color groups store all 32 explicit theme roles. Root color aliases and semantic aliases resolve to light by default for existing consumers. A mode-aware native consumer selects the equivalent role from theme.dark.color when the system requests dark mode. The extension records this mapping explicitly.

The token file describes the design system; the Compose ColorScheme remains the app's runtime source of truth. If its values change, update this table and both mode groups together.

## Typography

Use the Android system sans-serif family and platform CJK fallback. MaterialTheme.typography controls size, line height and system font scaling. The former Fira Code/Fira Sans pairing is removed: report titles and Chinese UI labels are not code.

| Content | Material role | Treatment |
| --- | --- | --- |
| One screen title | headlineSmall | Strong, naturally wrapping |
| Major section title | titleLarge | Clear hierarchy below the screen title |
| Metric value | titleLarge | Bold; largest text in its metric panel |
| Normal content and state reason | bodyMedium | Readable, untruncated explanation |
| Supporting description | bodySmall | onSurfaceVariant, still contrast-checked |
| Metadata and compact badge | labelSmall / labelMedium | Secondary to content, never the only state cue |

Use weight to distinguish data from its labels. Keep report IDs and storage metadata out of the main title. Long video titles wrap; if a preview must truncate, provide the complete title on its detail page. Numeric abbreviation must preserve an accessible exact value where needed.

## Spacing, shape and layout

- Base the page rhythm on 4/8dp increments: 8–12dp inline gaps, 16dp normal gutters and 24dp major section spacing. Increase outer gutters on larger screens and keep long content at a readable width.
- Use 14–18dp compact panel padding, 22–24dp hero corners and 16–20dp ordinary panel corners. The theme's metric tile uses an 18dp corner; its local optical padding remains a component detail rather than a new page-spacing scale.
- Phone metric summaries use two columns and two rows. Reflow labels and values at narrow width or large font scale; do not squeeze four metrics into one row.
- Keep one vertical scroll area per screen. Reserve space for the anchored action, navigation bar, software keyboard and safe drawing insets.
- Use boundaries and surface grouping for structure. Avoid applying the same elevation, fill and radius to every component regardless of its role.

DTCG dimension values are encoded as px because that is the exchange unit. For Android these values represent logical dp, not physical screenshot pixels. Text roles continue to resolve to scalable sp through Material typography.

## Screen composition

### Analysis workspace

1. A compact app bar contains the brand mark, workspace title and login status control.
2. A single analytical hero explains the job; latest-operation, error and active-job feedback sit directly after it.
3. One analysis-object group contains source selection, ID entry, the first fetch action and loaded-video preview.
4. Collection strategy and page budget form a progressive-disclosure settings group.
5. One primary start-analysis action stays immediately above the persistent labeled navigation.

The two primary navigation destinations use consistent 24dp vectors and visible labels. Their selected state is explicit. Secondary settings and account controls do not compete with the main task.

### Reports and history

- Use a compact top app bar with return navigation and a small export action. The report's real title and explicit task status lead the content.
- Place video count, views, collected comment samples and danmaku in a 2×2 metric summary.
- Preserve complete, partial and unknown comment coverage counts beside a short explanation. A completed worker does not imply a complete sample.
- Consolidate rankings into one panel with selectable metrics. Each ranking row is at least 56dp high, shows its value and relative magnitude, and opens the video.
- Follow with a scan-friendly video list. History rows prioritize report title, date, compact status and useful counts; report IDs are secondary metadata. Search and sort remain easy to reach.
- Destructive actions use a separate overflow action and confirmation rather than competing with open/export.

### Mobile login

QR sign-in is the first mobile method and official web login is the second. Manual SESSDATA entry stays collapsed until requested, with local-encryption context before entry. Keep sign-out or clear-session separate from sign-in methods. Preserve input after errors and explain the recovery near the affected control.

## Component, state and motion rules

- Use Material 3 controls, field labels and state layers. Provide an accessible name for icon-only actions; hide decorative glyphs beside visible labels from the accessibility tree.
- Interactive rows and controls have a minimum 48dp Android hit target and at least 8dp separation. The glyph may be smaller. Expanded/collapsed and selected state must be exposed to accessibility services.
- Status badges map exactly to the theme helper: success uses tertiaryContainer/onTertiaryContainer; partial uses secondaryContainer/onSecondaryContainer; neutral uses surfaceVariant/onSurfaceVariant; error uses errorContainer/onErrorContainer. Add a readable label in every case.
- Loading, empty, complete and error states each explain what is happening and what the next action is. A finished operation remains visible as a result rather than appearing as busy progress.
- Use motion only to explain a user-triggered state change. Keep feedback immediate, support interruption and honor system animation scale/reduced motion. Do not hide useful data until an entrance animation completes.
- Keep keyboard paste and platform input behavior available, especially during authentication. Clear a field error when the user corrects it, without discarding the entered value.

## Review gates

These are delivery checks, not claims that a build or device run has passed.

- Check normal text at 4.5:1 and meaningful control/icon contrast at 3:1 in both themes.
- Check safe areas, the anchored primary action, navigation, keyboard clearance and 48dp targets on an actual Android device.
- Check a narrow phone, large system font, landscape and larger-window reflow.
- Check selected, disabled, busy, error, empty and completed states with the same semantic system.
- Keep illustrative marks separate from actual collected values and distinguish task progress from sample completeness.
- Verify the design document, token groups and Compose theme remain synchronized.
