/**
 * Mock story for investigation mode: Revenue drops 5.2% this month. Almost all
 * of it is Gross sales in the EU, because new customer orders from paid search
 * fell off a cliff. Refunds are flat, Discounts are up but normal for
 * Black Friday month. Numbers are made up.
 */

export type Operator = "+" | "−" | "×";

export type Breakout = {
  label: string;
  /** Share of the node's previous-period value. */
  share: number;
  /** Change vs previous period, as a fraction. */
  delta: number;
};

export type BreakoutTab = {
  id: string;
  label: string;
  /** Filter chip prefix, e.g. "Region is". */
  filterPrefix: string;
  items: Breakout[];
};

export type AnnotationKind = "break" | "seasonal" | "none";

export type InvestigationNode = {
  id: string;
  name: string;
  kind: "metric" | "measure";
  format: "currency" | "count";
  previous: number;
  current: number;
  /** Terms, each with the operator it enters its parent with. */
  children?: { id: string; op: Operator | null }[];
  /** Operator used to combine children, for contribution math. */
  combine?: "sum" | "product";
  /** An average or rate: a slice of it is not a share of the whole. */
  isRatio?: boolean;
  annotation: { kind: AnnotationKind; label?: string };
  breakouts: BreakoutTab[];
};

export const PERIODS = [
  { value: "month", label: "Month over month" },
  { value: "quarter", label: "Quarter over quarter" },
  { value: "yoy", label: "Year over year" },
];

/** 14 months, ending in the current one. */
export const MONTH_LABELS = [
  "Oct",
  "Nov",
  "Dec",
  "Jan",
  "Feb",
  "Mar",
  "Apr",
  "May",
  "Jun",
  "Jul",
  "Aug",
  "Sep",
  "Oct",
  "Nov",
];

const tab = (
  id: string,
  label: string,
  filterPrefix: string,
  items: Breakout[],
): BreakoutTab => ({ id, label, filterPrefix, items });

/** Segments overlap, so they are never drawn as parts of a whole. */
export const SEGMENT_TAB_ID = "segment";

/** More dimensions than fit in a row, to show the overflow menu. */
const extraTabs = (delta: number): BreakoutTab[] => [
  tab("device", "Device", "Device is", [
    { label: "Desktop", share: 0.6, delta: delta + 0.001 },
    { label: "Mobile", share: 0.3, delta: delta - 0.002 },
    { label: "Tablet", share: 0.1, delta },
  ]),
  tab("industry", "Industry", "Industry is", [
    { label: "Software", share: 0.4, delta: delta + 0.002 },
    { label: "Retail", share: 0.25, delta: delta - 0.003 },
    { label: "Finance", share: 0.2, delta },
    { label: "Healthcare", share: 0.15, delta: delta + 0.001 },
  ]),
  tab("company-size", "Company size", "Company size is", [
    { label: "1–50", share: 0.3, delta: delta - 0.001 },
    { label: "51–500", share: 0.45, delta: delta + 0.002 },
    { label: "500+", share: 0.25, delta },
  ]),
  tab("billing", "Billing cycle", "Billing cycle is", [
    { label: "Monthly", share: 0.55, delta: delta + 0.001 },
    { label: "Annual", share: 0.45, delta: delta - 0.001 },
  ]),
];

const uniform = (delta: number): BreakoutTab[] => [
  tab("region", "Region", "Region is", [
    { label: "EU", share: 0.35, delta: delta - 0.004 },
    { label: "US", share: 0.45, delta: delta + 0.003 },
    { label: "APAC", share: 0.12, delta: delta + 0.002 },
    { label: "LatAm", share: 0.08, delta: delta - 0.002 },
  ]),
  tab("plan", "Plan", "Plan is", [
    { label: "Starter", share: 0.25, delta: delta + 0.002 },
    { label: "Pro", share: 0.4, delta: delta - 0.001 },
    { label: "Enterprise", share: 0.35, delta },
  ]),
  tab("channel", "Channel", "Channel is", [
    { label: "Paid search", share: 0.3, delta: delta - 0.003 },
    { label: "Organic", share: 0.4, delta: delta + 0.002 },
    { label: "Partner", share: 0.2, delta },
    { label: "Email", share: 0.1, delta: delta + 0.001 },
  ]),
  ...extraTabs(delta),
  tab(SEGMENT_TAB_ID, "Segments", "Segment is", [
    { label: "New customers", share: 0.3, delta: delta - 0.002 },
    { label: "Returning customers", share: 0.7, delta: delta + 0.001 },
    { label: "Enterprise customers", share: 0.35, delta },
    { label: "EU small businesses", share: 0.14, delta: delta - 0.003 },
  ]),
];

const eu = (
  euDelta: number,
  usDelta: number,
  plan: [number, number, number],
  channel: [number, number, number, number],
  segments: [number, number, number, number],
): BreakoutTab[] => [
  tab("region", "Region", "Region is", [
    { label: "EU", share: 0.35, delta: euDelta },
    { label: "US", share: 0.45, delta: usDelta },
    { label: "APAC", share: 0.12, delta: -0.01 },
    { label: "LatAm", share: 0.08, delta: 0.005 },
  ]),
  tab("plan", "Plan", "Plan is", [
    { label: "Starter", share: 0.25, delta: plan[0] },
    { label: "Pro", share: 0.4, delta: plan[1] },
    { label: "Enterprise", share: 0.35, delta: plan[2] },
  ]),
  tab("channel", "Channel", "Channel is", [
    { label: "Paid search", share: 0.3, delta: channel[0] },
    { label: "Organic", share: 0.4, delta: channel[1] },
    { label: "Partner", share: 0.2, delta: channel[2] },
    { label: "Email", share: 0.1, delta: channel[3] },
  ]),
  ...extraTabs(0.35 * euDelta + 0.45 * usDelta - 0.0008),
  tab(SEGMENT_TAB_ID, "Segments", "Segment is", [
    { label: "New customers", share: 0.3, delta: segments[0] },
    { label: "Returning customers", share: 0.7, delta: segments[1] },
    { label: "Enterprise customers", share: 0.35, delta: segments[2] },
    { label: "EU small businesses", share: 0.14, delta: segments[3] },
  ]),
];

type ScriptedNode = Omit<InvestigationNode, "breakouts"> & {
  /** Only on nodes without terms; the others get theirs from their terms. */
  breakouts?: BreakoutTab[];
};

const SCRIPTED_NODES: Record<string, ScriptedNode> = {
  revenue: {
    id: "revenue",
    name: "Revenue",
    kind: "metric",
    format: "currency",
    previous: 1_276_000,
    current: 1_209_600,
    combine: "sum",
    children: [
      { id: "gross", op: null },
      { id: "refunds", op: "−" },
      { id: "discounts", op: "−" },
    ],
    annotation: { kind: "none" },
  },
  gross: {
    id: "gross",
    name: "Gross sales",
    kind: "metric",
    format: "currency",
    previous: 1_400_000,
    current: 1_340_800,
    combine: "product",
    children: [
      { id: "orders", op: null },
      { id: "aov", op: "×" },
    ],
    annotation: { kind: "none" },
  },
  refunds: {
    id: "refunds",
    name: "Refunds",
    kind: "measure",
    format: "currency",
    previous: 70_000,
    current: 70_700,
    annotation: { kind: "none" },
    breakouts: uniform(0.01),
  },
  discounts: {
    id: "discounts",
    name: "Discounts",
    kind: "measure",
    format: "currency",
    previous: 54_000,
    current: 60_500,
    annotation: {
      kind: "seasonal",
      label: "Black Friday: +13% last November too",
    },
    breakouts: uniform(0.12),
  },
  orders: {
    id: "orders",
    name: "Orders",
    kind: "measure",
    format: "count",
    previous: 20_000,
    current: 18_992,
    combine: "sum",
    children: [
      { id: "newOrders", op: null },
      { id: "returningOrders", op: "+" },
    ],
    annotation: { kind: "none" },
  },
  aov: {
    id: "aov",
    name: "Average order value",
    kind: "metric",
    format: "currency",
    previous: 70,
    current: 70.6,
    isRatio: true,
    annotation: { kind: "none" },
    breakouts: uniform(0.009),
  },
  newOrders: {
    id: "newOrders",
    name: "New customer orders",
    kind: "measure",
    format: "count",
    previous: 6_000,
    current: 4_980,
    annotation: {
      kind: "break",
      label: "Trend broke in November: EU paid search −52%",
    },
    breakouts: eu(
      -0.51,
      0.02,
      [-0.4, -0.14, -0.04],
      [-0.52, -0.03, -0.02, 0.02],
      [-0.17, 0, -0.04, -0.52],
    ),
  },
  returningOrders: {
    id: "returningOrders",
    name: "Returning customer orders",
    kind: "measure",
    format: "count",
    previous: 14_000,
    current: 14_012,
    annotation: { kind: "none" },
    breakouts: uniform(0.001),
  },
};

/** A node's value in a slice, before and after. */
export function sliceValuesOf(
  node: Pick<InvestigationNode, "previous" | "isRatio">,
  item: Breakout,
): { previous: number; current: number } {
  const previous = node.isRatio ? node.previous : node.previous * item.share;
  return { previous, current: previous * (1 + item.delta) };
}

/**
 * A node with terms is broken down by combining its terms' slices, so the
 * tree adds up inside any slice. Every node lists the same slices in the
 * same order.
 */
function breakoutsOf(id: string): BreakoutTab[] {
  const node = SCRIPTED_NODES[id];
  if (node.breakouts) {
    return node.breakouts;
  }
  const terms = (node.children ?? []).map((child) => ({
    op: child.op,
    node: SCRIPTED_NODES[child.id],
    tabs: breakoutsOf(child.id),
  }));
  const isProduct = node.combine === "product";
  const combine = (values: number[]) =>
    values.reduce(
      (total, value, i) =>
        isProduct
          ? total * value
          : total + (terms[i].op === "−" ? -1 : 1) * value,
      isProduct ? 1 : 0,
    );

  return terms[0].tabs.map((tab, tabIndex) => ({
    ...tab,
    items: tab.items.map((item, itemIndex) => {
      const slices = terms.map((term) =>
        sliceValuesOf(term.node, term.tabs[tabIndex].items[itemIndex]),
      );
      const previous = combine(slices.map((slice) => slice.previous));
      const current = combine(slices.map((slice) => slice.current));
      return {
        label: item.label,
        share: previous / node.previous,
        delta: (current - previous) / previous,
      };
    }),
  }));
}

export const NODES: Record<string, InvestigationNode> = Object.fromEntries(
  Object.entries(SCRIPTED_NODES).map(([id, node]) => [
    id,
    { ...node, breakouts: breakoutsOf(id) },
  ]),
);

export const ROOT_ID = "revenue";

export const deltaOf = (node: { previous: number; current: number }) =>
  node.previous === 0 ? 0 : (node.current - node.previous) / node.previous;

/** 14 months ending in previous, current; shaped by the node's annotation. */
export function seriesOf(node: InvestigationNode, scale = 1): number[] {
  const n = MONTH_LABELS.length;
  const values = MONTH_LABELS.map((_, i) => {
    const t = i - (n - 2);
    const trend = 1 + t * 0.012;
    const wobble = 0.012 * Math.sin(i * 1.7 + node.name.length);
    const seasonal = node.annotation.kind === "seasonal" && i === 1 ? 0.13 : 0;
    return node.previous * (trend + wobble + seasonal);
  });
  values[n - 2] = node.previous;
  values[n - 1] = node.current;
  return values.map((value) => value * scale);
}

export function formatValue(node: InvestigationNode, value: number): string {
  if (node.format === "count") {
    return Math.round(value).toLocaleString("en-US");
  }
  if (Math.abs(value) >= 1_000_000) {
    return `$${(value / 1_000_000).toFixed(2)}M`;
  }
  if (Math.abs(value) >= 1_000) {
    return `$${(value / 1_000).toFixed(1)}k`;
  }
  return `$${value.toFixed(2)}`;
}

export const formatPct = (delta: number, digits = 1) =>
  `${delta >= 0 ? "+" : "−"}${(Math.abs(delta) * 100).toFixed(digits)}%`;

export type Series = { label: string; values: number[] };

/** The change in everyone outside a slice, which is what each slice is read against. */
export function restDeltaOf(node: InvestigationNode, item: Breakout): number {
  return (deltaOf(node) - item.share * item.delta) / (1 - item.share);
}

export type Comparison = { slice: number[]; rest: number[] };

/** A slice and everyone else, both indexed to the node's previous period. */
export function comparisonSeriesOf(
  node: InvestigationNode,
  item: Breakout,
): Comparison {
  const total = seriesOf(node);
  const n = total.length;
  const drift = (i: number) =>
    i < n - 2 ? 0.02 * Math.sin(i * 2.1 + item.label.length) : 0;
  const restWeight = item.share / (1 - item.share);
  return {
    slice: total.map((value, i) =>
      i === n - 1 ? node.previous * (1 + item.delta) : value * (1 + drift(i)),
    ),
    rest: total.map((value, i) =>
      i === n - 1
        ? node.previous * (1 + restDeltaOf(node, item))
        : value * (1 - drift(i) * restWeight),
    ),
  };
}

export type Mover = Breakout & {
  tab: BreakoutTab;
  /** Position in its tab, which picks its colour in the bars. */
  index: number;
  /** Its part of the node's change, in the node's units. */
  impact: number;
};

/** Dimension values and segments alike, biggest impact first. */
export function moversOf(
  node: InvestigationNode,
  tabs: BreakoutTab[] = node.breakouts,
): Mover[] {
  return tabs
    .flatMap((tab) =>
      tab.items.map((item, index) => ({
        ...item,
        tab,
        index,
        impact: node.previous * item.share * item.delta,
      })),
    )
    .sort((a, b) => Math.abs(b.impact) - Math.abs(a.impact));
}

const UNIFORM_SPREAD = 0.02;

/** No slice of the given breakdowns moved differently from the whole. */
export function isUniform(
  node: InvestigationNode,
  tabs: BreakoutTab[] = node.breakouts,
): boolean {
  const overall = deltaOf(node);
  return moversOf(node, tabs).every(
    (mover) => Math.abs(mover.delta - overall) < UNIFORM_SPREAD,
  );
}

export const SLICE_COLOR = "var(--mb-color-accent2)";

export const SERIES_COLORS = [
  "var(--mb-color-accent0)",
  "var(--mb-color-accent1)",
  "var(--mb-color-accent2)",
  "var(--mb-color-accent3)",
  "var(--mb-color-accent4)",
];

/** Each breakout value's monthly series: its share of the total, then its own change. */
export function breakoutSeriesOf(
  node: InvestigationNode,
  tab: BreakoutTab,
  scale = 1,
): Series[] {
  const total = seriesOf(node, scale);
  const n = total.length;
  return tab.items.map((item) => ({
    label: item.label,
    values: total.map((value, i) =>
      i === n - 1
        ? node.previous * scale * item.share * (1 + item.delta)
        : value * item.share,
    ),
  }));
}
