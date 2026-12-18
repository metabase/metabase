import "@xyflow/react/dist/style.css";
import {
  Background,
  Controls,
  type Edge,
  type EdgeProps,
  Handle,
  type Node,
  type NodeProps,
  Position,
  ReactFlow,
  ReactFlowProvider,
  getSmoothStepPath,
  useReactFlow,
} from "@xyflow/react";
import cx from "classnames";
import {
  Fragment,
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { t } from "ttag";
import _ from "underscore";

import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import {
  ActionIcon,
  Box,
  Breadcrumbs,
  Button,
  Card,
  type CardProps,
  FixedSizeIcon,
  Group,
  Icon,
  Loader,
  Menu,
  Select,
  Skeleton,
  Stack,
  Text,
  Tooltip,
  UnstyledButton,
  useColorScheme,
} from "metabase/ui";

import { LineChart } from "../Sparkline";
import T from "../tree/MetricTreeHiFi.module.css";

import { ExplorerModal } from "./ExplorerModal";
import S from "./Investigation.module.css";
import { TrendChart } from "./TrendChart";
import {
  type BreakoutTab,
  type InvestigationNode,
  type Mover,
  NODES,
  type Operator,
  PERIODS,
  ROOT_ID,
  SEGMENT_TAB_ID,
  SERIES_COLORS,
  breakoutSeriesOf,
  comparisonSeriesOf,
  deltaOf,
  formatPct,
  formatValue,
  isUniform,
  moversOf,
  restDeltaOf,
  seriesOf,
  sliceValuesOf,
} from "./data";

const TABS = ["About", "Overview", "Definition", "Dimensions", "Dependencies"];
const NODE_W = 300;
const NODE_H = 150;
const COL_GAP = 120;
const ROW_GAP = 32;

type Filter = { tabId: string; prefix: string; label: string };
type Slice = Pick<Filter, "tabId" | "label">;

type QueryStatus = "loading" | "loaded";

/** How long each breakdown pretends to take, so results arrive one by one. */
const BREAKDOWN_DELAY_MS: Record<string, number> = {
  region: 1800,
  plan: 3000,
  channel: 4400,
  [SEGMENT_TAB_ID]: 6000,
};
const DEFAULT_DELAY_MS = 3000;

const breakdownKey = (nodeId: string, tabId: string) =>
  `breakdown:${nodeId}:${tabId}`;
const focusKey = (nodeId: string, filter: Filter) =>
  `focus:${filter.tabId}:${filter.label}:${nodeId}`;
/** Differs per card, so focused cards come back one at a time. */
const focusDelayMs = (nodeId: string) => 1000 + ((nodeId.length * 740) % 3000);

/**
 * Stands in for the queries a breakdown or a focus would run: nothing has a
 * status until it is asked for, and each result is kept for the session.
 */
function useFakeQueries() {
  const [statuses, setStatuses] = useState<Record<string, QueryStatus>>({});
  const delays = useRef(new Map<string, number>());
  const timers = useRef(new Map<string, number>());

  // Any loading query without a timer gets one, so a remount or hot reload
  // that cleared the timers can't leave a query loading forever.
  useEffect(() => {
    Object.entries(statuses).forEach(([key, status]) => {
      if (status !== "loading" || timers.current.has(key)) {
        return;
      }
      timers.current.set(
        key,
        window.setTimeout(
          () => {
            timers.current.delete(key);
            setStatuses((prev) =>
              prev[key] === "loading" ? { ...prev, [key]: "loaded" } : prev,
            );
          },
          delays.current.get(key) ?? DEFAULT_DELAY_MS,
        ),
      );
    });
  }, [statuses]);

  useEffect(() => {
    const pending = timers.current;
    return () => {
      pending.forEach((timer) => window.clearTimeout(timer));
      pending.clear();
    };
  }, []);

  const run = useCallback((key: string, delayMs: number) => {
    delays.current.set(key, delayMs);
    setStatuses((prev) => (prev[key] ? prev : { ...prev, [key]: "loading" }));
  }, []);

  const cancel = useCallback((keys: string[]) => {
    keys.forEach((key) => {
      window.clearTimeout(timers.current.get(key));
      timers.current.delete(key);
    });
    setStatuses((prev) =>
      Object.fromEntries(
        Object.entries(prev).filter(
          ([key, status]) => status === "loaded" || !keys.includes(key),
        ),
      ),
    );
  }, []);

  return { statuses, run, cancel };
}

/** A node's numbers, in the focused slice if there is one. */
type View = {
  previous: number;
  current: number;
  delta: number;
  scale: number;
  /** The slice the numbers are for; null when they are the whole node's. */
  slice: string | null;
};

function viewOf(node: InvestigationNode, filter: Filter | null): View {
  const item = filter
    ? node.breakouts
        .find((tab) => tab.id === filter.tabId)
        ?.items.find((candidate) => candidate.label === filter.label)
    : undefined;
  if (!item) {
    return {
      previous: node.previous,
      current: node.current,
      delta: deltaOf(node),
      scale: 1,
      slice: null,
    };
  }
  return {
    ...sliceValuesOf(node, item),
    delta: item.delta,
    scale: node.isRatio ? 1 : item.share,
    slice: item.label,
  };
}

/** The view's monthly values: the node's, scaled to the slice and ending on its number. */
function seriesOfView(node: InvestigationNode, view: View): number[] {
  const values = seriesOf(node, view.scale);
  return [...values.slice(0, -1), view.current];
}

/** Marks numbers that are for the focused slice, not the whole node. */
function SliceTag({ label }: { label: string }) {
  return (
    <Text
      className={S.sliceTag}
      fz="xs"
      fw={700}
      lh={1.5}
      px="xs"
      bg="background_surface-primary"
      c="text-primary"
    >
      {label}
    </Text>
  );
}

/** A term's part in its parent's change. Arithmetic on the two cards' numbers, so it needs no query. */
function shareNoteOf(share: number): string {
  const rounded = Math.round(Math.abs(share) * 100);
  const percent = rounded === 0 ? "Under 1%" : `${rounded}%`;
  if (share < 0) {
    return `Offsets ${percent.toLowerCase()} of the change`;
  }
  // Only possible when another term offsets part of it.
  return rounded > 100
    ? "More than the whole change"
    : `${percent} of the change`;
}

/** How much of the parent's change this term explains, in the parent's units. */
function impactOf(
  parent: InvestigationNode,
  parentView: View,
  childView: View,
  op: Operator | null,
): number {
  if (parent.combine === "product") {
    // Split by log growth, so the terms of a product add up to its change.
    const change = parentView.current - parentView.previous;
    return change === 0
      ? 0
      : (change * Math.log1p(childView.delta)) / Math.log1p(parentView.delta);
  }
  const sign = op === "−" ? -1 : 1;
  return sign * (childView.current - childView.previous);
}

type CardData = {
  nodeId: string;
  view: View;
  /** Read from numbers the cards already hold; null while one of them is loading. */
  note: string | null;
  isPending: boolean;
  childCount: number;
  expanded: boolean;
};
type CardNode = Node<CardData, "card">;
type LineData = { highlighted: boolean };
type LineEdge = Edge<LineData, "line">;

type InvestigationContextValue = {
  selectedId: string | null;
  select: (id: string) => void;
  toggle: (id: string) => void;
};

/** On in iteration 6: breakout pills all look alike, cancel by clicking. */
const SimpleBreakoutsContext = createContext(false);

const InvestigationContext = createContext<InvestigationContextValue>({
  selectedId: null,
  select: () => {},
  toggle: () => {},
});

/** Root on the left, its terms to the right; only expanded nodes show children. */
function buildGraph({
  expanded,
  filter,
  comparison,
  isPending,
}: {
  expanded: Set<string>;
  filter: Filter | null;
  comparison: string;
  isPending: (nodeId: string) => boolean;
}) {
  const nodes: CardNode[] = [];
  const edges: LineEdge[] = [];
  let slot = 0;

  const visit = (id: string, depth: number, note: string | null) => {
    const node = NODES[id];
    const view = viewOf(node, filter);
    const children = node.children ?? [];
    const isExpanded = expanded.has(id) && children.length > 0;
    let y: number;

    if (!isExpanded) {
      y = slot++ * (NODE_H + ROW_GAP);
    } else {
      const change = view.current - view.previous;
      const childYs = children.map(({ id: childId, op }) => {
        const impact = impactOf(node, view, viewOf(NODES[childId], filter), op);
        const isKnown = change !== 0 && !isPending(id) && !isPending(childId);
        return visit(
          childId,
          depth + 1,
          isKnown ? `· ${shareNoteOf(impact / change)}` : null,
        );
      });
      y = (childYs[0] + childYs[childYs.length - 1]) / 2;
      children.forEach(({ id: childId }) =>
        edges.push({
          id: `${id}->${childId}`,
          source: id,
          target: childId,
          type: "line",
          data: { highlighted: false },
        }),
      );
    }

    nodes.push({
      id,
      type: "card",
      position: { x: depth * (NODE_W + COL_GAP), y },
      draggable: false,
      data: {
        nodeId: id,
        view,
        note,
        isPending: isPending(id),
        childCount: children.length,
        expanded: isExpanded,
      },
    });
    return y;
  };

  visit(ROOT_ID, 0, isPending(ROOT_ID) ? null : `vs ${comparison}`);
  return { nodes, edges };
}

const NODE_TYPES = { card: NodeCard };
const EDGE_TYPES = { line: TermLine };

/**
 * Investigation mode on a metric's Dependencies tab: walk the tree from the
 * metric on the left into its parts to find the branch behind the change.
 */
export function InvestigationModePrototype() {
  return (
    <Box
      bd="1px solid var(--mb-color-border-neutral)"
      style={{ borderRadius: 8, overflow: "hidden" }}
    >
      <PageContainer pt="md" h="auto">
        <PaneHeader
          icon="metric"
          breadcrumbs={
            <Breadcrumbs
              separator={<Icon size={12} name="chevronright" />}
              fz="sm"
              c="text-secondary"
            >
              <Text size="sm" c="inherit">
                Our analytics
              </Text>
            </Breadcrumbs>
          }
          title={<PanelHeaderTitle>Revenue</PanelHeaderTitle>}
          tabs={
            <PillTabNavigation
              tabs={TABS.map((label) => ({
                label,
                onClick: () => undefined,
                isSelected: label === "Dependencies",
              }))}
            />
          }
          menu={
            <Group gap="xs" wrap="nowrap">
              <ActionIcon variant="subtle" c="text-secondary">
                <Icon name="bookmark" />
              </ActionIcon>
              <ActionIcon variant="subtle" c="text-secondary">
                <Icon name="ellipsis" />
              </ActionIcon>
            </Group>
          }
        />
        <InvestigationCanvas h={720} />
      </PageContainer>
    </Box>
  );
}

type CanvasSize = Pick<CardProps, "h" | "flex" | "mih"> & {
  simpleBreakouts?: boolean;
};

/** The on-demand investigation canvas and side panel, on scripted data. */
export function InvestigationCanvas({
  simpleBreakouts = false,
  ...size
}: CanvasSize) {
  return (
    <ReactFlowProvider>
      <SimpleBreakoutsContext.Provider value={simpleBreakouts}>
        <Investigation {...size} />
      </SimpleBreakoutsContext.Provider>
    </ReactFlowProvider>
  );
}

function Investigation(size: CanvasSize) {
  const [period, setPeriod] = useState(PERIODS[0].value);
  const [filter, setFilter] = useState<Filter | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(ROOT_ID);
  const [expanded, setExpanded] = useState(() => new Set([ROOT_ID]));

  const toggle = (id: string) =>
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(id)) {
        next.delete(id);
      } else {
        next.add(id);
      }
      return next;
    });

  const { statuses, run, cancel } = useFakeQueries();
  const comparison =
    { month: "last month", quarter: "last quarter", yoy: "last year" }[
      period
    ] ?? "last month";

  const graph = useMemo(
    () =>
      buildGraph({
        expanded,
        filter,
        comparison,
        // A card already broken down by the focus's dimension holds the slice.
        isPending: (nodeId) =>
          filter !== null &&
          statuses[focusKey(nodeId, filter)] !== "loaded" &&
          statuses[breakdownKey(nodeId, filter.tabId)] !== "loaded",
      }),
    [expanded, filter, comparison, statuses],
  );

  // A focus re-queries the cards on screen, and the ones opened while it is on.
  const pendingIds = graph.nodes
    .filter((node) => node.data.isPending)
    .map((node) => node.id)
    .join();
  useEffect(() => {
    if (filter && pendingIds) {
      pendingIds
        .split(",")
        .forEach((nodeId) =>
          run(focusKey(nodeId, filter), focusDelayMs(nodeId)),
        );
    }
  }, [filter, pendingIds, run]);

  const selectedCard = graph.nodes.find((node) => node.id === selectedId);
  const selectedPath = new Set(pathTo(selectedId));
  const edges = graph.edges.map((edge) => ({
    ...edge,
    data: {
      highlighted:
        selectedPath.has(edge.source) && selectedPath.has(edge.target),
    },
  }));

  return (
    <InvestigationContext.Provider
      value={{ selectedId, select: setSelectedId, toggle }}
    >
      <Card withBorder shadow="none" p={0} {...size}>
        <Stack gap={0} h="100%">
          <Group gap={0} wrap="nowrap" flex={1} mih={0} align="stretch">
            <Box pos="relative" flex={1} miw={0} h="100%">
              <Group
                gap="sm"
                wrap="nowrap"
                pos="absolute"
                top={16}
                left={16}
                style={{ zIndex: 5 }}
              >
                <Select
                  w={220}
                  data={PERIODS}
                  value={period}
                  onChange={(value) => value && setPeriod(value)}
                  leftSection={<FixedSizeIcon name="calendar" />}
                />
                {filter && (
                  <Group
                    className={S.filterChip}
                    gap="xs"
                    pl="md"
                    pr="xs"
                    wrap="nowrap"
                    bg="background_surface-primary"
                    c="text-primary"
                  >
                    <FixedSizeIcon name="filter" c="text-filter" />
                    <Text fw={700} c="inherit">
                      {filter.prefix} {filter.label}
                    </Text>
                    <UnstyledButton
                      className={S.filterChipClear}
                      c="icon-secondary"
                      p={2}
                      aria-label="Clear filter"
                      onClick={() => setFilter(null)}
                    >
                      <FixedSizeIcon name="close" />
                    </UnstyledButton>
                  </Group>
                )}
              </Group>
              <TreeCanvas nodes={graph.nodes} edges={edges} />
            </Box>
            {selectedId && (
              <SidePanel
                key={selectedId}
                node={NODES[selectedId]}
                filter={filter}
                note={selectedCard?.data.note ?? null}
                isPending={selectedCard?.data.isPending ?? false}
                rerunCountOf={(tabId) =>
                  graph.nodes.filter(
                    (card) =>
                      statuses[breakdownKey(card.id, tabId)] !== "loaded",
                  ).length
                }
                breakdownStatusOf={(tabId) =>
                  statuses[breakdownKey(selectedId, tabId)]
                }
                onRunBreakdowns={(tabIds) =>
                  tabIds.forEach((tabId) =>
                    run(
                      breakdownKey(selectedId, tabId),
                      BREAKDOWN_DELAY_MS[tabId] ?? DEFAULT_DELAY_MS,
                    ),
                  )
                }
                onCancelBreakdowns={(tabIds) =>
                  cancel(tabIds.map((tabId) => breakdownKey(selectedId, tabId)))
                }
                comparison={comparison}
                periodLabel={
                  PERIODS.find((option) => option.value === period)?.label ?? ""
                }
                onFilter={setFilter}
                onClose={() => setSelectedId(null)}
              />
            )}
          </Group>
        </Stack>
      </Card>
    </InvestigationContext.Provider>
  );
}

function TreeCanvas({
  nodes,
  edges,
}: {
  nodes: CardNode[];
  edges: LineEdge[];
}) {
  const { colorScheme } = useColorScheme();
  const { fitView } = useReactFlow();

  useEffect(() => {
    const frame = requestAnimationFrame(() =>
      fitView({ padding: 0.15, maxZoom: 0.9, duration: 300 }),
    );
    return () => cancelAnimationFrame(frame);
  }, [nodes.length, fitView]);

  return (
    <Box className={S.canvas}>
      <ReactFlow
        nodes={nodes}
        edges={edges}
        nodeTypes={NODE_TYPES}
        edgeTypes={EDGE_TYPES}
        proOptions={{ hideAttribution: true }}
        colorMode={colorScheme === "dark" ? "dark" : "light"}
        fitView
        fitViewOptions={{ padding: 0.15, maxZoom: 0.9 }}
        minZoom={0.2}
        maxZoom={1.25}
        nodesConnectable={false}
      >
        <Background />
        <Controls showInteractive={false} />
      </ReactFlow>
    </Box>
  );
}

function NodeCard({ data }: NodeProps<CardNode>) {
  const { selectedId, select, toggle } = useContext(InvestigationContext);
  const node = NODES[data.nodeId];
  const { view } = data;
  const canToggle = data.childCount > 0 && node.id !== ROOT_ID;
  const isSelected = selectedId === data.nodeId;
  const isSimple = useContext(SimpleBreakoutsContext);
  // Iteration 6: the dependency graph's dots, only where a line attaches.
  const handleClass = (hasLine: boolean) =>
    isSimple ? (hasLine ? undefined : S.handle) : S.handle;

  return (
    <Stack
      className={T.card}
      w={NODE_W}
      gap={0}
      style={{
        cursor: "pointer",
        outline: isSelected
          ? "2px solid var(--mb-color-core-brand)"
          : undefined,
      }}
      onClick={() => {
        select(data.nodeId);
        if (canToggle) {
          toggle(data.nodeId);
        }
      }}
    >
      <Handle
        type="target"
        position={Position.Left}
        className={handleClass(data.nodeId !== ROOT_ID)}
        isConnectable={false}
      />
      <Group p={24} gap="md" wrap="nowrap" align="center">
        <Stack gap={8} flex={1} miw={0}>
          <Group gap={6} wrap="nowrap">
            <Box
              fz={14}
              c="text-primary"
              className={T.truncate}
              style={{ flex: "0 1 auto" }}
            >
              {node.name}
            </Box>
            <FixedSizeIcon
              name={node.kind === "metric" ? "metric" : "ruler"}
              c={node.kind === "metric" ? "core-brand" : "core-summarize"}
              size={12}
            />
            {view.slice && <SliceTag label={view.slice} />}
          </Group>
          {data.isPending ? (
            <Skeleton h={32} w={140} />
          ) : (
            <Text fz={32} fw={700} lh={1.1} c="text-primary">
              {formatValue(node, view.current)}
            </Text>
          )}
        </Stack>
        <Box w={112} c="core-brand" style={{ flexShrink: 0 }}>
          {data.isPending ? (
            <Skeleton h={36} w={112} />
          ) : (
            <LineChart
              values={sparklineOf(seriesOfView(node, view))}
              width={112}
              height={36}
              showAxes={false}
            />
          )}
        </Box>
      </Group>
      <Group
        px="lg"
        py="sm"
        gap="sm"
        wrap="nowrap"
        justify="space-between"
        style={{ borderTop: "1px solid var(--mb-color-border-neutral)" }}
      >
        {data.isPending || data.note == null ? (
          <Skeleton h={14} w={180} />
        ) : (
          <CardChangeLine node={node} view={view} note={data.note} />
        )}
        {canToggle && (
          <Text fz="sm" c="text-brand" style={{ flexShrink: 0 }}>
            {data.expanded ? "Hide inputs" : `${data.childCount} inputs`}
          </Text>
        )}
      </Group>
      <Handle
        type="source"
        position={Position.Right}
        className={handleClass(data.expanded)}
        isConnectable={false}
      />
    </Stack>
  );
}

/** The card's footer change: "↓ 5.2% (–$66k) vs. last month". */
function CardChangeLine({
  node,
  view,
  note,
}: {
  node: InvestigationNode;
  view: View;
  note: string;
}) {
  return (
    <Group gap={4} wrap="nowrap" miw={0}>
      <Group
        gap={4}
        wrap="nowrap"
        c={view.delta >= 0 ? "feedback-positive" : "feedback-negative"}
        style={{ flexShrink: 0 }}
      >
        <FixedSizeIcon
          name={view.delta >= 0 ? "arrow_up" : "arrow_down"}
          size={12}
        />
        <Text fz="sm" c="inherit">
          {formatPct(view.delta).slice(1)} (
          {formatEffect(node, view.current - view.previous)})
        </Text>
      </Group>
      <Text fz="sm" c="text-secondary" className={T.truncate}>
        {note}
      </Text>
    </Group>
  );
}

/** The change as one statement: percent, amount, and what it's measured against. */
function ChangeLine({
  node,
  view,
  note,
}: {
  node: InvestigationNode;
  view: View;
  note: string;
}) {
  return <CardChangeLine node={node} view={view} note={note} />;
}

/**
 * The shared sparkline draws from zero, which flattens a few percent of
 * movement. Lift the baseline so the shape of the last months shows.
 */
function sparklineOf(values: number[]): number[] {
  const min = Math.min(...values);
  const max = Math.max(...values);
  const floor = min - (max - min) * 0.25;
  return values.map((value) => value - floor);
}

function TermLine(props: EdgeProps<LineEdge>) {
  const highlighted = props.data?.highlighted ?? false;
  const isSimple = useContext(SimpleBreakoutsContext);
  const [path] = getSmoothStepPath({
    sourceX: props.sourceX,
    sourceY: props.sourceY,
    sourcePosition: props.sourcePosition,
    targetX: props.targetX,
    targetY: props.targetY,
    targetPosition: props.targetPosition,
  });

  return (
    <path
      d={path}
      fill="none"
      stroke={
        highlighted
          ? "var(--mb-color-core-brand)"
          : isSimple
            ? "var(--xy-edge-stroke, var(--xy-edge-stroke-default))"
            : "var(--mb-color-border-neutral-strong)"
      }
      strokeWidth={highlighted ? 2 : 1}
      strokeDasharray={highlighted || isSimple ? undefined : "6 6"}
    />
  );
}

/** The ids from the root down to `id`. */
function pathTo(id: string | null): string[] {
  if (id == null) {
    return [];
  }
  const parent = Object.values(NODES).find((node) =>
    node.children?.some((child) => child.id === id),
  );
  return parent ? [...pathTo(parent.id), id] : [id];
}

function SidePanel({
  node,
  filter,
  note,
  isPending,
  rerunCountOf,
  breakdownStatusOf,
  onRunBreakdowns,
  onCancelBreakdowns,
  comparison,
  periodLabel,
  onFilter,
  onClose,
}: {
  node: InvestigationNode;
  filter: Filter | null;
  /** The card's line about its part in the parent's change. */
  note: string | null;
  /** The focused slice of this node is still loading. */
  isPending: boolean;
  /** Open cards a focus on a slice of this breakdown would have to query. */
  rerunCountOf: (tabId: string) => number;
  breakdownStatusOf: (tabId: string) => QueryStatus | undefined;
  onRunBreakdowns: (tabIds: string[]) => void;
  onCancelBreakdowns: (tabIds: string[]) => void;
  comparison: string;
  periodLabel: string;
  onFilter: (filter: Filter | null) => void;
  onClose: () => void;
}) {
  const [onlyTabId, setOnlyTabId] = useState<string | null>(null);
  const [visibleTabIds, setVisibleTabIds] = useState(() =>
    node.breakouts.slice(0, VISIBLE_PILLS).map((tab) => tab.id),
  );
  const [hovered, setHovered] = useState<Slice | null>(null);
  const [locked, setLocked] = useState<Slice | null>(null);
  const view = viewOf(node, filter);

  const tabsWith = (status: QueryStatus | undefined) =>
    node.breakouts.filter((tab) => breakdownStatusOf(tab.id) === status);
  const loadedTabs = tabsWith("loaded");
  const loadingTabs = tabsWith("loading");

  const onlyTab = loadedTabs.find((tab) => tab.id === onlyTabId);
  const movers = moversOf(node, onlyTab ? [onlyTab] : loadedTabs);
  const rows = movers;
  const nothingStandsOut =
    onlyTab === undefined &&
    loadedTabs.length > 0 &&
    isUniform(node, loadedTabs);

  // Each breakdown comes back by month, so comparing a loaded row needs no query.
  const comparedSlice = hovered ?? locked;
  const compared = moversOf(node, loadedTabs).find(
    (mover) =>
      mover.tab.id === comparedSlice?.tabId &&
      mover.label === comparedSlice.label,
  );
  // Overlapping segments and a mix of dimensions can't be bars of one whole.
  const hasBars = onlyTab !== undefined && onlyTab.id !== SEGMENT_TAB_ID;

  const [isExplorerOpen, setIsExplorerOpen] = useState(false);
  const isSimple = useContext(SimpleBreakoutsContext);

  return (
    <Box className={S.panel}>
      <Group
        className={S.panelSection}
        px="xl"
        py="md"
        gap="sm"
        wrap="nowrap"
        align="center"
      >
        <FixedSizeIcon
          name={node.kind === "metric" ? "metric" : "ruler"}
          c={node.kind === "metric" ? "core-brand" : "core-summarize"}
        />
        <Text fw={700} fz="lg" lh={1.2} flex={1} miw={0} truncate>
          {node.name}
        </Text>
        <Tooltip label="Open in Metric Explorer">
          <ActionIcon
            variant="subtle"
            aria-label="Open in Metric Explorer"
            onClick={() => setIsExplorerOpen(true)}
          >
            <FixedSizeIcon name="external" />
          </ActionIcon>
        </Tooltip>
        <ActionIcon variant="subtle" aria-label="Close" onClick={onClose}>
          <FixedSizeIcon name="close" />
        </ActionIcon>
      </Group>

      {/* Stays put so the chart is in view while hovering the lists below. */}
      <Stack px="xl" pt="lg" pb="md" gap="lg">
        <Stack gap={4}>
          <Group gap="sm" align="center">
            {isPending ? (
              <Skeleton h={36} w={160} />
            ) : (
              <Text fz={32} fw={700} lh={1.1}>
                {formatValue(node, view.current)}
              </Text>
            )}
            {view.slice && <SliceTag label={view.slice} />}
          </Group>
          {isPending ? (
            <Skeleton h={14} w={200} />
          ) : (
            <ChangeLine
              node={node}
              view={view}
              note={
                node.id === ROOT_ID || !note
                  ? `vs ${comparison}`
                  : `vs ${comparison} ${note}`
              }
            />
          )}
          {view.slice && (
            <Text fz="sm" c="text-secondary">
              Overall: {formatValue(node, node.current)} (
              {formatPct(deltaOf(node))})
            </Text>
          )}
        </Stack>

        <Stack gap="sm">
          <Group justify="space-between" wrap="nowrap" mih={26}>
            <Text fw={700}>Break out by</Text>
            {loadingTabs.length > 0 && !isSimple ? (
              <Button
                variant="subtle"
                size="compact-sm"
                onClick={() =>
                  onCancelBreakdowns(loadingTabs.map((tab) => tab.id))
                }
              >
                {loadingTabs.length > 1 ? "Cancel queries" : "Cancel query"}
              </Button>
            ) : null}
          </Group>
          <Group gap="xs" wrap="nowrap">
            {_.sortBy(visibleTabIds, (tabId) =>
              breakdownStatusOf(tabId) === undefined ? 1 : 0,
            ).map((tabId) => {
              const tab = node.breakouts.find(({ id }) => id === tabId);
              return (
                tab && (
                  <BreakdownChip
                    key={tab.id}
                    tab={tab}
                    status={breakdownStatusOf(tab.id)}
                    isOnly={onlyTab?.id === tab.id}
                    onRun={() => {
                      onRunBreakdowns([tab.id]);
                      // Selected right away: it shows once its query is back.
                      if (isSimple) {
                        setOnlyTabId(tab.id);
                      }
                    }}
                    onCancel={() => onCancelBreakdowns([tab.id])}
                    onToggleOnly={() =>
                      setOnlyTabId(onlyTab?.id === tab.id ? null : tab.id)
                    }
                  />
                )
              );
            })}
            <OverflowMenu
              tabs={node.breakouts.filter(
                (tab) => !visibleTabIds.includes(tab.id),
              )}
              breakdownStatusOf={breakdownStatusOf}
              onPick={(tabId) => {
                setVisibleTabIds((ids) =>
                  swapIn(ids, tabId, breakdownStatusOf),
                );
                if (breakdownStatusOf(tabId) === undefined) {
                  onRunBreakdowns([tabId]);
                }
                if (isSimple) {
                  setOnlyTabId(tabId);
                }
              }}
            />
          </Group>
        </Stack>

        <Box>
          <TrendChart
            values={seriesOf(node, 1)}
            bars={hasBars && !compared ? breakoutSeriesOf(node, onlyTab) : []}
            compare={compared && comparisonSeriesOf(node, compared)}
            annotation={node.annotation}
            formatTick={(value) => formatEffect(node, value).slice(1)}
          />
          <ChartLegend node={node} compared={compared} />
          {node.annotation.label && (
            <Text fz="xs" c="text-secondary" mt="xs">
              {node.annotation.label}
            </Text>
          )}
        </Box>
      </Stack>

      <Stack px="xl" py="lg" gap="lg" flex={1} style={{ overflow: "auto" }}>
        <Stack gap="sm">
          {nothingStandsOut ? (
            <Text fz="sm" c="text-secondary">
              Nothing stands out so far. Every slice moved about{" "}
              {formatPct(deltaOf(node), 0)}, the same as the whole.
            </Text>
          ) : (
            <MoverRows
              node={node}
              rows={rows}
              hasBars={hasBars}
              locked={locked}
              filter={filter}
              rerunCountOf={rerunCountOf}
              onLock={setLocked}
              onFilter={onFilter}
              onHover={setHovered}
            />
          )}
          <PendingRows tabs={loadingTabs} />
        </Stack>
      </Stack>

      {isExplorerOpen && (
        <ExplorerModal
          node={node}
          initialTabId={onlyTab?.id}
          filter={filter}
          periodLabel={periodLabel}
          onClose={() => setIsExplorerOpen(false)}
        />
      )}
    </Box>
  );
}

/** Names the three lines on the trend chart while a row is hovered or picked. */
function ChartLegend({
  node,
  compared,
}: {
  node: InvestigationNode;
  compared?: Mover;
}) {
  return (
    <Group gap="md" mt="xs" h={20} wrap="nowrap" style={{ overflow: "hidden" }}>
      {compared && (
        <>
          <LegendItem swatch={<Box className={S.totalSwatch} />}>
            {node.name}
          </LegendItem>
          <LegendItem swatch={<Box className={S.sliceSwatch} />}>
            {compared.label}
          </LegendItem>
          <LegendItem swatch={<Box className={S.restSwatch} />}>
            {restLabelOf(compared.tab)}
          </LegendItem>
        </>
      )}
    </Group>
  );
}

function LegendItem({
  swatch,
  children,
}: {
  swatch: ReactNode;
  children: ReactNode;
}) {
  return (
    <Group gap={6} wrap="nowrap" miw={0}>
      {swatch}
      <Text fz="xs" lh="20px" c="text-secondary" truncate>
        {children}
      </Text>
    </Group>
  );
}

const VISIBLE_PILLS = 3;

/**
 * Drops the rightmost pill that has not run, so pills with results stay in
 * view, and adds the picked breakdown at the end.
 */
function swapIn(
  ids: string[],
  tabId: string,
  statusOf: (tabId: string) => QueryStatus | undefined,
): string[] {
  const notRunIndex = ids.findLastIndex((id) => statusOf(id) === undefined);
  const notLoadingIndex = ids.findLastIndex((id) => statusOf(id) !== "loading");
  const index =
    notRunIndex >= 0
      ? notRunIndex
      : notLoadingIndex >= 0
        ? notLoadingIndex
        : ids.length - 1;
  return [...ids.filter((_, i) => i !== index), tabId];
}

function StatusIcon({ status }: { status: QueryStatus | undefined }) {
  return status === "loading" ? <Loader size={12} color="core-brand" /> : null;
}

function OverflowMenu({
  tabs,
  breakdownStatusOf,
  onPick,
}: {
  tabs: BreakoutTab[];
  breakdownStatusOf: (tabId: string) => QueryStatus | undefined;
  onPick: (tabId: string) => void;
}) {
  const isSimple = useContext(SimpleBreakoutsContext);
  if (tabs.length === 0) {
    return null;
  }
  const isRun = (tab: BreakoutTab) => breakdownStatusOf(tab.id) !== undefined;
  const menuGroups = isSimple
    ? [{ label: "", items: tabs, isRun: true }]
    : [
        { label: t`Already run`, items: tabs.filter(isRun), isRun: true },
        {
          label: t`Not run yet`,
          items: tabs.filter((tab) => !isRun(tab)),
          isRun: false,
        },
      ];
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <ActionIcon
          variant="subtle"
          c="text-primary"
          aria-label="More dimensions"
        >
          <FixedSizeIcon name="ellipsis" />
        </ActionIcon>
      </Menu.Target>
      <Menu.Dropdown>
        {menuGroups.map(
          ({ label, items, isRun }, index) =>
            items.length > 0 && (
              <Fragment key={label}>
                {index > 0 && menuGroups[0].items.length > 0 && (
                  <Menu.Divider mx="-0.75rem" />
                )}
                {label && <Menu.Label>{label}</Menu.Label>}
                {items.map((tab) => (
                  <Menu.Item
                    key={tab.id}
                    c={isRun ? "text-primary" : "text-secondary"}
                    leftSection={
                      breakdownStatusOf(tab.id) === "loading" && (
                        <Loader size={12} color="core-brand" />
                      )
                    }
                    onClick={() => onPick(tab.id)}
                  >
                    {tab.label}
                  </Menu.Item>
                ))}
              </Fragment>
            ),
        )}
      </Menu.Dropdown>
    </Menu>
  );
}

const CHIP_COLORS = {
  idle: "text-secondary",
  loading: "text-secondary",
  loaded: "text-primary",
} as const;

/**
 * One breakdown of a node. It costs a query, so it only runs when clicked;
 * once it is back, clicking narrows the list to it.
 */
function BreakdownChip({
  tab,
  status,
  isOnly,
  onRun,
  onCancel,
  onToggleOnly,
}: {
  tab: BreakoutTab;
  status: QueryStatus | undefined;
  isOnly: boolean;
  onRun: () => void;
  onCancel: () => void;
  onToggleOnly: () => void;
}) {
  const isSimple = useContext(SimpleBreakoutsContext);
  const isLoading = status === "loading";
  const isLoaded = status === "loaded";

  const handleSimpleClick = () => {
    if (isLoading) {
      onCancel();
    } else if (isLoaded) {
      onToggleOnly();
    } else {
      onRun();
    }
  };

  if (isSimple) {
    return (
      <Tooltip label={t`Click to cancel`} disabled={!isLoading}>
        <UnstyledButton
          className={cx(S.chip, { [S.only]: isOnly })}
          px="sm"
          fz="sm"
          fw={700}
          c="text-primary"
          aria-pressed={isLoaded ? isOnly : undefined}
          onClick={handleSimpleClick}
        >
          <StatusIcon status={status} />
          {tab.label}
        </UnstyledButton>
      </Tooltip>
    );
  }

  return (
    <Tooltip label={t`Click to run`} disabled={status !== undefined}>
      <UnstyledButton
        className={cx(S.chip, { [S.only]: isOnly, [S.notRun]: !status })}
        px="sm"
        fz="sm"
        fw={700}
        c={CHIP_COLORS[status ?? "idle"]}
        disabled={isLoading}
        aria-pressed={isLoaded ? isOnly : undefined}
        onClick={isLoaded ? onToggleOnly : onRun}
      >
        <StatusIcon status={status} />
        {tab.label}
      </UnstyledButton>
    </Tooltip>
  );
}

/**
 * Slices of a node, each read against everyone outside it. Hovering one
 * compares the two on the trend chart and clicking keeps that comparison;
 * focusing the tree on it is a separate step, because it re-runs the cards.
 */
function MoverRows({
  node,
  rows,
  hasBars,
  locked,
  filter,
  onLock,
  onFilter,
  onHover,
}: {
  node: InvestigationNode;
  rows: Mover[];
  /** The rows are the chart's bars, so each carries its bar's colour. */
  hasBars: boolean;
  locked: Slice | null;
  filter: Filter | null;
  rerunCountOf: (tabId: string) => number;
  onLock: (slice: Slice | null) => void;
  onFilter: (filter: Filter | null) => void;
  onHover: (slice: Slice | null) => void;
}) {
  const change = node.current - node.previous;
  const maxImpact = Math.max(
    ...rows.flatMap((row) => [
      Math.abs(row.impact),
      Math.abs(change - row.impact),
    ]),
    1e-9,
  );

  if (rows.length === 0) {
    return null;
  }

  return (
    <Stack gap={2} onMouseLeave={() => onHover(null)}>
      {rows.map((row) => {
        const slice = { tabId: row.tab.id, label: row.label };
        const isLocked =
          locked?.tabId === row.tab.id && locked.label === row.label;
        const isFocus =
          filter?.tabId === row.tab.id && filter.label === row.label;
        return (
          <Box
            key={`${row.tab.id}:${row.label}`}
            className={cx(S.breakoutRow, { [S.active]: isLocked })}
            onMouseEnter={() => onHover(slice)}
          >
            <UnstyledButton
              w="100%"
              px="sm"
              py="xs"
              aria-pressed={isLocked}
              onClick={() => onLock(isLocked ? null : slice)}
            >
              <Group gap="sm" wrap="nowrap">
                <Group gap="sm" w={LABEL_W} wrap="nowrap">
                  {hasBars && (
                    <Box
                      w={8}
                      h={8}
                      mx={2}
                      style={{
                        flexShrink: 0,
                        borderRadius: "50%",
                        background:
                          SERIES_COLORS[row.index % SERIES_COLORS.length],
                      }}
                    />
                  )}
                  <Text
                    fz="sm"
                    lh={1.25}
                    className={S.truncate}
                    style={{ flex: "0 1 auto" }}
                  >
                    {row.label}
                  </Text>
                  {isFocus && (
                    <FixedSizeIcon
                      name="filter"
                      size={12}
                      c="text-filter"
                      ml={-4}
                    />
                  )}
                </Group>
                <ImpactBar impact={row.impact} maxImpact={maxImpact} />
                <Text
                  fz="sm"
                  lh={1.25}
                  fw={700}
                  w={EFFECT_W}
                  className={S.rowValue}
                  ta="right"
                  c={
                    row.impact >= 0 ? "feedback-positive" : "feedback-negative"
                  }
                >
                  {formatEffect(node, row.impact)}
                </Text>
                <Text
                  fz="sm"
                  lh={1.25}
                  fw={700}
                  w={CHANGE_W}
                  className={S.rowValue}
                  ta="right"
                  c={row.delta >= 0 ? "feedback-positive" : "feedback-negative"}
                >
                  {formatPct(row.delta, 0)}
                </Text>
              </Group>
              <Group gap="sm" wrap="nowrap">
                <Group gap="sm" w={LABEL_W} pl={hasBars ? 20 : 0} wrap="nowrap">
                  <Text
                    fz="xs"
                    lh={1.25}
                    c="text-secondary"
                    className={S.truncate}
                  >
                    {restLabelOf(row.tab)}
                  </Text>
                </Group>
                <ImpactBar
                  impact={change - row.impact}
                  maxImpact={maxImpact}
                  muted
                />
                <Text
                  fz="xs"
                  lh={1.25}
                  c="text-secondary"
                  w={EFFECT_W}
                  className={S.rowValue}
                  ta="right"
                >
                  {formatEffect(node, change - row.impact)}
                </Text>
                <Text
                  fz="xs"
                  lh={1.25}
                  c="text-secondary"
                  w={CHANGE_W}
                  className={S.rowValue}
                  ta="right"
                >
                  {formatPct(restDeltaOf(node, row), 0)}
                </Text>
              </Group>
            </UnstyledButton>
            <UnstyledButton
              className={S.rowFilter}
              c={isFocus ? "text-secondary" : "text-filter"}
              onClick={() =>
                onFilter(
                  isFocus ? null : { ...slice, prefix: row.tab.filterPrefix },
                )
              }
            >
              <Group gap={4} wrap="nowrap">
                <FixedSizeIcon name={isFocus ? "close" : "filter"} />
                <Text fz="sm" fw={700} c="inherit">
                  {isFocus ? t`Clear` : t`Filter`}
                </Text>
              </Group>
            </UnstyledButton>
          </Box>
        );
      })}
    </Stack>
  );
}

/**
 * The rows a running breakdown will fill in. A dimension's values and the
 * segments are known before the query returns; only their numbers are not.
 */
function PendingRows({ tabs }: { tabs: BreakoutTab[] }) {
  return (
    <Stack gap={2}>
      {tabs.flatMap((tab) =>
        tab.items.map((item) => (
          <Stack key={`${tab.id}:${item.label}`} gap={0} px="sm" py="xs">
            <Group gap="sm" wrap="nowrap">
              <Group gap="sm" w={LABEL_W} wrap="nowrap">
                <Text fz="sm" lh={1.25} className={S.truncate}>
                  {item.label}
                </Text>
              </Group>
              <Skeleton h={8} flex={1} />
              <Skeleton h={12} w={EFFECT_W} />
              <Skeleton h={12} w={CHANGE_W} />
            </Group>
            <Group gap="sm" wrap="nowrap">
              <Group gap="sm" w={LABEL_W} wrap="nowrap">
                <Text
                  fz="xs"
                  lh={1.25}
                  c="text-secondary"
                  className={S.truncate}
                >
                  {restLabelOf(tab)}
                </Text>
              </Group>
            </Group>
          </Stack>
        )),
      )}
    </Stack>
  );
}

const LABEL_W = 136;
const EFFECT_W = 48;
const CHANGE_W = 44;

/** A part of the node's change in the node's own units, signed and rounded to fit a narrow column. */
function formatEffect(node: InvestigationNode, impact: number): string {
  const sign = impact >= 0 ? "+" : "−";
  const size = Math.abs(impact);
  if (node.format === "count") {
    return `${sign}${Math.round(size).toLocaleString("en-US")}`;
  }
  if (size >= 1_000_000) {
    return `${sign}$${(size / 1_000_000).toFixed(1)}M`;
  }
  if (size >= 1_000) {
    return `${sign}$${Math.round(size / 1_000)}k`;
  }
  return `${sign}$${size >= 10 ? Math.round(size) : size.toFixed(2)}`;
}

/** Names what a slice is compared with, which also says what kind of slice it is. */
const restLabelOf = (tab: BreakoutTab) =>
  tab.id === SEGMENT_TAB_ID
    ? "Everyone else"
    : `Other ${tab.label.toLowerCase()}s`;

/** A part of the node's change, drawn from the centre: left is down, right is up. */
function ImpactBar({
  impact,
  maxImpact,
  muted = false,
}: {
  impact: number;
  maxImpact: number;
  muted?: boolean;
}) {
  const width = `${(Math.abs(impact) / maxImpact) * 50}%`;
  return (
    <Box className={cx(S.barTrack, { [S.thin]: muted })}>
      <Box className={S.barAxis} />
      <Box
        className={S.bar}
        bg={impact >= 0 ? "feedback-positive" : "feedback-negative"}
        opacity={muted ? 0.4 : 1}
        style={impact >= 0 ? { left: "50%", width } : { right: "50%", width }}
      />
    </Box>
  );
}
