import { DEFAULT_VISUALIZATION_THEME } from "metabase/viz-core";
import type { VisualizationSettings } from "metabase-types/api";

import { createColorGetter, normalizeVisualizationColors } from "./colors";
import {
  INJECTED_COLOR,
  NESTED_IMAGE_COLOR,
  URL_PAINT,
} from "./colors.unit.spec.fixtures";
import { replaceFunctionalColors } from "./svg";

describe("static chart axis colors", () => {
  it("uses the same opaque gray for axis lines and gridlines", () => {
    const axisColor = createColorGetter()("chart-axis");
    const gridlineColor =
      DEFAULT_VISUALIZATION_THEME.cartesian.splitLine.lineStyle.color;

    expect(axisColor).toBe("#DCDFE0");
    expect(gridlineColor).toBe(axisColor);
    expect(replaceFunctionalColors(`<path stroke="${gridlineColor}"/>`)).toBe(
      `<path stroke="${axisColor}"/>`,
    );
  });
});

describe("normalizeVisualizationColors", () => {
  const normalizeWaterfallIncrease = (value: string) =>
    normalizeVisualizationColors({ "waterfall.increase_color": value })[
      "waterfall.increase_color"
    ];

  it.each([
    ["a nested data: image", NESTED_IMAGE_COLOR],
    ["an attribute break-out", INJECTED_COLOR],
    ["a url() paint", URL_PAINT],
    ["garbage", "not a colour"],
    ["an empty string", ""],
  ])("drops %s so the setting falls back to its default", (_label, value) => {
    const settings = normalizeVisualizationColors({
      "waterfall.increase_color": value,
    });

    expect(settings).not.toHaveProperty("waterfall.increase_color");
  });

  it.each([
    ["hex", "#509ee3", "#509EE3"],
    ["short hex", "#fff", "#FFFFFF"],
    ["rgb", "rgb(80, 158, 227)", "#509EE3"],
    ["opaque rgba", "rgba(80, 158, 227, 1)", "#509EE3"],
    ["hsl", "hsl(0, 100%, 50%)", "#FF0000"],
    ["a named colour", "rebeccapurple", "#663399"],
  ])("keeps the colour of %s as hex", (_label, value, expected) => {
    expect(normalizeWaterfallIncrease(value)).toBe(expected);
  });

  it("keeps the alpha of a translucent colour", () => {
    expect(normalizeWaterfallIncrease("rgba(80, 158, 227, 0.5)")).toBe(
      "rgba(80, 158, 227, 0.5)",
    );
  });

  it("normalises colours nested in series, row and formatting settings", () => {
    const settings = normalizeVisualizationColors({
      series_settings: {
        Amount: { color: INJECTED_COLOR, title: "Amount" },
        Count: { color: "red", "trendline.color": URL_PAINT },
      },
      "graph.series_order": [
        { key: "a", name: "a", enabled: true, color: URL_PAINT },
      ],
      "pie.rows": [
        {
          key: "a",
          name: "a",
          originalName: "a",
          color: "#00ff00",
          defaultColor: true,
          enabled: true,
          hidden: false,
          isOther: false,
        },
      ],
      "table.column_formatting": [
        {
          columns: ["Amount"],
          type: "range",
          colors: ["#ffffff", INJECTED_COLOR],
          min_type: null,
          max_type: null,
        },
      ],
    });

    expect(settings.series_settings).toEqual({
      Amount: { title: "Amount" },
      Count: { color: "#FF0000" },
    });
    expect(settings["graph.series_order"]).toEqual([
      { key: "a", name: "a", enabled: true },
    ]);
    expect(settings["pie.rows"]?.[0].color).toBe("#00FF00");
    expect(settings["table.column_formatting"]?.[0]).not.toHaveProperty(
      "colors",
    );
  });

  it("drops a colour list holding any unusable entry, and keeps a valid one", () => {
    const settings: VisualizationSettings = normalizeVisualizationColors({
      "graph.colors": ["#ff0000", URL_PAINT],
      "map.colors": ["#ff0000", "blue"],
    });

    expect(settings).not.toHaveProperty("graph.colors");
    expect(settings["map.colors"]).toEqual(["#FF0000", "#0000FF"]);
  });

  it("normalises the values of colour maps keyed by data", () => {
    const settings = normalizeVisualizationColors({
      "pie.colors": { Soy: "#ff0000", Rye: INJECTED_COLOR },
      "series_settings.colors": { Amount: URL_PAINT, Count: "blue" },
    });

    expect(settings["pie.colors"]).toEqual({ Soy: "#FF0000" });
    expect(settings["series_settings.colors"]).toEqual({ Count: "#0000FF" });
  });

  it("does not treat series named like colour settings as colours", () => {
    const settings = normalizeVisualizationColors({
      series_settings: { color: { title: "Paint colour" } },
    });

    expect(settings.series_settings).toEqual({
      color: { title: "Paint colour" },
    });
  });

  it.each(["source", "target", "gray"] as const)(
    "keeps the sankey edge colour mode %s",
    (mode) => {
      expect(
        normalizeVisualizationColors({ "sankey.edge_color": mode })[
          "sankey.edge_color"
        ],
      ).toBe(mode);
    },
  );

  it("drops a sankey edge colour that is not one of its modes", () => {
    const edgeColor =
      // Stored settings are not validated, so a card can hold any string
      INJECTED_COLOR as VisualizationSettings["sankey.edge_color"];

    expect(
      normalizeVisualizationColors({ "sankey.edge_color": edgeColor }),
    ).not.toHaveProperty("sankey.edge_color");
  });
});
