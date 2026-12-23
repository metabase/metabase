/* eslint-disable boundaries/element-types -- throwaway prototype: embeds the real Metric Explorer's parts. */
import { useReducedMotion } from "@mantine/hooks";
import cx from "classnames";
import {
  type CSSProperties,
  type ReactNode,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";

import {
  useCreateCardMutation,
  useGetCardQuery,
  useListMeasuresQuery,
  useListTablesQuery,
  useUpdateCardMutation,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { EditableText } from "metabase/common/components/EditableText";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { ForwardRefLink } from "metabase/common/components/Link";
import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PaneHeaderActions,
  PaneHeaderInput,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import {
  ReadOnlyContext,
  useIsPanelBesideChart,
  useIsReadOnly,
  useIsV7,
  useIsV8NoSidebar,
  useIsV8Sections,
  useIsV9,
  useMeasureCreateStyle,
  useV8NonAdminCardId,
} from "metabase/common/metrics/definition-prototype";
import { getDimensionDescriptors } from "metabase/common/metrics/utils/dimension-descriptors";
import { BreakoutLegend } from "metabase/metrics-viewer/components/BreakoutLegend/BreakoutLegend";
import { DimensionPickerSidebar } from "metabase/metrics-viewer/components/DimensionPickerSidebar";
import {
  OwnDimensionsContext,
  useOwnDimensionCategories,
} from "metabase/metrics-viewer/components/DimensionPickerSidebar/own-dimensions";
import { hasSameDimensions } from "metabase/metrics-viewer/components/DimensionPickerSidebar/utils";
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
import { DetachedViewerContext } from "metabase/metrics-viewer/hooks/use-viewer-url";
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
  Modal,
  SegmentedControl,
  Select,
  Stack,
  Text,
  TextInput,
  Textarea,
  rem,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type * as LibMetric from "metabase-lib/metric";
import type {
  CardId,
  Card as CardType,
  CollectionId,
  MathOperator,
} from "metabase-types/api";

import { MetricTabContent, isRealTab } from "../MetricTabContent";
import {
  chooseNoExample,
  definitionSessionKey,
} from "../definition_variants/exampleChoice";
import {
  filterLabels,
  useMetricFilters,
} from "../definition_variants/metricFilters";
import {
  type NewMetricMapping,
  type Term,
  chartColumnsOf,
  mappingProblem,
  remapDimensions,
  termsOfFormula,
} from "../dimension_side_by_side/data";
import {
  saveMapping,
  useSavedMapping,
} from "../dimension_side_by_side/savedMappings";
import {
  MetricsList,
  useMetrics,
} from "../explorer_v2/MetricExplorerPrototype";
import { EXAMPLE_PARAM_PREFIX, ExamplesBar } from "../explorer_v3/ExamplesBar";
import S from "../explorer_v3/Explorer.module.css";
import { MissingMeasures } from "../explorer_v3/MissingMeasures";
import { NewSegmentModal } from "../explorer_v3/NewSegmentModal";
import type { BarItem } from "../explorer_v3/TokenBar";
import {
  COLUMNS,
  MEASURE_COLUMNS,
  MEASURE_TABLES,
} from "../explorer_v3/catalog";
import {
  EMPTY_MAPPING,
  type MetricDimensions,
  type Resolver,
  dimensionLabelOf,
  findFilterProblem,
  flattenDraft,
  metricDimensions,
  pillOf,
  pillsOf,
  tableDimensions,
} from "../explorer_v3/dimensions";
import {
  BASE_METRICS,
  type BaseMetricSpec,
  COMPOSITE_IDS,
  COMPOSITE_PREFIX,
  EXAMPLES,
  type MetricExample,
  PICKER_EXAMPLES,
  applyFilters,
  exampleDraft,
  exampleOfCard,
  measuresOf,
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
  NEW_SEGMENT_PREFIX,
  SEGMENTS,
  SEGMENT_PREFIX,
  type Segment,
  expandSegments,
  segmentItems,
  toSegments,
} from "../explorer_v3/segments";
import { TABLES as EXTENDED_TABLES } from "../extended_mapping/catalog";
import { InvestigationCanvas } from "../investigation/InvestigationModePrototype";
import { SessionStore, useSessionState } from "../sessionStore";

import {
  ComponentDimensionsTab,
  EMPTY_MATCH_STATE,
  type MatchState,
} from "./ComponentDimensionsTab";
import {
  CreatePanelContext,
  DiscardPanelModal,
  NewMeasureSidebar,
  NewSegmentSidebar,
  useSidePanel,
} from "./CreateSidebars";
import CreateS from "./CreateSidebars.module.css";
import { DefinitionEditor, ReadOnlyFormula } from "./DefinitionEditor";
import { EntitySidebar, MeasureSidebar, SidebarSection } from "./EntitySidebar";
import { HeadlineValue } from "./HeadlineValue";
import { MetricYamlTab } from "./MetricYamlTab";
import { NewMeasureModal } from "./NewMeasureModal";
import {
  type DimensionsLayout,
  NewMetricBottomBar,
  NewMetricDimensions,
  NewMetricDimensionsBelow,
  NewMetricHeaderActions,
  type NewMetricStep,
  NewMetricSwitch,
  NewMetricTabs,
  isSteppedLayout,
  isTitledLayout,
} from "./NewMetricSteps";
import { PanelResizingContext } from "./NotebookTablePicker";
import { INLINE_SEGMENT_PREFIX, withoutDrafts } from "./inlineCreate";
import { metricTreeOf } from "./metricTree";
import { OpenEntityContext } from "./openEntity";
import { sourceTermsOf, useTermColumns } from "./useTermColumns";
import { useTermDates } from "./useTermDates";

const TABS = [
  "About",
  "Overview",
  "Definition",
  "Dimensions",
  "Dependencies",
  "Metric tree",
  "YAML",
];
const NEW_TABS = ["Definition", "Dimensions"];
const NEW = "new";
const NEW_SEGMENT_SEP = "::";
const EXAMPLE = EXAMPLE_PARAM_PREFIX;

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

const COMPOSITES = EXAMPLES.filter(({ id }) => COMPOSITE_IDS.includes(id));

/** Measures and metrics on this instance, as the bar's options. */
function useSourceItems() {
  const { metrics, isLoading: isLoadingMetrics } = useMetrics();
  const { data: measures = [], isLoading: isLoadingMeasures } =
    useListMeasuresQuery();
  const { data: tables = [], isLoading: isLoadingTables } =
    useListTablesQuery();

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
          section: MEASURE_TABLES[measure.name] ?? "Measures",
          sectionIcon: "table",
        }),
      )
      .toSorted((a, b) => (a.section ?? "").localeCompare(b.section ?? ""));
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
    const compositeItems = COMPOSITES.filter((example) =>
      measuresOf(example).every((name) =>
        measures.some((m) => m.name === name && !m.archived),
      ),
    ).map(
      (example): BarItem => ({
        id: `${COMPOSITE_PREFIX}${example.id}`,
        label: example.name,
        icon: "metric",
        info: "Math over measures, used here as one pill.",
        section: "Metrics",
        sectionIcon: "metric",
      }),
    );
    return [...measureItems, ...compositeItems, ...metricItems];
  }, [measures, metrics]);

  const nameOf = (id: string) =>
    items.find((item) => item.id === id)?.label ?? id;
  /** The example's measures this instance doesn't have, by name. */
  const missingFor = (example: MetricExample) =>
    measuresOf(example).filter(
      (name) => !measures.some((m) => m.name === name && !m.archived),
    );

  // A name that isn't a measure is a metric card, like Library metrics' parts.
  const idOf = useCallback(
    (measureName: string) => {
      const measure = measures.find((m) => m.name === measureName);
      const metric = metrics.find((card) => card.name === measureName);
      return measure || !metric
        ? `measure:${measure?.id}`
        : `metric:${metric.id}`;
    },
    [measures, metrics],
  );

  /** What each pill is: its table's dimensions, or the pills it's math over. */
  const resolver = useMemo((): Resolver => {
    const inner = new Map(
      COMPOSITES.map((example) => [
        `${COMPOSITE_PREFIX}${example.id}`,
        exampleDraft(example, idOf),
      ]),
    );
    const tableOf = (id: string) => {
      const [type, rawId] = id.split(":");
      const source = (type === "measure" ? measures : metrics).find(
        (candidate) => String(candidate.id) === rawId,
      );
      const table = tables.find(({ id }) => id === source?.table_id);
      return table && { id: table.id, name: table.display_name };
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
              dimensions: table ? tableDimensions(table.name) : [],
              table,
              date: id.startsWith("metric:")
                ? baseMetricOf(item.label)?.time
                : undefined,
            }
          : null;
      },
    };
  }, [items, measures, metrics, tables, idOf]);

  const queryOf = (id: string) => {
    const [type, rawId] = id.split(":");
    return type === "measure"
      ? measures.find((measure) => String(measure.id) === rawId)?.definition
      : metrics.find((card) => String(card.id) === rawId)?.dataset_query;
  };

  return {
    metrics,
    measures,
    queryOf,
    items,
    nameOf,
    resolver,
    idOf,
    missingFor,
    isLoading: isLoadingMetrics || isLoadingMeasures || isLoadingTables,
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

const baseMetricOf = (name: string) =>
  BASE_METRICS.find((spec) => spec.name === name);

/**
 * A base metric as its own one pill: no measure has its filter or its date, so
 * only the saved card charts the right numbers.
 */
const baseMetricDraft = ({ id, name }: CardType): MetricDraft => ({
  name,
  formula: [
    { key: newKey(), kind: "term", measureId: `metric:${id}`, filters: [] },
  ],
  where: [],
  mapping: EMPTY_MAPPING,
});

/** Comparable form of a draft, without the tokens' keys. */
const signature = ({ name, formula, where, mapping }: MetricDraft) =>
  JSON.stringify({
    name,
    formula: formula.map(({ key: _, ...token }) => token),
    where: where.map(({ filter }) => filter),
    mapping,
  });

/**
 * Iteration 3: filters live inside the pill, as segments or filters on its
 * dimensions, with New segment and New measure on the spot. The Dimensions
 * tab lists dimensions by component and makes matching them a visible job.
 */
export function FiltersInPillPrototype() {
  return <SegmentsEditorPrototype />;
}

/** V3's Dimensions tab alone, with + Add instead of the list of the rest. */
export function DimensionsVariantPrototype() {
  return <SegmentsEditorPrototype dimensionsOnly />;
}

const DEFAULT_EXAMPLE_ID = "revenue-per-new-customer";

function SegmentsEditorPrototype({
  dimensionsOnly = false,
}: {
  dimensionsOnly?: boolean;
}) {
  const defaultExampleId = DEFAULT_EXAMPLE_ID;
  const sources = useSourceItems();
  const { metrics, isLoading } = sources;
  const { pathname, search } = useLocation();
  const navigate = useNavigate();
  const [view, setView] = useState<"list" | "metric">("metric");
  /** The segment catalog, with the ones created here. */
  const [segments, setSegments] = useState<Segment[]>(SEGMENTS);
  const tableOf = (id: string) => MEASURE_TABLES[sources.nameOf(id)];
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
      navigate(`${pathname}?metric=${EXAMPLE}${defaultExampleId}`, {
        replace: true,
      });
    }
  }, [view, isNew, selected, example, pathname, navigate, defaultExampleId]);

  const savedDraft = param ? saved[param] : undefined;
  const missingMeasures = example ? sources.missingFor(example) : [];

  return (
    <Stack gap="sm">
      <Group justify="space-between" wrap="nowrap" align="flex-start">
        <ExamplesBar
          activeId={example?.id}
          onSelect={(id) => open(`${EXAMPLE}${id}`)}
        />
        <Group
          gap="sm"
          wrap="nowrap"
          display={dimensionsOnly ? "none" : undefined}
        >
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
            dimensionsOnly={dimensionsOnly}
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
              setSegments((prev) => upsertSegment(prev, segment))
            }
          />
        ) : (
          <Text p="xl" c="text-secondary">
            No metrics in this instance yet. Create one from the Metrics page.
          </Text>
        )}
      </Box>
    </Stack>
  );
}

const DRAFTS = new SessionStore<MetricDraft>();

/** The Definition tab's chart card, and the side panel's metric. */
const DEFINITION_CHART_HEIGHT = 680;

/** V9: on a short screen the page scrolls instead of squeezing the chart. */
const MIN_SPLIT_HEIGHT = 760;
const MIN_PREVIEW_HEIGHT = 400;

/** The side panel's metric beside the chart: what's left of the card under the definition. */
const PREVIEW_HEIGHT_BESIDE_CHART = 470;

/** Adds a segment, or replaces the one with its id, like after a rename. */
const upsertSegment = (segments: Segment[], segment: Segment) =>
  segments.some(({ id }) => id === segment.id)
    ? segments.map((s) => (s.id === segment.id ? segment : s))
    : [...segments, segment];
const MATCH_STATES = new SessionStore<MatchState>();
const REVISIONS = new SessionStore<number>();
const NAME_TOUCHED = new SessionStore<boolean>();
const NEW_METRIC_MAPPINGS = new SessionStore<NewMetricMapping | undefined>();
const SEGMENT_CATALOG = new SessionStore<Segment[]>();

/** The tables of every measure in the formula, metrics flattened. */
function sourceTablesOf(
  draft: MetricDraft,
  resolver: Resolver,
  nameOf: (id: string) => string,
): string[] {
  const tables = flattenDraft(draft, resolver).flatMap((token) =>
    token.kind === "term"
      ? (MEASURE_TABLES[nameOf(token.measureId)] ??
        EXTENDED_TABLES[nameOf(token.measureId)] ??
        [])
      : [],
  );
  return [...new Set(tables)];
}

const segmentNameIn = (segments: Segment[]) => (id: string) =>
  segments.find((s) => s.id === id || `${SEGMENT_PREFIX}${s.id}` === id)
    ?.name ?? id.replace(SEGMENT_PREFIX, "");

/** The formula as the expression bar's pills in a grey card, each linked to its page. */
function FormulaDefinition({
  draft,
  nameOf,
  segments,
}: {
  draft: MetricDraft;
  nameOf: (id: string) => string;
  segments: Segment[];
}) {
  const { data: measures = [] } = useListMeasuresQuery();
  const isNoSidebar = useIsV8NoSidebar();
  const hrefOf = (id: string) => {
    const [kind, rawId] = id.split(":");
    const numericId = Number(rawId);
    if (kind === "metric" && Number.isFinite(numericId)) {
      return `/metric/${numericId}`;
    }
    const measure =
      kind === "measure" ? measures.find((m) => m.id === numericId) : undefined;
    return measure
      ? `/data-studio/library/tables/${measure.table_id}/measures/${measure.id}`
      : undefined;
  };
  const formula = (
    <ReadOnlyFormula
      formula={draft.formula}
      measureName={nameOf}
      segmentName={segmentNameIn(segments)}
      hrefOf={hrefOf}
      isBare
    />
  );
  // V8 no sidebar: already in its own Definition card, no grey card around it.
  return isNoSidebar ? (
    formula
  ) : (
    <MetadataCard withConnector={false}>{formula}</MetadataCard>
  );
}

/**
 * Where the sidebar and footer go: beside and under the chart, or, in V8's one
 * pagers, the sidebar's cards under (or, sections, above) it and, sections, the
 * footer inside the chart's card.
 */
function placementOf<T>(
  sidebar: T | undefined,
  footer: ReactNode,
  isNoSidebar: boolean,
  isSections: boolean,
) {
  return {
    sidebarBeside: isNoSidebar ? undefined : sidebar,
    sidebarBelow: isNoSidebar ? sidebar : undefined,
    footerInside: isSections ? footer : undefined,
    footerBelow: isSections ? undefined : footer,
  };
}

/** V8 sections: the card grows to hold Show more under the chart. */
function chartHeightsOf(
  isSections: boolean,
  isMappingBelow: boolean,
  isV9: boolean,
) {
  if (isV9) {
    return { card: "100%", chart: "100%" };
  }
  if (isSections) {
    return { card: "auto", chart: DEFINITION_CHART_HEIGHT };
  }
  return {
    card: isMappingBelow
      ? CHART_HEIGHT_OVER_DIMENSIONS
      : DEFINITION_CHART_HEIGHT,
    chart: "100%",
  };
}

/** V9: the Definition and its side column fill the height left on the screen. */
const rowPropsOf = (isV9: boolean) =>
  isV9
    ? {
        align: "stretch",
        className: S.v9,
        flex: 1,
        mih: MIN_SPLIT_HEIGHT,
      }
    : { align: "flex-start" };

/** The card around the bar and the chart. In V9 they have a card each. */
function DefinitionCard({
  header,
  footer,
  heights,
  children,
}: {
  /** New metric's Definition / Dimensions switch, above the card. */
  header?: ReactNode;
  /** V8 sections: Show more inside the card, under a divider. */
  footer: ReactNode;
  heights: { card: number | string; chart: number | string };
  children: ReactNode;
}) {
  if (useIsV9()) {
    return (
      <Box flex={1} miw={0}>
        {children}
      </Box>
    );
  }
  const card = (
    <Card
      withBorder
      shadow="none"
      p={0}
      h={heights.card}
      // Under the switch it's in a column, where growing would override its height.
      flex={header ? "none" : 1}
      miw={0}
    >
      <Box h={heights.chart}>{children}</Box>
      {footer && (
        <Box
          p="sm"
          style={{ borderTop: "1px solid var(--mb-color-border-neutral)" }}
        >
          {footer}
        </Box>
      )}
    </Card>
  );
  return header ? (
    <Stack gap="sm" flex={1} miw={0}>
      {header}
      {card}
    </Stack>
  ) : (
    card
  );
}

/** V8 no sidebar: the editor sits in the one page's section, no padding or scroll of its own. */
const pagePropsOf = (isNoSidebar: boolean) =>
  isNoSidebar
    ? { px: 0, pb: 0, h: "auto", style: { overflow: "visible" } }
    : {};

/**
 * The Definition or Dimensions tab of a real metric, in Data Studio: this
 * prototype's editor, started from the example of the same name or from the
 * measure the metric is named after. Both tabs share the edits kept for the
 * session under `sessionKey`.
 */
export function FiltersInPillDefinition({
  card,
  exampleId,
  sessionKey,
  tab,
  renderHeader,
  sidebar,
  footer,
}: {
  card: CardType;
  /** The example to start from; by default the one named like the metric. */
  exampleId?: string;
  sessionKey: string;
  tab: "Definition" | "Dimensions";
  renderHeader: (actions: ReactNode) => ReactNode;
  /** Shown to the right of the Definition (V7 tab rework: About's side panel), given the formula's tables. */
  sidebar?: (sourceTables: string[], definition: ReactNode) => ReactNode;
  /** Shown under the Definition (V7 non-admin Overview: the dimension charts). */
  footer?: ReactNode;
}) {
  const sources = useSourceItems();
  const [segments, setSegments] = useSessionState(
    SEGMENT_CATALOG,
    "catalog",
    SEGMENTS,
  );
  const example = exampleId
    ? PICKER_EXAMPLES.find(({ id }) => id === exampleId)
    : exampleOfCard(card.name);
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
      dimensionsOnly={false}
      cardId={card.id}
      collection={card.collection?.name ?? "Our analytics"}
      isNew={false}
      initial={
        example
          ? toSegments(
              exampleDraft(example, sources.idOf),
              segments,
              (id) => MEASURE_TABLES[sources.nameOf(id)],
            )
          : baseMetricOf(card.name)
            ? baseMetricDraft(card)
            : initialDraftFor(card, sources.measures, (name) =>
                filterLabels(metricFilters, COLUMNS, MEASURE_TABLES[name]),
              )
      }
      items={sources.items}
      nameOf={sources.nameOf}
      resolver={sources.resolver}
      onSave={() => undefined}
      onCancelNew={() => undefined}
      segments={segments}
      onCreateSegment={(segment) =>
        setSegments(upsertSegment(segments, segment))
      }
      sessionKey={sessionKey}
      fixedTab={tab}
      renderHeader={renderHeader}
      sidebar={sidebar}
      footer={footer}
    />
  );
}

/**
 * The New metric page as V4: this prototype's Definition editor under the
 * app's header, with the editable name, Cancel and Save. Starts blank or from
 * an example. In V7, the dimensions are mapped here too, and Save creates
 * a metric to open. The backend can't store a formula, so the metric only
 * queries its first measure; the rest is kept for the session.
 */
export function FiltersInPillNewMetric({
  exampleId,
  sessionKey,
  dimensionsLayout,
  collection,
  onCancel,
  onCancelled,
  onCreated,
  openedIn,
  renderHeader,
}: {
  exampleId?: string;
  sessionKey: string;
  /** Where the dimensions are mapped, in the variants that do it here. */
  dimensionsLayout?: DimensionsLayout;
  /** Where the metric is saved. */
  collection: { id: CollectionId | null; name: string };
  onCancel: () => void;
  /** Once Cancel has left the page. */
  onCancelled: () => void;
  onCreated: (cardId: CardId) => void;
  /** The Definition variant the created metric opens in, which keeps its formula. */
  openedIn: "v7" | "v9";
  renderHeader: RenderEditorHeader;
}) {
  const sources = useSourceItems();
  const [segments, setSegments] = useSessionState(
    SEGMENT_CATALOG,
    "catalog",
    SEGMENTS,
  );
  const example = PICKER_EXAMPLES.find(({ id }) => id === exampleId);
  const missingMeasures = example ? sources.missingFor(example) : [];
  const [createCard] = useCreateCardMutation();

  // After Save or Cancel the next new metric starts blank, once this page is
  // out of view. Leaving any other way keeps the draft.
  const finishedByRef = useRef<"save" | "cancel" | null>(null);
  useEffect(
    () => () => {
      if (finishedByRef.current === "cancel") {
        onCancelled();
      }
      if (finishedByRef.current) {
        DRAFTS.delete(`${sessionKey}:base`);
        DRAFTS.delete(`${sessionKey}:draft`);
        NAME_TOUCHED.delete(sessionKey);
        NEW_METRIC_MAPPINGS.delete(sessionKey);
        MATCH_STATES.delete(sessionKey);
        REVISIONS.delete(sessionKey);
      }
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps -- only once the page is left
    [sessionKey],
  );
  const handleCancel = () => {
    finishedByRef.current = "cancel";
    onCancel();
  };

  const handleCreate = async (draft: MetricDraft, description: string) => {
    const saved = withoutDrafts(draft);
    const firstTerm = flattenDraft(saved, sources.resolver).find(
      (token) => token.kind === "term",
    );
    const query = firstTerm && sources.queryOf(firstTerm.measureId);
    if (!query) {
      throw new Error("The formula has no measure to query");
    }
    const card = await createCard({
      name: saved.name,
      description: description.trim() || null,
      type: "metric",
      dataset_query: query,
      display: "scalar",
      visualization_settings: {},
      collection_id: collection.id,
    }).unwrap();

    const savedKey = definitionSessionKey(openedIn, card.id);
    DRAFTS.set(`${savedKey}:base`, saved);
    DRAFTS.set(`${savedKey}:draft`, saved);
    chooseNoExample(openedIn, card.id);
    chooseNoExample("v5-dimensions", card.id);
    const mapping = NEW_METRIC_MAPPINGS.get(sessionKey);
    if (mapping) {
      saveMapping(card.id, mapping);
    }
    finishedByRef.current = "save";
    onCreated(card.id);
  };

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
      dimensionsOnly={false}
      cardId={undefined}
      collection={collection.name}
      isNew
      initial={
        example
          ? toSegments(
              exampleDraft(example, sources.idOf),
              segments,
              (id) => MEASURE_TABLES[sources.nameOf(id)],
            )
          : EMPTY_DRAFT
      }
      items={sources.items}
      nameOf={sources.nameOf}
      resolver={sources.resolver}
      onSave={() => undefined}
      onCancelNew={handleCancel}
      onStay={() => {
        finishedByRef.current = null;
      }}
      segments={segments}
      onCreateSegment={(segment) =>
        setSegments(upsertSegment(segments, segment))
      }
      sessionKey={sessionKey}
      dimensionsLayout={dimensionsLayout}
      onCreate={dimensionsLayout ? handleCreate : undefined}
      fixedTab="Definition"
      renderHeader={renderHeader}
    />
  );
}

/** Given the header's buttons and, for a new metric, its name field and tabs. */
type RenderEditorHeader = (
  actions: ReactNode,
  nameInput?: ReactNode,
  tabs?: ReactNode,
) => ReactNode;

/** A little longer than the column's 200ms transition. */
const RESIZE_FALLBACK_MS = 400;

/** Lower than elsewhere, so the dimensions under it are seen without scrolling. */
const CHART_HEIGHT_OVER_DIMENSIONS = 520;

/** Changes when the mapping has to: another term, name or set of columns. */
const termsKeyOf = (terms: Term[]) =>
  JSON.stringify(
    terms.map(({ id, name, dimensions }) => [
      id,
      name,
      dimensions.map((dimension) => dimension.id),
    ]),
  );

/**
 * The dimensions mapped for the draft's formula: a new metric's, which follow the
 * formula, or the ones a saved metric was created with, for its chart.
 */
function useDimensionMapping({
  sessionKey,
  cardId,
  draft,
  nameOf,
  resolver,
  dimensionsLayout,
  isMappingStep,
}: {
  sessionKey: string;
  cardId: CardType["id"] | undefined;
  draft: MetricDraft;
  nameOf: (id: string) => string;
  resolver: Resolver;
  dimensionsLayout: DimensionsLayout | undefined;
  isMappingStep: boolean;
}) {
  const [mapping, setMapping] = useSessionState(
    NEW_METRIC_MAPPINGS,
    sessionKey,
    undefined,
  );
  const savedMapping = useSavedMapping(String(cardId ?? ""));
  const runnable = withoutDrafts(draft);
  const columns = useTermColumns(
    dimensionsLayout || savedMapping
      ? sourceTermsOf(runnable, resolver.inner)
      : [],
  );
  const hasColumns = !columns.isLoading && columns.failedIds.length === 0;

  // The mapping follows the formula once its columns are loaded, but waits while
  // a part of it is being typed, so the author's work isn't dropped with every edit.
  const isMappingShown =
    isMappingStep ||
    dimensionsLayout === "below" ||
    dimensionsLayout === "tabs" ||
    dimensionsLayout === "switch";
  const liveMapping =
    draft.formula.length > 0 && mapping?.terms.length ? mapping : undefined;
  const isFormulaSettled =
    runnable.formula.length === draft.formula.length &&
    isComplete(draft.formula) &&
    findProblem(draft.formula, nameOf) == null;
  const termSource = {
    nameOf,
    dimensionsOf: columns.dimensionsOf,
    inner: resolver.inner,
    dateOf: (id: string) => resolver.leaf(id)?.date,
  };
  const terms =
    isMappingShown && isFormulaSettled && hasColumns
      ? termsOfFormula(runnable, termSource)
      : undefined;
  const isMappingStale =
    terms !== undefined &&
    termsKeyOf(terms) !== termsKeyOf(mapping?.terms ?? []);
  useEffect(() => {
    if (terms && isMappingStale) {
      setMapping(remapDimensions(mapping, terms));
    }
  });

  /**
   * For the chart's Break out: V9's, or a saved metric's. V8 lists the viewer's
   * own matches, and the dimensions of a metric made earlier aren't known.
   */
  const newMetricMapping =
    dimensionsLayout === "switch" ? liveMapping : undefined;
  const chartMapping = dimensionsLayout ? newMetricMapping : savedMapping;
  // A saved metric's mapping doesn't follow its formula: with another term in it,
  // the chart lists the dimensions it finds by itself.
  const isEveryTermMapped = runnable.formula.every(
    (token) =>
      token.kind !== "term" ||
      chartMapping?.terms.some(({ id }) => id === token.measureId),
  );
  const ownDimensions =
    chartMapping &&
    hasColumns &&
    isFormulaSettled &&
    isEveryTermMapped &&
    !isMappingStale
      ? chartMapping.dimensions.map(({ id, name, members }) => ({
          id,
          name: name.trim() || "Unnamed dimension",
          columnIds: chartColumnsOf(runnable, members, termSource),
        }))
      : undefined;
  const columnsState = {
    // Until the mapping has the loaded columns, it's still the previous one.
    isLoading: columns.isLoading || isMappingStale,
    failedNames: columns.failedIds.map(nameOf),
    onRetry: columns.retry,
  };

  const getSavingProblem = () => {
    if (!isMappingShown) {
      return undefined;
    }
    if (columnsState.isLoading) {
      return "Loading the dimensions";
    }
    if (columns.failedIds.length > 0) {
      return "The dimensions couldn't be loaded";
    }
    return mapping && mappingProblem(mapping);
  };

  return {
    liveMapping,
    setMapping,
    columnsState,
    ownDimensions,
    savingProblem: getSavingProblem(),
  };
}

function draftProblemOf(
  draft: MetricDraft,
  nameOf: (id: string) => string,
  hasFilterProblem: boolean,
): string | undefined {
  if (draft.name.trim() === "") {
    return "Give the metric a name";
  }
  if (
    !isComplete(draft.formula) ||
    findProblem(draft.formula, nameOf) != null
  ) {
    return "Finish the definition";
  }
  return hasFilterProblem ? "Fix the filters" : undefined;
}

function MetricEditorPage({
  sessionKey,
  dimensionsLayout,
  onCreate,
  fixedTab,
  renderHeader,
  sidebar,
  footer,
  cardId,
  collection,
  isNew,
  initial,
  items,
  nameOf,
  resolver,
  onSave,
  onCancelNew,
  onStay,
  segments,
  onCreateSegment,
  dimensionsOnly,
}: {
  /** Keeps the edits for the session; without it they live as long as the page. */
  sessionKey?: string;
  /** Given for a new metric whose dimensions are mapped before Save. */
  dimensionsLayout?: DimensionsLayout;
  /** Creates the new metric and leaves the page. */
  onCreate?: (draft: MetricDraft, description: string) => Promise<void>;
  /** The one tab shown, when the app's own tabs switch between them. */
  fixedTab?: string;
  /** Replaces the prototype's own header. */
  renderHeader?: RenderEditorHeader;
  sidebar?: (sourceTables: string[], definition: ReactNode) => ReactNode;
  footer?: ReactNode;
  dimensionsOnly: boolean;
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
  /** The author was asked about leaving, and stayed. */
  onStay?: () => void;
}) {
  const [localKey] = useState(newKey);
  const key = sessionKey ?? localKey;
  const isV7 = useIsV7();
  /** V7: the one side panel: an opened measure or metric, or V8's New measure / segment. */
  const sidePanel = useSidePanel();
  const { panel } = sidePanel;
  /** V8: any side panel hides About's panel beside the Definition. */
  const shownSidebar = panel == null ? sidebar : undefined;
  /** V8 no sidebar: the sidebar's cards go under the chart, the page has no padding of its own. */
  const isNoSidebar = useIsV8NoSidebar();
  /** V8 sections: the sidebar's cards (the Definition section) go above the chart. */
  const isSections = useIsV8Sections();
  /** V9: the definition and the chart are two cards, as tall as the screen. */
  const isV9 = useIsV9();
  const { sidebarBeside, sidebarBelow, footerInside, footerBelow } =
    placementOf(shownSidebar, footer, isNoSidebar, isSections);
  const [base, setBase] = useSessionState(DRAFTS, `${key}:base`, initial);
  const [draft, setDraft] = useSessionState(DRAFTS, `${key}:draft`, initial);
  // Remounts the name field and the bar on Cancel, so they show `base` again.
  const [revision, setRevision] = useSessionState(REVISIONS, key, 0);
  const [selectedTab, setTab] = useState(
    dimensionsOnly ? "Dimensions" : "Definition",
  );
  const [step, setStep] = useState<NewMetricStep>("Definition");
  const hasNextButton = isSteppedLayout(dimensionsLayout);
  const hasSteps =
    hasNextButton ||
    dimensionsLayout === "tabs" ||
    dimensionsLayout === "switch";
  const isMappingStep = hasSteps && step === "Dimensions";
  const tab = fixedTab ?? selectedTab;
  const [matchState, setMatchState] = useSessionState(
    MATCH_STATES,
    key,
    EMPTY_MATCH_STATE,
  );
  const tabs = isNew ? NEW_TABS : TABS;

  // A new metric's name follows its definition until the author types one.
  const [isNameTouched, setNameTouched] = useSessionState(
    NAME_TOUCHED,
    key,
    false,
  );
  const [isSaveModalOpen, setSaveModalOpen] = useState(false);
  const autoName = isNew
    ? autoNameOf(draft, nameOf, (id) =>
        id.startsWith(SEGMENT_PREFIX)
          ? (segments.find((segment) => segment.id === id)?.name ?? id)
          : id,
      )
    : "";
  const shownName = isNew && !isNameTouched ? autoName : draft.name;
  useEffect(() => {
    if (shownName !== draft.name) {
      setDraft({ ...draft, name: shownName });
    }
  }, [shownName, draft, setDraft]);

  const isDirty = isNew || signature(draft) !== signature(base);
  const filterProblem = findFilterProblem(
    expandSegments(withoutDrafts(draft), segments),
    resolver,
  );
  const problem = draftProblemOf(draft, nameOf, filterProblem != null);

  const handleCancel = () => {
    if (isNew) {
      onCancelNew();
      return;
    }
    setDraft(base);
    setRevision(revision + 1);
  };

  const handleSave = () => {
    if (isNew) {
      setSaveModalOpen(true);
      return;
    }
    setBase(draft);
    onSave(draft);
  };

  const isMappingBelow = dimensionsLayout === "below";
  const {
    liveMapping,
    setMapping,
    columnsState,
    ownDimensions,
    savingProblem,
  } = useDimensionMapping({
    sessionKey: key,
    cardId,
    draft,
    nameOf,
    resolver,
    dimensionsLayout,
    isMappingStep,
  });
  const stepActions = {
    step,
    problem: problem ?? savingProblem,
    onCancel: handleCancel,
    onChangeStep: setStep,
    onSave: handleSave,
  };
  const actions = hasNextButton ? (
    <NewMetricHeaderActions
      {...stepActions}
      layout={dimensionsLayout}
      canOpenDimensions={problem == null}
    />
  ) : (
    <PaneHeaderActions
      isDirty={isDirty}
      isValid={problem == null && savingProblem == null}
      errorMessage={problem ?? savingProblem}
      onSave={handleSave}
      onCancel={handleCancel}
    />
  );

  const nameInput = (
    <PaneHeaderInput
      key={`${revision}:${isNameTouched ? "" : shownName}`}
      initialValue={shownName}
      placeholder="New metric"
      onContentChange={(name) => {
        setNameTouched(name.trim() !== "");
        setDraft({ ...draft, name });
      }}
    />
  );

  const sidebarCards =
    sidebarBelow && tab === "Definition" ? (
      <Stack gap="lg">
        {sidebarBelow(
          sourceTablesOf(draft, resolver, nameOf),
          <FormulaDefinition
            key="definition"
            draft={draft}
            nameOf={nameOf}
            segments={segments}
          />,
        )}
      </Stack>
    ) : null;

  const heights = chartHeightsOf(isSections, isMappingBelow, isV9);
  const stepSwitch = dimensionsLayout === "switch" && (
    <NewMetricSwitch step={step} onChange={setStep} />
  );
  const explorer = (
    <OwnDimensionsContext.Provider value={ownDimensions}>
      <EmbeddedExplorer
        key={revision}
        draft={draft}
        items={items}
        nameOf={nameOf}
        resolver={resolver}
        filterProblem={filterProblem}
        segments={segments}
        onCreateSegment={onCreateSegment}
        onChange={setDraft}
        autoFocus={isNew}
        cardId={cardId}
      />
    </OwnDimensionsContext.Provider>
  );

  const page = (
    <PageContainer
      {...(renderHeader ? {} : { pt: "md", h: "auto" })}
      {...pagePropsOf(isNoSidebar)}
    >
      {renderHeader ? (
        renderHeader(
          actions,
          isNew ? nameInput : undefined,
          dimensionsLayout === "tabs" && (
            <NewMetricTabs step={step} onChange={setStep} />
          ),
        )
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
            isNew ? nameInput : <PanelHeaderTitle>{base.name}</PanelHeaderTitle>
          }
          tabs={
            <PillTabNavigation
              tabs={tabs.map((label) => ({
                label,
                onClick: () =>
                  (!dimensionsOnly || label === "Dimensions") && setTab(label),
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
      {tab === "Metric tree" && (
        <InvestigationCanvas
          isIteration3
          tree={metricTreeOf(draft, {
            nameOf,
            resolver,
            segmentName: (id) =>
              segments.find((segment) => segment.id === id)?.name ?? id,
          })}
        />
      )}
      {tab === "YAML" && (
        <MetricYamlTab
          draft={draft}
          nameOf={nameOf}
          segments={segments}
          dimensions={metricDimensions(draft, resolver)}
          state={matchState}
        />
      )}
      {tab === "Dimensions" ? (
        <ComponentDimensionsTab
          pills={pillsOf(draft, resolver)}
          dimensions={metricDimensions(draft, resolver)}
          state={matchState}
          onChangeState={setMatchState}
          withAddButton={dimensionsOnly || fixedTab != null}
        />
      ) : (
        isRealTab(tab) &&
        !isNew && <MetricTabContent tab={tab} cardId={cardId} />
      )}
      {isMappingStep && (
        <NewMetricDimensions
          header={stepSwitch}
          isTitled={isTitledLayout(dimensionsLayout)}
          columns={columnsState}
          mapping={liveMapping}
          onChange={setMapping}
        />
      )}
      {isSections ? sidebarCards : null}
      {(fixedTab == null || fixedTab === "Definition") && (
        <Flex
          gap="lg"
          {...rowPropsOf(isV9)}
          display={tab === "Definition" && !isMappingStep ? undefined : "none"}
        >
          <DefinitionCard
            header={stepSwitch}
            footer={footerInside}
            heights={heights}
          >
            {explorer}
          </DefinitionCard>
          <BesideChartColumn
            height={heights.card}
            sidePanel={sidePanel}
            draft={draft}
            onChange={setDraft}
            segments={segments}
            onCreateSegment={onCreateSegment}
            about={
              sidebarBeside &&
              sidebarBeside(
                sourceTablesOf(draft, resolver, nameOf),
                <FormulaDefinition
                  key="definition"
                  draft={draft}
                  nameOf={nameOf}
                  segments={segments}
                />,
              )
            }
          />
        </Flex>
      )}
      {isSections ? null : sidebarCards}
      {tab === "Definition" && footerBelow && (
        // As wide as the chart above: the sidebar's column stays empty.
        <Flex gap="lg">
          <Box flex={1} miw={0}>
            {footerBelow}
          </Box>
          {shownSidebar && <Box flex="0 0 360px" />}
        </Flex>
      )}
      {isMappingBelow && (
        <NewMetricDimensionsBelow
          columns={columnsState}
          mapping={liveMapping}
          onChange={setMapping}
        />
      )}
      {dimensionsLayout === "bottom-bar" && (
        <NewMetricBottomBar {...stepActions} />
      )}
      {isSaveModalOpen && (
        <SaveMetricModal
          name={draft.name}
          collection={collection}
          onClose={() => setSaveModalOpen(false)}
          onSave={async (name, description) => {
            const saved = { ...draft, name };
            if (onCreate) {
              await onCreate(saved, description);
              return;
            }
            setNameTouched(true);
            setDraft(saved);
            setBase(saved);
            setRevision(revision + 1);
            setSaveModalOpen(false);
            onSave(saved);
          }}
        />
      )}
    </PageContainer>
  );

  if (!isV7) {
    return page;
  }
  return (
    <SidePanelLayout
      page={page}
      onStay={onStay}
      sidePanel={sidePanel}
      draft={draft}
      onChange={setDraft}
      segments={segments}
      onCreateSegment={onCreateSegment}
    />
  );
}

type SidePanelContentProps = {
  sidePanel: ReturnType<typeof useSidePanel>;
  draft: MetricDraft;
  onChange: (draft: MetricDraft) => void;
  segments: Segment[];
  onCreateSegment: (segment: Segment) => void;
};

/**
 * Right of the chart: About's panel, or in V8 beside chart, the open side
 * panel in its place and wider.
 */
function BesideChartColumn({
  height,
  about,
  ...props
}: SidePanelContentProps & {
  height: number | string;
  /** About's panel, when it's shown. */
  about: ReactNode;
}) {
  const isPanelBesideChart = useIsPanelBesideChart();
  const isV9 = useIsV9();
  const isWide = isPanelBesideChart && props.sidePanel.panel != null;
  // Whether the column has finished widening (true) or narrowing (false).
  const [settledIsWide, setSettledIsWide] = useState(isWide);
  const isResizing = !useReducedMotion() && isWide !== settledIsWide;
  useEffect(() => {
    if (!isResizing) {
      return;
    }
    // In case the transition never ends, like in a hidden tab.
    const timeout = setTimeout(
      () => setSettledIsWide(isWide),
      RESIZE_FALLBACK_MS,
    );
    return () => clearTimeout(timeout);
  }, [isResizing, isWide]);
  // V9 has no About: its column stays, closed, so that it can slide open.
  if (!isWide && !about && !isV9) {
    return null;
  }
  return (
    // One column for both, so its width can animate between them.
    <Box
      className={cx(CreateS.besideChartColumn, {
        [CreateS.wide]: isWide,
        [CreateS.sliding]: isV9,
      })}
      onTransitionEnd={(event) => {
        if (
          event.target === event.currentTarget &&
          event.propertyName === "flex-basis"
        ) {
          setSettledIsWide(isWide);
        }
      }}
    >
      {isWide ? (
        <Stack key="panel" className={CreateS.fadeIn} h={height} gap="md">
          {isV9 && (
            // As tall as the Definition title, so the panel lines up with its card.
            <Text fw={700} fz="lg" aria-hidden>
              &nbsp;
            </Text>
          )}
          <Box flex={1} mih={0}>
            <PanelResizingContext.Provider value={isResizing}>
              <SidePanelContent {...props} />
            </PanelResizingContext.Provider>
          </Box>
        </Stack>
      ) : about ? (
        <Stack
          key="about"
          className={CreateS.fadeIn}
          mah={680}
          style={{ overflow: "auto" }}
        >
          {about}
        </Stack>
      ) : null}
    </Box>
  );
}

/** The open side panel: a measure's or metric's details, or V8's New measure / segment. */
function SidePanelContent({
  sidePanel,
  draft,
  onChange: setDraft,
  segments,
  onCreateSegment,
}: SidePanelContentProps) {
  const { panel } = sidePanel;
  const openedId = panel?.kind === "entity" ? panel.id : null;
  const [openedType, openedRawId] = openedId?.split(":") ?? [];
  const closePanel = () => sidePanel.show(null);
  const segmentTerm =
    panel?.kind === "segment"
      ? draft.formula.find(
          (token) => token.kind === "term" && token.key === panel.termKey,
        )
      : undefined;
  return (
    <>
      {panel?.kind === "measure" && (
        <NewMeasureSidebar
          key={sidePanel.key}
          table={panel.table}
          initialName={panel.name}
          onDirtyChange={sidePanel.setDirty}
          onClose={sidePanel.requestClose}
          onCreated={(measureId) => {
            panel.insert(measureId);
            closePanel();
          }}
        />
      )}
      {panel?.kind === "segment" && segmentTerm?.kind === "term" && (
        <NewSegmentSidebar
          key={sidePanel.key}
          initialName={panel.name}
          table={panel.table}
          tableId={panel.tableId}
          onDirtyChange={sidePanel.setDirty}
          onClose={sidePanel.requestClose}
          onSave={(segment) => {
            onCreateSegment(segment);
            setDraft({
              ...draft,
              formula: draft.formula.map((token) =>
                token.key === segmentTerm.key && token.kind === "term"
                  ? { ...token, filters: [...token.filters, segment.id] }
                  : token,
              ),
            });
            closePanel();
          }}
        />
      )}
      {openedType === "measure" && (
        <MeasureSidebar
          key={openedId}
          measureId={Number(openedRawId)}
          onClose={closePanel}
        />
      )}
      {openedType === "metric" && (
        <MetricSidebar
          key={openedId}
          cardId={Number(openedRawId)}
          segments={segments}
          onCreateSegment={onCreateSegment}
          onClose={closePanel}
        />
      )}
    </>
  );
}

/** V7: the page, and its one side panel on the right, unless it's beside the chart. */
function SidePanelLayout({
  page,
  onStay,
  ...props
}: SidePanelContentProps & {
  page: ReactNode;
  /** The author was asked about leaving, and stayed. */
  onStay?: () => void;
}) {
  const { sidePanel } = props;
  const isLeavingRef = useRef(false);
  const { pathname } = useLocation();
  const isPanelBesideChart = useIsPanelBesideChart();
  return (
    <OpenEntityContext.Provider value={sidePanel.openEntity}>
      <CreatePanelContext.Provider value={sidePanel.request}>
        <Flex h="100%" w="100%" miw={0}>
          <Box flex={1} miw={0} h="100%" style={{ overflow: "auto" }}>
            {page}
          </Box>
          {!isPanelBesideChart && <SidePanelContent {...props} />}
        </Flex>
        {sidePanel.isDiscardAsked && (
          <DiscardPanelModal
            onCancel={sidePanel.keepEditing}
            onConfirm={sidePanel.discard}
          />
        )}
        <LeaveRouteConfirmModal
          isEnabled={sidePanel.isDirty}
          // The chart keeps its state in the URL's hash.
          isLocationAllowed={(next) => next?.pathname === pathname}
          onConfirm={() => {
            isLeavingRef.current = true;
          }}
          onOpenChange={(isOpen) => {
            if (!isOpen && !isLeavingRef.current) {
              onStay?.();
            }
          }}
        />
      </CreatePanelContext.Provider>
    </OpenEntityContext.Provider>
  );
}

/** V7: a metric's Definition, as on its own page, in the side panel. */
function MetricSidebar({
  cardId,
  segments,
  onCreateSegment,
  onClose,
}: {
  cardId: CardType["id"];
  segments: Segment[];
  onCreateSegment: (segment: Segment) => void;
  onClose: () => void;
}) {
  const { data: card } = useGetCardQuery({ id: cardId });
  const sources = useSourceItems();
  if (!card || sources.isLoading) {
    return (
      <EntitySidebar icon="metric" name="" href="#" onClose={onClose}>
        <Loader m="xl" />
      </EntitySidebar>
    );
  }
  return (
    <MetricSidebarBody
      card={card}
      sources={sources}
      segments={segments}
      onCreateSegment={onCreateSegment}
      onClose={onClose}
    />
  );
}

function MetricSidebarBody({
  card,
  sources,
  segments,
  onCreateSegment,
  onClose,
}: {
  card: CardType;
  sources: ReturnType<typeof useSourceItems>;
  segments: Segment[];
  onCreateSegment: (segment: Segment) => void;
  onClose: () => void;
}) {
  const isBesideChart = useIsPanelBesideChart();
  const metricFilters = useMetricFilters(card);
  const example = exampleOfCard(card.name);
  const base = baseMetricOf(card.name);
  const initial = base
    ? baseMetricDraft(card)
    : example
      ? toSegments(
          exampleDraft(example, sources.idOf),
          segments,
          (id) => MEASURE_TABLES[sources.nameOf(id)],
        )
      : initialDraftFor(card, sources.measures, (name) =>
          filterLabels(metricFilters, COLUMNS, MEASURE_TABLES[name]),
        );
  const draft = initial;
  const filterProblem = findFilterProblem(
    expandSegments(withoutDrafts(draft), segments),
    sources.resolver,
  );
  return (
    <EntitySidebar
      icon="metric"
      name={card.name}
      href={`/data-studio/library/metrics/${card.id}/query`}
      onClose={onClose}
    >
      <Stack gap="xl" p="lg">
        <SidebarSection label="Definition">
          {base ? (
            <ReadOnlyFormula
              formula={[
                {
                  key: "base",
                  kind: "term",
                  measureId: "base",
                  filters: base.notEmpty ? ["notEmpty"] : [],
                },
              ]}
              measureName={() => baseMeasureOf(base)}
              segmentName={() => `${base.notEmpty} is not empty`}
            />
          ) : (
            <ReadOnlyFormula
              formula={draft.formula}
              measureName={sources.nameOf}
              segmentName={segmentNameIn(segments)}
            />
          )}
        </SidebarSection>
        <SidebarSection label="Preview">
          <DetachedViewerContext.Provider value>
            <ReadOnlyContext.Provider value>
              <Box
                h={
                  isBesideChart
                    ? PREVIEW_HEIGHT_BESIDE_CHART
                    : DEFINITION_CHART_HEIGHT
                }
              >
                <EmbeddedExplorer
                  draft={draft}
                  items={sources.items}
                  nameOf={sources.nameOf}
                  resolver={sources.resolver}
                  filterProblem={filterProblem}
                  segments={segments}
                  onCreateSegment={onCreateSegment}
                  onChange={() => undefined}
                />
              </Box>
            </ReadOnlyContext.Provider>
          </DetachedViewerContext.Provider>
        </SidebarSection>
      </Stack>
    </EntitySidebar>
  );
}

/** "Count of Accounts": the aggregation of a plain metric card. */
const baseMeasureOf = ({ table, distinct }: BaseMetricSpec) =>
  distinct ? `Distinct ${distinct} of ${table}` : `Count of ${table}`;

/** "Revenue (Gizmos) ÷ Orders, Large orders": the definition read out as a name. */
function autoNameOf(
  draft: MetricDraft,
  nameOf: (id: string) => string,
  filterName: (filter: string) => string,
) {
  const withFilters = (name: string, filters: string[]) =>
    filters.length > 0
      ? `${name} (${filters.map(filterName).join(", ")})`
      : name;
  const formula = draft.formula
    .map((token) =>
      token.kind === "term"
        ? withFilters(nameOf(token.measureId), token.filters)
        : token.kind === "op"
          ? token.op
          : token.side,
    )
    .join(" ")
    .replace(/\( /g, "(")
    .replace(/ \)/g, ")");
  const where = draft.where.map(({ filter }) => filterName(filter));
  return [formula, ...where].filter(Boolean).join(", ");
}

/** The app's "Save your metric" modal. */
function SaveMetricModal({
  name: initialName,
  collection,
  onClose,
  onSave,
}: {
  name: string;
  collection: string;
  onClose: () => void;
  onSave: (name: string, description: string) => Promise<void>;
}) {
  const [name, setName] = useState(initialName);
  const [description, setDescription] = useState("");
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const handleSave = async () => {
    setIsSaving(true);
    setError(null);
    try {
      await onSave(name.trim(), description);
    } catch (error) {
      setError(getErrorMessage(error));
      setIsSaving(false);
    }
  };
  return (
    <Modal density="relaxed" title="Save your metric" opened onClose={onClose}>
      <Stack gap="xl">
        <TextInput
          label="Name"
          placeholder="What is the name of your metric?"
          value={name}
          onChange={(event) => setName(event.currentTarget.value)}
          data-autofocus
        />
        <Textarea
          label="Description"
          placeholder="This is optional, but helpful"
          minRows={4}
          maxRows={10}
          autosize
          value={description}
          onChange={(event) => setDescription(event.currentTarget.value)}
        />
        <Select
          label="Where do you want to save this?"
          data={[collection]}
          value={collection}
          leftSection={<Icon name="folder" />}
        />
        {error && <Text c="feedback-negative">{error}</Text>}
      </Stack>
      <Modal.Footer>
        <Button variant="subtle" onClick={onClose}>
          Back
        </Button>
        <Button
          variant="filled"
          disabled={name.trim() === ""}
          loading={isSaving}
          onClick={handleSave}
        >
          Save
        </Button>
      </Modal.Footer>
    </Modal>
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
  autoFocus = false,
  cardId,
}: {
  autoFocus?: boolean;
  /** The saved metric, for V9's description. */
  cardId?: CardId;
  segments: Segment[];
  onCreateSegment: (segment: Segment) => void;
  draft: MetricDraft;
  items: BarItem[];
  nameOf: (id: string) => string;
  resolver: Resolver;
  filterProblem: FormulaProblem | null;
  onChange: (draft: MetricDraft) => void;
}) {
  const isV7 = useIsV7();
  const isReadOnly = useIsReadOnly();
  /** V7 non-admin Overview: the number, no bar. V8 non-admin keeps the bar. */
  const v8CardId = useV8NonAdminCardId();
  const isNoSidebar = useIsV8NoSidebar();
  const isHeadlineOnly = isV7 && isReadOnly && v8CardId == null;
  const requestPanel = useContext(CreatePanelContext);
  const measureCreateStyle = useMeasureCreateStyle();
  const openCreatePanel =
    isV7 && measureCreateStyle === "sidebar" ? requestPanel : null;
  // In the side panel, the section around it has the padding.
  const isDetached = useContext(DetachedViewerContext);
  /** V9: a card for the definition and one for the chart, but not in the side panel. */
  const isSplit = useIsV9() && !isDetached;
  const viewerState = useViewerState();
  const {
    initialLoadComplete,
    definitions,
    addMetric,
    removeMetric,
    setFormulaEntities,
  } = viewerState;
  const [newMeasure, setNewMeasure] = useState<{
    table: string;
    name: string;
    insert: (measureId: string) => void;
  } | null>(null);
  /** The pill a New segment is being made for, and its suggested name. */
  const [newSegment, setNewSegment] = useState<{
    termKey: string;
    table: string;
    name: string;
  } | null>(null);

  // Math over measures only: metrics that are math themselves are replaced
  // by their parts, and each measure carries every filter that applies to it.
  // What's still being typed in the bar doesn't run yet.
  const runnable = withoutDrafts(draft);
  const flat = flattenDraft(expandSegments(runnable, segments), resolver);
  const sourceIds = [
    ...new Set(
      flat.flatMap((token) => (token.kind === "term" ? [token.measureId] : [])),
    ),
  ];
  const loadedCount = sourceIds.filter(
    (id) => definitions[toSourceId(id)]?.definition != null,
  ).length;
  const isValid =
    isComplete(runnable.formula) &&
    findProblem(runnable.formula, nameOf) == null &&
    filterProblem == null;
  const draftKey = JSON.stringify(flat.map(({ key: _, ...token }) => token));
  const hasFilters = flat.some(
    (token) => token.kind === "term" && token.filters.length > 0,
  );
  const isLoaded = loadedCount === sourceIds.length;

  const namePills = ({ unshared }: MetricDimensions) =>
    unshared.map(({ dimension, pills }) => ({ label: dimension.label, pills }));
  const filtersForTerm = (id: string, query: string, exclude: string[]) => {
    const inner = resolver.inner(id);
    return suggestFilters(
      pillOf(id, resolver)?.dimensions ?? [],
      query,
      exclude,
      inner
        ? {
            hint: "Only the dimensions its measures share. To filter one of them, add it to the formula on its own.",
            unshared: namePills(metricDimensions(inner, resolver)),
          }
        : { first: MEASURE_COLUMNS[nameOf(id)], alias: nameOf(id) },
    );
  };

  /** Segments of the pill's table; for a metric over tables, the ones its dimensions fit. */
  const tableOfTerm = (id: string): string | undefined =>
    resolver.leaf(id)?.table?.name ??
    MEASURE_TABLES[nameOf(id)] ??
    EXTENDED_TABLES[nameOf(id)];
  const availableSegments = (id: string) => {
    const table = tableOfTerm(id);
    if (table) {
      return segments.filter((segment) => segment.table === table);
    }
    const labels = (pillOf(id, resolver)?.dimensions ?? []).map(
      (dimension) => dimension.label,
    );
    return segments.filter((segment) =>
      segment.conditions.every((condition) => {
        const label = dimensionLabelOf(condition);
        return label != null && labels.includes(label);
      }),
    );
  };
  /**
   * A pill's segments, by table, with New segment at the end of each
   * table's section.
   */
  const segmentsForTerm = (id: string, query: string, exclude: string[]) => {
    const available = availableSegments(id);
    const ownTable = tableOfTerm(id);
    const segmentTables = [
      ...new Set(available.map((segment) => segment.table)),
    ];
    // Always offer New segment, even when the pill has none to pick.
    const fallbackTables =
      segmentTables.length > 0 ? segmentTables : [nameOf(id)];
    const tables = ownTable ? [ownTable] : fallbackTables;
    const segmentOptions = tables.flatMap((table) =>
      segmentItems(
        available.filter((segment) => segment.table === table),
        query,
        exclude,
      ).map((item) => ({
        ...item,
        id: item.id.startsWith(NEW_SEGMENT_PREFIX)
          ? `${NEW_SEGMENT_PREFIX}${table}${NEW_SEGMENT_SEP}${item.id.slice(NEW_SEGMENT_PREFIX.length)}`
          : item.id,
        section: undefined,
        sectionIcon: undefined,
        isAction: item.id.startsWith(NEW_SEGMENT_PREFIX),
      })),
    );
    return segmentOptions;
  };
  const segmentName = (id: string) =>
    segments.find((segment) => segment.id === id)?.name ?? id;
  const newSegmentTerm = draft.formula.find(
    (token) => token.kind === "term" && token.key === newSegment?.termKey,
  );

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

  useTermDates(viewerState, flat);

  const definitionEditor = (
    <DefinitionEditor
      draft={draft}
      onChange={onChange}
      measureItems={items}
      measureName={nameOf}
      segmentsForTerm={segmentsForTerm}
      segmentName={segmentName}
      onNewSegment={(termKey, payload) => {
        const [table, name = ""] = payload.split(NEW_SEGMENT_SEP);
        if (openCreatePanel) {
          // Until it's edited, the draft gets new keys with every render, and the panel would lose its pill.
          onChange(draft);
          const term = draft.formula.find(({ key }) => key === termKey);
          const tableId =
            term?.kind === "term"
              ? resolver.leaf(term.measureId)?.table?.id
              : undefined;
          openCreatePanel({ kind: "segment", termKey, table, tableId, name });
          return;
        }
        setNewSegment({ termKey, table, name });
      }}
      onNewMeasure={(table, name, insert) =>
        openCreatePanel
          ? openCreatePanel({ kind: "measure", table, name, insert })
          : setNewMeasure({ table, name, insert })
      }
      extraProblem={filterProblem}
      autoFocus={autoFocus}
      inlineSegments={{
        conditionsForTerm: filtersForTerm,
        tableOf: (measureId) => tableOfTerm(measureId) ?? nameOf(measureId),
        create: (measureId, condition, name) => {
          const segment: Segment = {
            id: `${INLINE_SEGMENT_PREFIX}${newKey()}`,
            name,
            table: tableOfTerm(measureId) ?? nameOf(measureId),
            conditions: [condition],
          };
          onCreateSegment(segment);
          return segment.id;
        },
      }}
    />
  );

  if (!initialLoadComplete) {
    return (
      <Center h="100%">
        <Loader />
      </Center>
    );
  }

  const modals = (
    <>
      {newSegment && newSegmentTerm?.kind === "term" && (
        <NewSegmentModal
          initialName={newSegment.name}
          table={newSegment.table}
          getItems={(query, exclude) =>
            filtersForTerm(newSegmentTerm.measureId, query, exclude)
          }
          onClose={() => setNewSegment(null)}
          onSave={(segment) => {
            onCreateSegment(segment);
            onChange({
              ...draft,
              formula: draft.formula.map((token) =>
                token.key === newSegmentTerm.key && token.kind === "term"
                  ? { ...token, filters: [...token.filters, segment.id] }
                  : token,
              ),
            });
            setNewSegment(null);
          }}
        />
      )}
      {newMeasure && (
        <NewMeasureModal
          table={newMeasure.table}
          initialName={newMeasure.name}
          onClose={() => setNewMeasure(null)}
          onCreated={(measureId) => {
            newMeasure.insert(measureId);
            setNewMeasure(null);
          }}
        />
      )}
    </>
  );

  if (isSplit) {
    return (
      <MetricsViewerProvider value={viewerState}>
        <Stack gap="xl" h="100%">
          <Stack gap="md" flex="none">
            <Text fw={700} fz="lg">
              Definition
            </Text>
            <Card withBorder shadow="none" radius="sm" p="lg">
              <Box className={S.v8Bar}>{definitionEditor}</Box>
              {cardId != null && isReadOnly && (
                <DefinitionDescription cardId={cardId} />
              )}
            </Card>
          </Stack>
          {cardId != null && !isReadOnly && <DescriptionCard cardId={cardId} />}
          <Stack gap="md" flex={1} mih={MIN_PREVIEW_HEIGHT}>
            <Text fw={700} fz="lg">
              {isReadOnly ? <GlanceTitle /> : "Preview"}
            </Text>
            <Card withBorder shadow="none" radius="sm" p={0} flex={1} mih={0}>
              <Stack px="xl" h="100%" gap={0} className={PageS.root}>
                <ExplorerBody />
              </Stack>
            </Card>
          </Stack>
        </Stack>
        {modals}
      </MetricsViewerProvider>
    );
  }

  return (
    <MetricsViewerProvider value={viewerState}>
      <Stack
        px={isDetached ? 0 : "xxl"}
        h="100%"
        gap={0}
        className={PageS.root}
      >
        <Box pt={isDetached ? 0 : "xxl"} flex="0 0 auto">
          {/* V7 non-admin Overview: no expression bar, only the number. */}
          {!isHeadlineOnly && v8CardId == null && (
            <Box className={cx({ [S.v8Bar]: openCreatePanel != null })}>
              {definitionEditor}
            </Box>
          )}
          {v8CardId != null && (
            <Group gap="sm" wrap="nowrap" align="center">
              {isNoSidebar ? (
                <Box flex={1} miw={0}>
                  <HeadlineValue isInline />
                </Box>
              ) : (
                <Box flex={1} miw={0} className={S.compactBar}>
                  {definitionEditor}
                </Box>
              )}
              <Button
                component={ForwardRefLink}
                to={Urls.exploreMetric(v8CardId)}
                leftSection={<Icon name="click" />}
                h={40}
                radius={8}
              >
                Explore
              </Button>
            </Group>
          )}
          {(isHeadlineOnly || (v8CardId != null && !isNoSidebar)) && (
            <HeadlineValue />
          )}
        </Box>
        {modals}
        <ExplorerBody withPreviewTitle={isV7 && !isReadOnly} />
      </Stack>
    </MetricsViewerProvider>
  );
}

/** V9 non-admin: the metric's description, under its expression. */
function DefinitionDescription({ cardId }: { cardId: CardId }) {
  const { data: card } = useGetCardQuery({ id: cardId });
  return card?.description ? (
    <Text mt="md" maw={768}>
      {card.description}
    </Text>
  ) : null;
}

/** V9 non-admin: the chart's title, "By Timestamp", or "At a glance" without a breakout. */
function GlanceTitle() {
  const {
    activeDimensionBreakout: breakout,
    definitions,
    metricSlots,
  } = useMetricsViewerContext();
  const ownCategories = useOwnDimensionCategories();

  if (!breakout || breakout.type === "scalar") {
    return "At a glance";
  }

  const ownName = ownCategories?.find((category) =>
    hasSameDimensions(category, breakout),
  )?.name;
  // The breakout's own label is "Time" for any date: name the column, unless the measures' differ.
  const columnNames = new Set(
    metricSlots.flatMap(({ slotIndex, sourceId }) => {
      const definition = definitions[sourceId]?.definition;
      const columnId = breakout.dimensionMapping[slotIndex];
      const column =
        definition && columnId
          ? getDimensionDescriptors(definition).get(columnId)
          : undefined;
      return column?.displayName ? [column.displayName] : [];
    }),
  );
  const [columnName] = columnNames;
  const dimensionName =
    ownName ??
    (columnNames.size === 1
      ? columnName
      : getDimensionBreakoutLabel(breakout, definitions, metricSlots));

  return dimensionName ? `By ${dimensionName}` : "At a glance";
}

/** V9 admin: the description's own section. A text area in a card, with its border on hover. */
function DescriptionCard({ cardId }: { cardId: CardId }) {
  const { data: card } = useGetCardQuery({ id: cardId });
  const [updateCard] = useUpdateCardMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();
  if (!card) {
    return null;
  }
  return (
    <Stack gap="md" flex="none">
      <Text fw={700} fz="lg">
        Description
      </Text>
      <Card withBorder shadow="none" radius="sm" p="sm">
        <EditableText
          className={S.descriptionInput}
          maw={768}
          initialValue={card.description ?? ""}
          placeholder="Add a description"
          aria-label="Description"
          isDisabled={!card.can_write}
          isMarkdown
          isOptional
          isMultiline
          onChange={async (value) => {
            const { error } = await updateCard({
              id: card.id,
              description: value.trim() || null,
            });
            if (error) {
              sendErrorToast("Failed to update metric description");
            } else {
              sendSuccessToast("Metric description updated");
            }
          }}
        />
      </Card>
    </Stack>
  );
}

/** MetricsViewerPage's body without its search panel. */
function ExplorerBody({
  withoutSidebar = false,
  withPreviewTitle = false,
}: {
  withoutSidebar?: boolean;
  withPreviewTitle?: boolean;
}) {
  const { definitions, activeDimensionBreakout, isSidebarOpen, metricSlots } =
    useMetricsViewerContext();
  // The breakout is set in the dimensions panel: under the chart it's a label.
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
  const showDimensionPickerSidebar =
    !withoutSidebar && isSidebarOpen && activeDimensionBreakout;
  const showBreakoutLegend =
    !showDimensionPickerSidebar && activeDimensionBreakout?.type !== "scalar";

  return (
    <Flex flex="1 1 auto" mih={0} pt="md">
      <Flex
        direction="column"
        pt="lg"
        pb="xxl"
        flex={1}
        miw={0}
        className={cx(PageS.content, { [S.staticBreakout]: withoutSidebar })}
        style={withoutSidebar ? labelStyle : undefined}
      >
        {withPreviewTitle && hasDefinitions && (
          <Text fz="sm" lh={rem(16)} fw={400} c="text-secondary" mb="md">
            Preview
          </Text>
        )}
        {!hasDefinitions ? (
          <MetricsViewerEmptyState
            hideTitle
            description="Use the expression bar above to build your metric."
          />
        ) : activeDimensionBreakout ? (
          <MetricsViewerDimensionBreakoutContent />
        ) : hasLoadedDefinitions ? (
          <MetricsViewerNoDimensionBreakoutEmptyState />
        ) : null}
      </Flex>
      {showBreakoutLegend && <BreakoutLegend />}
      {showDimensionPickerSidebar && (
        <DimensionPickerSidebar
          activeDimensionBreakout={activeDimensionBreakout}
        />
      )}
    </Flex>
  );
}
