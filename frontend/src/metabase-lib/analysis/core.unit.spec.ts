import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import type {
  CohortsReturnRule,
  DatetimeUnit,
  JsProductAnalysis,
  ProductAnalyticsKind,
  RowValue,
  Segment,
  TableId,
} from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockSegment,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PEOPLE_ID,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isJsProductAnalysis, isObject } from "metabase-types/guards";

import * as LibAnalysis from "./core";
import type {
  Analysis,
  AnalysisChanges,
  AnalysisDateRange,
  AnalysisDrill,
  AnalysisEvent,
  CohortsAnalysisDisplayInfo,
  HabitAnalysisDisplayInfo,
} from "./types";

const STAGE_INDEX = -1;

const createProvider = (segments: Segment[] = []) =>
  createMetadataProvider({
    metadata: createMockMetadata({
      databases: [
        createSampleDatabase({
          features: [
            ...COMMON_DATABASE_FEATURES,
            ...LibAnalysis.requiredFeatures("cohorts"),
          ],
          tables: [
            createOrdersTable({
              segments,
              event_settings: {
                "columns.person": "USER_ID",
                "columns.timestamp": "CREATED_AT",
              },
            }),
            createPeopleTable({
              event_settings: {
                "columns.person": "ID",
                "columns.timestamp": "CREATED_AT",
                "columns.session": "SOURCE",
              },
            }),
            createProductsTable(),
          ],
        }),
      ],
    }),
  });

const PROVIDER = createProvider();

type SetupOpts = {
  kind?: ProductAnalyticsKind;
  metadataProvider?: Lib.MetadataProvider;
  tableId?: TableId;
  changes?: AnalysisChanges;
};

const setup = ({
  kind = "habit",
  metadataProvider = PROVIDER,
  tableId = ORDERS_ID,
  changes = {},
}: SetupOpts = {}): Analysis =>
  LibAnalysis.updateAnalysis(
    LibAnalysis.fromTableMetadata(
      metadataProvider,
      checkNotNull(Lib.tableMetadata(metadataProvider, tableId)),
      kind,
    ),
    changes,
  );

const getHabitInfo = (analysis: Analysis): HabitAnalysisDisplayInfo => {
  const info = LibAnalysis.displayInfo(analysis);
  if (info.kind !== "habit") {
    throw new Error(`Not a Habit analysis: ${info.kind}`);
  }
  return info;
};

const findColumn = (query: Lib.Query, name: string): Lib.ColumnMetadata =>
  checkNotNull(
    Lib.returnedColumns(query, STAGE_INDEX).find(
      (column) => Lib.displayInfo(query, STAGE_INDEX, column).name === name,
    ),
  );

const getColumnKey = (query: Lib.Query, name: string): Lib.ColumnUniqueKey =>
  Lib.columnUniqueKey(findColumn(query, name));

const PAST_30_DAYS: AnalysisDateRange = {
  type: "relative",
  value: -30,
  unit: "day",
  options: {},
};

const PAST_90_DAYS: AnalysisDateRange = {
  type: "relative",
  value: -90,
  unit: "day",
  options: {},
};

const PAST_13_WEEKS: AnalysisDateRange = {
  type: "relative",
  value: -13,
  unit: "week",
  options: {},
};

const ORDERS_QUERY = LibAnalysis.eventQuery(setup());
const PEOPLE_QUERY = LibAnalysis.eventQuery(setup({ tableId: PEOPLE_ID }));

const getFilter = (minimumTotal: number): Lib.FilterClause => {
  const query = Lib.filter(
    ORDERS_QUERY,
    STAGE_INDEX,
    Lib.numberFilterClause({
      operator: ">",
      column: findColumn(ORDERS_QUERY, "TOTAL"),
      values: [minimumTotal],
    }),
  );
  return checkNotNull(Lib.filters(query, STAGE_INDEX)[0]);
};

const getEvent = (minimumTotal: number): AnalysisEvent => ({
  name: null,
  conditions: [getFilter(minimumTotal)],
});

const getBreakout = (
  longDisplayName: string,
  temporalUnit?: DatetimeUnit,
): Lib.BreakoutClause => {
  const column = checkNotNull(
    Lib.breakoutableColumns(ORDERS_QUERY, STAGE_INDEX).find(
      (column) =>
        Lib.displayInfo(ORDERS_QUERY, STAGE_INDEX, column).longDisplayName ===
        longDisplayName,
    ),
  );
  const bucket =
    temporalUnit !== undefined
      ? Lib.availableTemporalBuckets(ORDERS_QUERY, STAGE_INDEX, column).find(
          (bucket) =>
            Lib.displayInfo(ORDERS_QUERY, STAGE_INDEX, bucket).shortName ===
            temporalUnit,
        )
      : undefined;
  const query = Lib.breakout(
    ORDERS_QUERY,
    STAGE_INDEX,
    bucket !== undefined ? Lib.withTemporalBucket(column, bucket) : column,
  );
  return checkNotNull(Lib.breakouts(query, STAGE_INDEX)[0]);
};

/** A drill into the bar for `periods` of the analysis's chart. */
const getDrill = (
  analysis: Analysis,
  periods: RowValue,
  group?: RowValue,
): AnalysisDrill => {
  const query = LibAnalysis.buildQuery(analysis);
  const dimensions = [
    { column: getColumnKey(query, "__mb_periods"), value: periods },
  ];
  if (group !== undefined) {
    dimensions.push({
      column: getColumnKey(query, "__mb_breakout"),
      value: group,
    });
  }
  return { type: "actors", dimensions };
};

/** A drill into a cell of a Cohorts analysis's table. */
const getCohortDrill = (analysis: Analysis, offset = 2): AnalysisDrill => {
  const query = LibAnalysis.buildQuery(analysis);
  return {
    type: "actors",
    dimensions: [
      {
        column: getColumnKey(query, "__mb_cohort"),
        value: "2026-01-04T00:00:00Z",
      },
      { column: getColumnKey(query, "__mb_offset"), value: offset },
    ],
  };
};

const getClauseNames = (
  query: Lib.Query,
  stageIndex: number,
  clauses: Lib.Clause[],
) =>
  clauses.map(
    (clause) => Lib.displayInfo(query, stageIndex, clause).displayName,
  );

const getFilterNames = (query: Lib.Query) =>
  getClauseNames(query, STAGE_INDEX, Lib.filters(query, STAGE_INDEX));

/** The analysis's JSON, through text and back. */
const toJsonText = (jsAnalysis: JsProductAnalysis): JsProductAnalysis => {
  const parsed: unknown = JSON.parse(JSON.stringify(jsAnalysis));
  if (!isJsProductAnalysis(parsed)) {
    throw new Error("Not an analysis");
  }
  return parsed;
};

/** The analysis's JSON without some of its keys. */
const withoutKeys = (
  jsAnalysis: JsProductAnalysis,
  keys: string[],
): JsProductAnalysis => {
  const parsed: unknown = JSON.parse(JSON.stringify(jsAnalysis));
  const value = isObject(parsed)
    ? Object.fromEntries(
        Object.entries(parsed).filter(([key]) => !keys.includes(key)),
      )
    : parsed;
  if (!isJsProductAnalysis(value)) {
    throw new Error("Not an analysis");
  }
  return value;
};

const areBuiltQueriesEqual = (analysis1: Analysis, analysis2: Analysis) =>
  Lib.areQueriesEqual(
    Lib.toJsQuery(LibAnalysis.buildQuery(analysis1)),
    Lib.toJsQuery(LibAnalysis.buildQuery(analysis2)),
  );

describe("fromTableMetadata", () => {
  it("gives every setting its default, with the table's role columns", () => {
    expect(LibAnalysis.displayInfo(setup())).toEqual({
      kind: "habit",
      date_range: PAST_90_DAYS,
      counting: "person",
      granularity: "day",
      "columns.person": getColumnKey(ORDERS_QUERY, "USER_ID"),
      "columns.timestamp": getColumnKey(ORDERS_QUERY, "CREATED_AT"),
      breakout: null,
      drill: null,
      "display.settings": {},
      "display.colors": {},
      "habit.active": null,
      "habit.values": "count",
    });
  });

  it("gives every Cohorts setting its default", () => {
    expect(LibAnalysis.displayInfo(setup({ kind: "cohorts" }))).toEqual({
      kind: "cohorts",
      date_range: PAST_13_WEEKS,
      counting: "person",
      granularity: "week",
      "columns.person": getColumnKey(ORDERS_QUERY, "USER_ID"),
      "columns.timestamp": getColumnKey(ORDERS_QUERY, "CREATED_AT"),
      drill: null,
      "display.settings": {},
      "display.colors": {},
      "cohorts.start": null,
      "cohorts.return": null,
      "cohorts.return_rule": "exactly",
      "cohorts.show_empty_periods": false,
      "cohorts.view": "table",
      "cohorts.lines": null,
      "cohorts.x_axis": null,
      "cohorts.values": "percent",
      breakout: null,
    });
  });

  it("gives every Lifecycle setting its default, with the table's session column", () => {
    expect(
      LibAnalysis.displayInfo(setup({ kind: "lifecycle", tableId: PEOPLE_ID })),
    ).toEqual({
      kind: "lifecycle",
      date_range: PAST_13_WEEKS,
      counting: "person",
      granularity: "week",
      "columns.person": getColumnKey(PEOPLE_QUERY, "ID"),
      "columns.timestamp": getColumnKey(PEOPLE_QUERY, "CREATED_AT"),
      "columns.session": getColumnKey(PEOPLE_QUERY, "SOURCE"),
      breakout: null,
      drill: null,
      "display.settings": {},
      "display.colors": {},
      "lifecycle.active": null,
      "lifecycle.shown": ["new", "returning", "resurrected", "dormant"],
    });
  });

  it("gives a Lifecycle analysis no session column when the table has none", () => {
    expect(LibAnalysis.displayInfo(setup({ kind: "lifecycle" }))).toMatchObject(
      { "columns.session": null },
    );
  });

  it("gives an analysis without filters", () => {
    expect(getFilterNames(LibAnalysis.filterQuery(setup()))).toEqual([]);
  });
});

describe("toJsAnalysis and fromJsAnalysis", () => {
  it("keep every setting through a round trip", () => {
    const analysis = setup({
      changes: {
        granularity: "week",
        date_range: PAST_30_DAYS,
        filters: [getFilter(100)],
        breakout: getBreakout("Product → Category"),
        "habit.active": getEvent(200),
        "habit.values": "percent",
        "display.colors": { series: "accent1" },
      },
    });
    const withDrill = LibAnalysis.updateAnalysis(analysis, {
      drill: getDrill(analysis, 6, "Gadget"),
    });
    const jsAnalysis = LibAnalysis.toJsAnalysis(withDrill);

    expect(
      LibAnalysis.toJsAnalysis(
        LibAnalysis.fromJsAnalysis(PROVIDER, jsAnalysis),
      ),
    ).toEqual(jsAnalysis);
  });

  it("keep every Cohorts setting through JSON text", () => {
    const analysis = setup({
      kind: "cohorts",
      changes: {
        granularity: "month",
        date_range: PAST_30_DAYS,
        filters: [getFilter(100)],
        "cohorts.start": { ...getEvent(200), name: "Big order" },
        "cohorts.return": getEvent(300),
        "cohorts.return_rule": "or-later",
        "cohorts.show_empty_periods": true,
        "cohorts.view": "curves",
        "cohorts.lines": "average",
        "cohorts.x_axis": "date",
        "cohorts.values": "count",
        breakout: getBreakout("Product → Category"),
        "display.settings": { "cohort.density": "compact" },
      },
    });
    const jsAnalysis = LibAnalysis.toJsAnalysis(
      LibAnalysis.updateAnalysis(analysis, { drill: getCohortDrill(analysis) }),
    );

    expect(
      LibAnalysis.toJsAnalysis(
        LibAnalysis.fromJsAnalysis(PROVIDER, toJsonText(jsAnalysis)),
      ),
    ).toEqual(jsAnalysis);
  });

  it("keep every Lifecycle setting through JSON text", () => {
    const jsAnalysis = LibAnalysis.toJsAnalysis(
      setup({
        kind: "lifecycle",
        changes: {
          counting: "session",
          granularity: "month",
          date_range: PAST_30_DAYS,
          filters: [getFilter(100)],
          breakout: getBreakout("Product → Category"),
          "columns.session": getColumnKey(ORDERS_QUERY, "PRODUCT_ID"),
          "lifecycle.active": getEvent(200),
          "lifecycle.shown": ["new", "dormant"],
          "display.colors": { "state.new": "accent1" },
        },
      }),
    );
    const analysis = LibAnalysis.fromJsAnalysis(
      PROVIDER,
      toJsonText(jsAnalysis),
    );

    expect(LibAnalysis.toJsAnalysis(analysis)).toEqual(jsAnalysis);
    expect(LibAnalysis.displayInfo(analysis)).toMatchObject({
      counting: "session",
      "lifecycle.shown": ["new", "dormant"],
    });
  });

  it("fill in the settings a saved Cohorts analysis can leave out", () => {
    const jsAnalysis = LibAnalysis.toJsAnalysis(setup({ kind: "cohorts" }));
    const savedAnalysis = withoutKeys(jsAnalysis, [
      "drill",
      "display.settings",
      "display.colors",
      "cohorts.start",
      "cohorts.return",
      "cohorts.show_empty_periods",
      "cohorts.view",
      "cohorts.lines",
      "cohorts.x_axis",
      "cohorts.values",
      "breakout",
    ]);

    expect(
      LibAnalysis.toJsAnalysis(
        LibAnalysis.fromJsAnalysis(PROVIDER, savedAnalysis),
      ),
    ).toEqual(jsAnalysis);
  });

  it("give the same JSON for equal analyses", () => {
    expect(LibAnalysis.toJsAnalysis(setup())).toEqual(
      LibAnalysis.toJsAnalysis(setup()),
    );
  });

  it("keep every setting through JSON text, as in a URL", () => {
    const jsAnalysis = LibAnalysis.toJsAnalysis(
      setup({
        changes: {
          filters: [getFilter(100)],
          breakout: getBreakout("Created At", "month"),
          "habit.active": getEvent(200),
        },
      }),
    );

    expect(
      LibAnalysis.toJsAnalysis(
        LibAnalysis.fromJsAnalysis(PROVIDER, toJsonText(jsAnalysis)),
      ),
    ).toEqual(jsAnalysis);
  });

  it("keep a segment as a filter and as an event's condition", () => {
    const segment = createMockSegment({
      id: 1,
      table_id: ORDERS_ID,
      name: "Discounted",
    });
    const metadataProvider = createProvider([segment]);
    const eventQuery = LibAnalysis.eventQuery(setup({ metadataProvider }));
    const conditions = Lib.filters(
      Lib.filter(
        eventQuery,
        STAGE_INDEX,
        checkNotNull(Lib.segmentMetadata(eventQuery, segment.id)),
      ),
      STAGE_INDEX,
    );
    const jsAnalysis = LibAnalysis.toJsAnalysis(
      setup({
        metadataProvider,
        changes: {
          filters: conditions,
          "habit.active": { name: null, conditions },
        },
      }),
    );

    const analysis = LibAnalysis.fromJsAnalysis(
      metadataProvider,
      toJsonText(jsAnalysis),
    );

    const filterQuery = LibAnalysis.filterQuery(analysis);
    const event = checkNotNull(getHabitInfo(analysis)["habit.active"]);
    expect(getFilterNames(filterQuery)).toEqual(["Discounted"]);
    expect(getClauseNames(eventQuery, STAGE_INDEX, event.conditions)).toEqual([
      "Discounted",
    ]);
  });

  it("fill in the settings a saved analysis can leave out", () => {
    const jsAnalysis = LibAnalysis.toJsAnalysis(setup());
    // The card API drops `counting` and `drill`, and doesn't require the
    // other settings that have a default.
    const savedAnalysis = withoutKeys(jsAnalysis, [
      "counting",
      "drill",
      "breakout",
      "display.settings",
      "display.colors",
      "habit.active",
    ]);

    expect(
      LibAnalysis.toJsAnalysis(
        LibAnalysis.fromJsAnalysis(PROVIDER, savedAnalysis),
      ),
    ).toEqual(jsAnalysis);
  });

  it("keep the kind readable on the JSON", () => {
    expect(LibAnalysis.toJsAnalysis(setup()).kind).toBe("habit");
  });

  it("throw on JSON whose date range the date picker can't read", () => {
    const jsAnalysis = {
      ...LibAnalysis.toJsAnalysis(setup()),
      date_range: [
        "during",
        {},
        ["field", { "base-type": "type/DateTime" }, ORDERS.CREATED_AT],
        "2024-01-15",
        "month",
      ],
    };

    expect(() => LibAnalysis.fromJsAnalysis(PROVIDER, jsAnalysis)).toThrow(
      "A date range must be",
    );
  });

  it("throw on JSON with a color that isn't in the palette", () => {
    const jsAnalysis = {
      ...LibAnalysis.toJsAnalysis(setup()),
      "display.colors": { series: "#EF8C8C" },
    };

    expect(() => LibAnalysis.fromJsAnalysis(PROVIDER, jsAnalysis)).toThrow(
      "must be the name of a palette color",
    );
  });

  it("throw on JSON with a value the kind doesn't allow", () => {
    const jsAnalysis = {
      ...LibAnalysis.toJsAnalysis(setup()),
      granularity: "month",
    };

    expect(() => LibAnalysis.fromJsAnalysis(PROVIDER, jsAnalysis)).toThrow(
      "Invalid analysis",
    );
  });

  it.each([
    "cohorts.view",
    "cohorts.lines",
    "cohorts.x_axis",
    "cohorts.values",
  ])("throw on Cohorts JSON with a %s it doesn't have", (key) => {
    const jsAnalysis = {
      ...LibAnalysis.toJsAnalysis(setup({ kind: "cohorts" })),
      [key]: "funnel",
    };

    expect(() => LibAnalysis.fromJsAnalysis(PROVIDER, jsAnalysis)).toThrow(
      "Invalid analysis",
    );
  });
});

describe("updateAnalysis", () => {
  it("changes only the settings it's given", () => {
    const analysis = setup();

    expect(
      LibAnalysis.displayInfo(
        LibAnalysis.updateAnalysis(analysis, { granularity: "week" }),
      ),
    ).toEqual({ ...LibAnalysis.displayInfo(analysis), granularity: "week" });
  });

  it("changes several settings at once", () => {
    const info = LibAnalysis.displayInfo(
      setup({
        changes: {
          "columns.person": getColumnKey(ORDERS_QUERY, "PRODUCT_ID"),
          "columns.timestamp": getColumnKey(ORDERS_QUERY, "CREATED_AT"),
        },
      }),
    );

    expect(info["columns.person"]).toBe(
      getColumnKey(ORDERS_QUERY, "PRODUCT_ID"),
    );
    expect(info["columns.timestamp"]).toBe(
      getColumnKey(ORDERS_QUERY, "CREATED_AT"),
    );
  });

  it("doesn't change the analysis it's given", () => {
    const analysis = setup();
    const jsAnalysis = LibAnalysis.toJsAnalysis(analysis);

    LibAnalysis.updateAnalysis(analysis, {
      granularity: "week",
      filters: [getFilter(100)],
    });

    expect(LibAnalysis.toJsAnalysis(analysis)).toEqual(jsAnalysis);
  });

  it("replaces the filters", () => {
    const analysis = setup({ changes: { filters: [getFilter(100)] } });

    expect(
      getFilterNames(
        LibAnalysis.filterQuery(
          LibAnalysis.updateAnalysis(analysis, {
            filters: [getFilter(200), getFilter(300)],
          }),
        ),
      ),
    ).toEqual(["Total is greater than 200", "Total is greater than 300"]);
  });

  it("takes filters edited on the filter query", () => {
    const analysis = setup({
      changes: { filters: [getFilter(100), getFilter(200)] },
    });
    const filterQuery = LibAnalysis.filterQuery(analysis);
    const [firstFilter] = Lib.filters(filterQuery, STAGE_INDEX);
    const newFilterQuery = Lib.filter(
      Lib.removeClause(filterQuery, STAGE_INDEX, checkNotNull(firstFilter)),
      STAGE_INDEX,
      Lib.numberFilterClause({
        operator: "<",
        column: findColumn(filterQuery, "DISCOUNT"),
        values: [5],
      }),
    );

    expect(
      getFilterNames(
        LibAnalysis.filterQuery(
          LibAnalysis.updateAnalysis(analysis, {
            filters: Lib.filters(newFilterQuery, STAGE_INDEX),
          }),
        ),
      ),
    ).toEqual(["Total is greater than 200", "Discount is less than 5"]);
  });

  it.each<[string, AnalysisChanges, AnalysisChanges]>([
    ["a filter", { filters: [getFilter(100)] }, { filters: [] }],
    [
      "a breakout",
      { breakout: getBreakout("Product → Category") },
      { breakout: null },
    ],
    [
      "an active event",
      { "habit.active": getEvent(100) },
      { "habit.active": null },
    ],
  ])(
    "gives the JSON it started with once %s is added and removed",
    (_name, changes, undoChanges) => {
      const analysis = setup();

      expect(
        LibAnalysis.toJsAnalysis(
          LibAnalysis.updateAnalysis(
            LibAnalysis.updateAnalysis(analysis, changes),
            undoChanges,
          ),
        ),
      ).toEqual(LibAnalysis.toJsAnalysis(analysis));
    },
  );

  it("changes nothing when it's given the analysis's own values", () => {
    const analysis = setup({
      changes: {
        filters: [getFilter(100)],
        breakout: getBreakout("Created At", "month"),
        "habit.active": getEvent(200),
      },
    });
    const info = LibAnalysis.displayInfo(analysis);

    expect(
      LibAnalysis.toJsAnalysis(
        LibAnalysis.updateAnalysis(analysis, {
          ...info,
          filters: Lib.filters(LibAnalysis.filterQuery(analysis), STAGE_INDEX),
        }),
      ),
    ).toEqual(LibAnalysis.toJsAnalysis(analysis));
  });

  it("keeps the filters when other settings change", () => {
    const analysis = setup({ changes: { filters: [getFilter(100)] } });

    expect(
      getFilterNames(
        LibAnalysis.filterQuery(
          LibAnalysis.updateAnalysis(analysis, { granularity: "week" }),
        ),
      ),
    ).toEqual(["Total is greater than 100"]);
  });

  it.each<[string, AnalysisChanges]>([
    ["a granularity the kind doesn't have", { granularity: "month" }],
    [
      "an event without conditions",
      { "habit.active": { name: null, conditions: [] } },
    ],
    ["another kind's setting", { "cohorts.return_rule": "or-later" }],
  ])("throws when it's given %s", (_name, changes) => {
    const analysis = setup();

    expect(() => LibAnalysis.updateAnalysis(analysis, changes)).toThrow(
      "Invalid analysis",
    );
  });
});

describe("updateAnalysis for Cohorts", () => {
  type CurvesSettings = Pick<
    CohortsAnalysisDisplayInfo,
    "cohorts.lines" | "cohorts.x_axis"
  >;

  it("changes how the cohorts are shown", () => {
    const analysis = LibAnalysis.updateAnalysis(setup({ kind: "cohorts" }), {
      "cohorts.view": "curves",
      "cohorts.x_axis": "date",
      "cohorts.values": "count",
    });

    expect(LibAnalysis.displayInfo(analysis)).toMatchObject({
      "cohorts.view": "curves",
      "cohorts.lines": "each",
      "cohorts.x_axis": "date",
      "cohorts.values": "count",
    });
  });

  it.each<[string, AnalysisChanges<"cohorts">, CurvesSettings]>([
    [
      "the table",
      { "cohorts.view": "table" },
      { "cohorts.lines": null, "cohorts.x_axis": null },
    ],
    [
      "the average",
      { "cohorts.lines": "average" },
      { "cohorts.lines": "average", "cohorts.x_axis": null },
    ],
    [
      "a breakout",
      { breakout: getBreakout("Product → Category") },
      { "cohorts.lines": null, "cohorts.x_axis": null },
    ],
  ])(
    "gives no lines or x-axis that don't apply to %s",
    (_name, changes, curvesSettings) => {
      const analysis = setup({
        kind: "cohorts",
        changes: { "cohorts.view": "curves", ...changes },
      });

      expect(LibAnalysis.displayInfo(analysis)).toMatchObject(curvesSettings);
    },
  );

  it("keeps the lines and the x-axis while they don't apply", () => {
    const table = setup({
      kind: "cohorts",
      changes: { "cohorts.lines": "average", "cohorts.x_axis": "date" },
    });
    const curves = LibAnalysis.updateAnalysis(table, {
      "cohorts.view": "curves",
    });

    expect(LibAnalysis.displayInfo(curves)).toMatchObject({
      "cohorts.lines": "average",
      "cohorts.x_axis": null,
    });
    expect(
      LibAnalysis.displayInfo(
        LibAnalysis.updateAnalysis(curves, { "cohorts.lines": "each" }),
      ),
    ).toMatchObject({ "cohorts.lines": "each", "cohorts.x_axis": "date" });
  });

  it.each<[string, AnalysisChanges, AnalysisChanges]>([
    [
      "a start event",
      { "cohorts.start": getEvent(100) },
      { "cohorts.start": null },
    ],
    [
      "a return event",
      { "cohorts.return": getEvent(100) },
      { "cohorts.return": null },
    ],
  ])(
    "gives the JSON it started with once %s is added and removed",
    (_name, changes, undoChanges) => {
      const analysis = setup({ kind: "cohorts" });

      expect(
        LibAnalysis.toJsAnalysis(
          LibAnalysis.updateAnalysis(
            LibAnalysis.updateAnalysis(analysis, changes),
            undoChanges,
          ),
        ),
      ).toEqual(LibAnalysis.toJsAnalysis(analysis));
    },
  );

  it.each<[string, AnalysisChanges]>([
    ["another kind's setting", { "habit.values": "percent" }],
    [
      "an event without conditions",
      { "cohorts.start": { name: null, conditions: [] } },
    ],
  ])("throws when it's given %s", (_name, changes) => {
    const analysis = setup({ kind: "cohorts" });

    expect(() => LibAnalysis.updateAnalysis(analysis, changes)).toThrow(
      "Invalid analysis",
    );
  });
});

describe("updateAnalysis for Lifecycle", () => {
  it("can show no states", () => {
    expect(
      LibAnalysis.displayInfo(
        setup({ kind: "lifecycle", changes: { "lifecycle.shown": [] } }),
      ),
    ).toMatchObject({ "lifecycle.shown": [] });
  });

  it.each<[string, ProductAnalyticsKind, AnalysisChanges]>([
    ["another kind's setting", "lifecycle", { "habit.values": "percent" }],
    ["sessions to count for Habit", "habit", { counting: "session" }],
    ["events to count for Cohorts", "cohorts", { counting: "event" }],
  ])("throws when it's given %s", (_name, kind, changes) => {
    const analysis = setup({ kind });

    expect(() => LibAnalysis.updateAnalysis(analysis, changes)).toThrow(
      "Invalid analysis",
    );
  });
});

describe("date range", () => {
  it.each<[string, AnalysisDateRange]>([
    ["relative dates", PAST_30_DAYS],
    [
      "relative dates with an offset",
      {
        type: "relative",
        value: -30,
        unit: "day",
        offsetValue: -1,
        offsetUnit: "year",
        options: {},
      },
    ],
    [
      "specific dates",
      {
        type: "specific",
        operator: "between",
        values: [new Date(2024, 0, 1), new Date(2024, 0, 31)],
        hasTime: false,
      },
    ],
    [
      "specific dates with a time",
      {
        type: "specific",
        operator: "between",
        values: [new Date(2024, 0, 1, 10, 30), new Date(2024, 0, 31, 12, 0)],
        hasTime: true,
      },
    ],
  ])("gives back %s", (_name, dateRange) => {
    const analysis = setup({ changes: { date_range: dateRange } });

    expect(LibAnalysis.displayInfo(analysis).date_range).toEqual(dateRange);
    expect(
      LibAnalysis.displayInfo(
        LibAnalysis.fromJsAnalysis(
          PROVIDER,
          toJsonText(LibAnalysis.toJsAnalysis(analysis)),
        ),
      ).date_range,
    ).toEqual(dateRange);
  });

  it("reads a date range whose field ref has no types", () => {
    const jsAnalysis = {
      ...LibAnalysis.toJsAnalysis(setup()),
      date_range: [
        "time-interval",
        {},
        ["field", {}, ORDERS.CREATED_AT],
        -30,
        "day",
      ],
    };

    expect(
      LibAnalysis.displayInfo(LibAnalysis.fromJsAnalysis(PROVIDER, jsAnalysis))
        .date_range,
    ).toEqual(PAST_30_DAYS);
  });

  it("gives the same JSON for the same date range, however it's set", () => {
    expect(
      LibAnalysis.toJsAnalysis(
        setup({ changes: { date_range: PAST_90_DAYS } }),
      ),
    ).toEqual(LibAnalysis.toJsAnalysis(setup()));
  });
});

describe("an analysis whose event table lacks a role column", () => {
  const missingColumn = getColumnKey(PEOPLE_QUERY, "BIRTH_DATE");

  it.each<[string, AnalysisChanges]>([
    ["Person", { "columns.person": missingColumn }],
    ["Event time", { "columns.timestamp": missingColumn }],
  ])(
    "can be loaded, changed and read without its %s column, but not built",
    (name, changes) => {
      const jsAnalysis = LibAnalysis.toJsAnalysis(setup({ changes }));

      const analysis = LibAnalysis.updateAnalysis(
        LibAnalysis.fromJsAnalysis(PROVIDER, jsAnalysis),
        {
          granularity: "week",
          date_range: PAST_30_DAYS,
          filters: [getFilter(100)],
        },
      );

      expect(LibAnalysis.displayInfo(analysis)).toMatchObject({
        ...changes,
        granularity: "week",
        date_range: PAST_30_DAYS,
      });
      expect(getFilterNames(LibAnalysis.filterQuery(analysis))).toEqual([
        "Total is greater than 100",
      ]);
      expect(() => LibAnalysis.buildQuery(analysis)).toThrow(
        `Couldn't find the ${name} column`,
      );
    },
  );
});

describe("displayInfo", () => {
  it("gives the breakout as a clause of the breakout query", () => {
    const analysis = setup({
      changes: { breakout: getBreakout("Product → Category") },
    });
    const query = LibAnalysis.breakoutQuery(analysis);
    const column = Lib.breakoutColumn(
      query,
      STAGE_INDEX,
      checkNotNull(getHabitInfo(analysis).breakout),
    );

    expect(
      Lib.displayInfo(query, STAGE_INDEX, checkNotNull(column)).longDisplayName,
    ).toBe("Product → Category");
  });

  it("gives an event's name and conditions", () => {
    const event = checkNotNull(
      getHabitInfo(
        setup({
          changes: { "habit.active": { ...getEvent(100), name: "Big order" } },
        }),
      )["habit.active"],
    );
    const query = event.conditions.reduce(
      (query, condition) => Lib.filter(query, STAGE_INDEX, condition),
      ORDERS_QUERY,
    );

    expect(event.name).toBe("Big order");
    expect(getFilterNames(query)).toEqual(["Total is greater than 100"]);
  });
});

describe("eventQuery", () => {
  it("is the event table's query, without the analysis's filters", () => {
    const query = LibAnalysis.eventQuery(
      setup({ changes: { filters: [getFilter(100)] } }),
    );

    const tableQuery = Lib.queryFromTableOrCardMetadata(
      PROVIDER,
      checkNotNull(Lib.tableMetadata(PROVIDER, ORDERS_ID)),
    );

    expect(getFilterNames(query)).toEqual([]);
    expect(
      Lib.areQueriesEqual(Lib.toJsQuery(query), Lib.toJsQuery(tableQuery)),
    ).toBe(true);
  });
});

describe("buildQuery", () => {
  const byCategory = getBreakout("Product → Category");

  it.each<[string, AnalysisChanges, AnalysisChanges]>([
    [
      "person column",
      { "columns.person": getColumnKey(ORDERS_QUERY, "USER_ID") },
      { "columns.person": getColumnKey(ORDERS_QUERY, "PRODUCT_ID") },
    ],
    ["granularity", { granularity: "day" }, { granularity: "week" }],
    ["date range", { date_range: PAST_90_DAYS }, { date_range: PAST_30_DAYS }],
    ["filters", { filters: [getFilter(100)] }, { filters: [] }],
    [
      "active event",
      { "habit.active": getEvent(100) },
      { "habit.active": null },
    ],
    [
      "active event's conditions",
      { "habit.active": getEvent(100) },
      { "habit.active": getEvent(200) },
    ],
    ["values", { "habit.values": "count" }, { "habit.values": "percent" }],
    ["breakout", { breakout: byCategory }, { breakout: null }],
    [
      "breakout's column",
      { breakout: byCategory },
      { breakout: getBreakout("Product → Vendor") },
    ],
    [
      "breakout's temporal unit",
      { breakout: getBreakout("Created At", "month") },
      { breakout: getBreakout("Created At", "year") },
    ],
  ])(
    "builds a query that depends on the %s",
    (_name, changes, otherChanges) => {
      expect(areBuiltQueriesEqual(setup({ changes }), setup({ changes }))).toBe(
        true,
      );
      expect(
        areBuiltQueriesEqual(
          setup({ changes }),
          setup({ changes: otherChanges }),
        ),
      ).toBe(false);
    },
  );

  it("builds a query that depends on the timestamp column", () => {
    const setupPeople = (timestampColumnName: string) =>
      setup({
        tableId: PEOPLE_ID,
        changes: {
          "columns.timestamp": getColumnKey(PEOPLE_QUERY, timestampColumnName),
        },
      });

    expect(
      areBuiltQueriesEqual(
        setupPeople("CREATED_AT"),
        setupPeople("CREATED_AT"),
      ),
    ).toBe(true);
    expect(
      areBuiltQueriesEqual(
        setupPeople("CREATED_AT"),
        setupPeople("BIRTH_DATE"),
      ),
    ).toBe(false);
  });

  it("doesn't build a query that depends on the display settings", () => {
    expect(
      areBuiltQueriesEqual(
        setup(),
        setup({
          changes: {
            "display.settings": { "graph.show_values": true },
            "display.colors": { series: "accent1" },
          },
        }),
      ),
    ).toBe(true);
  });

  it("builds a query that depends on the drill", () => {
    const analysis = setup();
    const withDrill = (periods: number | null) =>
      LibAnalysis.updateAnalysis(analysis, {
        drill: periods !== null ? getDrill(analysis, periods) : null,
      });

    expect(areBuiltQueriesEqual(withDrill(6), withDrill(6))).toBe(true);
    expect(areBuiltQueriesEqual(withDrill(6), withDrill(null))).toBe(false);
    expect(areBuiltQueriesEqual(withDrill(6), withDrill(7))).toBe(false);
  });

  it("builds a query that depends on a broken-out drill's group", () => {
    const analysis = setup({ changes: { breakout: byCategory } });
    const withDrill = (group: string | null) =>
      LibAnalysis.updateAnalysis(analysis, {
        drill: getDrill(analysis, 6, group),
      });

    expect(areBuiltQueriesEqual(withDrill("Gadget"), withDrill("Gadget"))).toBe(
      true,
    );
    expect(areBuiltQueriesEqual(withDrill("Gadget"), withDrill("Widget"))).toBe(
      false,
    );
    expect(areBuiltQueriesEqual(withDrill("Gadget"), withDrill(null))).toBe(
      false,
    );
  });

  it("gives a query with the planner's result columns", () => {
    const query = LibAnalysis.buildQuery(setup());

    expect(
      Lib.returnedColumns(query, STAGE_INDEX).map(
        (column) => Lib.displayInfo(query, STAGE_INDEX, column).name,
      ),
    ).toEqual(["__mb_periods", "__mb_people"]);
  });

  it("builds the date range on the Event time column it has when it's built", () => {
    const timestamp = getColumnKey(PEOPLE_QUERY, "BIRTH_DATE");
    const setOnBirthDate = setup({
      tableId: PEOPLE_ID,
      changes: { "columns.timestamp": timestamp, date_range: PAST_30_DAYS },
    });
    const movedToBirthDate = LibAnalysis.updateAnalysis(
      setup({ tableId: PEOPLE_ID, changes: { date_range: PAST_30_DAYS } }),
      { "columns.timestamp": timestamp },
    );

    expect(areBuiltQueriesEqual(setOnBirthDate, movedToBirthDate)).toBe(true);
  });
});

describe("buildQuery for Cohorts", () => {
  const getColumnNames = (query: Lib.Query) =>
    Lib.returnedColumns(query, STAGE_INDEX).map(
      (column) => Lib.displayInfo(query, STAGE_INDEX, column).name,
    );

  it.each<[string, AnalysisChanges, AnalysisChanges]>([
    [
      "person column",
      { "columns.person": getColumnKey(ORDERS_QUERY, "USER_ID") },
      { "columns.person": getColumnKey(ORDERS_QUERY, "PRODUCT_ID") },
    ],
    ["granularity", { granularity: "week" }, { granularity: "month" }],
    ["date range", { date_range: PAST_90_DAYS }, { date_range: PAST_30_DAYS }],
    ["filters", { filters: [getFilter(100)] }, { filters: [] }],
    [
      "start event",
      { "cohorts.start": getEvent(100) },
      { "cohorts.start": null },
    ],
    [
      "return event",
      { "cohorts.return": getEvent(100) },
      { "cohorts.return": null },
    ],
    [
      "return rule",
      { "cohorts.return_rule": "exactly" },
      { "cohorts.return_rule": "or-later" },
    ],
    [
      "periods after the last event",
      { "cohorts.show_empty_periods": false },
      { "cohorts.show_empty_periods": true },
    ],
    [
      "breakout",
      { breakout: getBreakout("Product → Category") },
      { breakout: null },
    ],
  ])(
    "builds a query that depends on the %s",
    (_name, changes, otherChanges) => {
      const setupCohorts = (changes: AnalysisChanges) =>
        setup({ kind: "cohorts", changes });

      expect(
        areBuiltQueriesEqual(setupCohorts(changes), setupCohorts(changes)),
      ).toBe(true);
      expect(
        areBuiltQueriesEqual(setupCohorts(changes), setupCohorts(otherChanges)),
      ).toBe(false);
    },
  );

  it("gives a query with the planner's result columns", () => {
    expect(
      getColumnNames(LibAnalysis.buildQuery(setup({ kind: "cohorts" }))),
    ).toEqual([
      "__mb_cohort",
      "__mb_offset",
      "__mb_cohort_size",
      "__mb_retained",
      "__mb_avg_events",
      "__mb_retention",
    ]);
  });

  it("gives the average of the curves a row per offset, without the cohort", () => {
    const average = setup({
      kind: "cohorts",
      changes: { "cohorts.view": "curves", "cohorts.lines": "average" },
    });

    expect(getColumnNames(LibAnalysis.buildQuery(average))).toEqual([
      "__mb_offset",
      "__mb_cohort_size",
      "__mb_retained",
      "__mb_avg_events",
      "__mb_retention",
    ]);
  });

  it.each<CohortsReturnRule>(["exactly", "or-later"])(
    'gives the curves by date a row per cohort and date by the "%s" rule',
    (returnRule) => {
      const byDate = setup({
        kind: "cohorts",
        changes: {
          "cohorts.view": "curves",
          "cohorts.x_axis": "date",
          "cohorts.return_rule": returnRule,
        },
      });

      expect(getColumnNames(LibAnalysis.buildQuery(byDate))).toEqual([
        "__mb_cohort",
        "__mb_date",
        "__mb_offset",
        "__mb_cohort_size",
        "__mb_retained",
        "__mb_avg_events",
        "__mb_retention",
      ]);
    },
  );

  it.each<[string, AnalysisChanges]>([
    ["the table", { "cohorts.view": "table" }],
    ["the average", { "cohorts.view": "curves", "cohorts.lines": "average" }],
    [
      "a breakout",
      { "cohorts.view": "curves", breakout: getBreakout("Product → Category") },
    ],
  ])("builds the query of %s whatever the x-axis is", (_name, changes) => {
    const setupXAxis = (xAxis: "since-start" | "date") =>
      setup({
        kind: "cohorts",
        changes: { ...changes, "cohorts.x_axis": xAxis },
      });

    expect(
      areBuiltQueriesEqual(setupXAxis("since-start"), setupXAxis("date")),
    ).toBe(true);
  });

  it("gives a breakout a row per group, whatever the lines are", () => {
    const setupGroups = (changes: AnalysisChanges) =>
      setup({
        kind: "cohorts",
        changes: {
          ...changes,
          "cohorts.view": "curves",
          breakout: getBreakout("Product → Category"),
        },
      });

    expect(
      getColumnNames(
        LibAnalysis.buildQuery(setupGroups({ "cohorts.lines": "average" })),
      ),
    ).toEqual([
      "__mb_cohort",
      "__mb_offset",
      "__mb_cohort_size",
      "__mb_retained",
      "__mb_avg_events",
      "__mb_retention",
    ]);
    expect(
      areBuiltQueriesEqual(
        setupGroups({ "cohorts.lines": "each" }),
        setupGroups({ "cohorts.lines": "average" }),
      ),
    ).toBe(true);
  });

  it("builds the table's query whatever the lines are, which only the curves have", () => {
    const setupTable = (changes: AnalysisChanges) =>
      setup({
        kind: "cohorts",
        changes: { ...changes, "cohorts.view": "table" },
      });

    expect(
      areBuiltQueriesEqual(
        setupTable({ "cohorts.lines": "each" }),
        setupTable({ "cohorts.lines": "average" }),
      ),
    ).toBe(true);
  });

  it("builds a query that lists a cell's people for a drill", () => {
    const analysis = setup({ kind: "cohorts" });
    const withDrill = (offset: number) =>
      LibAnalysis.updateAnalysis(analysis, {
        drill: getCohortDrill(analysis, offset),
      });

    const columnNames = getColumnNames(LibAnalysis.buildQuery(withDrill(2)));
    expect(columnNames).toEqual(
      expect.arrayContaining([
        "USER_ID",
        "__mb_cohort",
        "__mb_offset",
        "__mb_events",
      ]),
    );
    expect(columnNames).not.toContain("returned");
    expect(areBuiltQueriesEqual(withDrill(2), withDrill(2))).toBe(true);
    expect(areBuiltQueriesEqual(withDrill(2), withDrill(3))).toBe(false);
  });
});

describe("requiredFeatures", () => {
  it("gives more features for Cohorts, like a row generator, than for Habit", () => {
    expect(LibAnalysis.requiredFeatures("cohorts")).toContain("row-generators");
    expect(LibAnalysis.requiredFeatures("habit")).not.toContain(
      "row-generators",
    );
  });
});
