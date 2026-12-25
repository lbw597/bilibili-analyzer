# Android Native Interface Override

This page override specializes the generated analytics baseline for Bilibili's native content analysis app. The catalog match was Social Media App: vibrant brand color with an engagement blue. The generic dashboard result remains useful for scan order and chart clarity, while its blue-and-amber palette and enterprise cards do not fit this product.

## Identity

The product is a creator content lab: calm, analytical, and unmistakably attached to Bilibili. Use a restrained deep-ink work surface and small vivid pink/blue moments. A navy analytical hero is the memorable element; all other panels stay quiet and functional. Avoid generic business dashboard density, uniform card stacks, fake sample metrics, and decorative gradients.

## Semantic colors

| Role | Light | Dark | Use |
| --- | --- | --- | --- |
| Brand / primary | #B51F50 | #FF8EAA | Main action, selected navigation, chart highlight |
| Data / secondary | #246C9E | #8FCBF0 | Comparison and secondary data |
| Success / tertiary | #14776F | #7DD9C8 | Completed state, never data meaning by color alone |
| App background | #F4F6FA | #10151E | Page canvas |
| Surface | #FFFFFF | #171E29 | Interactive group and report panel |
| Main text | #17212B | #E2E8F0 | Title and values |
| Supporting text | #465667 | #C3CDD9 | Descriptions and metadata |
| Outline | #CFD8E3 | #3D4A59 | Panel separation and field boundary |

Keep all view colors in the app ColorScheme. Use white on the dark hero, with pink text only as a small brand label. Text and important icons must remain at least 4.5:1 against their surfaces.

## Type and spacing

- Use MaterialTheme.typography roles so Android font scale remains in control. Use headlineSmall for one screen title, titleLarge for section titles, bodyMedium for content and labelSmall/Medium for metadata.
- Numeric metrics get the largest text in their panel; descriptions stay secondary. Long report IDs belong in metadata, not in the visual title.
- Use a 4/8dp rhythm: 8–12dp inline gaps, 14–18dp panel padding, 22–24dp hero radius, 16–20dp smaller panel radius.
- Phone first. At narrow widths, summary metrics use a 2×2 grid; labels and video titles wrap. Do not squeeze four metrics into one row.

## Screen patterns

### Analysis

- A compact app bar contains the brand mark, current workspace and a login status control.
- A single dark blue analytical hero explains the job. Its bars and trend line are an unlabelled illustration, never mock metrics.
- Put source selection, ID entry, loaded video preview and the first fetch action together inside one “分析对象” surface.
- Keep collection strategy and page budget in one progressive-disclosure settings group.
- Keep one primary “开始分析” action anchored immediately above the persistent labeled bottom navigation.
- Place the latest operation, error or active job status below the hero. Show cancellation beside progress; do not display completed statuses as busy progress.

### Reports

- Use a top app bar with a small export action. Put the report title and explicit task status directly below.
- Show video count, views, collected comment samples and danmaku as a 2×2 metric grid.
- Keep complete, partial and unknown comment coverage counts next to an explanation. Never merge task completion with comment coverage.
- Show one ranking panel with four selectable metrics. Ranking rows are at least 56dp high, indicate relative magnitude, display the value and open the selected video.
- Follow with a scan-friendly video list. Hide report IDs behind metadata emphasis rather than making them headline content.

### Login

- The primary mobile task is QR sign-in; web login is the second action.
- Manual SESSDATA remains collapsed until requested. Explain local encryption before entry and keep exit/clear separate from login methods.
- Persist input on validation errors, show the reason near its source and provide a clear next action.

## Component and accessibility rules

- Material 3 controls, text-field labels and state layers are used throughout; do not add an icon library solely for two navigation glyphs. The small analytics and report vectors are drawn in one consistent stroke style and the tab labels stay visible.
- Interactive rows and buttons reach 48dp minimum. Selectable rows expose button semantics. Icons beside visible labels are decorative to the accessibility tree.
- Use high-contrast status text and a label for success, partial or unknown; color alone never communicates completeness.
- Respect system light/dark theme, status-bar icon contrast, keyboard insets and safe drawing insets. Keep scrollable content above the anchored action and navigation area.
- Use motion only when it clarifies a state change. Keep collection feedback immediate and preserve a static readable result under reduced motion.
