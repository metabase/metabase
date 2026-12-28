import { registerVisualizations } from "metabase/visualizations/register";
import type { ClickObject } from "metabase/visualizations/types";
import { getComputedSettingsForSeries } from "metabase/viz-core";

import {
  PEOPLE_COLUMN,
  PLAN_COLUMN,
  STATES_BY_PLAN_SETTINGS,
  WEEK_COLUMN,
  createSmallMultiplesSeries,
} from "./test-utils";
import {
  getSmallMultiplesCharts,
  hasSmallMultiples,
  withGroupDimension,
} from "./utils";

registerVisualizations();

describe("hasSmallMultiples", () => {
  it("is true for one card whose settings name a column", () => {
    expect(hasSmallMultiples([createSmallMultiplesSeries()])).toBe(true);
  });

  it("is true before the card's data has loaded", () => {
    const { card } = createSmallMultiplesSeries();

    expect(hasSmallMultiples([{ card }])).toBe(true);
  });

  it.each([
    { name: "no series", rawSeries: undefined },
    {
      name: "a card whose settings name no column",
      rawSeries: [createSmallMultiplesSeries({ settings: {} })],
    },
    {
      name: "several cards",
      rawSeries: [createSmallMultiplesSeries(), createSmallMultiplesSeries()],
    },
    {
      name: "a card with a display that has no small multiples",
      rawSeries: [createSmallMultiplesSeries({ display: "pie" })],
    },
  ])("is false for $name", ({ rawSeries }) => {
    expect(hasSmallMultiples(rawSeries)).toBe(false);
  });
});

describe("getSmallMultiplesCharts", () => {
  it("makes a chart per group, with the settings of the whole result", () => {
    const rawSeries = [createSmallMultiplesSeries()];

    const charts = getSmallMultiplesCharts({ rawSeries });

    expect(charts?.charts.map(({ label }) => label)).toEqual(["Pro", "Free"]);
    expect(charts?.column).toBe(PLAN_COLUMN);
    expect(charts?.settings["graph.dimensions"]).toEqual(["week", "state"]);
    expect(charts?.settings["graph.x_axis.scale"]).toBe("ordinal");
  });

  it("uses the computed settings it is given", () => {
    const rawSeries = [createSmallMultiplesSeries()];
    const settings = {
      ...getSmallMultiplesCharts({ rawSeries })?.settings,
      "graph.x_axis.title_text": "Custom",
    };

    const charts = getSmallMultiplesCharts({ rawSeries, settings });

    expect(charts?.settings).toBe(settings);
  });

  it("turns Stack series off, which keeps the chart's stacking", () => {
    const rawSeries = [
      createSmallMultiplesSeries({
        settings: {
          ...STATES_BY_PLAN_SETTINGS,
          "graph.split_panels": true,
          "stackable.stack_type": "stacked",
        },
      }),
    ];

    const charts = getSmallMultiplesCharts({ rawSeries });

    expect(charts?.settings["graph.split_panels"]).toBe(false);
    expect(charts?.settings["stackable.stack_type"]).toBe("stacked");
    expect(
      charts?.charts.map(
        ({ series }) =>
          getComputedSettingsForSeries(series)["graph.split_panels"],
      ),
    ).toEqual([false, false]);
  });

  it.each([
    {
      name: "has no small multiples setting",
      rawSeries: [createSmallMultiplesSeries({ settings: {} })],
    },
    {
      name: "has no data yet",
      rawSeries: [{ card: createSmallMultiplesSeries().card }],
    },
    {
      name: "can't be drawn with its settings",
      rawSeries: [
        createSmallMultiplesSeries({
          rows: [["Pro"], ["Free"]],
          cols: [PLAN_COLUMN],
          settings: { "small_multiples.column": "plan" },
        }),
      ],
    },
    {
      name: "has no column of that name",
      rawSeries: [
        createSmallMultiplesSeries({
          settings: {
            ...STATES_BY_PLAN_SETTINGS,
            "small_multiples.column": "country",
          },
        }),
      ],
    },
  ])("returns nothing for a card that $name", ({ rawSeries }) => {
    expect(getSmallMultiplesCharts({ rawSeries })).toBeNull();
  });
});

describe("withGroupDimension", () => {
  const clicked: ClickObject = {
    value: 3,
    column: PEOPLE_COLUMN,
    dimensions: [{ column: WEEK_COLUMN, value: "Week 1" }],
  };

  it("adds the group to a click's dimensions", () => {
    expect(withGroupDimension(clicked, PLAN_COLUMN, "Pro").dimensions).toEqual([
      { column: WEEK_COLUMN, value: "Week 1" },
      { column: PLAN_COLUMN, value: "Pro" },
    ]);
  });

  it("adds a group that has no value", () => {
    expect(
      withGroupDimension(clicked, PLAN_COLUMN, null).dimensions,
    ).toContainEqual({ column: PLAN_COLUMN, value: null });
  });

  it("leaves a click that carries the group already, as when the groups are the chart's series", () => {
    const clickedSeries: ClickObject = {
      ...clicked,
      dimensions: [
        { column: WEEK_COLUMN, value: "Week 1" },
        { column: { ...PLAN_COLUMN }, value: "Pro" },
      ],
    };

    expect(withGroupDimension(clickedSeries, PLAN_COLUMN, "Pro")).toBe(
      clickedSeries,
    );
  });

  it("leaves a click that has no dimensions", () => {
    const clickedColumn: ClickObject = { column: PEOPLE_COLUMN };

    expect(withGroupDimension(clickedColumn, PLAN_COLUMN, "Pro")).toBe(
      clickedColumn,
    );
  });
});
