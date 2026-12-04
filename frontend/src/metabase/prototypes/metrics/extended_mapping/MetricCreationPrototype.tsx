/* eslint-disable boundaries/element-types -- throwaway prototype: embeds the real Metric Explorer's parts. */
import cx from "classnames";
import {
  type CSSProperties,
  type ReactNode,
  useCallback,
  useEffect,
  useMemo,
  useState,
} from "react";

import { useListMeasuresQuery, useListTablesQuery } from "metabase/api";
import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PaneHeaderActions,
  PaneHeaderInput,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { BreakoutLegend } from "metabase/metrics-viewer/components/BreakoutLegend/BreakoutLegend";
import {
  MetricsViewerEmptyState,
  MetricsViewerNoDimensionBreakoutEmptyState,
} from "metabase/metrics-viewer/components/EmptyState";
import { MetricsViewerDimensionBreakoutContent } from "metabase/metrics-viewer/components/MetricsViewerDimensionBreakoutContent";
import {
  MetricsViewerProvider,
  useMetricsViewerContext,
} from "metabase/metrics-viewer/context";
import { useViewerState } from "metabase/metrics-viewer/hooks";
import PageS from "metabase/metrics-viewer/pages/MetricsViewerPage/MetricsViewerPage.module.css";
import type {
  ExpressionSubToken,
  MetricSourceId,
  MetricsViewerFormulaEntity,
} from "metabase/metrics-viewer/types/viewer-state";
import { getDimensionBreakoutLabel } from "metabase/metrics-viewer/utils/dimension-breakouts";
import { stampMetricCounts } from "metabase/metrics-viewer/utils/expression";
import { useLocation, useNavigate } from "metabase/router";
import {
  ActionIcon,
  Box,
  Breadcrumbs,
  Button,
  Card,
  Center,
  Flex,
  Group,
  Icon,
  Loader,
  SegmentedControl,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import type * as LibMetric from "metabase-lib/metric";
import { datasetContainsNoResults } from "metabase-lib/v1/queries/utils/dataset";
import type { Card as CardType, MathOperator } from "metabase-types/api";

import { MetricTabContent, isRealTab } from "../MetricTabContent";
import {
  filterLabels,
  useMetricFilters,
} from "../definition_variants/metricFilters";
import {
  MetricsList,
  useMetrics,
} from "../explorer_v2/MetricExplorerPrototype";
import S from "../explorer_v3/Explorer.module.css";
import { type BarItem, matchesItem } from "../explorer_v3/TokenBar";
import {
  EMPTY_MAPPING,
  type MetricDimensions,
  type Resolver,
  findFilterProblem,
  flattenDraft,
  metricDimensions,
  pillOf,
  pillsOf,
} from "../explorer_v3/dimensions";
import {
  COMPOSITE_PREFIX,
  type MetricExample,
  exampleDraft,
  suggestFilters,
} from "../explorer_v3/examples";
import {
  type FormulaProblem,
  type FormulaToken,
  type MetricDraft,
  type Op,
  findProblem,
  isComplete,
  newKey,
} from "../explorer_v3/formula";
import {
  SEGMENTS,
  type Segment,
  expandSegments,
  toSegments,
} from "../explorer_v3/segments";
import { SessionStore, useSessionState } from "../sessionStore";

import { DefinitionEditor } from "./DefinitionEditor";
import { DimensionsPanel } from "./DimensionsPanel";
import { ExampleDiagram } from "./ExampleDiagram";
import { MappingCanvas } from "./MappingCanvas";
import { MissingMeasures } from "./MissingMeasures";
import PreviewS from "./Preview.module.css";
import {
  ALL_COLUMNS,
  DEFAULT_EXAMPLE_ID,
  EXAMPLES,
  EXAMPLE_ROWS,
  MEASURE_COLUMNS,
  SAVED_METRICS,
  TABLES,
  dimensionsOf,
  measuresOf,
} from "./catalog";
import { applyFilters } from "./filters";
import { EMPTY_MATCHING, type Matching } from "./matching";
import { withAuthorNames } from "./saved";

// Copied from explorer_v3/MetricEditorPrototype.tsx and changed for the
// 2026-11-27 review: Iteration 2 stays as it was reviewed.

const TABS = ["About", "Overview", "Definition", "Dependencies"];
const NEW_TABS = ["Definition"];
const NEW = "new";
const EXAMPLE = "example-";

// The three ways "Filters by dimension" offers to filter a pill.

const OP_TO_MATH: Record<Op, MathOperator> = {
  "+": "+",
  "−": "-",
  "×": "*",
  "÷": "/",
};

const EMPTY_DRAFT: MetricDraft = {
  name: "",
  formula: [],
  where: [],
  mapping: EMPTY_MAPPING,
};

/** Measures and metrics on this instance, as the bar's options. */
function useSourceItems() {
  const { metrics, isLoading: isLoadingMetrics } = useMetrics();
  const { data: measures = [], isLoading: isLoadingMeasures } =
    useListMeasuresQuery();
  const { data: tables = [] } = useListTablesQuery();

  const items = useMemo((): BarItem[] => {
    const measureItems = measures
      .filter((measure) => !measure.archived)
      .map(
        (measure): BarItem => ({
          id: `measure:${measure.id}`,
          label: measure.name,
          icon: "ruler",
          info:
            measure.description ?? measure.definition_description ?? undefined,
          // A term is a named thing: its table only tells same-named ones apart.
          description: tables.find((table) => table.id === measure.table_id)
            ?.display_name,
          section: "Measures",
          sectionIcon: "ruler",
        }),
      )
      .toSorted((a, b) => a.label.localeCompare(b.label));
    const metricItems = metrics.map(
      (metric): BarItem => ({
        id: `metric:${metric.id}`,
        label: metric.name,
        icon: "metric",
        section: "Metrics",
        sectionIcon: "metric",
      }),
    );
    // Only the ones this instance has every measure for.
    const savedItems = SAVED_METRICS.filter((example) =>
      measuresOf(example).every((name) =>
        measures.some((m) => m.name === name && !m.archived),
      ),
    ).map(
      (example): BarItem => ({
        id: `${COMPOSITE_PREFIX}${example.id}`,
        label: example.name,
        icon: "metric",
        info: "A metric: math over measures, used here as one term.",
        section: "Metrics",
        sectionIcon: "metric",
      }),
    );
    return [...savedItems, ...metricItems, ...measureItems];
  }, [measures, metrics, tables]);

  const nameOf = (id: string) =>
    items.find((item) => item.id === id)?.label ?? id;
  /** The example's measures this instance doesn't have, by name. */
  const missingFor = (example: MetricExample) =>
    measuresOf(example).filter(
      (name) => !measures.some((m) => m.name === name && !m.archived),
    );

  const idOf = useCallback(
    (measureName: string) =>
      `measure:${measures.find((m) => m.name === measureName)?.id}`,
    [measures],
  );

  /** What each term is: the dimensions it exposes, or the terms it's math over. */
  const resolver = useMemo((): Resolver => {
    const inner = new Map(
      SAVED_METRICS.map((example) => [
        `${COMPOSITE_PREFIX}${example.id}`,
        {
          ...exampleDraft(example, idOf),
          mapping: {
            confirmed: Object.keys(example.named ?? {}),
            removed: [],
          },
        },
      ]),
    );
    const tableOfMeasure = (measure?: { name: string }) =>
      measure ? TABLES[measure.name] : undefined;
    const tableOf = (id: string) => {
      const [type, rawId] = id.split(":");
      if (type === "measure") {
        return tableOfMeasure(measures.find((m) => String(m.id) === rawId));
      }
      const metric = metrics.find((card) => String(card.id) === rawId);
      return tableOfMeasure(
        measures.find(
          (m) =>
            metric != null &&
            m.table_id === metric.table_id &&
            m.name in TABLES,
        ),
      );
    };
    return {
      inner: (id) => inner.get(id) ?? null,
      leaf: (id) => {
        const item = items.find((candidate) => candidate.id === id);
        const table = tableOf(id);
        return item
          ? {
              id,
              name: item.label,
              dimensions: table ? dimensionsOf(table) : [],
            }
          : null;
      },
    };
  }, [items, measures, metrics, idOf]);

  return {
    metrics,
    measures,
    items,
    nameOf,
    resolver,
    idOf,
    missingFor,
    isLoading: isLoadingMetrics || isLoadingMeasures,
  };
}

/**
 * The instance's metrics aren't measure math yet, so start each one from the
 * measure on its table that it's named after, like Number of Orders → Orders.
 */
function initialDraftFor(
  metric: CardType,
  measures: { id: number; name: string; table_id: number | string }[],
  /** The metric's own filters, as text for the pill of the measure it starts from. */
  filtersFor: (measureName: string) => string[] = () => [],
): MetricDraft {
  const onTable = measures.filter((m) => m.table_id === metric.table_id);
  const measure =
    onTable.find((m) =>
      metric.name.toLowerCase().includes(m.name.toLowerCase()),
    ) ??
    onTable[0] ??
    measures[0];
  const id = measure ? `measure:${measure.id}` : `metric:${metric.id}`;
  return {
    name: metric.name,
    formula: [
      {
        key: newKey(),
        kind: "term",
        measureId: id,
        filters: measure ? filtersFor(measure.name) : [],
      },
    ],
    where: [],
    mapping: EMPTY_MAPPING,
  };
}

/** Comparable form of a draft, without the tokens' keys. */
const signature = ({ name, formula, where, mapping }: MetricDraft) =>
  JSON.stringify({
    name,
    formula: formula.map(({ key: _, ...token }) => token),
    where: where.map(({ filter }) => filter),
    mapping,
  });

/**
 * Iteration 3: the metric definition editor after the 2026-11-27 review.
 * Filters live inside the pill, every term is a named measure or metric, and
 * dimensions are matched between the terms instead of mapped to tables.
 */
export function ExtendedMappingPrototype() {
  const sources = useSourceItems();
  const { metrics, isLoading } = sources;
  const { pathname, search } = useLocation();
  const navigate = useNavigate();
  const [view, setView] = useState<"list" | "metric">("metric");
  /** The segment catalog, with the ones created here. */
  const [segments, setSegments] = useState<Segment[]>(SEGMENTS);
  const tableOf = (id: string) => TABLES[sources.nameOf(id)];
  /** Saved definitions, by metric id or by the new metric's name. */
  const [saved, setSaved] = useState<Record<string, MetricDraft>>({});

  const param = new URLSearchParams(search).get("metric");
  const isNew = param === NEW || (param?.startsWith(`${NEW}-`) ?? false);
  const selected = metrics.find((card) => String(card.id) === param);
  const example = EXAMPLES.find(({ id }) => `${EXAMPLE}${id}` === param);

  // Drop the Explorer's hash so each metric opens fresh.
  const open = (next: string) => {
    setView("metric");
    navigate(`${pathname}?metric=${next}`);
  };

  useEffect(() => {
    if (view === "metric" && !isNew && !selected && !example) {
      navigate(`${pathname}?metric=${EXAMPLE}${DEFAULT_EXAMPLE_ID}`, {
        replace: true,
      });
    }
  }, [view, isNew, selected, example, pathname, navigate]);

  const savedDraft = param ? saved[param] : undefined;
  const missingMeasures = example ? sources.missingFor(example) : [];

  return (
    <Stack gap="sm">
      <Group justify="space-between" wrap="nowrap" align="flex-start">
        <Group gap="sm" align="baseline" wrap="nowrap">
          <Text fw="bold" c="text-secondary" flex="none">
            Examples
          </Text>
          <Stack gap="xs">
            {EXAMPLE_ROWS.map((row, index) => (
              <Group key={index} gap="sm">
                {row.map((candidate) => (
                  <Tooltip
                    key={candidate.id}
                    label={candidate.hint}
                    maw="24rem"
                    multiline
                    openDelay={300}
                  >
                    <Button
                      size="sm"
                      variant={
                        candidate.id === example?.id ? "filled" : "default"
                      }
                      onClick={() => open(`${EXAMPLE}${candidate.id}`)}
                    >
                      {candidate.name}
                    </Button>
                  </Tooltip>
                ))}
              </Group>
            ))}
          </Stack>
        </Group>
        <Group gap="sm" wrap="nowrap">
          <SegmentedControl
            value={view}
            onChange={(value) => setView(value === "list" ? "list" : "metric")}
            data={[
              { value: "list", label: "Metrics page" },
              { value: "metric", label: "Definition tab" },
            ]}
          />
        </Group>
      </Group>
      <Box
        bd="1px solid var(--mb-color-border-neutral)"
        style={{ borderRadius: 8, overflow: "hidden" }}
      >
        {isLoading ? (
          <Loader m="xl" />
        ) : view === "list" ? (
          <MetricsList
            metrics={metrics}
            onNew={() => open(`${NEW}-${newKey()}`)}
            onOpen={(id) => open(String(id))}
          />
        ) : missingMeasures.length > 0 ? (
          <MissingMeasures names={missingMeasures} />
        ) : isNew || selected || example ? (
          <MetricEditorPage
            key={param}
            cardId={
              selected?.id ??
              metrics.find((m) => m.name === example?.name)?.id ??
              metrics[0]?.id
            }
            collection={selected?.collection?.name ?? "Our analytics"}
            isNew={isNew && savedDraft == null}
            initial={
              savedDraft ??
              (example
                ? toSegments(
                    exampleDraft(example, sources.idOf),
                    segments,
                    tableOf,
                  )
                : selected
                  ? initialDraftFor(selected, sources.measures)
                  : EMPTY_DRAFT)
            }
            items={sources.items}
            nameOf={sources.nameOf}
            resolver={sources.resolver}
            onSave={(draft) =>
              param && setSaved((prev) => ({ ...prev, [param]: draft }))
            }
            onCancelNew={() => setView("list")}
            segments={segments}
            onCreateSegment={(segment) =>
              setSegments((prev) => [...prev, segment])
            }
          />
        ) : (
          <Text p="xl" c="text-secondary">
            No metrics in this instance yet. Create one from the Metrics page.
          </Text>
        )}
      </Box>
      {example && view === "metric" && (
        <Box mt="lg" mb="xl">
          <ExampleDiagram example={example} />
        </Box>
      )}
    </Stack>
  );
}

const DRAFTS = new SessionStore<MetricDraft>();
const MATCHINGS = new SessionStore<Matching>();
const REVISIONS = new SessionStore<number>();
const SEGMENT_CATALOG = new SessionStore<Segment[]>();

/**
 * The Definition tab of a real metric, in Data Studio: this prototype's
 * editor, started from the example of the same name or from the measure the
 * metric is named after. Edits are kept for the session under `sessionKey`.
 */
export function ExtendedMappingDefinition({
  card,
  exampleId,
  sessionKey,
  renderHeader,
}: {
  card: CardType;
  /** The example to start from; by default the one named like the metric. */
  exampleId?: string;
  sessionKey: string;
  renderHeader: (actions: ReactNode) => ReactNode;
}) {
  const sources = useSourceItems();
  const [segments, setSegments] = useSessionState(
    SEGMENT_CATALOG,
    "catalog",
    SEGMENTS,
  );
  const example = EXAMPLES.find(({ id, name }) =>
    exampleId ? id === exampleId : name === card.name,
  );
  const metricFilters = useMetricFilters(card);
  const missingMeasures = example ? sources.missingFor(example) : [];

  if (sources.isLoading) {
    return <Loader m="xl" />;
  }
  return missingMeasures.length > 0 ? (
    <PageContainer>
      {renderHeader(null)}
      <MissingMeasures names={missingMeasures} />
    </PageContainer>
  ) : (
    <MetricEditorPage
      key={sessionKey}
      cardId={card.id}
      collection={card.collection?.name ?? "Our analytics"}
      isNew={false}
      initial={
        example
          ? toSegments(
              exampleDraft(example, sources.idOf),
              segments,
              (id) => TABLES[sources.nameOf(id)],
            )
          : initialDraftFor(card, sources.measures, (name) =>
              filterLabels(metricFilters, ALL_COLUMNS, TABLES[name]),
            )
      }
      items={sources.items}
      nameOf={sources.nameOf}
      resolver={sources.resolver}
      onSave={() => undefined}
      onCancelNew={() => undefined}
      segments={segments}
      onCreateSegment={(segment) => setSegments([...segments, segment])}
      sessionKey={sessionKey}
      renderHeader={renderHeader}
    />
  );
}

function MetricEditorPage({
  cardId,
  collection,
  isNew,
  initial,
  items,
  nameOf,
  resolver,
  onSave,
  onCancelNew,
  segments,
  onCreateSegment,
  sessionKey,
  renderHeader,
}: {
  /** Keeps the edits for the session; without it they live as long as the page. */
  sessionKey?: string;
  /** Replaces the prototype's own header, given the Save and Cancel buttons. */
  renderHeader?: (actions: ReactNode) => ReactNode;
  segments: Segment[];
  onCreateSegment: (segment: Segment) => void;
  cardId: CardType["id"] | undefined;
  collection: string;
  isNew: boolean;
  initial: MetricDraft;
  items: BarItem[];
  nameOf: (id: string) => string;
  resolver: Resolver;
  onSave: (draft: MetricDraft) => void;
  onCancelNew: () => void;
}) {
  const [localKey] = useState(newKey);
  const key = sessionKey ?? localKey;
  const [base, setBase] = useSessionState(DRAFTS, `${key}:base`, initial);
  const [draft, setDraft] = useSessionState(DRAFTS, `${key}:draft`, initial);
  // Remounts the name field and the bar on Cancel, so they show `base` again.
  const [revision, setRevision] = useSessionState(REVISIONS, key, 0);
  const [tab, setTab] = useState("Definition");
  const [baseMatching, setBaseMatching] = useSessionState(
    MATCHINGS,
    `${key}:base`,
    EMPTY_MATCHING,
  );
  const [matching, setMatching] = useSessionState(
    MATCHINGS,
    `${key}:draft`,
    EMPTY_MATCHING,
  );
  const tabs = isNew ? NEW_TABS : TABS;

  const isDirty =
    isNew || signature(draft) !== signature(base) || matching !== baseMatching;
  const filterProblem = findFilterProblem(
    expandSegments(draft, segments),
    resolver,
  );
  const problem =
    draft.name.trim() === ""
      ? "Give the metric a name"
      : !isComplete(draft.formula) || findProblem(draft.formula, nameOf) != null
        ? "Finish the definition"
        : filterProblem != null
          ? "Fix the filters"
          : undefined;

  const handleCancel = () => {
    if (isNew) {
      onCancelNew();
      return;
    }
    setDraft(base);
    setMatching(baseMatching);
    setRevision(revision + 1);
  };

  const handleSave = () => {
    setBase(draft);
    setBaseMatching(matching);
    onSave(draft);
  };

  const actions = (
    <PaneHeaderActions
      isDirty={isDirty}
      isValid={problem == null}
      errorMessage={problem}
      onSave={handleSave}
      onCancel={handleCancel}
    />
  );

  return (
    <PageContainer {...(renderHeader ? {} : { pt: "md", h: "auto" })}>
      {renderHeader ? (
        renderHeader(actions)
      ) : (
        <PaneHeader
          icon="metric"
          breadcrumbs={
            <Breadcrumbs
              separator={<Icon size={12} name="chevronright" />}
              fz="sm"
              c="text-secondary"
            >
              <Text size="sm" c="inherit">
                {collection}
              </Text>
            </Breadcrumbs>
          }
          title={
            isNew ? (
              <PaneHeaderInput
                key={revision}
                initialValue={draft.name}
                placeholder="New metric"
                onContentChange={(name) => setDraft({ ...draft, name })}
              />
            ) : (
              <PanelHeaderTitle>{base.name}</PanelHeaderTitle>
            )
          }
          tabs={
            <PillTabNavigation
              tabs={tabs.map((label) => ({
                label,
                onClick: () => setTab(label),
                isSelected: label === tab,
              }))}
            />
          }
          menu={
            isNew ? undefined : (
              <Group gap="xs" wrap="nowrap">
                <ActionIcon variant="subtle" c="text-secondary">
                  <Icon name="bookmark" />
                </ActionIcon>
                <ActionIcon variant="subtle" c="text-secondary">
                  <Icon name="ellipsis" />
                </ActionIcon>
              </Group>
            )
          }
          actions={actions}
        />
      )}
      {isRealTab(tab) && !isNew && (
        <MetricTabContent tab={tab} cardId={cardId} />
      )}
      <Card
        withBorder
        shadow="none"
        p={0}
        h={780}
        display={tab === "Definition" ? undefined : "none"}
      >
        <EmbeddedExplorer
          matching={matching}
          onChangeMatching={setMatching}
          key={revision}
          draft={draft}
          items={items}
          nameOf={nameOf}
          resolver={resolver}
          filterProblem={filterProblem}
          segments={segments}
          onCreateSegment={onCreateSegment}
          onChange={setDraft}
        />
      </Card>
    </PageContainer>
  );
}

const parseSourceId = (id: string) => {
  const [sourceType, rawId] = id.split(":");
  return {
    id: Number(rawId),
    sourceType: sourceType === "metric" ? "metric" : "measure",
  } as const;
};

const toSourceId = (id: string): MetricSourceId => {
  const source = parseSourceId(id);
  return source.sourceType === "metric"
    ? `metric:${source.id}`
    : `measure:${source.id}`;
};

/**
 * The flattened definition as the Explorer's formula: one source, or one
 * expression. Each measure already carries every filter that applies to it.
 */
function toFormulaEntities(
  formula: FormulaToken[],
  name: string,
  baseDefinition: (id: string) => LibMetric.MetricDefinition | null,
): MetricsViewerFormulaEntity[] {
  const filtered = ({
    measureId,
    filters,
  }: FormulaToken & { kind: "term" }) => {
    const base = baseDefinition(measureId);
    return base && filters.length > 0 ? applyFilters(base, filters) : null;
  };
  const isSingleTerm = formula.length === 1 && formula[0].kind === "term";
  if (isSingleTerm && formula[0].kind === "term") {
    return [
      {
        type: "metric",
        id: toSourceId(formula[0].measureId),
        definition: filtered(formula[0]),
      },
    ];
  }
  const tokens = formula.map((token): ExpressionSubToken => {
    switch (token.kind) {
      case "term":
        return {
          type: "metric",
          sourceId: toSourceId(token.measureId),
          occurrenceCount: 0,
          definition: filtered(token) ?? undefined,
        };
      case "op":
        return { type: "operator", op: OP_TO_MATH[token.op] };
      case "paren":
        return { type: token.side === "(" ? "open-paren" : "close-paren" };
    }
  });
  return [
    {
      id: "expression:draft",
      type: "expression",
      name: name || "New metric",
      tokens: stampMetricCounts(tokens),
    },
  ];
}

/**
 * The real Explorer with our definition bar in place of its search bar and
 * Filter button. Everything under the bar is the Explorer's own.
 */
function EmbeddedExplorer({
  draft,
  items,
  nameOf,
  resolver,
  filterProblem,
  segments,
  onCreateSegment,
  onChange,
  matching,
  onChangeMatching,
}: {
  matching: Matching;
  onChangeMatching: (matching: Matching) => void;
  segments: Segment[];
  onCreateSegment: (segment: Segment) => void;
  draft: MetricDraft;
  items: BarItem[];
  nameOf: (id: string) => string;
  resolver: Resolver;
  filterProblem: FormulaProblem | null;
  onChange: (draft: MetricDraft) => void;
}) {
  const [previewRequest, setPreviewRequest] = useState<{
    matching: Matching;
    componentId: string;
    dimensionId: string;
  } | null>(null);
  const viewerState = useViewerState();
  const previewSeries = useMemo(
    () =>
      viewerState.series.map((series) =>
        series.card.display === "map"
          ? {
              ...series,
              card: {
                ...series.card,
                visualization_settings: {
                  ...series.card.visualization_settings,
                  "legend.position": "bottom" as const,
                },
              },
            }
          : series,
      ),
    [viewerState.series],
  );
  const {
    initialLoadComplete,
    definitions,
    addMetric,
    removeMetric,
    setFormulaEntities,
  } = viewerState;
  // Math over measures only: metrics that are math themselves are replaced
  // by their parts, and each measure carries every filter that applies to it.
  const flat = flattenDraft(expandSegments(draft, segments), resolver);
  const sourceIds = [
    ...new Set(
      flat.flatMap((token) => (token.kind === "term" ? [token.measureId] : [])),
    ),
  ];
  const loadedCount = sourceIds.filter(
    (id) => definitions[toSourceId(id)]?.definition != null,
  ).length;
  const isValid =
    isComplete(draft.formula) &&
    findProblem(draft.formula, nameOf) == null &&
    filterProblem == null;
  const draftKey = JSON.stringify(flat.map(({ key: _, ...token }) => token));
  const hasFilters = flat.some(
    (token) => token.kind === "term" && token.filters.length > 0,
  );
  const isLoaded = loadedCount === sourceIds.length;

  const namePills = ({ unshared }: MetricDimensions) =>
    unshared.map(({ dimension, pills }) => ({ label: dimension.label, pills }));

  /** The one table a term reads, if it reads just one: its segments fit. */
  const tableOf = (id: string) => {
    const tables = new Set(
      (pillOf(id, resolver)?.dimensions ?? []).flatMap((dimension) =>
        dimension.columns.map((column) => column.table),
      ),
    );
    const [table] = tables;
    return tables.size === 1 ? table : undefined;
  };
  /** What a pill can be filtered by: a segment, or an ad hoc filter on its dimensions. */
  const filtersForTerm = (id: string, query: string, exclude: string[]) => {
    const table = tableOf(id);
    const segmentItems = segments
      .filter(
        (segment) => segment.table === table && !exclude.includes(segment.id),
      )
      .map(
        (segment): BarItem => ({
          id: segment.id,
          label: segment.name,
          icon: "segment",
          description: segment.conditions.join(", "),
          section: "Segments",
          sectionIcon: "segment",
        }),
      )
      // The heading is the same for all of them, so it mustn't match.
      .filter((item) => matchesItem({ ...item, section: undefined }, query));
    const inner = resolver.inner(id);
    const section = `Dimensions of ${nameOf(id)}`;
    const adHocItems = suggestFilters(
      pillOf(id, resolver)?.dimensions ?? [],
      query,
      exclude,
      inner
        ? {
            section,
            hint:
              table == null
                ? "Only the dimensions its measures share, and no segments: a segment is on one table. To filter one measure, add it to the formula on its own."
                : undefined,
            unshared: namePills(metricDimensions(inner, resolver)),
          }
        : { section, first: MEASURE_COLUMNS[nameOf(id)], alias: nameOf(id) },
    ).map(
      (item): BarItem =>
        item.section === section ? { ...item, sectionIcon: "label" } : item,
    );
    return [...segmentItems, ...adHocItems];
  };
  const segmentOf = (id: string) =>
    segments.find((segment) => segment.id === id);

  // Load what the bar references and unload what it dropped; then hand the
  // Explorer the formula. Re-run once everything loaded, so the Explorer
  // picks its default dimensions from loaded definitions.
  useEffect(() => {
    if (!initialLoadComplete) {
      return;
    }
    for (const id of sourceIds) {
      const source = parseSourceId(id);
      addMetric({ ...source, name: nameOf(id) });
    }
    for (const id of Object.keys(definitions)) {
      if (!sourceIds.includes(id)) {
        const source = parseSourceId(id);
        removeMetric(source.id, source.sourceType);
      }
    }
    // Filters need the measures' definitions; wait for them.
    if (isValid && (isLoaded || !hasFilters)) {
      setFormulaEntities(
        toFormulaEntities(
          flat,
          draft.name,
          (id) => definitions[toSourceId(id)]?.definition ?? null,
        ),
      );
    } else if (draft.formula.length === 0) {
      setFormulaEntities([]);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- keyed on the formula's content
  }, [initialLoadComplete, draftKey, loadedCount, isValid]);

  if (!initialLoadComplete) {
    return (
      <Center h="100%">
        <Loader />
      </Center>
    );
  }

  const hasNoResults =
    !viewerState.queriesAreLoading &&
    !viewerState.queriesError &&
    previewSeries.length > 0 &&
    previewSeries.every(({ data }) => datasetContainsNoResults(data));

  const components = pillsOf(draft, resolver).map(withAuthorNames);
  const [firstTerm] = components;
  // One term, or several with the very same dimensions like three measures of
  // one table, have nothing to match: the mapping's place goes to the chart.
  const hasNothingToMatch =
    firstTerm != null &&
    components.every(
      ({ dimensions }) =>
        dimensions.length === firstTerm.dimensions.length &&
        dimensions.every(
          ({ id }, index) => id === firstTerm.dimensions[index]?.id,
        ),
    );
  const preview = hasNoResults ? (
    <Stack role="status" ta="center" gap="xs" py="lg">
      <Text fw="bold">No results</Text>
      <Text size="sm" c="text-secondary">
        Try changing or removing a filter.
      </Text>
    </Stack>
  ) : (
    <Stack
      className={PreviewS.frame}
      data-display={viewerState.activeDimensionBreakout?.display}
      data-size={hasNothingToMatch ? "large" : undefined}
      gap={0}
    >
      <ExplorerBody />
    </Stack>
  );

  return (
    <MetricsViewerProvider value={{ ...viewerState, series: previewSeries }}>
      <Stack px="xl" h="100%" gap={0} className={PageS.root}>
        <Box pt="lg" flex="0 0 auto">
          <DefinitionEditor
            draft={draft}
            onChange={onChange}
            measureItems={items}
            measureName={nameOf}
            filtersForTerm={filtersForTerm}
            segmentName={(filter) => segmentOf(filter)?.name}
            segmentFilter={(filter) => segmentOf(filter)?.conditions.join(", ")}
            canNameFilter={(id) => tableOf(id) != null}
            onNameFilter={(termId, filter, name) => {
              const id = `segment:new-${newKey()}`;
              onCreateSegment({
                id,
                name,
                table: tableOf(termId) ?? nameOf(termId),
                conditions: [filter],
              });
              return id;
            }}
            extraProblem={filterProblem}
          />
        </Box>
        <Flex flex="1 1 auto" mih={0} mx="-xl" mt="md" align="stretch">
          <Box flex="1 1 0" miw={0} h="100%">
            {hasNothingToMatch ? (
              <Box h="100%" px="xl" pb="xl">
                {preview}
              </Box>
            ) : (
              <MappingCanvas
                components={components}
                matching={matching}
                onChange={(next, endpoint) => {
                  if (next !== matching) {
                    setPreviewRequest({
                      matching: next,
                      componentId: endpoint.componentId,
                      dimensionId: endpoint.dimension.id,
                    });
                    onChangeMatching(next);
                  }
                }}
              />
            )}
          </Box>
          <Stack
            w="30%"
            className={PreviewS.column}
            maw={400}
            miw={0}
            flex="0 0 30%"
            gap="sm"
            px="lg"
            pb="lg"
            style={{ borderLeft: "1px solid var(--mb-color-border-neutral)" }}
          >
            {!hasNothingToMatch && preview}
            <DimensionsPanel
              previewRequest={previewRequest}
              compact
              startsOverTime={hasNothingToMatch}
              canRestore={hasNothingToMatch}
              components={components}
              matching={matching}
              onChange={onChangeMatching}
              tableOfSource={(id) =>
                resolver.leaf(id)?.dimensions[0]?.columns[0]?.table
              }
            />
          </Stack>
        </Flex>
      </Stack>
    </MetricsViewerProvider>
  );
}

/** MetricsViewerPage's body without its search panel and sidebar: the breakout is picked in the dimensions panel. */
function ExplorerBody() {
  const { definitions, activeDimensionBreakout, metricSlots } =
    useMetricsViewerContext();
  const breakoutLabel =
    activeDimensionBreakout && activeDimensionBreakout.type !== "scalar"
      ? getDimensionBreakoutLabel(
          activeDimensionBreakout,
          definitions,
          metricSlots,
        )
      : null;
  // CSSProperties has no index signature for custom properties.
  const labelStyle = {
    "--breakout-label": JSON.stringify(breakoutLabel ?? ""),
  } as CSSProperties;

  const hasDefinitions = Object.keys(definitions).length > 0;
  const hasLoadedDefinitions = Object.values(definitions).some(
    (entry) => entry.definition != null,
  );

  return (
    <Flex flex="1 1 auto" mih={0}>
      <Flex
        direction="column"
        flex={1}
        miw={0}
        className={cx(PageS.content, S.staticBreakout, PreviewS.preview)}
        style={labelStyle}
      >
        {!hasDefinitions ? (
          <MetricsViewerEmptyState />
        ) : activeDimensionBreakout ? (
          <MetricsViewerDimensionBreakoutContent
            gridSize={
              activeDimensionBreakout.display === "map"
                ? { width: 4, height: 4 }
                : undefined
            }
          />
        ) : hasLoadedDefinitions ? (
          <MetricsViewerNoDimensionBreakoutEmptyState />
        ) : null}
      </Flex>
      {activeDimensionBreakout?.type !== "scalar" && <BreakoutLegend />}
    </Flex>
  );
}
