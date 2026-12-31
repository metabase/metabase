# Reference screens

Most new pages land in Data Studio, Monitor, the Embedding Hub or Admin, and most of them are one of two patterns: a **list page** or a **settings page**. Pick the pattern, open its reference screen for your space, then start from the skeleton. The skeletons leave out data fetching and types; the reference files show those.

| Reference screen | URL | Pattern | File |
| --- | --- | --- | --- |
| Alerts management | `/monitor/notifications` | List, opens a drawer | `frontend/src/metabase/monitor/tools/notifications/NotificationsAdminPage/NotificationsAdminPage.tsx` |
| Transforms | `/data-studio/transforms` | Tree list, opens a detail page | `frontend/src/metabase/transforms/pages/TransformListPage/TransformListPage.tsx` |
| Dashboard and question caching | `/admin/performance/dashboards-and-questions` | List, opens a drawer, in Admin | `enterprise/frontend/src/metabase-enterprise/caching/components/StrategyEditorForQuestionsAndDashboards/StrategyEditorForQuestionsAndDashboards.tsx` |
| Git integration | `/admin/settings/git-sync` | Settings page | `enterprise/frontend/src/metabase-enterprise/remote_sync/components/SettingsPage/SettingsPage.tsx`, with `enterprise/frontend/src/metabase-enterprise/remote_sync/components/SettingsForm/SettingsForm.tsx` |

Don't mix the spaces' kits. `PageContainer` inside Monitor or the Embedding Hub doubles the side padding, and a `SettingsSection` card in Data Studio looks like a stray admin page.

## Pattern 1: the list page

The default page in Data Studio, Monitor and the Embedding Hub, and it shows up in Admin too. It lists one type of thing.

**Anatomy, top to bottom**

1. **The space's header**: breadcrumbs or a title, then tabs if the section has sibling lists.
2. **One toolbar row**: a search input that takes the remaining width, then a Filter button if the list needs one, then the primary action.
3. **The list, in a bordered card**: a `TreeTable`, either flat or an expandable tree of folders. One type of entity per list.
4. **Pagination**, bottom right, when the list is paged.
5. **What a row opens**: a drawer, which is either a panel docked beside the list or a `Sidesheet` over it, or a detail page. Never a modal.

**The toolbar row**

- **Search** is `DebouncedSearchInput` from `metabase/common/components/DebouncedSearchInput` when the server does the searching. When the whole list is already loaded, it's a `TextInput` with a `search` icon in `leftSection`, wired to the table's `globalFilter`. Either way it flexes to fill the row. The placeholder says what it searches when that isn't obvious: `Search by question or owner…`.
- **Filter** is `ListFilterPopover` from `metabase/common/components/ListFilterPopover`, with `FilterSection` and `FilterPill` inside. It draws the Filter button, the dot that shows a filter is active, and the Clear filters and Apply footer.
- **The primary action** creates the thing the list holds. In Data Studio it's a default-variant `Button` labeled `New` with an `add` icon, and it opens a `Menu` when there's more than one kind to create. Match the sibling list's label and variant.
- **Space the row** with `gap="lg"`.
- A list has one toolbar row. Tabs go above it, never beside it.
- **Tabs are for a few fixed views of the list** that people switch between often, like `All alerts`, `Failing` and `Ownerless` on `/monitor/notifications`. Anything a person combines with other criteria is a filter, in the Filter popover.

**Drawer or detail page**

| A row opens | When | Reference |
| --- | --- | --- |
| A drawer | The item is a record to inspect or adjust: a few facts, a status, a short form. People step through many in a row | `/monitor/notifications`, `/admin/performance/dashboards-and-questions` |
| A detail page | The item is something people build: it has an editor, its own tabs or sub-pages | `/data-studio/transforms` to `/data-studio/transforms/:id` |

A drawer comes in two forms. Both are fine. Use the one the sibling lists in the same section use, and in Data Studio use the `Sidesheet`.

| Form | What it does | Where it's used |
| --- | --- | --- |
| Docked panel | Sits to the right of the list, which gets narrower and stays usable. People can click another row without closing it | `/monitor/notifications`, `/admin/performance/dashboards-and-questions` |
| `Sidesheet` | Slides in over the page, with an overlay behind it. The list is visible but can't be used until it closes | Data Studio |

Both forms share these rules:

- **It has a URL** when people would link to the item. The row navigates to `<list>/:id`, the same page component serves both routes, and closing navigates back to the list. Register both routes and add a URL helper for the item. See `frontend/src/metabase/monitor/tools/notifications/routes.tsx`.
- **Previous and next buttons** step through the list without closing it.
- **The body** is built from `SidebarSection`s, with a `DetailsTable` of `DetailsRow`s for facts and `SidebarCard` for free-form content. These are in `metabase/common/components/DetailSidebar`.
- **A form in it** either saves as it changes or has Cancel and a submit button at the bottom, never both. See "A form in a drawer" in [forms.md](./forms.md).
- Destructive actions confirm first. See [overlays.md](./overlays.md).

**The `Sidesheet` form** uses `Sidesheet` from `metabase/common/components/Sidesheet`. Pass the item's name as `title`, and put previous, next and a `Menu` in `actions`, which sit beside the close button. It supplies the surface, the padding, the scrolling body and a pinned `footer` for a form's buttons. See "Side sheet" in [overlays.md](./overlays.md). For previous and next buttons in a sheet's `actions`, see `frontend/src/metabase/detail-view/components/DetailViewSidesheet/DetailViewSidesheet.tsx`, which has its own shell; use the shared `Sidesheet` for yours.

**The docked form** has no shared shell outside Monitor, so you build these parts:

- **The open row stays highlighted**: pass `selectedRowId` to `useTreeTableInstance`.
- **The header row**: previous and next buttons on the left (`SidebarNavButton`), then on the right a `Menu` for more actions, any single frequent action as an `ActionIcon`, and Close. All are `ActionIcon size="lg"`.
- **The title block**: a small secondary line that says what the item is, over `Title order={3}` with its name.
- **The body**: one scrolling `Stack p="xl" gap="xl"` that holds the header and then the sections, which sit in their own `Stack gap="xxl"`.
- **The surface**: `background_page-primary`, with a `border-neutral` left border set in a CSS module. The Monitor reference sets its border with an inline `style`; don't copy that.
- **In Monitor**, render it through `Sidebar` from `metabase/monitor/components/MonitorLayout/Sidebar`, which makes it resizable. See `frontend/src/metabase/monitor/tools/notifications/NotificationDetailSidebar/`.
- **In Admin**, there's no shared panel yet. `enterprise/frontend/src/metabase-enterprise/caching/components/PolicySidePanel/PolicySidePanel.tsx` is the one to copy.

**A detail page** is reached by a real link, so rows can open in a new tab: pass `renderRowLink` to `TreeTable`, as `TransformListPage.tsx` does. In a tree, clicking a folder row expands it.

More on tables, columns, selection and bulk actions: [tables.md](./tables.md). Loading and empty states: [states.md](./states.md).

## Pattern 2: the settings page

The default page in Admin settings and the Embedding Hub. `/admin/settings/git-sync` is the typical one.

**The kit**, all from `metabase/settings-components`:

- `SettingsPageWrapper`: the page. Takes `title` and `description`, renders the `order={1}` title and stacks its children.
- `SettingsSection`: one bordered card. Takes `title` and `description`. For a card of form fields, pass `titleProps={SETTINGS_CARD_TITLE_PROPS}` and `stackProps={SETTINGS_CARD_STACK_PROPS}`.
- `CollapsibleSettingsSection`: a card that folds, for advanced options.
- `SwitchSettingsSection`: a card with a switch in its header, and children that show while it's on. Use it when a toggle turns on a group of dependent settings.
- `AdminSettingInput`: one auto-saving setting row with a label, a description and a control. `inputType` is `text`, `number`, `password`, `textarea`, `select`, `radio` or `boolean`.
- `SettingHeader` and `SettingTitle`: the label and description alone, for a row with a custom control.

**Two ways a settings page saves.** Choose one per page. See [forms.md](./forms.md).

- **One form with a Save button**, when the settings depend on each other or need to be tested together. This is the git-sync page.
- **Each setting saves on its own**, when the settings are independent. This is the General page.

**Skeleton: a settings page that is one form**

```tsx
export function SettingsPage() {
  return (
    <SettingsPageWrapper
      title={t`Git integration`}
      description={t`Keep your content in sync with a git repository.`}
    >
      <FormProvider initialValues={initialValues} onSubmit={handleSubmit}>
        <Form>
          <Stack gap="xl">
            <SettingsSection
              title={t`Connect to a repository`}
              titleProps={SETTINGS_CARD_TITLE_PROPS}
              stackProps={SETTINGS_CARD_STACK_PROPS}
            >
              {/* FormTextInput and the other form fields */}
            </SettingsSection>

            <CollapsibleSettingsSection
              title={t`Advanced`}
              description={advancedSummary}
            >
              <Stack gap="xl">{/* switches, then a Divider, then action rows */}</Stack>
            </CollapsibleSettingsSection>

            <FormErrorMessage />
            <Group justify="flex-end" gap="sm">
              <FormSubmitButton
                variant="filled"
                label={isEnabled ? t`Save changes` : t`Set up git integration`}
                disabled={!dirty}
              />
            </Group>
          </Stack>
        </Form>
      </FormProvider>
    </SettingsPageWrapper>
  );
}
```

What the git-sync page shows:

- **One page title and one line of description.** Card titles are short and say what the card decides.
- **The first card holds the choice everything else depends on.** Options that only some people need are in a collapsed Advanced card, whose description sums up the current values.
- **An action that isn't a setting is a row**: bold label and small secondary description on the left, the button on the right, separated from the settings above by a `Divider`. Turning the feature off is the last row. There's no shared component for this row; write it in the feature the way `ActionRow` in `SettingsForm.tsx` does.
- **One Save button, bottom right, outside the cards.** Its label changes from `Set up git integration` to `Save changes` once the feature is on.

**Skeleton: a settings page that saves each setting**

```tsx
export function ExampleSettingsPage() {
  return (
    <SettingsPageWrapper title={t`General`}>
      <SettingsSection title={t`App config`}>
        <AdminSettingInput name="site-name" title={t`Site name`} inputType="text" />
        <ExampleCustomWidget />
      </SettingsSection>

      <SettingsSection title={t`Tables and X-Rays`}>
        <AdminSettingInput
          name="enable-xrays"
          title={t`Enable X-Ray features`}
          inputType="boolean"
        />
      </SettingsSection>
    </SettingsPageWrapper>
  );
}
```

**Rules for settings pages**

- **`name` is a real setting key.** `AdminSettingInput` is typed to `EnterpriseSettingKey` in `frontend/src/metabase-types/api/settings.ts`, reads the value and description from the backend, and saves on change. A setting that doesn't exist on the backend yet needs one there first. Don't cast the name to get past the type.
- **A row that needs more than a plain control is a widget**: a small component that renders `SettingHeader` above a `metabase/ui` control and saves through `useAdminSetting`. Admin's are in `frontend/src/metabase/admin/settings/components/widgets/`. Don't add props to `AdminSettingInput` for one screen.
- **A setting locked by an environment variable** shows `SetByEnvVar` in place of its control. `AdminSettingInput` does this for you. In a form, see how `frontend/src/metabase/admin/settings/components/SettingsLdapForm.tsx` uses `getExtraFormFieldProps`.
- **A header with actions** replaces the wrapper's `title`: leave `title` off and render a `Group justify="space-between"` with the `Title order={1}` on the left and the buttons on the right. See `frontend/src/metabase/admin/settings/components/ApiKeys/ManageApiKeys.tsx`.
- **A paid feature that's off** shows an upsell, not a disabled page.

More settings pages to read: `frontend/src/metabase/admin/settings/components/SettingsPages/GeneralSettingsPage.tsx` (auto-saving), `frontend/src/metabase/admin/settings/components/SettingsLdapForm.tsx` (a form with a leave guard), `frontend/src/metabase/embedding-hub/pages/EmbeddingHubSecurityPage.tsx` (one widget per card).

## What each space supplies

Data Studio, Monitor and the Embedding Hub share one shell, `AreaLayout` from `metabase/nav/components/AreaLayout`: a collapsible nav rail on the left, the app switcher top right, and content on `background_page-secondary`. They differ in what a page starts with.

| | Data Studio | Monitor | Embedding Hub | Admin |
| --- | --- | --- | --- | --- |
| Lives in | `frontend/src/metabase/data-studio/`, `frontend/src/metabase/transforms/` | `frontend/src/metabase/monitor/`, `enterprise/frontend/src/metabase-enterprise/monitor/` | `frontend/src/metabase/embedding-hub/` | `frontend/src/metabase/admin/`, plus enterprise feature folders |
| Who pads the page | The page, through `PageContainer` | The shell | The shell, which also caps the width | The shell (`AdminSettingsLayout`), which also caps the width |
| Page wrapper | `PageContainer` | `MonitorMain` inside `<Flex h="100%" wrap="nowrap">` | `SettingsPageWrapper` | `SettingsPageWrapper` |
| Title | Breadcrumbs. Detail pages add a bold title beside an icon | `MonitorHeaderTitle`, small and secondary | `Title order={1}` from the wrapper | `Title order={1}` from the wrapper |
| Tabs | `PillTabNavigation` in `PaneHeader`'s `tabs` | `PillTabNavigation` under the title | `Tabs variant="pills"` under the title | None in settings. The sidebar nav shows where you are |
| List card | `Card withBorder p={0}` | `MonitorTableCard` | `Card withBorder p={0}` | `Card withBorder p={0}` |
| A row opens | A detail page, or a `Sidesheet` | A docked drawer, or a detail page | | A docked drawer |
| Save and Cancel | `PaneHeaderActions` in the header | In the drawer or the content | Bottom right of the form | Bottom right of the form |

### Data Studio

**The kit**, from `metabase/common/data-studio/components`: `PageContainer`, `PaneHeader` (with `PaneHeaderInput`, `PanelHeaderTitle`, `PaneHeaderActions`), `DataStudioBreadcrumbs`, `TitleSection`, `FeatureEmptyState`.

**Skeleton: a list page**

```tsx
<PageContainer gap={0}>
  <PaneHeader
    breadcrumbs={<DataStudioBreadcrumbs>{t`Data transformation`}</DataStudioBreadcrumbs>}
    tabs={<PillTabNavigation tabs={tabs} />}
    py={0}
    mb="lg"
  />
  <Stack>
    <Flex gap="lg">
      <TextInput
        flex="1"
        placeholder={t`Search...`}
        leftSection={<Icon name="search" />}
        value={searchQuery}
        onChange={(event) => setSearchQuery(event.target.value)}
      />
      <Button leftSection={<Icon name="add" />}>{t`New`}</Button>
    </Flex>
    <Card withBorder p={0}>
      {isLoading ? (
        <TreeTableSkeleton columnWidths={[0.35, 0.15, 0.15, 0.2, 0.05]} />
      ) : (
        <TreeTable
          instance={treeTableInstance}
          emptyState={emptyMessage ? <ListEmptyState label={emptyMessage} /> : null}
          onRowClick={handleRowClick}
          renderRowLink={renderRowLink}
        />
      )}
    </Card>
  </Stack>
</PageContainer>
```

**Skeleton: a detail or edit page**

```tsx
<PageContainer>
  <PaneHeader
    icon="clock"
    title={<PaneHeaderInput initialValue={name} onChange={onNameChange} />}
    breadcrumbs={
      <DataStudioBreadcrumbs>
        <Link to={Urls.transformJobList()}>{t`Jobs`}</Link>
        {name}
      </DataStudioBreadcrumbs>
    }
    tabs={<PillTabNavigation tabs={tabs} />}
    actions={<PaneHeaderActions isDirty={isDirty} onSave={onSave} onCancel={onCancel} />}
  />
  <Stack gap="xxl">
    <TitleSection label={t`Schedule`} description={t`Choose when this job runs.`}>
      {/* the section body, padded inside the card */}
    </TitleSection>
  </Stack>
</PageContainer>
```

**More reference screens**

- `frontend/src/metabase/transforms/pages/JobListPage/JobListPage.tsx`: a flat list, with the same header and toolbar as the transforms tree.
- `frontend/src/metabase/data-studio/common/components/LibraryTreePage/LibraryTreePage.tsx`: a tree list with bulk actions.
- `frontend/src/metabase/transforms/components/JobEditor/JobEditor.tsx` with `frontend/src/metabase/transforms/pages/NewJobPage/NewJobPage.tsx`: a create and edit page. Editable title, Save and Cancel in the header, the body in `TitleSection` blocks.
- `frontend/src/metabase/transforms/pages/TransformSettingsPage/TransformSettingsPage.tsx`: a detail page under a header with tabs.

**Registering the page**:

- A route in `frontend/src/metabase/data-studio/routes.tsx` or the feature's own `routes.tsx`.
- An `AreaLayoutTab` in `frontend/src/metabase/data-studio/app/pages/DataStudioLayout/DataStudioLayout.tsx`.
- A case in `getCurrentTab` in `frontend/src/metabase/data-studio/app/pages/DataStudioLayout/utils.ts`. Without it the nav highlights Guide while your page is open.
- A URL helper in `frontend/src/metabase/urls/data-studio.ts`.

### Monitor

**The kit**, from `metabase/monitor/components`: `MonitorMain` and `Sidebar` (in `MonitorLayout`), `MonitorHeaderTitle`, `MonitorTableCard`, `MonitorPageContent`, `MonitorBreadcrumbs`, `MonitorEmptyState`.

**Skeleton: a list page with a drawer**

```tsx
<>
  <Flex ref={containerRef} h="100%" wrap="nowrap">
    <MonitorMain>
      <MonitorHeaderTitle mb="sm">{t`Alerts management`}</MonitorHeaderTitle>
      <PillTabNavigation tabs={tabs} />

      <Flex gap="lg" align="center">
        <DebouncedSearchInput
          value={urlState.query}
          placeholder={t`Search by question or owner…`}
          onChange={handleSearchChange}
        />
        <ExampleFilters state={urlState} onChange={patchUrlState} />
      </Flex>

      <MonitorTableCard aria-busy={isFetching} data-testid="alerts-table">
        {/* TreeTableSkeleton, or TreeTable with hierarchical={false} and an emptyState */}
      </MonitorTableCard>

      <Flex justify="end">
        <PaginationControls {...paginationProps} />
      </Flex>
    </MonitorMain>

    {selectedId !== undefined && (
      <Sidebar containerWidth={containerWidth}>
        <ExampleDetailSidebar id={selectedId} onClose={handleSidebarClose} />
      </Sidebar>
    )}
  </Flex>

  <BulkActionBar opened={selectedCount > 0} message={selectionMessage}>
    {/* BulkActionButton items */}
  </BulkActionBar>
</>
```

Monitor lists keep their search, filters, sort and page in the URL through `useUrlState` from `metabase/common/hooks/use-url-state`, so a filtered list can be shared.

**More reference screens**

- `enterprise/frontend/src/metabase-enterprise/monitor/session-management/SessionsPage/SessionsPage.tsx`: the same list and drawer, with a default-variant action button in the toolbar.
- `frontend/src/metabase/monitor/tools/components/TaskListPage/TaskListPage.tsx` with `TasksTable.tsx` beside it: a list filtered by selects, whose rows open a detail page.
- `frontend/src/metabase/monitor/tools/components/TaskDetailsPage/TaskDetailsPage.tsx`: a detail page with a way back and a `MonitorPageContent` panel.

**Registering the page**:

- A route in `frontend/src/metabase/monitor/routes.tsx`.
- An `AreaLayoutTab` in `frontend/src/metabase/monitor/components/MonitorLayout/MonitorLayout.tsx`, whose `onClick` calls `trackMonitorSectionClicked`.
- The section's name in the `MonitorSection` type in `frontend/src/metabase/common/monitor/analytics.ts`. A new name is a new analytics value; see the analytics-events skill.
- A URL helper in `frontend/src/metabase/urls/monitor.ts`.

### Embedding Hub

The hub's shell centers the content and caps its width, so don't cap it again. Most pages here are settings pages (pattern 2).

**Reference screens**

- `frontend/src/metabase/embedding-hub/pages/EmbeddingHubSecurityPage.tsx`: a settings page of single-widget cards, with an upsell banner between them.
- `frontend/src/metabase/embedding-hub/pages/EmbeddingHubTenancyPage.tsx`: a page with pill tabs over lists.
- `frontend/src/metabase/embedding-hub/pages/GetStarted/EmbeddingHubGetStartedPage.tsx`: a landing page with a setup checklist as a grid of small cards.

A new list page here follows pattern 1 inside `SettingsPageWrapper`. If the list needs more width than the cap allows, the tab can opt out with `fullWidth` in `frontend/src/metabase/embedding-hub/components/EmbeddingHubLayout/EmbeddingHubLayout.tsx`. Flag that in your summary, because it's a layout decision.

**Registering the page**: a route in `frontend/src/metabase/embedding-hub/routes.tsx`, an entry in the `tabs` array in `EmbeddingHubLayout.tsx`, and a URL helper in `frontend/src/metabase/urls/embedding-hub.ts`.

### Admin

`AdminSettingsLayout` renders the sidebar nav, the page background, the padding around the content and a centered column with a max width. The route renders it, never the page. A page returns one `SettingsPageWrapper` and nothing outside it. There are no breadcrumbs: a page with sub-pages gets nested nav items.

**Skeleton: a list page with a drawer**, as on `/admin/performance/dashboards-and-questions`

```tsx
<Flex h="100%" wrap="nowrap">
  <PerformancePageContent>
    <SettingsPageWrapper
      title={t`Dashboard and question caching`}
      description={t`These dashboards and questions have custom caching policies that override default or database-level policies.`}
    >
      <Flex gap="lg" align="center">
        <DebouncedSearchInput
          value={searchQuery}
          placeholder={t`Search by name or collection…`}
          onChange={handleSearchChange}
        />
        <ExampleFilters filters={filters} onChange={handleFiltersChange} />
      </Flex>
      <Card withBorder p={0}>{/* TreeTable with hierarchical={false} */}</Card>
      <Flex justify="end">
        <PaginationControls {...paginationProps} />
      </Flex>
    </SettingsPageWrapper>
  </PerformancePageContent>
  {selectedRow && (
    <ExampleSidePanel title={selectedRow.name} onClose={closePanel}>
      {/* a short form, or details */}
    </ExampleSidePanel>
  )}
</Flex>
```

It's the settings page header over the list pattern: the title and description come from `SettingsPageWrapper`, and the toolbar, card and drawer are the same as in Monitor.

**More reference screens**

- `frontend/src/metabase/admin/settings/components/ApiKeys/ManageApiKeys.tsx` with `CreateApiKeyModal.tsx` and `DeleteApiKeyModal.tsx` beside it: a short list on a settings page. Header with actions, a table in a card, a row menu, and create, edit and delete in modals.
- `enterprise/frontend/src/metabase-enterprise/whitelabel/components/WhiteLabelBrandingSettingsPage.tsx`: an enterprise settings page with custom widgets in cards.

**Registering a settings page**: a lazy route in `frontend/src/metabase/admin/settingsRoutes.tsx` and a `SettingsNavItem` in `frontend/src/metabase/admin/settings/components/SettingsNav/SettingsNav.tsx`. An enterprise page comes in through a plugin slot; see how those two files wire the git-sync page. Other admin sections are routed in `frontend/src/metabase/admin/routes.tsx`.

## The main app

New pages are rare here. Collections, browse, search and account are the pages a person without admin rights sees, and routes are in `frontend/src/metabase/routes.tsx`.

The shell gives you the app bar, the navbar and a scrolling `main`. There is no shared page wrapper, so the page sets its own background, padding and max width. Copy those from the nearest sibling instead of choosing new ones.

- `frontend/src/metabase/browse/models/BrowseModels.tsx`: a list page. `Title order={1}` with an icon, icon actions on the right, a centered column, a skeleton while loading, a full-page empty state.
- `frontend/src/metabase/account/app/components/AccountLayout/AccountLayout.tsx` with `frontend/src/metabase/account/profile/components/UserProfileForm/UserProfileForm.tsx`: a narrow centered form under a tabs header.
- `frontend/src/metabase/detail-view/components/DetailViewPage/DetailViewPage.tsx`: an entity detail page with a header band, a main column and a right rail.

The main app has no breadcrumbs, no settings cards and no page-level Save bar. An entity's info and settings open in a `Sidesheet`. See [overlays.md](./overlays.md).

These pages are older than the rest of this skill, so take the frame from them and the parts from the other files:

- **The frame**: reuse the sibling's CSS module classes for the page padding and the centered column, like `frontend/src/metabase/browse/components/BrowseContainer.module.css`. Its padding is off the spacing scale. Import the classes; don't retype the values, and don't use them outside the main app.
- **The list**: `TreeTable` in a bordered card, per [tables.md](./tables.md). The browse pages use the legacy `ItemsTable`; don't start a new list with it.
- **The toolbar**: the list page's row of search, `ListFilterPopover` and primary action. Don't copy `CollectionTypeFilter`.
- **The empty state** for a page with nothing at all is full-page, and replaces the toolbar and the list. See [states.md](./states.md).

