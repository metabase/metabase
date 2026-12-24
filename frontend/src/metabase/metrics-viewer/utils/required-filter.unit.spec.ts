import { createMockMetadata } from "__support__/metadata";
import {
  AFTER_RULE,
  BEFORE_RULE,
  RULE_SET_AT,
} from "metabase/querying/required-filter/test-utils";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import * as LibMetric from "metabase-lib/metric";
import type { FieldId, TableRequiredFilterDefault } from "metabase-types/api";
import {
  createMockDatabase,
  createMockField,
  createMockMeasure,
  createMockMetricDimension,
  createMockTable,
} from "metabase-types/api/mocks";

import { findFilterDimensionById } from "./dimension-lookup";
import {
  addRequiredFilter,
  getRequiredFilterViolation,
  isLockedRequiredFilter,
  withRequiredFilterDefault,
} from "./required-filter";

const DATABASE_ID = 1;
const TABLE_ID = 10;
const MEASURE_ID = 20;

const FIELDS = {
  text: { id: 101, effective_type: "type/Text", semantic_type: null },
  number: { id: 102, effective_type: "type/Integer", semantic_type: null },
  coordinate: {
    id: 103,
    effective_type: "type/Float",
    semantic_type: "type/Latitude",
  },
  boolean: { id: 104, effective_type: "type/Boolean", semantic_type: null },
  datetime: { id: 105, effective_type: "type/DateTime", semantic_type: null },
  date: { id: 106, effective_type: "type/Date", semantic_type: null },
  time: { id: 107, effective_type: "type/Time", semantic_type: null },
} as const;

type FieldKind = keyof typeof FIELDS;

const dimensionId = (fieldId: FieldId) =>
  `00000000-0000-4000-8000-000000000${fieldId}`;

type SetupOpts = {
  kind?: FieldKind;
  defaultValue?: TableRequiredFilterDefault | null;
  createdAt?: string;
  /** Leaves the Measure with no dimension on any field. */
  hasDimensions?: boolean;
  hasRule?: boolean;
  /** Leaves the Measure with a definition that cannot be compiled. */
  hasDefinition?: boolean;
  /** Gives every dimension this type, which can differ from its field's. */
  dimensionType?: string;
};

function setup({
  kind = "datetime",
  defaultValue = null,
  createdAt = AFTER_RULE,
  hasDimensions = true,
  hasRule = true,
  hasDefinition = true,
  dimensionType,
}: SetupOpts = {}) {
  const fields = Object.values(FIELDS).map((field) =>
    createMockField({
      id: field.id,
      table_id: TABLE_ID,
      name: `FIELD_${field.id}`,
      display_name: `Field ${field.id}`,
      base_type: field.effective_type,
      effective_type: field.effective_type,
      semantic_type: field.semantic_type,
    }),
  );
  const table = createMockTable({
    id: TABLE_ID,
    db_id: DATABASE_ID,
    fields,
    required_filter_field_id: hasRule ? FIELDS[kind].id : null,
    required_filter_default: defaultValue,
    required_filter_set_at: RULE_SET_AT,
  });
  const database = createMockDatabase({ id: DATABASE_ID, tables: [table] });
  const tableProvider = Lib.metadataProvider(
    DATABASE_ID,
    createMockMetadata({ databases: [database] }),
  );
  const countQuery = Lib.createTestQuery(tableProvider, {
    stages: [
      {
        source: { type: "table", id: TABLE_ID },
        aggregations: [{ type: "operator", operator: "count", args: [] }],
      },
    ],
  });
  const measure = createMockMeasure({
    id: MEASURE_ID,
    table_id: TABLE_ID,
    created_at: createdAt,
    ...(hasDefinition && { definition: Lib.toJsQuery(countQuery) }),
    dimensions: hasDimensions
      ? Object.values(FIELDS).map((field) =>
          createMockMetricDimension({
            id: dimensionId(field.id),
            display_name: `Field ${field.id}`,
            effective_type: dimensionType ?? field.effective_type,
            semantic_type: field.semantic_type,
          }),
        )
      : [],
    dimension_mappings: hasDimensions
      ? Object.values(FIELDS).map((field) => ({
          type: "table",
          table_id: TABLE_ID,
          dimension_id: dimensionId(field.id),
          target: ["field", {}, field.id],
        }))
      : [],
  });
  const provider = LibMetric.metadataProvider(
    createMockMetadata({ databases: [database], measures: [measure] }),
  );
  const definition = LibMetric.fromMeasureMetadata(
    provider,
    checkNotNull(LibMetric.measureMetadata(provider, MEASURE_ID)),
  );

  return { definition, fieldId: FIELDS[kind].id };
}

const sentFilters = (definition: LibMetric.MetricDefinition) =>
  (LibMetric.toJsMetricDefinition(definition).filters ?? []).map(
    ({ filter }) => filter,
  );

describe("getRequiredFilterViolation", () => {
  it("returns the violation of a Measure that is newer than the rule", () => {
    const { definition, fieldId } = setup();

    const found = getRequiredFilterViolation(definition);

    expect(
      found &&
        Lib.displayInfo(found.query, 0, found.violation.column).displayName,
    ).toBe(`Field ${fieldId}`);
  });

  it("does not compile a Measure of a Table with no rule", () => {
    const { definition } = setup({ hasRule: false, hasDefinition: false });

    expect(getRequiredFilterViolation(definition)).toBeNull();
  });

  it("returns null for a Measure that is older than the rule", () => {
    const { definition } = setup({ createdAt: BEFORE_RULE });

    expect(getRequiredFilterViolation(definition)).toBeNull();
  });
});

describe("addRequiredFilter", () => {
  it("returns null when no dimension is mapped to the column", () => {
    const { definition } = setup({ hasDimensions: false, kind: "number" });
    const { query, violation } = checkNotNull(
      getRequiredFilterViolation(definition),
    );

    const filter = Lib.numberFilterClause({
      operator: "=",
      column: violation.column,
      values: [1],
    });

    expect(
      addRequiredFilter(definition, query, violation.column, filter),
    ).toBeNull();
  });

  it("returns null for a filter that cannot be read back", () => {
    const { definition } = setup({
      kind: "text",
      dimensionType: "type/Integer",
    });
    const { query, violation } = checkNotNull(
      getRequiredFilterViolation(definition),
    );

    const filter = Lib.stringFilterClause({
      operator: "is-empty",
      column: violation.column,
      values: [],
      options: {},
    });

    expect(
      addRequiredFilter(definition, query, violation.column, filter),
    ).toBeNull();
  });

  it("returns null for a filter on a pair of columns", () => {
    const { definition } = setup({ kind: "coordinate" });
    const { query, violation } = checkNotNull(
      getRequiredFilterViolation(definition),
    );

    const filter = Lib.coordinateFilterClause({
      operator: "inside",
      column: violation.column,
      longitudeColumn: violation.column,
      values: [1, 2, 3, 4],
    });

    expect(
      addRequiredFilter(definition, query, violation.column, filter),
    ).toBeNull();
  });
});

type DefaultCase = [
  name: string,
  kind: FieldKind,
  defaultValue: Omit<TableRequiredFilterDefault, "type">,
  /** The operator, options and arguments of the clause that is sent, or null when the viewer cannot express it. */
  sent: [operator: string, options: object, ...args: unknown[]] | null,
];

const NO_OPTIONS = {};

const CASES: DefaultCase[] = [
  ["text =", "text", { operator: "=", args: ["a"] }, ["=", NO_OPTIONS, "a"]],
  ["text !=", "text", { operator: "!=", args: ["a"] }, ["!=", NO_OPTIONS, "a"]],
  [
    "text in",
    "text",
    { operator: "in", args: ["a", "b"] },
    ["=", NO_OPTIONS, "a", "b"],
  ],
  [
    "text not-in",
    "text",
    { operator: "not-in", args: ["a", "b"] },
    ["!=", NO_OPTIONS, "a", "b"],
  ],
  [
    "text contains",
    "text",
    { operator: "contains", args: ["a"], options: { "case-sensitive": false } },
    ["contains", { "case-sensitive": false }, "a"],
  ],
  [
    "text does-not-contain",
    "text",
    {
      operator: "does-not-contain",
      args: ["a"],
      options: { "case-sensitive": false },
    },
    ["does-not-contain", { "case-sensitive": false }, "a"],
  ],
  [
    "text starts-with",
    "text",
    {
      operator: "starts-with",
      args: ["a"],
      options: { "case-sensitive": false },
    },
    ["starts-with", { "case-sensitive": false }, "a"],
  ],
  [
    "text ends-with",
    "text",
    {
      operator: "ends-with",
      args: ["a"],
      options: { "case-sensitive": false },
    },
    ["ends-with", { "case-sensitive": false }, "a"],
  ],
  [
    "text contains, no options",
    "text",
    { operator: "contains", args: ["a"] },
    ["contains", { "case-sensitive": true }, "a"],
  ],
  [
    "text contains, case-sensitive",
    "text",
    { operator: "contains", args: ["a"], options: { "case-sensitive": true } },
    ["contains", { "case-sensitive": true }, "a"],
  ],
  [
    "text is-empty",
    "text",
    { operator: "is-empty", args: [] },
    ["is-empty", NO_OPTIONS],
  ],
  [
    "text not-empty",
    "text",
    { operator: "not-empty", args: [] },
    ["not-empty", NO_OPTIONS],
  ],
  ["text is-null", "text", { operator: "is-null", args: [] }, null],
  ["text not-null", "text", { operator: "not-null", args: [] }, null],
  ["number =", "number", { operator: "=", args: [1] }, ["=", NO_OPTIONS, 1]],
  ["number !=", "number", { operator: "!=", args: [1] }, ["!=", NO_OPTIONS, 1]],
  [
    "number in",
    "number",
    { operator: "in", args: [1, 2] },
    ["=", NO_OPTIONS, 1, 2],
  ],
  [
    "number not-in",
    "number",
    { operator: "not-in", args: [1, 2] },
    ["!=", NO_OPTIONS, 1, 2],
  ],
  ["number >", "number", { operator: ">", args: [1] }, [">", NO_OPTIONS, 1]],
  ["number >=", "number", { operator: ">=", args: [1] }, [">=", NO_OPTIONS, 1]],
  ["number <", "number", { operator: "<", args: [1] }, ["<", NO_OPTIONS, 1]],
  ["number <=", "number", { operator: "<=", args: [1] }, ["<=", NO_OPTIONS, 1]],
  [
    "number between",
    "number",
    { operator: "between", args: [1, 2] },
    ["between", NO_OPTIONS, 1, 2],
  ],
  [
    "number is-null",
    "number",
    { operator: "is-null", args: [] },
    ["is-null", NO_OPTIONS],
  ],
  [
    "number not-null",
    "number",
    { operator: "not-null", args: [] },
    ["not-null", NO_OPTIONS],
  ],
  [
    "coordinate =",
    "coordinate",
    { operator: "=", args: [10] },
    ["=", NO_OPTIONS, 10],
  ],
  [
    "coordinate >",
    "coordinate",
    { operator: ">", args: [10] },
    [">", NO_OPTIONS, 10],
  ],
  [
    "coordinate between",
    "coordinate",
    { operator: "between", args: [10, 20] },
    ["between", NO_OPTIONS, 10, 20],
  ],
  [
    "boolean =",
    "boolean",
    { operator: "=", args: [true] },
    ["=", NO_OPTIONS, true],
  ],
  [
    "boolean is-null",
    "boolean",
    { operator: "is-null", args: [] },
    ["is-null", NO_OPTIONS],
  ],
  [
    "date =",
    "date",
    { operator: "=", args: ["2026-01-01"] },
    ["=", NO_OPTIONS, "2026-01-01"],
  ],
  [
    "date >",
    "date",
    { operator: ">", args: ["2026-01-01"] },
    [">", NO_OPTIONS, "2026-01-01"],
  ],
  [
    "date <",
    "date",
    { operator: "<", args: ["2026-01-01"] },
    ["<", NO_OPTIONS, "2026-01-01"],
  ],
  [
    "date between",
    "date",
    { operator: "between", args: ["2026-01-01", "2026-02-01"] },
    ["between", NO_OPTIONS, "2026-01-01", "2026-02-01"],
  ],
  [
    "datetime =",
    "datetime",
    { operator: "=", args: ["2026-01-01T10:30:00"] },
    ["=", NO_OPTIONS, "2026-01-01T10:30:00"],
  ],
  [
    "datetime >",
    "datetime",
    { operator: ">", args: ["2026-01-01T10:30:00"] },
    [">", NO_OPTIONS, "2026-01-01T10:30:00"],
  ],
  [
    "datetime <",
    "datetime",
    { operator: "<", args: ["2026-01-01T10:30:00"] },
    ["<", NO_OPTIONS, "2026-01-01T10:30:00"],
  ],
  [
    "datetime between",
    "datetime",
    {
      operator: "between",
      args: ["2026-01-01T10:30:00", "2026-02-01T11:45:00"],
    },
    ["between", NO_OPTIONS, "2026-01-01T10:30:00", "2026-02-01T11:45:00"],
  ],
  [
    "datetime = a date",
    "datetime",
    { operator: "=", args: ["2026-01-01"] },
    ["=", NO_OPTIONS, "2026-01-01"],
  ],
  [
    "datetime time-interval",
    "datetime",
    { operator: "time-interval", args: [-30, "day"] },
    ["time-interval", NO_OPTIONS, -30, "day"],
  ],
  [
    "date time-interval",
    "date",
    { operator: "time-interval", args: [-3, "month"] },
    ["time-interval", NO_OPTIONS, -3, "month"],
  ],
  [
    "datetime time-interval, include-current",
    "datetime",
    {
      operator: "time-interval",
      args: [-30, "day"],
      options: { "include-current": true },
    },
    ["time-interval", { "include-current": true }, -30, "day"],
  ],
  [
    "datetime relative-time-interval",
    "datetime",
    { operator: "relative-time-interval", args: [-30, "day", -7, "day"] },
    ["time-interval", { "offset-value": -7, "offset-unit": "day" }, -30, "day"],
  ],
  [
    "datetime is-null",
    "datetime",
    { operator: "is-null", args: [] },
    ["is-null", NO_OPTIONS],
  ],
  [
    "datetime not-null",
    "datetime",
    { operator: "not-null", args: [] },
    ["not-null", NO_OPTIONS],
  ],
  [
    "time >",
    "time",
    { operator: ">", args: ["10:30:00"] },
    [">", NO_OPTIONS, "10:30"],
  ],
  [
    "time <",
    "time",
    { operator: "<", args: ["10:30:00"] },
    ["<", NO_OPTIONS, "10:30"],
  ],
  [
    "time between",
    "time",
    { operator: "between", args: ["10:30:00", "11:45:00"] },
    ["between", NO_OPTIONS, "10:30", "11:45"],
  ],
  [
    "coordinate !=",
    "coordinate",
    { operator: "!=", args: [10] },
    ["!=", NO_OPTIONS, 10],
  ],
  [
    "coordinate >=",
    "coordinate",
    { operator: ">=", args: [10] },
    [">=", NO_OPTIONS, 10],
  ],
  [
    "coordinate <=",
    "coordinate",
    { operator: "<=", args: [10] },
    ["<=", NO_OPTIONS, 10],
  ],
  [
    "coordinate is-null",
    "coordinate",
    { operator: "is-null", args: [] },
    ["is-null", NO_OPTIONS],
  ],
  [
    "boolean not-null",
    "boolean",
    { operator: "not-null", args: [] },
    ["not-null", NO_OPTIONS],
  ],
  [
    "date is-null",
    "date",
    { operator: "is-null", args: [] },
    ["is-null", NO_OPTIONS],
  ],
  [
    "date not-null",
    "date",
    { operator: "not-null", args: [] },
    ["not-null", NO_OPTIONS],
  ],
  [
    "time is-null",
    "time",
    { operator: "is-null", args: [] },
    ["is-null", NO_OPTIONS],
  ],
  [
    "time not-null",
    "time",
    { operator: "not-null", args: [] },
    ["not-null", NO_OPTIONS],
  ],
];

describe("withRequiredFilterDefault", () => {
  const defaultSetup = (kind: FieldKind, defaultValue: DefaultCase[2]) =>
    setup({ kind, defaultValue: { type: "filter", ...defaultValue } });

  it.each(CASES.filter(([, , , sent]) => sent !== null))(
    "%s",
    (_name, kind, defaultValue, sent) => {
      const { definition, fieldId } = defaultSetup(kind, defaultValue);
      const [operator, options, ...args] = checkNotNull(sent);

      const result = withRequiredFilterDefault(definition);

      expect(sentFilters(result)).toEqual([
        [
          operator,
          expect.objectContaining(options),
          ["dimension", expect.anything(), dimensionId(fieldId)],
          ...args,
        ],
      ]);
      expect(getRequiredFilterViolation(result)).toBeNull();
    },
  );

  it.each(CASES.filter(([, , , sent]) => sent === null))(
    "%s cannot be expressed, so the Measure keeps no filter",
    (_name, kind, defaultValue) => {
      const { definition } = defaultSetup(kind, defaultValue);

      expect(withRequiredFilterDefault(definition)).toBe(definition);
    },
  );

  it("leaves a Measure that is older than the rule as it is", () => {
    const { definition } = setup({
      createdAt: BEFORE_RULE,
      defaultValue: {
        type: "filter",
        operator: "time-interval",
        args: [-30, "day"],
      },
    });

    expect(withRequiredFilterDefault(definition)).toBe(definition);
  });

  it("leaves a Measure as it is when the rule has no default value", () => {
    const { definition } = setup();

    expect(withRequiredFilterDefault(definition)).toBe(definition);
  });
});

describe("isLockedRequiredFilter", () => {
  const defaultValue: TableRequiredFilterDefault = {
    type: "filter",
    operator: "time-interval",
    args: [-30, "day"],
  };

  it("locks the sole filter on a newer Measure's required field", () => {
    const { definition } = setup({ defaultValue });
    const withDefault = withRequiredFilterDefault(definition);
    const [filter] = LibMetric.filters(withDefault);

    expect(isLockedRequiredFilter(withDefault, filter)).toBe(true);
  });

  it("does not lock either filter when two filters cover the required field", () => {
    const { definition, fieldId } = setup({ defaultValue });
    const withDefault = withRequiredFilterDefault(definition);
    const dim = checkNotNull(
      findFilterDimensionById(withDefault, dimensionId(fieldId)),
    );
    const secondClause = LibMetric.relativeDateFilterClause({
      dimension: dim,
      value: -7,
      unit: "day",
      offsetValue: null,
      offsetUnit: null,
      options: {},
    });
    const withTwo = LibMetric.filter(withDefault, secondClause);
    const [first, second] = LibMetric.filters(withTwo);

    expect(isLockedRequiredFilter(withTwo, first)).toBe(false);
    expect(isLockedRequiredFilter(withTwo, second)).toBe(false);
  });

  it("does not lock a filter on a non-required field", () => {
    const { definition } = setup({ defaultValue });
    const withDefault = withRequiredFilterDefault(definition);
    const otherDim = checkNotNull(
      findFilterDimensionById(withDefault, dimensionId(FIELDS.number.id)),
    );
    const otherClause = LibMetric.numberFilterClause({
      operator: "=",
      dimension: otherDim,
      values: [42],
    });
    const withBoth = LibMetric.filter(withDefault, otherClause);
    const [requiredFilter, otherFilter] = LibMetric.filters(withBoth);

    expect(isLockedRequiredFilter(withBoth, requiredFilter)).toBe(true);
    expect(isLockedRequiredFilter(withBoth, otherFilter)).toBe(false);
  });

  it("does not lock a filter on an older exempt Measure", () => {
    const { definition, fieldId } = setup({
      createdAt: BEFORE_RULE,
      defaultValue,
    });
    const dim = checkNotNull(
      findFilterDimensionById(definition, dimensionId(fieldId)),
    );
    const withFilter = LibMetric.filter(
      definition,
      LibMetric.relativeDateFilterClause({
        dimension: dim,
        value: -30,
        unit: "day",
        offsetValue: null,
        offsetUnit: null,
        options: {},
      }),
    );
    const [filter] = LibMetric.filters(withFilter);

    expect(isLockedRequiredFilter(withFilter, filter)).toBe(false);
  });

  it("does not lock when the table has no required filter rule", () => {
    const { definition, fieldId } = setup({ hasRule: false });
    const dim = checkNotNull(
      findFilterDimensionById(definition, dimensionId(fieldId)),
    );
    const withFilter = LibMetric.filter(
      definition,
      LibMetric.relativeDateFilterClause({
        dimension: dim,
        value: -30,
        unit: "day",
        offsetValue: null,
        offsetUnit: null,
        options: {},
      }),
    );
    const [filter] = LibMetric.filters(withFilter);

    expect(isLockedRequiredFilter(withFilter, filter)).toBe(false);
  });
});
