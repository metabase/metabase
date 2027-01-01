# Find a component before you build one

Most design review comments on agent-written screens are about a hand-rolled copy of something that already exists. Search first.

## Search in this order

1. **`metabase/ui`**, the design system. Components are grouped by job in `frontend/src/metabase/ui/components/`: `buttons`, `data-display`, `feedback`, `inputs`, `layout`, `navigation`, `overlays`, `typography`, `utils`. List the folder for the job you have.
2. **`metabase/common/components`**, app-level components built on `metabase/ui`: `EmptyState`, `ListEmptyState`, `ConfirmModal`, `DebouncedSearchInput`, `ListFilterPopover`, `BulkActionBar`, `PaginationControls`, `DetailSidebar`, `Sidesheet`, `LoadingAndErrorWrapper`, `Link`, `ExternalLink`, pickers, and more.
3. **The space's own kit.** `metabase/settings-components` for Admin settings and the Embedding Hub, `metabase/common/data-studio/components` for Data Studio, `metabase/monitor/components` for Monitor. See [screens.md](./screens.md).
4. **A sibling feature.** Search the screens in the same nav section for the thing you need, like a filter row or a status badge. If two screens already do it the same way, do it that way.

Search by what the element does, not what you'd call it:

```bash
ls frontend/src/metabase/ui/components/*/
rg -l "export (const|function) \w*(Empty|Placeholder)" frontend/src/metabase/common/components
```

## Read the component before you use it

Each `metabase/ui` component has a folder with up to four files worth reading:

- `*.mdx`: when to use the component and when not to. `Button`, `Modal`, `Menu`, `Switch`, `Checkbox`, `Radio`, `ActionIcon`, `SegmentedControl`, `Tabs` and `Loader` have real guidance. Many others only link to Mantine.
- `*.stories.tsx`: every variant and size the design system supports. A variant that isn't in the stories isn't supported, even if Mantine has it.
- `*.config.tsx` or `types.ts`: the allowed `variant`, `size` and `color` values, and the default props. Check the defaults before you pass a prop. Most of the time the default is the design.
- `index.ts`: what the component exports, including compound parts like `Modal.Footer`.

Mantine's own docs describe props that Metabase has narrowed or removed. When the two disagree, the files above win.

## Use the component, not the element

| Instead of | Use |
| --- | --- |
| `div` with flex or grid CSS | `Stack` (vertical), `Group` (horizontal, wraps), `Flex`, `SimpleGrid`, `Grid`, `Center`, `Box` |
| `h1` to `h6` | `Title order={n}` |
| `p`, `span`, a styled `div` of text | `Text` |
| `a` | `Anchor` in body text. `Link` from `metabase/common/components/Link` for in-app routes, `ExternalLink` from `metabase/common/components/ExternalLink` for other sites |
| `button` | `Button`. `ActionIcon` when there's only an icon. `UnstyledButton` for a clickable row or card |
| `input`, `select`, `textarea` | `TextInput`, `NumberInput`, `PasswordInput`, `Select`, `MultiSelect`, `Textarea`, `Switch`, `Checkbox`, `Radio`, `SegmentedControl`, `DateInput` |
| `table` | `TreeTable`. See [tables.md](./tables.md) |
| `hr`, a border used as a separator | `Divider` |
| An inline `svg` | `Icon name="..."`. The names are the `IconName` type |
| A bordered or raised box | `Card` or `Paper`. In Admin settings, `SettingsSection` |
| A spinner or shimmer | `Loader`, `Skeleton`, `TreeTableSkeleton`. See [states.md](./states.md) |
| A status pill or count | `Badge` |
| A banner or inline warning | `Alert` |
| `title="..."` or a custom hover box | `Tooltip` for a short label, `HoverCard` for more |
| Text cut off with CSS | `Ellipsified`, or `Text` with `truncate` or `lineClamp` |
| A copy-to-clipboard button | `CopyButton` |
| A keyboard hint | `Kbd` or `KeyboardShortcut` |
| Hand-built tabs | `Tabs`. `PillTabNavigation` for route tabs in Data Studio and Monitor |
| A breadcrumb trail | `Breadcrumbs`. `DataStudioBreadcrumbs` in Data Studio |
| A modal built from `Modal.Root` parts | `Modal` with `title` and `Modal.Footer`. See [overlays.md](./overlays.md) |
| `window.confirm` or a one-off confirm dialog | `ConfirmModal`, or the `useConfirmation` hook |
| A search box over a list | `DebouncedSearchInput`, or a `TextInput` with a `search` icon |
| A filter button and its popover | `ListFilterPopover` with `FilterSection` and `FilterPill` |
| A bar of actions for selected rows | `BulkActionBar` with `BulkActionButton` |
| Page numbers or next and previous | `PaginationControls` |
| A panel of details for a list item | The drawer in [screens.md](./screens.md): a docked panel or a `Sidesheet`, with a body built from `metabase/common/components/DetailSidebar` |
| A key and value list | `DetailsTable` with `DetailsRow` |
| A slide-in panel over a page | `Sidesheet` |
| A custom "nothing here" block | `EmptyState` or `ListEmptyState` |
| A custom toast | `useToast` from `metabase/common/hooks` |

## Choose between similar inputs

- **On or off, applied right away**: `Switch`, with the label on the left (`labelPosition="left"`).
- **Any number of a few options**: `Checkbox.Group`. More than a handful: `MultiSelect`.
- **One of a few options, all worth seeing**: `Radio.Group`. More than a handful: `Select`.
- **One of two to four views or modes**: `SegmentedControl`.
- **Up to ten fixed actions**: `Menu`. Not for filters or pickers.

## When nothing fits

1. Compose it in the feature folder from layout primitives (`Box`, `Flex`, `Stack`, `Group`, `Paper`, `Text`) and semantic tokens. Keep it private to the feature.
2. If it needs a color, size or variant the design system doesn't have, stop. Tell the person you're working with what's missing and which existing component is closest. That's a design decision, and a new token or variant goes through **metabase-ui-component-from-figma**.

Don't copy a legacy pattern because it's nearby. Skip anything that uses `CS.*` utility classes, `AdminContentTable`, a raw `<table>`, or the `icon` and `image` props of `EmptyState`.
