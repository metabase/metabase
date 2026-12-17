import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import {
  extractRemappings,
  getComputedSettingsForSeries,
  getSettingsWidgetsForSeries,
  getVisualizationTransformed,
} from "metabase/viz-core";
import type { CardType, VisualizationSettings } from "metabase-types/api";

import { createSmallMultiplesSeries } from "./test-utils";

registerVisualizations();

const BY_PLAN: VisualizationSettings = {
  "graph.dimensions": ["week", "plan"],
  "graph.metrics": ["people"],
};

const STATES_BY_PLAN: VisualizationSettings = {
  "graph.dimensions": ["week", "state"],
  "graph.metrics": ["people"],
  "small_multiples.column": "plan",
};

type SetupOpts = {
  settings: VisualizationSettings;
  type?: CardType;
  isCombined?: boolean;
};

const setup = ({
  settings,
  type = "product-analysis",
  isCombined = false,
}: SetupOpts) => {
  const { card, data } = createSmallMultiplesSeries({ settings });
  const single = { card: { ...card, type }, data };
  const rawSeries = isCombined ? [single, single] : [single];
  const { series } = getVisualizationTransformed(extractRemappings(rawSeries));
  const widgets = getSettingsWidgetsForSeries(series, () => {});
  return {
    settings: getComputedSettingsForSeries(series),
    getWidget: (id: string) =>
      checkNotNull(widgets.find((widget) => widget.id === id)),
    stackSeriesWidgetIds: widgets
      .filter(({ title, hidden }) => title === "Stack series" && !hidden)
      .map(({ id }) => id),
  };
};

describe("the Stack series toggle", () => {
  it("is off for a product analysis with its series in one chart", () => {
    const { getWidget, stackSeriesWidgetIds } = setup({
      settings: BY_PLAN,
    });

    expect(stackSeriesWidgetIds).toEqual(["small_multiples.column"]);
    expect(getWidget("small_multiples.column").props).toMatchObject({
      value: false,
    });
  });

  it("is on for a product analysis with a chart per series", () => {
    const { getWidget, stackSeriesWidgetIds } = setup({
      settings: { ...BY_PLAN, "small_multiples.column": "plan" },
    });

    expect(stackSeriesWidgetIds).toEqual(["small_multiples.column"]);
    expect(getWidget("small_multiples.column").props).toMatchObject({
      value: true,
    });
  });

  it("draws the series of other questions as panels", () => {
    const { stackSeriesWidgetIds } = setup({
      settings: BY_PLAN,
      type: "question",
    });

    expect(stackSeriesWidgetIds).toEqual(["graph.split_panels"]);
  });

  it.each([
    {
      name: "has no series to split",
      settings: { ...BY_PLAN, "graph.dimensions": ["week"] },
    },
    {
      name: "is split by a column outside its dimensions",
      settings: STATES_BY_PLAN,
    },
  ])("is hidden for a product analysis that $name", ({ settings }) => {
    expect(setup({ settings }).stackSeriesWidgetIds).toEqual([]);
  });
});

describe("small_multiples.column", () => {
  it("is dropped when the result has no such column", () => {
    const { settings } = setup({
      settings: { ...BY_PLAN, "small_multiples.column": "country" },
    });

    expect(settings["small_multiples.column"]).toBeUndefined();
  });

  it("leaves Stack series on for cards combined in one chart", () => {
    const { settings } = setup({
      settings: { ...STATES_BY_PLAN, "graph.split_panels": true },
      type: "question",
      isCombined: true,
    });

    expect(settings["small_multiples.column"]).toBeUndefined();
    expect(settings["graph.split_panels"]).toBe(true);
  });

  it("turns off stacking and hides the legend when each chart has one series", () => {
    const { settings, getWidget } = setup({
      settings: {
        ...BY_PLAN,
        "small_multiples.column": "plan",
        "stackable.stack_type": "normalized",
      },
    });

    expect(settings["stackable.stack_type"]).toBeNull();
    expect(getWidget("stackable.stack_type").hidden).toBe(true);
    expect(getWidget("legend.position").hidden).toBe(true);
  });

  it("keeps stacking and the legend when each chart has several series", () => {
    const { settings, getWidget } = setup({
      settings: { ...STATES_BY_PLAN, "stackable.stack_type": "stacked" },
    });

    expect(settings["stackable.stack_type"]).toBe("stacked");
    expect(getWidget("stackable.stack_type").hidden).toBe(false);
    expect(getWidget("legend.position").hidden).toBe(false);
  });
});
