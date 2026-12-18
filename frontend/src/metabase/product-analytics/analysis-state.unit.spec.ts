import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type { ProductAnalysisEvent } from "metabase-types/api";
import { createMockColumn } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PEOPLE_ID,
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import type { CohortsSettings, HabitSettings } from "./analyses/types";
import { getAnalysisState } from "./analysis-state";
import { getTableQuery } from "./base-query";
import { getClickedDrill } from "./drills/drill";
import {
  getEventQuery,
  getQueryEventDefinition,
  toJsEventDefinition,
} from "./event-definition";
import {
  COHORTS_DATABASE_FEATURES,
  getColumnUniqueKey,
  getHabitDrill,
  getJsBreakout,
} from "./test-utils";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const SETTINGS: HabitSettings = {
  base_query: Lib.toJsQuery(TABLE_QUERY),
  "columns.person": getColumnUniqueKey(TABLE_QUERY, "USER_ID"),
  "columns.timestamp": getColumnUniqueKey(TABLE_QUERY, "CREATED_AT"),
  date_range: "past90days",
  counting: "person",
  granularity: "week",
  "display.settings": {},
  "display.colors": {},
  drill: null,
  "habit.active": null,
  "habit.values": "count",
  breakout: null,
};

const getStoredEvent = (minimumTotal: number) =>
  toJsEventDefinition(
    getQueryEventDefinition(
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            filters: [
              {
                type: "operator",
                operator: ">",
                args: [
                  { type: "column", name: "TOTAL" },
                  { type: "literal", value: minimumTotal },
                ],
              },
            ],
          },
        ],
      }),
      null,
    ),
  );

type SetupOpts = {
  settings?: HabitSettings;
  baseQuery?: Lib.Query;
};

const setup = ({
  settings = SETTINGS,
  baseQuery = TABLE_QUERY,
}: SetupOpts = {}) => getAnalysisState({ kind: "habit", settings, baseQuery });

const getClauseNames = (
  query: Lib.Query,
  stageIndex: number,
  clauses: Lib.Clause[],
) =>
  clauses.map(
    (clause) => Lib.displayInfo(query, stageIndex, clause).displayName,
  );

describe("getAnalysisState", () => {
  it("gives the planner the column for each role", () => {
    const query = Lib.buildProductAnalyticsQuery(setup());

    expect(getClauseNames(query, 0, Lib.breakouts(query, 0))).toEqual([
      "User ID",
    ]);
    expect(getClauseNames(query, 0, Lib.aggregations(query, 0))).toEqual([
      "Distinct values of Created At: Week",
    ]);
  });

  it("builds a query that depends on the person column", () => {
    const buildQuery = (personColumnName: string) =>
      Lib.toJsQuery(
        Lib.buildProductAnalyticsQuery(
          setup({
            settings: {
              ...SETTINGS,
              "columns.person": getColumnUniqueKey(
                TABLE_QUERY,
                personColumnName,
              ),
            },
          }),
        ),
      );

    expect(
      Lib.areQueriesEqual(buildQuery("USER_ID"), buildQuery("USER_ID")),
    ).toBe(true);
    expect(
      Lib.areQueriesEqual(buildQuery("USER_ID"), buildQuery("PRODUCT_ID")),
    ).toBe(false);
  });

  it("builds a query that depends on the timestamp column", () => {
    const tableQuery = getTableQuery(SAMPLE_PROVIDER, PEOPLE_ID);
    const buildQuery = (timestampColumnName: string) =>
      Lib.toJsQuery(
        Lib.buildProductAnalyticsQuery(
          setup({
            baseQuery: tableQuery,
            settings: {
              ...SETTINGS,
              base_query: Lib.toJsQuery(tableQuery),
              "columns.person": getColumnUniqueKey(tableQuery, "ID"),
              "columns.timestamp": getColumnUniqueKey(
                tableQuery,
                timestampColumnName,
              ),
            },
          }),
        ),
      );

    expect(
      Lib.areQueriesEqual(buildQuery("CREATED_AT"), buildQuery("CREATED_AT")),
    ).toBe(true);
    expect(
      Lib.areQueriesEqual(buildQuery("CREATED_AT"), buildQuery("BIRTH_DATE")),
    ).toBe(false);
  });

  it("gives a query with the planner's result columns", () => {
    const query = Lib.buildProductAnalyticsQuery(setup());

    expect(
      Lib.returnedColumns(query, -1).map(
        (column) => Lib.displayInfo(query, -1, column).name,
      ),
    ).toEqual(["periods", "people"]);
  });

  it("filters events to the date range", () => {
    const query = Lib.buildProductAnalyticsQuery(setup());

    expect(getClauseNames(query, 0, Lib.filters(query, 0))).toEqual([
      "Created At is in the previous 90 days",
    ]);
  });

  it("gives the planner the date range as its own condition, not as a filter of the base query", () => {
    const state = setup();

    expect(Lib.filters(state.base_query, -1)).toHaveLength(0);
    expect(
      Lib.displayInfo(state.base_query, -1, state.date_range).displayName,
    ).toBe("Created At is in the previous 90 days");
  });

  it("keeps the base query's filters, before the date range's", () => {
    const baseQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "literal", value: 100 },
              ],
            },
          ],
        },
      ],
    });
    const query = Lib.buildProductAnalyticsQuery(setup({ baseQuery }));

    expect(getClauseNames(query, 0, Lib.filters(query, 0))).toEqual([
      "Total is greater than 100",
      "Created At is in the previous 90 days",
    ]);
  });

  it("gives the planner the active event", () => {
    const settings = { ...SETTINGS, "habit.active": getStoredEvent(100) };

    const event = checkNotNull(setup({ settings })["habit.active"]);
    const query = getEventQuery(TABLE_QUERY, event);

    expect(getClauseNames(query, -1, Lib.filters(query, -1))).toEqual([
      "Total is greater than 100",
    ]);
  });

  it("builds a query that depends on the active event", () => {
    const buildQuery = (event: ProductAnalysisEvent | null) =>
      Lib.toJsQuery(
        Lib.buildProductAnalyticsQuery(
          setup({ settings: { ...SETTINGS, "habit.active": event } }),
        ),
      );

    expect(
      Lib.areQueriesEqual(
        buildQuery(getStoredEvent(100)),
        buildQuery(getStoredEvent(100)),
      ),
    ).toBe(true);
    expect(
      Lib.areQueriesEqual(buildQuery(getStoredEvent(100)), buildQuery(null)),
    ).toBe(false);
    expect(
      Lib.areQueriesEqual(
        buildQuery(getStoredEvent(100)),
        buildQuery(getStoredEvent(200)),
      ),
    ).toBe(false);
  });

  it("builds a query that depends on the values", () => {
    const buildQuery = (values: HabitSettings["habit.values"]) =>
      Lib.toJsQuery(
        Lib.buildProductAnalyticsQuery(
          setup({ settings: { ...SETTINGS, "habit.values": values } }),
        ),
      );

    expect(
      Lib.areQueriesEqual(buildQuery("percent"), buildQuery("percent")),
    ).toBe(true);
    expect(
      Lib.areQueriesEqual(buildQuery("count"), buildQuery("percent")),
    ).toBe(false);
  });

  it("builds a query that depends on the breakout", () => {
    const buildQuery = (breakout: HabitSettings["breakout"]) =>
      Lib.toJsQuery(
        Lib.buildProductAnalyticsQuery(
          setup({ settings: { ...SETTINGS, breakout } }),
        ),
      );
    const byCategory = getJsBreakout(TABLE_QUERY, "Product → Category");

    expect(
      Lib.areQueriesEqual(buildQuery(byCategory), buildQuery(byCategory)),
    ).toBe(true);
    expect(Lib.areQueriesEqual(buildQuery(byCategory), buildQuery(null))).toBe(
      false,
    );
    expect(
      Lib.areQueriesEqual(
        buildQuery(byCategory),
        buildQuery(getJsBreakout(TABLE_QUERY, "Product → Vendor")),
      ),
    ).toBe(false);
    expect(
      Lib.areQueriesEqual(
        buildQuery(getJsBreakout(TABLE_QUERY, "Created At", "month")),
        buildQuery(getJsBreakout(TABLE_QUERY, "Created At", "year")),
      ),
    ).toBe(false);
  });

  it("builds a query that depends on the drill", () => {
    const habitQuery = Lib.buildProductAnalyticsQuery(setup());
    const getDrill = (periods: number) => getHabitDrill(habitQuery, periods);
    const buildQuery = (drill: Lib.AnalysisDrill | null) =>
      Lib.toJsQuery(
        Lib.buildProductAnalyticsQuery(
          setup({ settings: { ...SETTINGS, drill } }),
        ),
      );

    expect(
      Lib.areQueriesEqual(buildQuery(getDrill(6)), buildQuery(getDrill(6))),
    ).toBe(true);
    expect(Lib.areQueriesEqual(buildQuery(getDrill(6)), buildQuery(null))).toBe(
      false,
    );
    expect(
      Lib.areQueriesEqual(buildQuery(getDrill(6)), buildQuery(getDrill(7))),
    ).toBe(false);
  });

  it("builds a query that depends on a broken-out drill's group", () => {
    const settings = {
      ...SETTINGS,
      breakout: getJsBreakout(TABLE_QUERY, "Product → Category"),
    };
    const habitQuery = Lib.buildProductAnalyticsQuery(setup({ settings }));
    const buildQuery = (group: string | null) =>
      Lib.toJsQuery(
        Lib.buildProductAnalyticsQuery(
          setup({
            settings: {
              ...settings,
              drill: getHabitDrill(habitQuery, 6, group),
            },
          }),
        ),
      );

    expect(
      Lib.areQueriesEqual(buildQuery("Gadget"), buildQuery("Gadget")),
    ).toBe(true);
    expect(
      Lib.areQueriesEqual(buildQuery("Gadget"), buildQuery("Widget")),
    ).toBe(false);
    expect(Lib.areQueriesEqual(buildQuery("Gadget"), buildQuery(null))).toBe(
      false,
    );
  });

  it("gives the planner no event when every event counts", () => {
    expect(setup()["habit.active"]).toBeNull();
  });

  it("throws when the date range isn't one the date picker can produce", () => {
    const settings = { ...SETTINGS, date_range: "not a date range" };

    expect(() => setup({ settings })).toThrow("Invalid date range");
  });

  it("throws when the query lacks a role column", () => {
    const settings = {
      ...SETTINGS,
      "columns.person": getColumnUniqueKey(
        getTableQuery(SAMPLE_PROVIDER, PRODUCTS_ID),
        "CATEGORY",
      ),
    };

    expect(() => setup({ settings })).toThrow(
      "Couldn't find the Person column",
    );
  });
});

describe("getAnalysisState for Cohorts", () => {
  const COHORTS_TABLE_QUERY = getTableQuery(
    createMetadataProvider({
      metadata: createMockMetadata({
        databases: [
          createSampleDatabase({ features: COHORTS_DATABASE_FEATURES }),
        ],
      }),
    }),
    ORDERS_ID,
  );

  const COHORTS_SETTINGS: CohortsSettings = {
    base_query: SETTINGS.base_query,
    "columns.person": SETTINGS["columns.person"],
    "columns.timestamp": SETTINGS["columns.timestamp"],
    date_range: "past90days",
    counting: "person",
    granularity: "week",
    "display.settings": {},
    "display.colors": {},
    drill: null,
    "cohorts.start": null,
    "cohorts.return": null,
    "cohorts.return_rule": "exactly",
    "cohorts.show_empty_periods": false,
    breakout: null,
  };

  const getState = (settings: Partial<CohortsSettings> = {}) =>
    getAnalysisState({
      kind: "cohorts",
      settings: { ...COHORTS_SETTINGS, ...settings },
      baseQuery: COHORTS_TABLE_QUERY,
    });

  const buildQuery = (settings: Partial<CohortsSettings> = {}) =>
    Lib.buildProductAnalyticsQuery(getState(settings));

  const getColumnNames = (query: Lib.Query) =>
    Lib.returnedColumns(query, -1).map(
      (column) => Lib.displayInfo(query, -1, column).name,
    );

  it("gives the planner the kind's own settings, and no breakout", () => {
    const state = getState({
      "cohorts.return_rule": "or-later",
      "cohorts.show_empty_periods": true,
    });

    expect(state).toMatchObject({
      kind: "cohorts",
      granularity: "week",
      "cohorts.start": null,
      "cohorts.return": null,
      "cohorts.return_rule": "or-later",
      "cohorts.show_empty_periods": true,
    });
    expect(state).not.toHaveProperty("breakout");
  });

  it("gives the planner the start and return events", () => {
    const state = getState({
      "cohorts.start": getStoredEvent(100),
      "cohorts.return": getStoredEvent(50),
    });

    const getFilterNames = (event: Lib.AnalysisEvent | null) => {
      const query = getEventQuery(TABLE_QUERY, checkNotNull(event));
      return getClauseNames(query, -1, Lib.filters(query, -1));
    };
    expect(getFilterNames(state["cohorts.start"])).toEqual([
      "Total is greater than 100",
    ]);
    expect(getFilterNames(state["cohorts.return"])).toEqual([
      "Total is greater than 50",
    ]);
  });

  it("gives a query with the planner's result columns", () => {
    expect(getColumnNames(buildQuery())).toEqual([
      "cohort",
      "offset",
      "cohort_size",
      "retained",
      "avg_events",
    ]);
  });

  it.each<[string, Partial<CohortsSettings>]>([
    ["the start event", { "cohorts.start": getStoredEvent(100) }],
    ["the return event", { "cohorts.return": getStoredEvent(100) }],
    ["the return rule", { "cohorts.return_rule": "or-later" }],
    ["the granularity", { granularity: "month" }],
  ])("builds a query that depends on %s", (_setting, settings) => {
    const buildJsQuery = (settings?: Partial<CohortsSettings>) =>
      Lib.toJsQuery(buildQuery(settings));

    expect(Lib.areQueriesEqual(buildJsQuery(), buildJsQuery())).toBe(true);
    expect(Lib.areQueriesEqual(buildJsQuery(settings), buildJsQuery())).toBe(
      false,
    );
  });

  it("builds a query that lists a cell's people for a drill", () => {
    const query = buildQuery();
    const drill = checkNotNull(
      getClickedDrill(query, {
        dimensions: [
          {
            column: createMockColumn({ name: "cohort" }),
            value: "2026-01-04T00:00:00Z",
          },
          { column: createMockColumn({ name: "offset" }), value: 2 },
        ],
      }),
    );

    const drillQuery = buildQuery({ drill });

    expect(Lib.aggregations(drillQuery, -1)).toHaveLength(0);
    expect(
      getClauseNames(drillQuery, -1, Lib.filters(drillQuery, -1)),
    ).toHaveLength(3);
    expect(getColumnNames(drillQuery)).toEqual(
      expect.arrayContaining(["USER_ID", "cohort", "offset", "events"]),
    );
    expect(getColumnNames(drillQuery)).not.toContain("returned");
  });
});
