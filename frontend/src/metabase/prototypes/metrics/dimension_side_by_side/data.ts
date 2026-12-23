import type { Kind } from "../explorer_v3/catalog";
import type { Dimension } from "../explorer_v3/dimensions";
import type { MetricDraft } from "../explorer_v3/formula";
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

/** A metric over the Accounts table that already picked its date. */
const accountsMetric = (name: string, side: Term["side"]) =>
  term(
    name,
    name,
    side,
    [
      column(name, "Time", "date"),
      column(name, "Plan", "string"),
      column(name, "Source", "string"),
      column(name, "Country", "country"),
      column(name, "Seats", "number"),
      column(name, "Trial Converted", "boolean"),
    ],
    "metric",
  );

/** The Sample Database's Products columns, reached from another table. */
const sampleProduct = (table: string) => {
  const via = { fk: "Product", table: "Products" };
  return [
    column(table, "Category", "string", via),
    column(table, "Vendor", "string", via),
    column(table, "Price", "number", via),
    column(table, "Rating", "number", via),
    column(table, "Created At", "date", via),
  ];
};

const sampleUser = (table: string) => {
  const via = { fk: "User", table: "People" };
  return [
    column(table, "Source", "string", via),
    column(table, "State", "state", via),
    column(table, "City", "string", via),
    column(table, "Birth Date", "date", via),
    column(table, "Created At", "date", via),
  ];
};

const orderColumns = [
  column("Orders", "Created At", "date"),
  column("Orders", "Quantity", "number"),
  column("Orders", "Total", "number"),
  ...sampleProduct("Orders"),
  ...sampleUser("Orders"),
];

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
    id: "library-cancellations-per-new-account",
    name: "Cancellations per created account (two metrics, two dates)",
    hint: "Stress test: two metrics on one table. Each already picked its date, Canceled At or Created At, so Time matches by itself.",
    terms: [
      accountsMetric("Canceled accounts", "top"),
      accountsMetric("Created accounts", "bottom"),
    ],
  },
  {
    id: "reviews-per-order",
    name: "Reviews per order (look-alike columns)",
    hint: "Stress test: Orders reaches three Created Ats, Reviews two, and there's a Rating that is the review's or the product's. Only the product's matches.",
    terms: [
      term("reviews", "Reviews", "top", [
        column("Reviews", "Created At", "date"),
        column("Reviews", "Rating", "number"),
        column("Reviews", "Reviewer", "string"),
        ...sampleProduct("Reviews"),
      ]),
      term("orders", "Orders", "bottom", orderColumns),
    ],
  },
  {
    id: "net-revenue-per-google-customer",
    name: "Net revenue per Google customer (four terms)",
    hint: "Stress test: three terms repeat the same columns. Created At matches the order's date to the customer's, though orders reach the customer's too.",
    terms: [
      term("revenue", "Revenue", "top", orderColumns),
      term("discounts", "Discounts", "top", orderColumns),
      term("tax", "Tax", "top", orderColumns),
      term("new-customers", "New customers", "bottom", [
        column("People", "Created At", "date"),
        column("People", "Source", "string"),
        column("People", "State", "state"),
        column("People", "City", "string"),
        column("People", "Birth Date", "date"),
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

/** Each table's own date of the same name, like two Created Ats: the time axis. */
const isSameOwnDate = (a: Dimension, b: Dimension) =>
  a.kind === "date" &&
  columnOf(a)?.via === undefined &&
  columnOf(b)?.via === undefined &&
  sameColumn(a, b);

const isSameField = (a: Dimension, b: Dimension) =>
  a.kind === b.kind &&
  columnOf(a) !== undefined &&
  columnOf(a)?.field === columnOf(b)?.field;

/** Strongest first, so a column isn't spent on a weaker match. */
const MATCHERS = [isSameOwnDate, isSameField, sameColumn];

/** Tier 1: a column every component has, under the same name. Matched for the author. */
export function autoMatches(
  terms: Term[],
  taken: Set<string> = new Set(),
): MetricDimension[] {
  const [first, ...others] = terms;
  if (!first) {
    return [];
  }
  const used = new Set(taken);
  const matches = new Map<string, MetricDimension>();
  MATCHERS.forEach((isMatch) =>
    first.dimensions.forEach((dimension) => {
      if (used.has(dimension.id)) {
        return;
      }
      const partners = others.flatMap(
        (other) =>
          other.dimensions.find(
            (candidate) =>
              !used.has(candidate.id) && isMatch(dimension, candidate),
          ) ?? [],
      );
      if (partners.length < others.length) {
        return;
      }
      const columns = [dimension, ...partners];
      columns.forEach(({ id }) => used.add(id));
      matches.set(dimension.id, {
        id: `auto:${dimension.id}`,
        name: columnOf(dimension)?.column ?? dimension.label,
        kind: dimension.kind,
        auto: true,
        members: Object.fromEntries(
          terms.map((term, index) => [term.id, columns[index].id]),
        ),
      });
    }),
  );
  return first.dimensions.flatMap(({ id }) => matches.get(id) ?? []);
}

/**
 * Each term's own date, mapped as one Time dimension when the names differ
 * (Date Received, Timestamp), so every metric over dated terms has a time axis.
 */
export function withTimeDimension(
  terms: Term[],
  dimensions: MetricDimension[],
): MetricDimension[] {
  const ownDates = terms.map((term) =>
    term.dimensions.find(
      (dimension) =>
        dimension.kind === "date" && columnOf(dimension)?.via === undefined,
    ),
  );
  // A row that was just added has a type, but isn't a time axis yet.
  const hasTime = dimensions.some(
    (dimension) => dimension.kind === "date" && !isEmptyDimension(dimension),
  );
  if (
    terms.length === 0 ||
    hasTime ||
    ownDates.some((date) => date === undefined)
  ) {
    return dimensions;
  }
  const time: MetricDimension = {
    id: "time",
    name: "Time",
    kind: "date",
    auto: true,
    members: Object.fromEntries(
      terms.map((term, index) => [term.id, ownDates[index]?.id ?? ""]),
    ),
  };
  return [time, ...dimensions];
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

/** What the mapping needs to know about the measures and metrics in a formula. */
export type TermSource = {
  nameOf: (id: string) => string;
  /** A measure's or a one-table metric's dimensions. */
  dimensionsOf: (id: string) => Dimension[];
  /** The definition of a metric that is itself math over other terms. */
  inner: (id: string) => MetricDraft | null;
  /** The date column a one-table metric counts by. */
  dateOf: (id: string) => string | undefined;
};

/** The dimensions a metric over several terms has: the ones its terms share. */
const sharedDimensions = (terms: Term[]): Dimension[] =>
  withUniqueNames(autoMatches(terms), terms).map(
    ({ id, name, kind, members }) => {
      const fields = new Set(
        terms.flatMap((term) =>
          term.dimensions
            .filter((dimension) => dimension.id === members[term.id])
            .map((dimension) => columnOf(dimension)?.field),
        ),
      );
      const [field] = fields;
      return {
        id,
        label: name,
        kind,
        tier: "field",
        columns: [
          {
            label: name,
            table: "",
            column: name,
            kind,
            field: fields.size === 1 && field ? field : id,
          },
        ],
      };
    },
  );

/** A metric that counts by one date offers it as its Time, and no other date. */
const withOwnTime = (dimensions: Dimension[], date: string | undefined) =>
  date == null
    ? dimensions
    : dimensions.flatMap((dimension) => {
        if (dimension.kind !== "date") {
          return [dimension];
        }
        return dimension.label === date
          ? [{ ...dimension, label: "Time" }]
          : [];
      });

/**
 * A formula's measures and metrics as terms to map, each once. Ids are per
 * term: two measures of one table have the same columns, and each is mapped
 * separately.
 */
export function termsOfFormula(
  { formula }: MetricDraft,
  source: TermSource,
): Term[] {
  const ids = new Set(
    formula.flatMap((token) => (token.kind === "term" ? token.measureId : [])),
  );
  return [...ids].map((termId) => {
    const inner = source.inner(termId);
    const isMetric = inner != null || termId.startsWith("metric:");
    const dimensions = inner
      ? withOwnTime(sharedDimensions(termsOfFormula(inner, source)), inner.date)
      : withOwnTime(source.dimensionsOf(termId), source.dateOf(termId));
    return term(
      termId,
      source.nameOf(termId),
      // Only the older variants show the side of the division.
      "top",
      dimensions.map((dimension) => ({
        ...dimension,
        id: `${termId}/${dimension.id}`,
        // A metric offers its own dimensions, not the columns behind them.
        columns: isMetric
          ? dimension.columns.map((column) => ({
              ...column,
              via: undefined,
              column: dimension.label,
            }))
          : dimension.columns,
      })),
      isMetric ? "metric" : "measure",
    );
  });
}

/**
 * The column each measure in the formula takes for a dimension, in the order the
 * chart reads them. A metric that is math itself stands for its own measures.
 */
export function chartColumnsOf(
  { formula }: MetricDraft,
  members: MetricDimension["members"],
  source: TermSource,
): (string | undefined)[] {
  return formula.flatMap((token) => {
    if (token.kind !== "term") {
      return [];
    }
    const termId = token.measureId;
    // Without the term's prefix from `termsOfFormula`.
    const columnId = members[termId]?.slice(termId.length + 1);
    const inner = source.inner(termId);
    if (!inner) {
      return [columnId];
    }
    const shared = autoMatches(termsOfFormula(inner, source)).find(
      ({ id }) => id === columnId,
    );
    return chartColumnsOf(inner, shared?.members ?? {}, source);
  });
}

/** A new metric's dimensions, with the terms they were mapped for. */
export type NewMetricMapping = {
  terms: Term[];
  dimensions: MetricDimension[];
};

export const isEmptyDimension = ({ members }: MetricDimension) =>
  Object.keys(members).length === 0;

const isFullyMapped = (dimension: MetricDimension, terms: Term[]) =>
  terms.every(({ id }) => dimension.members[id] != null);

/** Why the metric can't be saved yet; rows with no columns are ignored. */
export function mappingProblem({
  terms,
  dimensions,
}: NewMetricMapping): string | undefined {
  const rows = dimensions.filter((dimension) => !isEmptyDimension(dimension));
  if (rows.some((dimension) => !isFullyMapped(dimension, terms))) {
    return "Map every dimension in all terms, or remove it";
  }
  return rows.some(({ name }) => name.trim() === "")
    ? "Name every dimension"
    : undefined;
}

/** Automatic names used twice say which foreign key they're from: "User Created At". */
function withUniqueNames(
  dimensions: MetricDimension[],
  terms: Term[],
): MetricDimension[] {
  const [first] = terms;
  return dimensions.map((dimension) => {
    const isRepeated = dimensions.some(
      ({ id, name }) => id !== dimension.id && name === dimension.name,
    );
    const source = first?.dimensions.find(
      ({ id }) => id === dimension.members[first.id],
    );
    const column = source && columnOf(source);
    return dimension.auto && isRepeated && column?.via
      ? { ...dimension, name: `${column.via} ${column.column}` }
      : dimension;
  });
}

const columnIdsOf = (dimensions: MetricDimension[]) =>
  new Set(dimensions.flatMap(({ members }) => Object.values(members)));

/**
 * The mapping after the formula changed. Automatic matches are made again for
 * the new terms, without the ones the author removed. The author's own stay:
 * they lose the removed terms' columns, and an added term joins with the same
 * column, or is left for the author to map.
 */
export function remapDimensions(
  previous: NewMetricMapping | undefined,
  terms: Term[],
): NewMetricMapping {
  if (!previous) {
    return {
      terms,
      dimensions: withUniqueNames(
        withTimeDimension(terms, autoMatches(terms)),
        terms,
      ),
    };
  }
  const previousColumns = columnIdsOf(previous.dimensions);
  const removedColumns = new Set(
    [
      ...columnIdsOf(
        withTimeDimension(previous.terms, autoMatches(previous.terms)),
      ),
    ].filter((id) => !previousColumns.has(id)),
  );

  const used = columnIdsOf(previous.dimensions.filter(({ auto }) => !auto));
  const authored = previous.dimensions
    .filter(({ auto }) => !auto)
    .flatMap((dimension): MetricDimension[] => {
      if (isEmptyDimension(dimension)) {
        return [dimension];
      }
      const columns = previous.terms.flatMap((term) =>
        term.dimensions.filter(({ id }) => id === dimension.members[term.id]),
      );
      const findColumn = (term: Term) => {
        const isKnownTerm = previous.terms.some(({ id }) => id === term.id);
        if (isKnownTerm) {
          return dimension.members[term.id];
        }
        const candidates = term.dimensions.filter(({ id }) => !used.has(id));
        return MATCHERS.flatMap((isMatch) =>
          candidates.filter((candidate) =>
            columns.some((column) => isMatch(column, candidate)),
          ),
        )[0]?.id;
      };
      const members = Object.fromEntries(
        terms.flatMap((term) => {
          const id = findColumn(term);
          return id ? [[term.id, id]] : [];
        }),
      );
      Object.values(members).forEach((id) => used.add(id));
      const remapped = { ...dimension, members };
      return isEmptyDimension(remapped) ? [] : [remapped];
    });

  // The Time row is made again, so a new term's date joins it, unless the
  // author removed it or made a date row of their own.
  const matched = withTimeDimension(terms, [
    ...authored,
    ...autoMatches(terms, used),
  ]).filter(
    (match) =>
      match.auto &&
      !Object.values(match.members).some((id) => removedColumns.has(id)) &&
      !authored.some(({ id }) => id === match.id),
  );

  // The author's order holds for the dimensions that were there before.
  const positionOf = ({ id, members }: MetricDimension) => {
    const columnIds = Object.values(members);
    const index = previous.dimensions.findIndex(
      (other) =>
        other.id === id ||
        Object.values(other.members).some((other) => columnIds.includes(other)),
    );
    return index < 0 ? previous.dimensions.length : index;
  };
  const dimensions = [...authored, ...matched].toSorted(
    (a, b) => positionOf(a) - positionOf(b),
  );
  return { terms, dimensions: withUniqueNames(dimensions, terms) };
}
