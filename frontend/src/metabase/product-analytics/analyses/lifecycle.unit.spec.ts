import { color } from "metabase/ui/colors";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { ProductAnalysisGranularity, RowValue } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import type { DrillValue } from "../drills/drill";
import {
  EVENTS_PROVIDER,
  createLifecycleAnalysis,
  getBreakoutClause,
  getLifecycleInfo,
  getTableQuery,
} from "../test-utils";

import { LIFECYCLE_CONFIG } from "./lifecycle";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
const BY_CATEGORY = getBreakoutClause(TABLE_QUERY, "Product → Category");

const INFO = getLifecycleInfo(
  createLifecycleAnalysis(ORDERS_ID, EVENTS_PROVIDER),
);

const PICKED_COLOR = "accent5-dark";

describe("LIFECYCLE_CONFIG.getDefaultDisplaySettings", () => {
  it("stacks the groups, which the user can change", () => {
    expect(LIFECYCLE_CONFIG.getDefaultDisplaySettings(INFO)).toEqual({
      "stackable.stack_type": "stacked",
    });
    expect(LIFECYCLE_CONFIG.getVizSettings(INFO)).not.toHaveProperty([
      "stackable.stack_type",
    ]);
  });
});

describe("LIFECYCLE_CONFIG.getVizSettings", () => {
  it("draws the groups in their own order, names and colors", () => {
    const vizSettings = LIFECYCLE_CONFIG.getVizSettings(INFO);

    expect(vizSettings).toMatchObject({
      "graph.tooltip_show_stack_totals": false,
      "graph.x_axis.title_text": "Week",
      "graph.y_axis.title_text": "People",
    });
    expect(vizSettings["graph.series_order"]?.map(({ name }) => name)).toEqual([
      "New",
      "Returning",
      "Came back",
      "Went quiet",
    ]);
    expect(vizSettings.series_settings?.dormant).toEqual({
      title: "Went quiet",
      color: color("accent3"),
      color_name: "accent3",
    });
  });

  it("hides the groups that aren't shown", () => {
    const vizSettings = LIFECYCLE_CONFIG.getVizSettings({
      ...INFO,
      "lifecycle.shown": ["new", "resurrected"],
    });

    expect(
      vizSettings["graph.series_order"]?.map(({ key, enabled }) => [
        key,
        enabled,
      ]),
    ).toEqual([
      ["new", true],
      ["returning", false],
      ["resurrected", true],
      ["dormant", false],
    ]);
  });

  it("draws a chart per group of a breakout", () => {
    expect(LIFECYCLE_CONFIG.getVizSettings(INFO)).not.toHaveProperty([
      "small_multiples.column",
    ]);
    expect(
      LIFECYCLE_CONFIG.getVizSettings({ ...INFO, breakout: BY_CATEGORY })[
        "small_multiples.column"
      ],
    ).toBe("__mb_breakout");
  });

  it.each([
    ["person", "People"],
    ["session", "Sessions"],
    ["event", "Events"],
  ] as const)("names the y-axis by what it counts: %s", (counting, title) => {
    expect(
      LIFECYCLE_CONFIG.getVizSettings({ ...INFO, counting })[
        "graph.y_axis.title_text"
      ],
    ).toBe(title);
  });

  it("shows a group in its picked color", () => {
    const vizSettings = LIFECYCLE_CONFIG.getVizSettings({
      ...INFO,
      "display.colors": { "state.new": PICKED_COLOR },
    });

    expect(vizSettings.series_settings?.new).toEqual({
      title: "New",
      color: color(PICKED_COLOR),
      color_name: PICKED_COLOR,
    });
  });
});

describe("LIFECYCLE_CONFIG.getColorSlots", () => {
  it("offers a color per group", () => {
    expect(
      LIFECYCLE_CONFIG.getColorSlots({
        ...INFO,
        "display.colors": { "state.resurrected": PICKED_COLOR },
      }),
    ).toEqual([
      { key: "state.new", label: "New", colorName: "accent0" },
      { key: "state.returning", label: "Returning", colorName: "accent2" },
      { key: "state.resurrected", label: "Came back", colorName: PICKED_COLOR },
      { key: "state.dormant", label: "Went quiet", colorName: "accent3" },
    ]);
  });
});

describe("LIFECYCLE_CONFIG.getDrillVizSettings", () => {
  it("titles the period by the granularity, and the breakout by its column", () => {
    expect(
      LIFECYCLE_CONFIG.getDrillVizSettings(
        { ...INFO, granularity: "month", breakout: BY_CATEGORY },
        { breakoutQuery: TABLE_QUERY, eventQuery: TABLE_QUERY },
      ),
    ).toEqual({
      column_settings: {
        [getColumnKey({ name: "__mb_period" })]: { column_title: "Month" },
        [getColumnKey({ name: "__mb_breakout" })]: {
          column_title: "Product → Category",
        },
      },
    });
  });
});

describe("LIFECYCLE_CONFIG.describeDrill", () => {
  type DrillOpts = {
    state?: RowValue;
    period?: string;
    group?: string;
  };

  const getDrillValues = ({ state, period, group }: DrillOpts) => {
    const values = new Map<string, DrillValue>();
    if (state !== undefined) {
      values.set("__mb_state", { value: state, displayValue: String(state) });
    }
    if (period !== undefined) {
      values.set("__mb_period", {
        value: "2026-03-01T00:00:00Z",
        displayValue: period,
      });
    }
    if (group !== undefined) {
      values.set("__mb_breakout", { value: group, displayValue: group });
    }
    return values;
  };

  it.each<[ProductAnalysisGranularity, string, string]>([
    ["day", "March 1, 2026", "Came back on March 1, 2026"],
    ["week", "March 1, 2026", "Came back in the week of March 1, 2026"],
    ["month", "March 2026", "Came back in March 2026"],
  ])(
    "names the group and the period by the granularity: %s",
    (granularity, period, title) => {
      expect(
        LIFECYCLE_CONFIG.describeDrill(
          { ...INFO, granularity },
          getDrillValues({ state: "resurrected", period }),
        ),
      ).toBe(title);
    },
  );

  it("names the breakout's group", () => {
    expect(
      LIFECYCLE_CONFIG.describeDrill(
        { ...INFO, breakout: BY_CATEGORY },
        getDrillValues({
          state: "dormant",
          period: "March 1, 2026",
          group: "Gadget",
        }),
      ),
    ).toBe("Went quiet in the week of March 1, 2026 · Gadget");
  });

  it.each<[string, DrillOpts]>([
    ["no state", { period: "March 1, 2026" }],
    ["an unknown state", { state: "asleep", period: "March 1, 2026" }],
    ["no period", { state: "new" }],
  ])("can't say for a drill with %s", (_case, drill) => {
    expect(
      LIFECYCLE_CONFIG.describeDrill(INFO, getDrillValues(drill)),
    ).toBeNull();
  });
});
