# Metrics 3.0 prototype: code map

Metrics 3.0 is a design prototype on branch `dsn-785-metrics` (PR #88057). It never merges, so it
has no tests, stories or docs.

1. [Abbreviations](#abbreviations)
2. [The variant switch](#the-variant-switch)
3. [Pages and what they render](#pages-and-what-they-render)
4. [Definition editor](#definition-editor)
5. [Dimensions tab](#dimensions-tab)
6. [Metric tree](#metric-tree)
7. [Real or faked](#real-or-faked)
8. [Gotchas](#gotchas)

Where the code for each piece of the prototype lives, as of `88733d0d530` (V7, 2026-12-11). Behaviour
and decisions are in the
[handover](https://linear.app/metabase/document/metrics-30-handover-db253fc9b21a). Two people commit to
this branch: when you move or add a piece, update this map in the same commit.

## Abbreviations

- `P` = `frontend/src/metabase/prototypes/metrics`
- `EE` = `enterprise/frontend/src/metabase-enterprise/data-studio/library/metrics`

## The variant switch

`frontend/src/metabase/common/metrics/definition-prototype.ts` holds every choice of the floating bar.
Each choice is a localStorage key read with `useSyncExternalStore`.

| Choice | Hook | Default | Values |
|---|---|---|---|
| Definition variant (saved metric) | `useDefinitionVariant` | `DEFAULT_VARIANT` (`v9`) | `v9` `v8` `v8-notebook-picker` `v8-beside-chart` `v7` `v7-tab-rework` `v7-custom-expression` `v7-custom-expression-2` `popover-c` `bar-below` `v6` `v5` `filters-in-pill` (V4) `extended-mapping` (Columns stitching) `current` |
| New metric variant | `useNewMetricVariant` | `v9` | `v9` `v7` (V8, with the stepper) `v7-step-title` `v7-bottom-bar` `v7-one-page` `v7-tabs` `v6` `v5` `filters-in-pill` (V4) `current` |
| Dimensions-only variant | `useDimensionVariant` | `none` | `v3-side-by-side` `v4-side-by-side` `v4-alien-spaceship` |
| Main app (non-admin) | `useMainAppVariant` | `v9-non-admin` | `current` `v6-non-admin` `v7-non-admin` `v8-non-admin` `v8-revised-about` `v8-sections` `v8-no-sidebar` `v9-non-admin` (grouped by iteration, `group`; `isOther` ones go in the bar's Others menu) |
| Metric tree iteration | `useTreeIteration` (`P/definition_variants/TreeIterationBar.tsx`) | latest | 5, 6, 7 |

- V5, V6 and V7 are not separate editors. They are the V4 editor (`P/pill_filters_v3/`) with nested
  boolean contexts: `V5Context`, `V6Context`, `V7Context` (`isV5OrLater`, `isV6OrLater`,
  `isV7OrLater`). Each later one turns on the earlier ones. The providers are in
  `EE/components/PrototypeMetricDefinition` and `EE/pages/NewMetricPage`.
- V8 (`v8`, iteration 8) is V7 tab rework's tabs plus Overview (the real Overview page) between
  Definition and Dimensions (`getTabReworkTabs` `withOverview`). New measure and New segment (style
  `sidebar`) skip V7's drafts and open in the right side panel (`pill_filters_v3/CreateSidebars.tsx`):
  the notebook's Summarize block (`MeasureAggregationPicker`) or Filter block (`SegmentFilterEditor`),
  asked for through `CreatePanelContext`. The page has one side panel (`useSidePanel`): opening a measure,
  metric, New measure or New segment replaces it. That, closing it and leaving the page ask first if what's open is filled in (`DiscardPanelModal`, `LeaveRouteConfirmModal`). The name is the panel's editable title, suggested
  from the definition; before a table is picked, the Summarize block shows disabled, and picking one opens its function picker (`useFormulaFocus`). A segment's conditions are the filters' display
  names, and `explorer_v3/realFilters.ts` keeps the filter behind each for the chart. Any side panel hides About's panel; About's panel has its About title (`withAboutTitle`).
- V8 notebook picker (`v8-notebook-picker`, iteration 8) is V8, but New measure's table is picked as in a
  question's Data step (`NotebookPickerContext` → `pill_filters_v3/NotebookTablePicker.tsx`, the real
  `NotebookDataPicker`), limited to the Sample Database's tables. Its sections are named Table and Formula, in
  their blocks' colours, Formula with a question's play button and preview (`pill_filters_v3/NotebookSection.tsx`), then a Description. New segment
  has the same blocks: the pill's Table (fixed), Filter and Description.
- V8 beside chart (`v8-beside-chart`, iteration 8) is V8 notebook picker, but New measure, New segment and View details open in
  About's place, right of the chart and as tall as it, in a column that widens from 360px to 480px
  (`PanelBesideChartContext`, `BesideChartColumn` in `MetricEditorPrototype.tsx`).
- V9 (`v9`, iteration 9; `v9-non-admin` in the main app) is V8 beside chart with `V9Context`: the Definition and the chart are
  two cards with their titles above them (`isSplit` in `EmbeddedExplorer`) that fill the screen's height with the column beside them, and the bar's text
  is 14px (`.v9` in `Explorer.module.css`). There is no About column, Source or Relationships: the
  description has its own card between the two, with a text area (`DescriptionCard`), and the column slides open
  only for a panel (`.sliding`). Last updated is in the header. As a non-admin, the description is plain text under the
  expression (`DefinitionDescription`), Explore is in the header, and the chart's title is "By {dimension}", or At a glance without a breakout (`GlanceTitle`), with no number above the chart. The New metric page's V9 is separate: it doesn't set `V9Context`.
- Popover steps (`popover-c`, iteration 7) is V7 plus `MeasureCreateStyleContext` (`useMeasureCreateStyle`,
  `measureCreateStyleOf`): `drill` in place of V7's `inline` New measure. Its last step names the measure, prefilled with the
  suggested name.
- V7 (`v7`) is V7 tab rework, but New measure's definition, after its table, is typed in the draft pill
  as pills (style `pill-expression`, `DraftMeasure` `isPillExpression` → `popover_create/PillExpressionStep.tsx`):
  aggregation pills, `+ − × ÷`, parentheses, numbers, and `Sum of …` pills holding a row calculation. No
  Custom expression, no bar below. Enter saves it, named after its pills (fake LLM).
  The original V7 (tabs as before, `inline` New measure) is gone.
- V7 tab rework (`v7-tab-rework`) is the old V7 with other tabs: Definition, Dimensions, Dependencies,
  Metric tree, History (`getTabReworkTabs` in `MetricTabs.tsx`). No About or Overview: About redirects
  to Definition (`EE/pages/DataStudioMetricAboutPage`), and About's side panel (`DescriptionSection`)
  sits right of the Definition (`sidebar` prop of `FiltersInPillDefinition`; `isCompact`: no About title,
  Last updated at the bottom). Its Source lists every table of the formula's measures (`sourceTablesOf`,
  `sidebar` is a render function given them). The Metric tree is unchanged.
- V7 custom expression (`v7-custom-expression`, style `inline-expression`) is V7, plus `=` (or
  Custom expression) at the draft measure's function step: it opens Bar below's formula bar under
  the bar on the draft's table (`MeasureFormulaBar` `initialTable`), straight to the formula.
- V7 custom expression 2 (`v7-custom-expression-2`, style `expression-popover`) is the same, but
  Custom expression opens iteration 6's mocked Ask AI / expression block (`CustomExpressionPlaceholder`)
  in a popover under the draft pill (`popover_create/ExpressionPopover.tsx`).
- Bar below (`bar-below`, style `formula`) is V7 with New measure in a bar under the metric's bar, like
  Excel mode: a table typed in its chip, then a column of it, saved at once as Sum or Distinct, and
  its pill switches the function or renames it. `=` typed first, or Custom expression, opens Excel
  mode's formula editor (`metabase/querying/components/FormulaEditor`), and the measure is that
  formula as a custom aggregation, like `Sum([Total]) / Count()`.
- `ReadOnlyContext` (`useIsReadOnly`) hides editing for the non-admin view.
- The storage keys end in `-v7`: bumping the suffix resets everyone's stored choice to the new default.
- Every floating bar is wrapped in `P/definition_variants/FloatingBar.tsx`, which minimizes it into a
  draggable ball. Whether it's minimized and where the ball is are shared by all pages, in localStorage.
- The bar UI: `P/definition_variants/DefinitionVariantBar.tsx`. Its "Examples" menu stores the chosen
  example per variant and card in `P/definition_variants/exampleChoice.ts` (in-memory `SessionStore`).

## Pages and what they render

| Route | Page | Renders |
|---|---|---|
| `/data-studio/library/metrics/:id/query` (Definition) | `EE/pages/DataStudioMetricQueryPage` | `current`: the real `MetricQueryPage`. Otherwise `EE/components/PrototypeMetricDefinition`: `FiltersInPillDefinition` (V4–V7) or `ExtendedMappingDefinition` (Columns stitching) |
| `…/:id/dimensions` | `EE/pages/DataStudioMetricDimensionsPage` | A dimension variant if set; else V5+ → `SideBySideDimensions variant="v5-dimensions"` → `P/dimension_side_by_side/V5SideBySide.tsx`; V4 → the editor's `ComponentDimensionsTab` |
| `…/:id/metric-tree` | `EE/pages/DataStudioMetricTreePage` | `P/investigation_v3` `InvestigationCanvas`, keyed by tree iteration (`simpleBreakouts` from 6) |
| `/data-studio/library/metrics/new` | `EE/pages/NewMetricPage` | `FiltersInPillNewMetric` in the V5/V6/V7 contexts. The `v7…` variants are labelled V8 and listed under Iteration 8 (V8 and V9: `isV8OrLaterNewMetricVariant`): New measure / segment open in V8 notebook picker's side panel, and a created metric opens in V9 (`openedIn`). `dimensionsLayout`: V9 (`v9`, `switch`) has Definition and Dimensions as a full-width switch above the card, open in any order, remapped as the formula changes, with Cancel and Save, and its Break out lists the mapped dimensions; V8 (`v7`, `step`) has two steps with a stepper, Definition then Dimensions; V8 one page (`below`) has the dimensions under the chart, remapped as the formula changes; V8 tabs (`tabs`) has the two as pill tabs under the name; V8 step title (`titled-step`) is V8 without the stepper: the button to the second step and that step's title both say "Map dimensions"; V8 bottom bar (`bottom-bar`) is V8 step title with the buttons in a sticky bar at the bottom, as in the embed wizard. In all, Save creates a metric and opens its Definition |
| `/metric/:id/…` (main app), V8 non-admin | Tabs Definition (About URL), Overview (the real Overview page), Metric tree (`getV8NonAdminTabs`). Definition is `NonAdminDefinition` with `V8NonAdminContext`: the read-only bar (`compactBar`, 40px) with an Explore button beside it, `HeadlineValue`, then the chart, About's panel with its About title and no Relationships, Last updated or Definition box, no charts below |
| `/metric/:id` (main app), V8 sections (One pager) | `V8SectionsPage` in `P/non_admin/V8OnePage.tsx`: no tabs, no menu. `NonAdminDefinition` in `V8NoSidebarContext` and `V8SectionsContext`: the sidebar render (`SectionsDefinition`) goes above the chart: a Definition section (description, read-only formula in a grey box), then the Overview title. The chart card holds `ShowMoreBreakouts` under a divider (`footerInside`), opening `Breakouts`. Then Relationships: the metric tree |
| `/metric/:id` (main app), V8 no sidebar (Others: One pager with menu) | `P/non_admin/V8OnePage.tsx`: no tabs (`MetricTabs` returns null), a sticky menu on the left that follows the scroll, and one page: Overview (`NonAdminDefinition` in `V8NoSidebarContext`: no bar, chart full width, Description and Definition cards under it via `sidebar`), Metric tree, Breakouts (the real Overview page's `MetricDimensionGrid`, collapsed, queried only once opened) |
| `/metric/:id/…` (main app) | `P/non_admin/NonAdminMetricPages.tsx`, wired in `frontend/src/metabase/metrics/routes.tsx` | `withMainAppBar`: the real page, or the V6 or V7 editor, V5SideBySide and the tree in `ReadOnlyContext`. V7 non-admin has two tabs (`getV7NonAdminTabs`): Overview at the About URL (no expression bar, `HeadlineValue`, About's panel right without Relationships and no Last updated, no empty description, and a Definition box (`FormulaDefinition`: `ReadOnlyFormula` pills in a grey card, each a link with a Click to open tooltip) above Source, the real dimension charts below via `footer`, as wide as the chart; `/query` redirects to it. `use-viewer-url.ts` keeps the explorer's hash on `/metric/:id`, else it jumps to `/explore`) and Metric tree |
| Library page | `EE/../pages/LibraryPage/SeedPrototypeMetrics.tsx` | Seeds a Library, the example measures and one metric card per example on a fresh instance. Also, on any instance, adds the missing metrics made of metrics by name: `BASE_METRICS` (real cards by `buildBaseMetric`, a date breakout each) and `LIBRARY_METRICS` (formulas over them; `PICKER_EXAMPLES` puts only the cancellations one in the Examples menu) in `explorer_v3/examples.ts`. Saved cards find their formula with `exampleOfCard`; a formula name that isn't a measure resolves to a metric card (`idOf`) |
| `/prototypes/…` (canvas) | `P/index.ts` | Older standalone iterations (`explorer`, `explorer_v2`, `investigation`, …). V5+ is only in Data Studio |

The tab strip (order, which tabs show, About folded into Definition) is
`frontend/src/metabase/metrics/components/MetricHeader/MetricTabs/MetricTabs.tsx`. The Metric tree tab
appears because `EE/urls.ts` sets `metricTree` and `hasDefinitionPrototypes: true`.

## Definition editor

All in `P/pill_filters_v3/`, built on pieces of `P/explorer_v3/`.

| What | Where |
|---|---|
| Editor, drafts, save/cancel, session stores (`DRAFTS`, `SEGMENT_CATALOG`, …) | `pill_filters_v3/MetricEditorPrototype.tsx` |
| Bar layout, pill menus, filters, `useIsV7()` branch | `pill_filters_v3/DefinitionEditor.tsx`; V7+ pills end with Open measure / Open metric (`openEntity.ts`) |
| Open measure / metric side panel (V7+): name, definition, open in new tab, close | `pill_filters_v3/EntitySidebar.tsx` (shell, `MeasureSidebar` on the real `MeasureEditor`), `MetricSidebar` in `MetricEditorPrototype.tsx`: Definition (`ReadOnlyFormula` pills; `BASE_METRICS` as their aggregation and filter) and Preview (`EmbeddedExplorer` in `DetachedViewerContext`, which hides the chart's controls) |
| Expression bar, suggestions, keyboard | `explorer_v3/TokenBar.tsx` |
| Formula model, flattening to measures | `explorer_v3/formula.ts`, `explorer_v3/dimensions.ts` (`flattenDraft`) |
| Segment filter picker (V5+: segments only) | `pill_filters_v3/AddFilterPopover.tsx` |
| New measure / New segment as modals (V5, V6) | `pill_filters_v3/NewMeasureModal.tsx`, `explorer_v3/NewSegmentModal.tsx` |
| New measure / New segment typed in the bar (V7) | `pill_filters_v3/V7Drafts.tsx` (`DraftMeasure`, `DraftSegment`), `pill_filters_v3/inlineCreate.ts` |
| New measure in a popover (Popover steps) | `pill_filters_v3/popover_create/`: `MeasurePopover.tsx` (shared shell), one body per style, `measureDefinition.ts` |
| New measure in a bar below (Bar below) | `pill_filters_v3/popover_create/`: `MeasureFormulaBar.tsx`, `columnMeasures.ts` (column options, dedupe), `useColumnMeasures.ts` (save, switch, rename), `ColumnMeasurePill.tsx`; `useInlineMeasures().createFromClause` |
| New metric's dimensions: V9's switch, V8's stepper (Next / Back / Save), V8 one page's mapping under the chart, V8 tabs, V8 step title and bottom bar | `pill_filters_v3/NewMetricSteps.tsx`; state in `MetricEditorPage` |
| Column stats in V7 drafts (histogram, value counts) | `pill_filters_v3/stats/` |
| Starting from the metric's own query | `definition_variants/metricFilters.ts` |
| Missing example measures | `explorer_v3/MissingMeasures.tsx` |
| Examples; `date` is the date column an example's terms are charted by, and `BASE_METRICS`' `time` a saved metric's | `explorer_v3/examples.ts`; applied by `pill_filters_v3/useTermDates.ts` |
| Fake AI | `explorer_v3/fakeAi.ts` |
| Measure → table map, columns, segment catalog | `explorer_v3/catalog.ts`, `explorer_v3/segments.ts` |

The editor also has its own tab strip (Metric tree via `metricTree.ts`, YAML via `MetricYamlTab.tsx`,
Dimensions via `ComponentDimensionsTab.tsx`). Data Studio pins it to one tab with `fixedTab`.

## Dimensions tab

- V5+ (the default): `P/dimension_side_by_side/V5SideBySide.tsx`, examples in
  `P/dimension_side_by_side/data.ts` (`V5_SIDE_BY_SIDE_EXAMPLES`). Matching: `autoMatches`, `namesakesOf`.
- New metric's second step (V7) is the same component with `mapping` passed in, on the formula's real
  terms and the API's dimensions (`apiDimensions.ts`, without PKs and FKs): `termsOfFormula`, `remapDimensions` (after the formula changes; it rebuilds the Time row unless the author removed it) and `mappingProblem` (blocks
  Save) in `data.ts`.
- The chart's Break out list shows the mapped dimensions of a new metric in V9, or of one created in this session, in place of the
  viewer's own matches: `OwnDimensionsContext` (`metrics-viewer/components/DimensionPickerSidebar/own-dimensions.ts`), filled in
  `MetricEditorPage` with `chartColumnsOf` (`data.ts`).
- Default dimension (pin by each row's X; always shown when set, unpin on hover, also read-only in the
  main app): `useDefaultDimension` in `savedMappings.ts`, a `SessionStore` by card id. It starts as the
  metric's time (`date`) dimension, none if it has none.
- Time dimension: `withTimeDimension` in `data.ts` maps each term's own date as one Time row when
  their names differ (Date Received, Timestamp), for every scripted example.
- V7 non-admin Overview charts (`OverviewCharts`): one per mapped dimension minus the default, picked
  from the card's real API dimensions by name, else its other non-date columns.
- Variants picked only on this tab: `V3SideBySide`, `V4SideBySide`, `V4AlienSpaceship` in the same folder.
- Router between them: `EE/components/SideBySideDimensions`.

## Metric tree

- `P/investigation_v3/InvestigationModePrototype.tsx` (canvas, side panel), `data.ts` (the scripted
  Revenue story and fake latencies), `ExplorerModal.tsx` (mock Metric Explorer), `TrendChart.tsx`.

## Real or faked

| Real | Faked |
|---|---|
| Measure and metric lists (`useListMeasuresQuery`) | Measure → table map, columns, segment catalog (`catalog.ts`) |
| Chart: the real Metrics Viewer with real queries | Metric drafts and created segments: `SessionStore`, lost on reload; Save never calls the backend, except on V7's New metric |
| New measure, both the modal and the V7 inline draft (`useCreateMeasureMutation`) | AI: keyword matching after `FAKE_AI_DELAY_MS` |
| New metric's mapping: each measure's and metric's `dimensions`, requested one by one like the chart does (`pill_filters_v3/useTermColumns.ts`), as the list of measures can come without them | What the author maps there: `SessionStore`, like the drafts |
| V7 column stats: queries through `/api/dataset` (`stats/api.ts`) | Dimensions tab: scripted examples, local state |
| V7's New metric creates a metric card (`handleCreate` in `FiltersInPillNewMetric`) | Its formula and dimensions: the card only queries the first measure, the rest is in `DRAFTS` and `dimension_side_by_side/savedMappings.ts` |
| `MissingMeasures` and Library seeding create real measures and cards | Metric tree: mock numbers, fake query timers |

## Gotchas

- A saved metric's Dimensions tab ignores the Definition draft. Only a metric created in this session shows
  its own dimensions, as they were when it was created or last mapped in the tab. "This metric" on the Dimensions tab picks a scripted
  example, so a real metric shows other terms and columns. That is expected, not a bug.
- `useIsV7()` alone isn't enough in `DefinitionEditor.tsx`: V7 behaviour also needs `inlineSegments`
  passed in. Popover steps and Bar below also need a create style other than `inline`.
- Bar below finds an existing measure for a column by its table (`MEASURE_TABLES`) and its
  `definition_description` ("Sum of Total"), so a renamed copy is still caught. Only measures made in
  this editor mount get the function menu on their pill.
- In the expression bar, a pill's table is its real one (`Pill.table`, from `table_id`), but the heading it's
  listed under in the suggestions, and its source table in About, come from `MEASURE_TABLES` by measure name. Measures created in the
  prototype are added to that map in memory, so only until the next reload. A measure created elsewhere (the real UI, the `mb` CLI)
  is listed under "Measures" until its name is added to `catalog.ts`.
