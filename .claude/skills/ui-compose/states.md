# Empty, loading and error states

A region that loads data has at least four states: loading, empty, error and loaded. Decide what each looks like before you build the loaded one. The data rules behind them are in `../_shared/react-redux-patterns.md`, under "Loading, error, and empty states".

## Loading

**Don't flash a spinner.** Use `DelayedLoadingAndErrorWrapper` from `metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper`. It shows nothing for the first 300ms, then a loader, and it renders the error for you.

```tsx
const { data, error, isLoading } = useListApiKeysQuery();

if (isLoading || error) {
  return (
    <Box p="xxl" mih="20rem">
      <DelayedLoadingAndErrorWrapper loading={isLoading} error={error} />
    </Box>
  );
}
```

- **Keep the frame, load the content.** Render the page title, tabs and the card border right away, and put the loader inside the card. Give the loading box the height the content will have (`mih`), so the page doesn't jump.
- **A list loads as a skeleton of itself.** Pass a skeleton to the wrapper's `loader` prop, or render `TreeTableSkeleton` in place of the table. `Skeleton` from `metabase/ui` covers other shapes.
- **A refetch isn't a first load.** Use `isLoading` for the first load. While `isFetching` on later loads, keep the old rows on screen and lay a `LoadingOverlay` over them, as `TasksTable.tsx` does.
- **A button that's working** shows its own `loading` state. `FormSubmitButton` does this in forms. Don't cover the page for a save.
- **A whole page waiting on its entity** centers the wrapper: `<Center h="100%"><LoadingAndErrorWrapper loading={isLoading} error={error} /></Center>`.

Don't write "Loading..." yourself, and don't render an empty state while the first load is still running.

## Empty

Three different situations look empty. Each gets its own copy.

| Situation | Show | Copy |
| --- | --- | --- |
| Nothing exists yet | An empty state where the list would be. The create action stays in the page header | `No API keys yet` |
| A search or filter matched nothing | The same component, different words. Keep the search input and filters visible | `No jobs found` |
| The feature has never been set up | A first-run explanation with one action | A title that says what the feature is for |

**Components**

- `EmptyState` from `metabase/common/components/EmptyState`: `title`, `message`, `illustrationElement`, and an `action` label with `onActionClick` or `link`. Don't use its `icon` and `image` props; they're legacy.
- `ListEmptyState` from `metabase/common/components/ListEmptyState`: `label`, `description`, `action`. Use it as the `emptyState` of a `TreeTable`.
- `MonitorEmptyState` from `metabase/monitor/components/MonitorEmptyState`: the Monitor version, with a `label` only.
- `FeatureEmptyState` from `metabase/common/data-studio/components/FeatureEmptyState`: a first-run card for a Data Studio feature, with a `title`, `description`, `actions` and a list of `features`.

```tsx
<Card withBorder p={0}>
  {hasKeys ? (
    <ApiKeysTable apiKeys={apiKeys} />
  ) : (
    <Center mih="20rem">
      <EmptyState
        illustrationElement={<ApiKeysEmptyIllustration aria-hidden />}
        message={t`No API keys yet`}
        spacing="sm"
      />
    </Center>
  )}
</Card>
```

- **Keep the page's frame.** The header, the search input and the primary action stay where they are. Only the list area changes.
- **An empty state in a card is quiet**: a small illustration or icon and one line. Say more only when the person might not know what to do next.
- **A full-page empty state** is for a main-app page with nothing to show at all. Center it, cap its width, and offer at most two actions, with the docs link as `variant="subtle"` and the create action as `variant="filled"`. See `frontend/src/metabase/browse/metrics/BrowseMetrics.tsx`.
- **Reuse an existing illustration**, or use an `Icon` in `text-secondary`. Don't add artwork.

## Error

Match the error to how much of the screen it breaks.

| What failed | Show |
| --- | --- |
| The page's main query | `DelayedLoadingAndErrorWrapper` or `LoadingAndErrorWrapper` with `error`, inside the page frame. On a list page the header and the toolbar stay, and the wrapper takes the table's place |
| The entity doesn't exist, or the person can't see it | `NotFound` or `Unauthorized` from `metabase/common/components/ErrorPages` |
| One section of a page | The wrapper inside that section, so the rest of the page still works |
| A form submit | `FormErrorMessage` beside the submit button, and field errors under the fields. See [forms.md](./forms.md) |
| An action from a button or a menu | A toast with `variant: "negative"`. See [overlays.md](./overlays.md) |
| The item open in a drawer | The wrapper inside the drawer's body, under its header, so Close and next and previous still work |
| A problem the person should fix before going on | `Alert` at the top of the section it concerns |
| A render crash in one part of the page | `ErrorBoundary` from `metabase/common/components/ErrorBoundary` around that part |

- **Show the server's message when there is one.** `getErrorMessage(error, fallback)` from `metabase/api/utils/errors` returns it, or your fallback. The wrappers already do this for the `error` you pass.
- **Say what failed and what to do.** See [copy.md](./copy.md).
- **`Alert` colors**: `color="error"` for something broken, `color="warning"` for something risky, the default for information. Add an `icon`. The allowed values are in `frontend/src/metabase/ui/components/feedback/Alert/Alert.config.tsx`.
- **Don't** catch an error and show the empty state, show a raw error object, or put red text on the page with `c`.

## Permission and plan states

- **No access to the page**: `Unauthorized`, or let the route guard redirect. Don't render the page with everything disabled.
- **Read-only access**: show the content, and leave out the controls the person can't use. A disabled control needs a `Tooltip` that says why.
- **A paid feature on a plan that lacks it**: an upsell component in the place the feature would be. Each space has its own: `frontend/src/metabase/admin/upsells/`, `frontend/src/metabase/monitor/upsells/`, `frontend/src/metabase/embedding-hub/upsells/`, `frontend/src/metabase/data-studio/upsells/`. Enterprise UI itself comes in through the plugin system, per `frontend/AGENTS.md`.
