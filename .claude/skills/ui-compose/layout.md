# Layout, spacing, type and density

## Tokens live in code

This file names the token to use in each place. It doesn't list token values, because those change. Read them at the source:

- **Spacing, radius, shadows, font sizes, line heights, heading sizes, breakpoints**: `frontend/src/metabase/ui/theme.ts` (`SPACING_SCALE`, `RADIUS_SCALE`, `fontSizes`, `headings`). In a CSS module they're `var(--mantine-spacing-*)`, `var(--mantine-radius-*)` and `var(--mantine-shadow-*)`.
- **Color keys**: `frontend/src/metabase/ui/colors/types/color-keys.ts`. Names follow `[category]-[property]-[variant]-[state]`. Light and dark values are in `frontend/src/metabase/ui/colors/constants/themes/`.
- **What lint accepts in a style prop**: `frontend/lint/eslint-plugin-metabase/rules/valid-theme-tokens.js`.

## Let the shell own the page frame

Each space's shell sets the page background, outer padding, max width and scrolling. A page inside it starts at its own wrapper and adds none of those. See [screens.md](./screens.md) for what each shell sets.

Build inward: page wrapper, page header, sections, then the controls in a section. Use `Stack` for anything vertical and `Group` for anything horizontal, and set space with `gap` on the parent. Reach for a margin prop only to nudge one child.

## Spacing rhythm

Space gets tighter as elements get more related. Use the same key for the same relationship everywhere on the screen.

| Between | Key | Seen in |
| --- | --- | --- |
| An icon and its label | `sm` | `Group gap="sm"` in page titles and links |
| Buttons in a row | `sm` | `Group gap="sm"` in a page header |
| A label line and its helper text | set by the input's `label` and `description` props | Don't space these by hand |
| A page title and its description | `sm` | `SettingsPageWrapper` |
| Fields in a compact card or a short form | `lg` | `SETTINGS_CARD_STACK_PROPS` |
| The search input, Filter button and primary action in a list toolbar | `lg` | `NotificationsAdminPage`, `TransformListPage` |
| A docked drawer's header and its body | `xl` | `NotificationDetailSidebar` |
| Sections in a drawer's body | `xxl` | `SidebarBody` in `NotificationDetailSidebar/` |
| Settings in a card, fields in a modal form | `xl` | `SettingsSection`, `Modal density="relaxed"` |
| Cards or sections on a page | `xl` | `SettingsPageWrapper` |
| The page header and the content, in Data Studio | `xxl` | `PageContainer` |

Padding follows the same idea:

- **A section card on a settings page**: `xxl`. `SettingsSection` sets it.
- **A small card in a grid**: `lg`.
- **A docked drawer's body**: `xl`. A `Sidesheet` sets its own.
- **A card in a side sheet**: `xl`. `SidesheetCard` sets it.
- **A card that holds a table**: `p={0}`, so the rows reach the border.
- **A modal**: don't set it. `Modal` owns its padding and takes only `padding={0}` for full-bleed content.

If a value you want isn't a key, the layout is probably wrong. Don't write `gap={10}` or `mt="14px"`.

## Type hierarchy

Use `Title` for headings and `Text` for everything else. Set the level with `order`, the look with `size`, and never with `fz` in pixels.

- **One page title.** In Admin and the Embedding Hub it's `Title order={1}`, supplied by `SettingsPageWrapper`. Data Studio and Monitor pages have no large title: Data Studio leads with breadcrumbs, Monitor with a small secondary title. See [screens.md](./screens.md).
- **A docked drawer's title** is `Title order={3}`, under a small secondary line that says what the item is. A `Sidesheet` takes the name as its `title`.
- **Section titles** are `Title order={2}`. Inside a compact card, keep `order={2}` and shrink the look with `size="h4"`. `SETTINGS_CARD_TITLE_PROPS` does exactly that, so the outline doesn't jump from h1 to h4.
- **Sub-sections** are `order={3}` or `order={4}`. Don't skip a level to get a smaller size.
- **A setting's label** is bold body text, not a heading: `SettingTitle`, or an input's `label` prop.
- **Body text** is `Text` with no `size`. The default is the body size.
- **Descriptions and helper text** are `Text c="text-secondary"`. Cap long ones at a readable measure (`maw="40rem"`).
- **Metadata**, like timestamps, counts and breadcrumbs, is `Text size="sm" c="text-secondary"`.
- **Emphasis** is `fw="bold"`. No italics, no all caps, no underline outside links.

A screen needs three levels at most: title, section, body. If you want a fourth, group the content differently.

## Color roles

Pick a color by its role, then find the key in `color-keys.ts`.

- **Page and surface**: content sits on a `background_page-*` key. In the settings-style spaces, the page is `background_page-secondary` and cards are `background_page-primary` with a `border-neutral` border. Don't put a card on a card.
- **Text**: `text-primary` for content, `text-secondary` for supporting text, `text-disabled` only for disabled controls.
- **Icons**: they inherit the text color. Use an `icon-*` key only to set one apart, like `icon-brand` beside a page title.
- **Brand color** marks the one primary action and the selected state. Don't use it for decoration, headings or body text.
- **Status** comes from a component: `Alert color`, `Badge color`, `Button color="negative"`, a toast `variant`. Don't color plain text red or green to show status.
- **Borders**: `border-neutral`, through `withBorder` on `Card` and `Paper`, or `Divider`.

Charts and data visualizations use a separate palette. This skill doesn't cover them.

## Density

Metabase screens are medium density: more compact than a marketing page, roomier than a spreadsheet.

- **Leave control sizes alone.** Buttons, inputs and selects default to `md`. Use a smaller size only where the sibling screen does, like a filter bar or a table cell.
- **Group related settings in one card**, and put unrelated ones in separate cards. A card can hold a single setting when that setting stands alone. Split a card that has grown past about six.
- **Keep helper text to a sentence or two.** Move longer help into a `HoverCard`, or a docs link.
- **Tables**: one line per row. Truncate with `Ellipsified` instead of wrapping. Details go in the drawer or the detail page.
- **Empty space is fine.** Don't stretch a form across a wide page, and don't add an illustration or a second column to fill room.

## Width and alignment

- **Left-align** titles, text and forms. Center only empty states, error pages and the content of a `layout="centered"` modal.
- **Forms and settings are narrow.** The Admin settings and Embedding Hub shells cap the column for you. Elsewhere, cap a form yourself with `maw` rather than letting inputs span the page.
- **Lists and tables take the full content width.**
- **A list's actions go in its toolbar row**, right of the search input, with the primary button last.
- **A settings page's actions** go in one of three places:

  | The action | Where |
  | --- | --- |
  | Creates an item for the page's list, like a new API key | Top right, beside the page title |
  | Acts on one section, like `Run now` or `Send a test` | An action row in that section's card: a label and description on the left, the button on the right |
  | Saves the form | Bottom right, under the last card |
- **Align to a few vertical edges.** A page header, the cards under it and the table in a card should share a left edge.

## Borders, radius and elevation

- **Page content is flat.** Cards on a page have a border and no shadow (`withBorder`, `shadow="none"` where the default isn't already flat).
- **Shadows mean "floating".** Only overlays cast one, and the overlay components set it.
- **Leave `radius` alone** unless the reference screen sets it.
- **Separate with space first**, then a `Divider`. Don't box every group.

## Icons

- Use `Icon` with an existing name. Don't add an icon for decoration.
- Leave the size at its default inside buttons, menus and inputs. A page-title icon is larger (`BrowseModels` uses `size={24}`).
- An icon-only control is an `ActionIcon` with an `aria-label`. Whether it also gets a `Tooltip` is in "Tooltip and hover card" in [overlays.md](./overlays.md).

