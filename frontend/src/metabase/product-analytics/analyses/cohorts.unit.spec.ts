import { color } from "metabase/ui/colors";
import { registerVisualizations } from "metabase/visualizations/register";
import * as LibAnalysis from "metabase-lib/analysis";
import type { CohortsAnalysisDisplayInfo } from "metabase-lib/analysis";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  CardDisplayType,
  CohortsReturnRule,
  DatasetColumn,
  ProductAnalysisGranularity,
  RawSeries,
  RowValue,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  type DrillValue,
  getClickedDrill,
  getDrillValues as getClickedDrillValues,
} from "../drills/drill";
import {
  COHORTS_EVENTS_PROVIDER,
  EVENTS_PROVIDER,
  createCohortsAnalysis,
  getBreakoutClause,
  getCohortsInfo,
  getTableQuery,
} from "../test-utils";

import { COHORTS_CONFIG } from "./cohorts";

registerVisualizations();

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
const BY_CATEGORY = getBreakoutClause(TABLE_QUERY, "Product → Category");

type CohortsChanges = LibAnalysis.AnalysisChanges<"cohorts">;

// From Lib, which says whether the lines and the x-axis apply.
const getInfo = (changes: CohortsChanges = {}) =>
  getCohortsInfo(createCohortsAnalysis(ORDERS_ID, EVENTS_PROVIDER, changes));

const CURVES_VIEW: CohortsChanges = { "cohorts.view": "curves" };
const AVERAGE_LINES: CohortsChanges = {
  ...CURVES_VIEW,
  "cohorts.lines": "average",
};
const DATE_X_AXIS: CohortsChanges = {
  ...CURVES_VIEW,
  "cohorts.x_axis": "date",
};

const INFO = getInfo();
const CURVES = getInfo(CURVES_VIEW);
const AVERAGE = getInfo(AVERAGE_LINES);
const BY_DATE = getInfo(DATE_X_AXIS);

const PICKED_COLOR = "accent5-dark";

const getDrillValues = (
  cohort: string | undefined,
  offset: RowValue | undefined,
): Map<string, DrillValue> =>
  new Map(
    [
      cohort !== undefined
        ? [
            "__mb_cohort",
            { value: "2026-01-04T00:00:00Z", displayValue: cohort },
          ]
        : undefined,
      offset !== undefined
        ? ["__mb_offset", { value: offset, displayValue: String(offset) }]
        : undefined,
    ].filter((entry): entry is [string, DrillValue] => entry !== undefined),
  );

describe("COHORTS_CONFIG.getDisplay", () => {
  it.each<[string, CohortsAnalysisDisplayInfo, CardDisplayType]>([
    ["the table", INFO, "cohort"],
    [
      "the table, whatever the curves' settings",
      getInfo({ ...AVERAGE_LINES, "cohorts.view": "table" }),
      "cohort",
    ],
    ["a line per cohort", CURVES, "line"],
    ["a line for the average", AVERAGE, "line"],
    ["a line per cohort by date", BY_DATE, "line"],
    [
      "a stacked area for counts by date",
      { ...BY_DATE, "cohorts.values": "count" },
      "area",
    ],
    [
      "a line per cohort for counts since the start",
      { ...CURVES, "cohorts.values": "count" },
      "line",
    ],
    [
      "a line per group",
      getInfo({
        ...DATE_X_AXIS,
        "cohorts.values": "count",
        breakout: BY_CATEGORY,
      }),
      "line",
    ],
  ])("draws %s", (_name, info, display) => {
    expect(COHORTS_CONFIG.getDisplay(info)).toBe(display);
  });
});

describe("COHORTS_CONFIG.getVizSettings", () => {
  it("names the table's periods, with the events per returning person in a cell's tooltip", () => {
    expect(COHORTS_CONFIG.getVizSettings(INFO)).toEqual({
      "cohort.period_unit": "week",
      "cohort.tooltip_columns": ["__mb_avg_events"],
      column_settings: {
        [getColumnKey({ name: "__mb_avg_events" })]: {
          column_title: "Events per returning person",
        },
      },
    });
  });

  it("names the table's periods by the granularity, also with a breakout by another unit", () => {
    expect(
      COHORTS_CONFIG.getVizSettings({
        ...INFO,
        granularity: "day",
        breakout: getBreakoutClause(TABLE_QUERY, "Created At", "month"),
      }),
    ).toMatchObject({ "cohort.period_unit": "day" });
  });

  it("draws a line per cohort over the periods since its start", () => {
    expect(COHORTS_CONFIG.getVizSettings(CURVES)).toMatchObject({
      "graph.dimensions": ["__mb_offset", "__mb_cohort"],
      "graph.metrics": ["__mb_retention"],
      "graph.x_axis.scale": "ordinal",
      "graph.x_axis.title_text": "Weeks since start",
      "graph.y_axis.title_text": "Retained",
    });
  });

  it("titles the tooltip's columns, and leaves the cohort as it is: it can be a breakout's value", () => {
    const columnSettings = {
      [getColumnKey({ name: "__mb_cohort_size" })]: {
        column_title: "Cohort size",
      },
      [getColumnKey({ name: "__mb_retained" })]: {
        column_title: "Retained people",
      },
      [getColumnKey({ name: "__mb_retention" })]: {
        column_title: "Retained",
        number_style: "percent",
      },
    };

    expect(COHORTS_CONFIG.getVizSettings(CURVES).column_settings).toEqual(
      columnSettings,
    );
    expect(
      COHORTS_CONFIG.getVizSettings(
        getInfo({ ...CURVES_VIEW, breakout: BY_CATEGORY }),
      ).column_settings,
    ).toEqual(columnSettings);
  });

  it("draws counts", () => {
    expect(
      COHORTS_CONFIG.getVizSettings({ ...CURVES, "cohorts.values": "count" }),
    ).toMatchObject({
      "graph.metrics": ["__mb_retained"],
      "graph.y_axis.title_text": "Retained people",
    });
  });

  it("draws one line for the average, in the picked color", () => {
    const vizSettings = COHORTS_CONFIG.getVizSettings({
      ...AVERAGE,
      "display.colors": { series: PICKED_COLOR },
    });

    expect(vizSettings).toMatchObject({
      "graph.dimensions": ["__mb_offset"],
      "graph.metrics": ["__mb_retention"],
      series_settings: {
        __mb_retention: {
          title: "All cohorts",
          color: color(PICKED_COLOR),
          color_name: PICKED_COLOR,
        },
      },
    });
  });

  it("draws a line per cohort along the dates, without an x-axis title", () => {
    expect(COHORTS_CONFIG.getVizSettings(BY_DATE)).toMatchObject({
      "graph.dimensions": ["__mb_date", "__mb_cohort"],
      "graph.x_axis.scale": "timeseries",
      "graph.x_axis.labels_enabled": false,
      "graph.y_axis.title_text": "Retained",
    });
  });

  it("draws a line per group over the periods since the start, whatever the lines and the x-axis are", () => {
    const vizSettings = COHORTS_CONFIG.getVizSettings(
      getInfo({
        ...AVERAGE_LINES,
        "cohorts.x_axis": "date",
        breakout: BY_CATEGORY,
      }),
    );

    expect(vizSettings).toMatchObject({
      "graph.dimensions": ["__mb_offset", "__mb_cohort"],
      "graph.x_axis.scale": "ordinal",
    });
    expect(vizSettings.series_settings).toBeUndefined();
  });

  it.each<[ProductAnalysisGranularity, string]>([
    ["day", "Days since start"],
    ["month", "Months since start"],
  ])("titles the x-axis by the granularity: %s", (granularity, title) => {
    expect(
      COHORTS_CONFIG.getVizSettings({ ...CURVES, granularity }),
    ).toMatchObject({ "graph.x_axis.title_text": title });
  });
});

describe("COHORTS_CONFIG.getDefaultDisplaySettings", () => {
  const COHORT_SIZE = getColumnKey({ name: "__mb_cohort_size" });

  it.each<[string, CohortsAnalysisDisplayInfo, VisualizationSettings]>([
    ["percentages", INFO, { "cohort.value_format": "percent" }],
    [
      "counts",
      { ...INFO, "cohorts.values": "count" },
      { "cohort.value_format": "counts" },
    ],
  ])("starts the table with %s", (_name, info, settings) => {
    expect(COHORTS_CONFIG.getDefaultDisplaySettings(info)).toEqual(settings);
  });

  it.each<[string, CohortsAnalysisDisplayInfo, VisualizationSettings]>([
    [
      "the counts in the tooltip of percentages",
      CURVES,
      {
        "graph.tooltip_columns": [
          COHORT_SIZE,
          getColumnKey({ name: "__mb_retained" }),
        ],
      },
    ],
    [
      "the percentages in the tooltip of counts",
      { ...CURVES, "cohorts.values": "count" },
      {
        "graph.tooltip_columns": [
          COHORT_SIZE,
          getColumnKey({ name: "__mb_retention" }),
        ],
      },
    ],
    [
      "the counts by date stacked",
      { ...BY_DATE, "cohorts.values": "count" },
      {
        "graph.tooltip_columns": [
          COHORT_SIZE,
          getColumnKey({ name: "__mb_retention" }),
        ],
        "stackable.stack_type": "stacked",
      },
    ],
  ])("starts the curves with %s", (_name, info, settings) => {
    expect(COHORTS_CONFIG.getDefaultDisplaySettings(info)).toEqual(settings);
  });
});

describe("COHORTS_CONFIG.getColorSlots", () => {
  it("lets the user pick the color of the average's line", () => {
    expect(COHORTS_CONFIG.getColorSlots(AVERAGE)).toEqual([
      { key: "series", label: "Color", colorName: "accent0" },
    ]);
  });

  it.each<[string, CohortsAnalysisDisplayInfo]>([
    ["the table", INFO],
    ["a line per cohort", CURVES],
    ["a line per group", getInfo({ ...AVERAGE_LINES, breakout: BY_CATEGORY })],
  ])("has no color to pick for %s", (_name, info) => {
    expect(COHORTS_CONFIG.getColorSlots(info)).toEqual([]);
  });
});

describe("COHORTS_CONFIG.getDrillVizSettings", () => {
  it.each<[ProductAnalysisGranularity, string]>([
    ["day", "Days since start"],
    ["week", "Weeks since start"],
    ["month", "Months since start"],
  ])(
    "titles the planner's columns by the granularity: %s",
    (granularity, title) => {
      expect(
        COHORTS_CONFIG.getDrillVizSettings(
          { ...INFO, granularity },
          { breakoutQuery: TABLE_QUERY, eventQuery: TABLE_QUERY },
        ),
      ).toEqual({
        column_settings: {
          [getColumnKey({ name: "USER_ID" })]: { column_title: "User ID" },
          [getColumnKey({ name: "__mb_person" })]: { column_title: "User ID" },
          [getColumnKey({ name: "__mb_cohort" })]: {
            column_title: "Cohort",
            time_enabled: null,
          },
          [getColumnKey({ name: "__mb_offset" })]: { column_title: title },
          [getColumnKey({ name: "__mb_events" })]: {
            column_title: "Return events",
          },
          [getColumnKey({ name: "__mb_date" })]: {
            column_title: "Came back",
            time_enabled: null,
          },
        },
      });
    },
  );

  it('says that people came back on or after the date by the "or later" rule', () => {
    expect(
      COHORTS_CONFIG.getDrillVizSettings(
        { ...BY_DATE, "cohorts.return_rule": "or-later" },
        { breakoutQuery: TABLE_QUERY, eventQuery: TABLE_QUERY },
      ).column_settings?.[getColumnKey({ name: "__mb_date" })],
    ).toEqual({ column_title: "Came back on or after", time_enabled: null });
  });

  it("titles the cohort by the breakout, whose groups the cohorts are", () => {
    expect(
      COHORTS_CONFIG.getDrillVizSettings(
        { ...INFO, breakout: BY_CATEGORY },
        { breakoutQuery: TABLE_QUERY, eventQuery: TABLE_QUERY },
      ).column_settings?.[getColumnKey({ name: "__mb_cohort" })],
    ).toEqual({ column_title: "Product → Category" });
  });
});

describe("COHORTS_CONFIG.describeDrill", () => {
  it("names the cohort and the period the people came back in", () => {
    expect(
      COHORTS_CONFIG.describeDrill(INFO, getDrillValues("January 4, 2026", 2)),
    ).toBe("Started January 4, 2026 and came back in week 2");
  });

  it("says so when the people came back in that period or later", () => {
    expect(
      COHORTS_CONFIG.describeDrill(
        { ...INFO, "cohorts.return_rule": "or-later" },
        getDrillValues("January 4, 2026", 2),
      ),
    ).toBe("Started January 4, 2026 and came back in week 2 or later");
  });

  it.each<[ProductAnalysisGranularity, string, string]>([
    [
      "day",
      "January 4, 2026",
      "Started January 4, 2026 and came back on day 3",
    ],
    ["month", "January 2026", "Started January 2026 and came back in month 3"],
  ])(
    "names the period by the granularity: %s",
    (granularity, cohort, title) => {
      expect(
        COHORTS_CONFIG.describeDrill(
          { ...INFO, granularity },
          getDrillValues(cohort, 3),
        ),
      ).toBe(title);
    },
  );

  it.each<[ProductAnalysisGranularity, CohortsReturnRule, string]>([
    ["day", "exactly", "Came back on day 2"],
    ["day", "or-later", "Came back on day 2 or later"],
    ["week", "exactly", "Came back in week 2"],
    ["week", "or-later", "Came back in week 2 or later"],
    ["month", "exactly", "Came back in month 2"],
    ["month", "or-later", "Came back in month 2 or later"],
  ])(
    "names only the period for a point of the average: %s, %s",
    (granularity, returnRule, title) => {
      expect(
        COHORTS_CONFIG.describeDrill(
          { ...AVERAGE, granularity, "cohorts.return_rule": returnRule },
          getDrillValues(undefined, 2),
        ),
      ).toBe(title);
    },
  );

  it.each<[ProductAnalysisGranularity, CohortsReturnRule, string]>([
    ["day", "exactly", "Widget, came back on day 2"],
    ["day", "or-later", "Widget, came back on day 2 or later"],
    ["week", "exactly", "Widget, came back in week 2"],
    ["week", "or-later", "Widget, came back in week 2 or later"],
    ["month", "exactly", "Widget, came back in month 2"],
    ["month", "or-later", "Widget, came back in month 2 or later"],
  ])(
    "names the group of a breakout: %s, %s",
    (granularity, returnRule, title) => {
      expect(
        COHORTS_CONFIG.describeDrill(
          {
            ...INFO,
            granularity,
            "cohorts.return_rule": returnRule,
            breakout: BY_CATEGORY,
          },
          getDrillValues("Widget", 2),
        ),
      ).toBe(title);
    },
  );

  it.each<
    [ProductAnalysisGranularity, CohortsReturnRule, string, string, string]
  >([
    [
      "day",
      "exactly",
      "January 4, 2026",
      "January 6, 2026",
      "Started January 4, 2026 and came back on January 6, 2026",
    ],
    [
      "day",
      "or-later",
      "January 4, 2026",
      "January 6, 2026",
      "Started January 4, 2026 and came back on January 6, 2026 or later",
    ],
    [
      "week",
      "exactly",
      "January 4, 2026",
      "January 18, 2026",
      "Started January 4, 2026 and came back in the week of January 18, 2026",
    ],
    [
      "week",
      "or-later",
      "January 4, 2026",
      "January 18, 2026",
      "Started January 4, 2026 and came back in the week of January 18, 2026 or later",
    ],
    [
      "month",
      "exactly",
      "January 2026",
      "March 2026",
      "Started January 2026 and came back in March 2026",
    ],
    [
      "month",
      "or-later",
      "January 2026",
      "March 2026",
      "Started January 2026 and came back in March 2026 or later",
    ],
  ])(
    "names the cohort and the date of a point by date: %s, %s",
    (granularity, returnRule, cohort, date, title) => {
      const values = new Map<string, DrillValue>([
        [
          "__mb_cohort",
          { value: "2026-01-04T00:00:00Z", displayValue: cohort },
        ],
        ["__mb_date", { value: "2026-01-18T00:00:00Z", displayValue: date }],
      ]);

      expect(
        COHORTS_CONFIG.describeDrill(
          { ...BY_DATE, granularity, "cohorts.return_rule": returnRule },
          values,
        ),
      ).toBe(title);
    },
  );

  it.each<[string, string | undefined, RowValue | undefined]>([
    ["no cohort", undefined, 2],
    ["no offset", "January 4, 2026", undefined],
    ["an offset that isn't a number", "January 4, 2026", "2"],
  ])("can't say for a drill with %s", (_case, cohort, offset) => {
    expect(
      COHORTS_CONFIG.describeDrill(INFO, getDrillValues(cohort, offset)),
    ).toBeNull();
  });
});

describe("a click on the chart of a Cohorts analysis", () => {
  const PERIOD = {
    base_type: "type/DateTime",
    effective_type: "type/DateTime",
  };
  const COHORT = createMockColumn({
    ...PERIOD,
    name: "__mb_cohort",
    unit: "week",
  });
  const DATE = createMockColumn({ ...PERIOD, name: "__mb_date", unit: "week" });
  const OFFSET = createMockColumn({
    name: "__mb_offset",
    base_type: "type/Integer",
  });
  const GROUP = createMockColumn({
    name: "__mb_cohort",
    base_type: "type/Text",
  });
  const HOUR = createMockColumn({
    ...PERIOD,
    name: "__mb_cohort",
    unit: "hour",
  });

  const BREAKOUT_QUERY = LibAnalysis.breakoutQuery(
    createCohortsAnalysis(ORDERS_ID, COHORTS_EVENTS_PROVIDER),
  );

  type Click = [DatasetColumn, RowValue][];

  /** The title of the drill from a click on these values, or null without a drill. */
  const getClickTitle = (
    changes: LibAnalysis.AnalysisChanges<"cohorts">,
    click: Click,
  ) => {
    const analysis = createCohortsAnalysis(
      ORDERS_ID,
      COHORTS_EVENTS_PROVIDER,
      changes,
    );
    const info = getCohortsInfo(analysis);
    const query = LibAnalysis.buildQuery(analysis);
    const drill = getClickedDrill(query, {
      dimensions: click.map(([column, value]) => ({ column, value })),
    });
    if (drill === null) {
      return null;
    }
    const series: RawSeries = [
      {
        card: createMockCard({
          display: COHORTS_CONFIG.getDisplay(info),
          visualization_settings: COHORTS_CONFIG.getVizSettings(info),
        }),
        data: createMockDatasetData({
          cols: click.map(([column]) => column),
          rows: [],
        }),
      },
    ];
    return COHORTS_CONFIG.describeDrill(
      info,
      getClickedDrillValues(query, series, drill),
    );
  };

  const JANUARY_4 = "2026-01-04T00:00:00Z";
  const JANUARY_18 = "2026-01-18T00:00:00Z";

  it.each<[string, LibAnalysis.AnalysisChanges<"cohorts">, Click, string]>([
    [
      "a cell of the table",
      {},
      [
        [COHORT, JANUARY_4],
        [OFFSET, 2],
      ],
      "Started January 4, 2026 and came back in week 2",
    ],
    [
      "a point of a cohort's curve",
      CURVES_VIEW,
      [
        [OFFSET, 2],
        [COHORT, JANUARY_4],
      ],
      "Started January 4, 2026 and came back in week 2",
    ],
    [
      "a point of the average",
      { ...CURVES_VIEW, "cohorts.lines": "average" },
      [[OFFSET, 2]],
      "Came back in week 2",
    ],
    [
      "a point of a cohort's curve by date",
      { ...CURVES_VIEW, "cohorts.x_axis": "date" },
      [
        [DATE, JANUARY_18],
        [COHORT, JANUARY_4],
      ],
      "Started January 4, 2026 and came back in the week of January 18, 2026",
    ],
    [
      "a point of a group's curve",
      {
        ...CURVES_VIEW,
        breakout: getBreakoutClause(BREAKOUT_QUERY, "Product → Category"),
      },
      [
        [OFFSET, 2],
        [GROUP, "Widget"],
      ],
      "Widget, came back in week 2",
    ],
    [
      "a point of a group's curve, with the time of a group by the hour",
      {
        ...CURVES_VIEW,
        breakout: getBreakoutClause(BREAKOUT_QUERY, "Created At", "hour"),
      },
      [
        [OFFSET, 2],
        [HOUR, "2026-01-04T10:00:00Z"],
      ],
      "January 4, 2026, 10:00 AM, came back in week 2",
    ],
    [
      "a point of the group without a value",
      {
        ...CURVES_VIEW,
        breakout: getBreakoutClause(BREAKOUT_QUERY, "Product → Category"),
      },
      [
        [OFFSET, 2],
        [GROUP, null],
      ],
      "(empty), came back in week 2",
    ],
  ])("drills from %s", (_name, changes, click, title) => {
    expect(getClickTitle(changes, click)).toBe(title);
  });

  it.each<[string, LibAnalysis.AnalysisChanges<"cohorts">, Click]>([
    ["a legend item of the curves", CURVES_VIEW, [[COHORT, JANUARY_4]]],
    [
      "a legend item of the curves by date",
      { ...CURVES_VIEW, "cohorts.x_axis": "date" },
      [[COHORT, JANUARY_4]],
    ],
  ])("doesn't drill from %s", (_name, changes, click) => {
    expect(getClickTitle(changes, click)).toBeNull();
  });
});
