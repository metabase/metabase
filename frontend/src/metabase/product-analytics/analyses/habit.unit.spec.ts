import { color } from "metabase/ui/colors";
import { ALL_ACCENT_COLOR_NAMES } from "metabase/ui/colors/constants/accents";
import type * as LibAnalysis from "metabase-lib/analysis";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { RowValue } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import type { DrillValue } from "../drills/drill";
import {
  EVENTS_PROVIDER,
  ORDERS_EVENT_TABLE,
  createHabitAnalysis,
  getBreakoutClause,
  getHabitInfo,
  getTableQuery,
} from "../test-utils";

import { HABIT_CONFIG } from "./habit";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
const BY_CATEGORY = getBreakoutClause(TABLE_QUERY, "Product → Category");
const BY_MONTH = getBreakoutClause(TABLE_QUERY, "Created At", "month");

const INFO = getHabitInfo(
  createHabitAnalysis(ORDERS_EVENT_TABLE.id, EVENTS_PROVIDER),
);

const PICKED_COLOR = "accent5-dark";

const PEOPLE_KEY = getColumnKey({ name: "__mb_people" });

describe("HABIT_CONFIG.getVizSettings", () => {
  it("shows how many people showed up", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings(INFO);

    expect(vizSettings["graph.y_axis.title_text"]).toBe("People");
    expect(vizSettings.column_settings?.[PEOPLE_KEY]).toBeUndefined();
  });

  it("shows people as a percent of the total", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings({
      ...INFO,
      "habit.values": "percent",
    });

    expect(vizSettings["graph.y_axis.title_text"]).toBe("Percent of total");
    expect(vizSettings.column_settings?.[PEOPLE_KEY]).toEqual({
      number_style: "percent",
    });
  });

  it("shows people as a percent of their group", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings({
      ...INFO,
      "habit.values": "percent",
      breakout: BY_CATEGORY,
    });

    expect(vizSettings["graph.y_axis.title_text"]).toBe("Percent of the group");
  });

  it("doesn't choose colors for a breakout's groups", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings({
      ...INFO,
      breakout: BY_CATEGORY,
    });

    expect(vizSettings.series_settings).toBeUndefined();
  });

  it("shows a series per group of a breakout", () => {
    expect(HABIT_CONFIG.getVizSettings(INFO)["graph.dimensions"]).toEqual([
      "__mb_periods",
    ]);
    expect(
      HABIT_CONFIG.getVizSettings({ ...INFO, breakout: BY_CATEGORY })[
        "graph.dimensions"
      ],
    ).toEqual(["__mb_periods", "__mb_breakout"]);
  });

  it("shows people in the shared color, which follows the palette", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings(INFO);

    expect(vizSettings.series_settings?.__mb_people).toEqual({
      title: "People",
      color: color("accent0"),
      color_name: "accent0",
    });
  });

  it("shows people in the picked color", () => {
    const vizSettings = HABIT_CONFIG.getVizSettings({
      ...INFO,
      "display.colors": { series: PICKED_COLOR },
    });

    expect(vizSettings.series_settings?.__mb_people).toEqual({
      title: "People",
      color: color(PICKED_COLOR),
      color_name: PICKED_COLOR,
    });
  });
});

describe("HABIT_CONFIG.getDefaultDisplaySettings", () => {
  it("starts with a chart per group of a breakout", () => {
    expect(
      HABIT_CONFIG.getDefaultDisplaySettings({
        ...INFO,
        breakout: BY_CATEGORY,
      }),
    ).toEqual({ "small_multiples.column": "__mb_breakout" });
  });

  it("starts with one chart without a breakout", () => {
    expect(HABIT_CONFIG.getDefaultDisplaySettings(INFO)).toEqual({});
  });
});

describe("HABIT_CONFIG.getColorSlots", () => {
  it("offers the chart's one color, which starts as the shared color", () => {
    expect(HABIT_CONFIG.getColorSlots(INFO)).toEqual([
      { key: "series", label: "Color", colorName: "accent0" },
    ]);
  });

  it("gives the picked color", () => {
    expect(
      HABIT_CONFIG.getColorSlots({
        ...INFO,
        "display.colors": { series: PICKED_COLOR },
      }),
    ).toEqual([{ key: "series", label: "Color", colorName: PICKED_COLOR }]);
  });

  it.each(ALL_ACCENT_COLOR_NAMES)(
    "can pick every color of the palette: %s",
    (colorName) => {
      const info = getHabitInfo(
        createHabitAnalysis(ORDERS_EVENT_TABLE.id, EVENTS_PROVIDER, {
          "display.colors": { series: colorName },
        }),
      );

      expect(HABIT_CONFIG.getColorSlots(info)).toEqual([
        { key: "series", label: "Color", colorName },
      ]);
    },
  );

  it("offers no color for a breakout, whose groups take the palette's", () => {
    expect(
      HABIT_CONFIG.getColorSlots({
        ...INFO,
        breakout: BY_CATEGORY,
        "display.colors": { series: PICKED_COLOR },
      }),
    ).toEqual([]);
  });
});

describe("HABIT_CONFIG.getDrillVizSettings", () => {
  const getColumnTitle = (
    settings: LibAnalysis.HabitAnalysisDisplayInfo,
    column: string,
  ) =>
    HABIT_CONFIG.getDrillVizSettings(settings, {
      breakoutQuery: TABLE_QUERY,
      eventQuery: TABLE_QUERY,
    }).column_settings?.[getColumnKey({ name: column })]?.column_title;

  it.each([
    { granularity: "day", title: "Days active" },
    { granularity: "week", title: "Weeks active" },
  ] as const)(
    "titles the periods column by $granularity",
    ({ granularity, title }) => {
      expect(getColumnTitle({ ...INFO, granularity }, "__mb_periods")).toBe(
        title,
      );
    },
  );

  it.each([
    { breakout: BY_CATEGORY, title: "Product → Category" },
    { breakout: BY_MONTH, title: "Created At: Month" },
  ])("titles the breakout column $title", ({ breakout, title }) => {
    expect(getColumnTitle({ ...INFO, breakout }, "__mb_breakout")).toBe(title);
  });

  it("doesn't title a breakout column without a breakout", () => {
    expect(getColumnTitle(INFO, "__mb_breakout")).toBeUndefined();
  });
});

const getPeriodsValue = (periods: RowValue): [string, DrillValue] => [
  "__mb_periods",
  { value: periods, displayValue: String(periods) },
];

describe("HABIT_CONFIG.describeDrill", () => {
  it.each([
    { granularity: "day", periods: 1, label: "People active on 1 day" },
    { granularity: "day", periods: 6, label: "People active on 6 days" },
    { granularity: "week", periods: 1, label: "People active in 1 week" },
    { granularity: "week", periods: 3, label: "People active in 3 weeks" },
  ] as const)(
    "describes people active in $periods periods by $granularity",
    ({ granularity, periods, label }) => {
      expect(
        HABIT_CONFIG.describeDrill(
          { ...INFO, granularity },
          new Map([getPeriodsValue(periods)]),
        ),
      ).toBe(label);
    },
  );

  it("describes people active in a group, as the chart shows it", () => {
    const values = new Map([
      getPeriodsValue(6),
      [
        "__mb_breakout",
        {
          value: "2026-10-01",
          displayValue: "October 2026",
        },
      ],
    ]);

    expect(
      HABIT_CONFIG.describeDrill({ ...INFO, breakout: BY_MONTH }, values),
    ).toBe("People active on 6 days · October 2026");
  });

  it.each([
    ["no number of periods", new Map<string, DrillValue>()],
    ["periods that aren't a number", new Map([getPeriodsValue("6")])],
  ])("can't describe a drill with %s", (_description, values) => {
    expect(HABIT_CONFIG.describeDrill(INFO, values)).toBeNull();
  });
});
