import type { Kind } from "../explorer_v3/catalog";
import type { Dimension } from "../explorer_v3/dimensions";
import { dimensionsOf } from "../extended_mapping/catalog";
import type { Component } from "../extended_mapping/matching";

/** A component of the metric, a measure or a metric, and which side of the division it's on. */
export type Term = Component & {
  side: "top" | "bottom";
  type: "measure" | "metric";
};

/** A dimension of the metric: its name, and the one dimension of each term it reads. */
export type MetricDimension = {
  id: string;
  name: string;
  kind: Kind;
  /** Term id → dimension id. */
  members: Record<string, string>;
  /** Matched by itself: the same column in every component. */
  auto?: boolean;
};

export type SideBySideExample = {
  id: string;
  name: string;
  hint: string;
  terms: Term[];
};

/** A column of a term's table, or of a table it reaches through a foreign key. */
const column = (
  table: string,
  name: string,
  kind: Kind,
  via?: { fk: string; table: string },
): Dimension => ({
  id: `${table}/${via ? `${via.fk} → ` : ""}${name}`,
  label: via ? `${via.fk} → ${name}` : name,
  kind,
  tier: "field",
  columns: [
    {
      label: via ? `${via.fk} → ${name}` : name,
      table,
      column: name,
      via: via?.fk,
      kind,
      field: `${via?.table ?? table}.${name}`,
    },
  ],
});

const account = (table: string) => {
  const via = { fk: "Account", table: "Accounts" };
  return [
    column(table, "Plan", "string", via),
    column(table, "Country", "country", via),
    column(table, "State", "state", via),
    column(table, "Industry", "string", via),
  ];
};

const product = (table: string) => {
  const via = { fk: "Product", table: "Products" };
  return [
    column(table, "Name", "string", via),
    column(table, "Line", "string", via),
  ];
};

const rep = (table: string) => {
  const via = { fk: "Sales rep", table: "Reps" };
  return [
    column(table, "Team", "string", via),
    column(table, "Region", "string", via),
  ];
};

const term = (
  id: string,
  name: string,
  side: Term["side"],
  dimensions: Dimension[],
  type: Term["type"] = "measure",
): Term => ({ id, name, side, type, dimensions });

const catalogTerm = (name: string, table: string, side: Term["side"]): Term =>
  term(name, name, side, dimensionsOf(table).map(asGeo));

/** Country and State match only their own kind, like the real product's geo types. */
const GEO_KINDS: Record<string, Kind> = { Country: "country", State: "state" };
const asGeo = (dimension: Dimension): Dimension => {
  const kind = GEO_KINDS[dimension.columns[0]?.column ?? ""];
  return kind
    ? {
        ...dimension,
        kind,
        columns: dimension.columns.map((column) => ({ ...column, kind })),
      }
    : dimension;
};

/** Three revenue components over three cost components, each from its own table. */
const SIX_TERMS: Term[] = [
  term("subscriptions", "Subscription revenue", "top", [
    column("Subscriptions", "Billed At", "date"),
    column("Subscriptions", "Billing period", "string"),
    column("Subscriptions", "Status", "string"),
    column("Subscriptions", "Auto-renew", "boolean"),
    ...account("Subscriptions"),
    ...product("Subscriptions"),
  ]),
  term(
    "services",
    "Professional services revenue",
    "top",
    [
      column("Service invoices", "Invoice Date", "date"),
      column("Service invoices", "Engagement type", "string"),
      column("Service invoices", "Hours billed", "number"),
      column("Service invoices", "Region", "string"),
      ...account("Service invoices"),
    ],
    "metric",
  ),
  term("marketplace", "Marketplace fees", "top", [
    column("Marketplace orders", "Ordered At", "date"),
    column("Marketplace orders", "Partner", "string"),
    column("Marketplace orders", "Channel", "string"),
    ...account("Marketplace orders"),
    ...product("Marketplace orders"),
  ]),
  term("cloud", "Cloud spend", "bottom", [
    column("Cloud bills", "Usage Date", "date"),
    column("Cloud bills", "Provider", "string"),
    column("Cloud bills", "Service", "string"),
    column("Cloud bills", "Region", "string"),
    ...account("Cloud bills"),
  ]),
  term(
    "support",
    "Customer support cost",
    "bottom",
    [
      column("Support tickets", "Closed At", "date"),
      column("Support tickets", "Priority", "string"),
      column("Support tickets", "Channel", "string"),
      ...account("Support tickets"),
      ...product("Support tickets"),
    ],
    "metric",
  ),
  term("commissions", "Sales commissions", "bottom", [
    column("Commissions", "Paid At", "date"),
    column("Commissions", "Deal type", "string"),
    ...account("Commissions"),
    ...rep("Commissions"),
  ]),
];

export const SIDE_BY_SIDE_EXAMPLES: SideBySideExample[] = [
  {
    id: "revenue-per-active-user",
    name: "Revenue per active user",
    hint: "Two unrelated tables, payments and an event log.",
    terms: [
      catalogTerm("Total payments", "Invoices", "top"),
      catalogTerm("Active users", "Analytic Events", "bottom"),
    ],
  },
  {
    id: "payments-per-utilized-seat",
    name: "Payments per utilized seat",
    hint: "Three components over three tables.",
    terms: [
      catalogTerm("Total payments", "Invoices", "top"),
      catalogTerm("Total seats", "Accounts", "bottom"),
      catalogTerm("Active users", "Analytic Events", "bottom"),
    ],
  },
  {
    id: "gross-margin-ratio",
    name: "Revenue to cost ratio",
    hint: "Six components over six tables: three revenue streams over three costs, measures and metrics.",
    terms: SIX_TERMS,
  },
];

const SHARED_ACCOUNT_COLUMNS = [
  "Segment",
  "Company size",
  "City",
  "Account owner",
  "Lifecycle stage",
  "Signup source",
];

const SHARED_OWN_COLUMNS = [
  "Currency",
  "Fiscal quarter",
  "Business unit",
  "Cost center",
  "Legal entity",
  "Sales channel",
  "Campaign",
  "Cohort",
  "Tier",
  "Language",
  "Platform",
];

/** The six terms, sharing 17 more columns: 20 dimensions matched by themselves. */
const SIX_TERMS_MANY_DIMENSIONS: Term[] = SIX_TERMS.map((sixTerm) => {
  const table = sixTerm.dimensions[0]?.columns[0]?.table ?? sixTerm.name;
  const via = { fk: "Account", table: "Accounts" };
  return {
    ...sixTerm,
    dimensions: [
      ...sixTerm.dimensions,
      ...SHARED_ACCOUNT_COLUMNS.map((name) =>
        column(table, name, "string", via),
      ),
      ...SHARED_OWN_COLUMNS.map((name) => column(table, name, "string")),
    ],
  };
});

const TERM_COUNTS: Record<string, string> = {
  "revenue-per-active-user": "two terms",
  "payments-per-utilized-seat": "three terms",
  "gross-margin-ratio": "six terms",
};

/** V5's examples: the term count in each name, and one with many dimensions. */
export const V5_SIDE_BY_SIDE_EXAMPLES: SideBySideExample[] = [
  ...SIDE_BY_SIDE_EXAMPLES.map((example) => ({
    ...example,
    name: `${example.name} (${TERM_COUNTS[example.id]})`,
  })),
  {
    id: "gross-margin-ratio-many-dimensions",
    name: "Revenue to cost ratio (six terms, many dimensions)",
    hint: "Six components sharing twenty dimensions, to show how the two halves scroll.",
    terms: SIX_TERMS_MANY_DIMENSIONS,
  },
  {
    id: "cancellations-per-new-account",
    name: "Cancellations per new account (one measure twice)",
    hint: "New accounts · Canceled ÷ New accounts. A measure used twice gets one column, so Canceled At on top and Created At below can't be mapped yet.",
    terms: [
      term("new-accounts", "New accounts", "top", [
        ...dimensionsOf("Accounts"),
        column("Accounts", "Canceled At", "date"),
      ]),
    ],
  },
];

const DEFAULT_V5_SIDE_BY_SIDE_EXAMPLE = "revenue-per-active-user";

export const v5SideBySideExample = (id: string | undefined) =>
  V5_SIDE_BY_SIDE_EXAMPLES.find((example) => example.id === id) ??
  V5_SIDE_BY_SIDE_EXAMPLES.find(
    (example) => example.id === DEFAULT_V5_SIDE_BY_SIDE_EXAMPLE,
  ) ??
  V5_SIDE_BY_SIDE_EXAMPLES[0];

export const DEFAULT_SIDE_BY_SIDE_EXAMPLE = "gross-margin-ratio";

export const sideBySideExample = (id: string | undefined) =>
  SIDE_BY_SIDE_EXAMPLES.find((example) => example.id === id) ??
  SIDE_BY_SIDE_EXAMPLES.find(
    (example) => example.id === DEFAULT_SIDE_BY_SIDE_EXAMPLE,
  ) ??
  SIDE_BY_SIDE_EXAMPLES[0];

const columnOf = (dimension: Dimension) => dimension.columns[0];

/** Same column wherever it's read from, or else the same name and type. */
const sameColumn = (a: Dimension, b: Dimension) => {
  const [first, second] = [columnOf(a), columnOf(b)];
  if (!first || !second || a.kind !== b.kind) {
    return false;
  }
  return (
    first.field === second.field ||
    (first.via === second.via &&
      first.column.toLowerCase() === second.column.toLowerCase())
  );
};

/** Tier 1: a column every component has, under the same name. Matched for the author. */
export function autoMatches(
  terms: Term[],
  taken: Set<string> = new Set(),
): MetricDimension[] {
  const [first, ...others] = terms;
  if (!first) {
    return [];
  }
  return first.dimensions.flatMap((dimension): MetricDimension[] => {
    if (taken.has(dimension.id)) {
      return [];
    }
    const partners = others.map((other) =>
      other.dimensions.find(
        (candidate) =>
          !taken.has(candidate.id) && sameColumn(dimension, candidate),
      ),
    );
    if (partners.some((partner) => partner == null)) {
      return [];
    }
    return [
      {
        id: `auto:${dimension.id}`,
        name: columnOf(dimension)?.column ?? dimension.label,
        kind: dimension.kind,
        auto: true,
        members: Object.fromEntries(
          terms.map((term, index) => [
            term.id,
            index === 0 ? dimension.id : (partners[index - 1]?.id ?? ""),
          ]),
        ),
      },
    ];
  });
}

/** Columns of other components with the same name and type, not matched yet. */
export const namesakesOf = (
  terms: Term[],
  term: Term,
  dimension: Dimension,
  taken: Set<string>,
) =>
  terms.flatMap((other) => {
    const namesake =
      other.id === term.id
        ? undefined
        : other.dimensions.find(
            (candidate) =>
              !taken.has(candidate.id) && sameColumn(dimension, candidate),
          );
    return namesake ? [{ term: other, dimension: namesake }] : [];
  });

/** Tier 3: no other component has a column of its type, so nothing to match it with. */
export const isUnmatchable = (
  terms: Term[],
  term: Term,
  dimension: Dimension,
) =>
  terms.length > 1 &&
  !terms.some(
    (other) =>
      other.id !== term.id &&
      other.dimensions.some(({ kind }) => kind === dimension.kind),
  );
