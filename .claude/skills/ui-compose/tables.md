# Lists and tables

The list page pattern, with its toolbar and what a row opens, is in [screens.md](./screens.md). This file covers the table itself.

## Use `TreeTable` for every list

`TreeTable`, `useTreeTableInstance` and `TreeTableSkeleton` come from `metabase/ui`. They handle flat lists and expandable trees, sorting, selection, keyboard navigation and virtualized rows. The types are in `frontend/src/metabase/ui/components/data-display/TreeTable/types.ts`.

```tsx
const columns = useMemo<TreeTableColumnDef<ApiKey>[]>(
  () => [
    { id: "name", header: t`Key name`, minWidth: 200, accessorFn: (key) => key.name },
    { id: "group", header: t`Group`, width: 180, accessorFn: (key) => key.group.name },
    {
      id: "actions",
      header: "",
      width: 64,
      enableSorting: false,
      cell: ({ row }) => <ApiKeyActionsMenu apiKey={row.original} />,
    },
  ],
  [],
);

const instance = useTreeTableInstance({
  data: apiKeys,
  columns,
  getNodeId: (key) => String(key.id),
});

<Card withBorder p={0}>
  <TreeTable
    instance={instance}
    hierarchical={false}
    ariaLabel={t`API keys`}
    emptyState={<ListEmptyState label={t`No API keys yet`} />}
    onRowClick={handleRowClick}
  />
</Card>
```

- **Flat list**: `hierarchical={false}`. **Tree**: give the instance `getSubRows`, and let a click on a folder row expand it.
- **The card**: `Card withBorder p={0}`, or `MonitorTableCard` in Monitor. The table reaches the card's border.
- **One type of entity per list.** A tree's folders are the only other row type.

Don't use these for a new list:

- A raw `<table>`, or `AdminContentTable`. Both are legacy.
- `DataGrid` from `metabase/data-grid`. It's for query results.
- `Table` from `metabase/common/components/Table`. Older admin pages use it. Keep it when you extend one of those pages, and don't start a new page with it.

## Columns

- **Name first.** It takes the flexible width (`minWidth`), and the rest get a fixed `width`. In a tree or a mixed list, render it with `EntityNameCell`, which adds the icon and truncates.
- **Three to six columns.** Each column should help someone pick a row. The rest belongs in the drawer or the detail page.
- **Headers** are one or two words in sentence case: `Last checked`, not `Last Checked Time`.
- **One line per row.** Wrap long text in `Ellipsified`, which shows the full text in a tooltip.
- **An empty cell** shows `EMPTY_CELL_PLACEHOLDER` from `metabase/utils/constants`, not a blank.
- **Status** is a `Badge`, or an icon with a `Tooltip`. Don't color the text.
- **Dates** render with `DateTime` from `metabase/common/components/DateTime`, and numbers with the formatters in `metabase/value-formatting`, so both follow the instance's settings. Use the one the sibling list uses.
- **Sorting**: make a column sortable only if the sort is useful, and turn it off on action and icon columns (`enableSorting: false`). When the server pages the list, sort on the server (`manualSorting`).

## Row actions

- **The whole row is the click target** for its main action: opening the drawer or the detail page.
- **Other actions go in one ellipsis `Menu`** in the last column, with an empty header and a fixed width. See `ApiKeyActionsMenu` in `frontend/src/metabase/admin/settings/components/ApiKeys/ManageApiKeys.tsx`.
- **Keep the menu's clicks from the row**: call `stopPropagation` in the trigger's `onClick` and in `Menu.Dropdown`'s. When the row or the cell is inside a link, the trigger also calls `preventDefault`, or opening the menu follows the link. See `frontend/src/metabase/transforms/pages/TransformIndexesPage/TransformIndexTable/IndexRowMenu.tsx`.
- **When the row opens a drawer**, put the actions in the drawer's header and leave the row clean, as `/monitor/notifications` does.
- **Destructive actions** are last in the menu and confirm first.

## Selection and bulk actions

- Turn on checkboxes (`enableRowSelection` on the instance, `showCheckboxes` on the table) only when there's a bulk action to run.
- Selected rows raise a `BulkActionBar` from `metabase/common/components/BulkActionBar` at the bottom of the screen. Its message counts the selection, and its `BulkActionButton`s end with `Clear`. The destructive one takes `danger`.
- Clear the selection when the search, filters, sort or page change.

## Pagination

- `PaginationControls` from `metabase/common/components/PaginationControls`, in a `<Flex justify="end">` under the card, with `showTotal`.
- Hide it while the first load is running or when the list failed.
- A list that's always short doesn't need paging. Trees aren't paged; people search them.
- Changing the search, a filter or the sort goes back to the first page.

## Loading and empty

- **First load**: `TreeTableSkeleton` inside the card, with `columnWidths` that roughly match the real columns.
- **Refetch**: keep the rows and lay `LoadingOverlay` over them.
- **Empty**: pass `emptyState`. Use different words for "nothing yet" and "nothing matched". See [states.md](./states.md) and [copy.md](./copy.md).
- **Error**: replace the table inside the card with `LoadingAndErrorWrapper`, and keep the page header and the toolbar, as `/monitor/notifications` does. The Data Studio list pages return the wrapper in place of the whole page; don't copy that.

## When it isn't a table

- **A handful of things with a picture or a number each**: a grid of `Card`s (`SimpleGrid`), as on the Embedding Hub's setup checklist.
- **Facts about one item**: a `DetailsTable` of `DetailsRow`s from `metabase/common/components/DetailSidebar`, not a two-column table.
- **A sequence of events**: `Timeline`.
