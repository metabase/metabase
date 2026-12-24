import ReactDOMServer from "react-dom/server";

import { StaticVisualization } from "metabase/static-viz/components/StaticVisualization";
import { createStaticRenderingContext } from "metabase/static-viz/lib/rendering-context";
import { STATIC_CARTESIAN_CHART_SIZE } from "metabase/static-viz/lib/utils";
import type { RawSeries } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import { MAX_COHORTS } from "./layout";
import {
  createDailySeries,
  createGroupSeries,
  createWeeklySeries,
} from "./stories-data";

type SetupOpts = {
  rawSeries: RawSeries;
  width?: number;
  height?: number;
  fitWithinBounds?: boolean;
};

const getTags = (markup: string, name: string) =>
  Array.from(
    markup.matchAll(new RegExp(`<${name}\\b[^>]*>`, "g")),
    ([tag]) => tag,
  );

const getAttribute = (tag: string, name: string) =>
  new RegExp(`\\s${name}="([^"]*)"`).exec(tag)?.[1];

const toSvg = (opts: SetupOpts) =>
  ReactDOMServer.renderToStaticMarkup(
    <StaticVisualization
      renderingContext={createStaticRenderingContext()}
      {...opts}
    />,
  );

const readSvg = (markup: string) => {
  const [svg] = getTags(markup, "svg");
  return {
    size: {
      width: Number(getAttribute(svg, "width")),
      height: Number(getAttribute(svg, "height")),
    },
    texts: Array.from(
      markup.matchAll(/<tspan[^>]*>([^<]*)<\/tspan>/g),
      ([, text]) => text,
    ),
    cells: getTags(markup, "rect").map((tag) => ({
      fill: getAttribute(tag, "fill"),
      opacity: Number(getAttribute(tag, "fill-opacity")),
      x: Number(getAttribute(tag, "x")),
      width: Number(getAttribute(tag, "width")),
    })),
    fills: [...getTags(markup, "rect"), ...getTags(markup, "text")].map((tag) =>
      getAttribute(tag, "fill"),
    ),
  };
};

const setup = (opts: SetupOpts) => readSvg(toSvg(opts));

describe("static CohortTable", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("draws a row per cohort, with its initial count and the share that came back in each period", () => {
    const { size, texts, cells } = setup({
      rawSeries: createWeeklySeries(3),
    });

    expect(texts).toEqual([
      "Cohort",
      "Initial count",
      "Week 0",
      "Week 1",
      "Week 2",
      "January 18, 2026",
      "474",
      "100%",
      "January 11, 2026",
      "437",
      "100%",
      "58.8%",
      "January 4, 2026",
      "400",
      "100%",
      "71.5%",
      "55.5%",
    ]);
    // A cohort has no cell for a period it hasn't reached.
    expect(cells).toHaveLength(6);
    expect(size.width).toBe(STATIC_CARTESIAN_CHART_SIZE.width);
  });

  it("shades a cell by its share of the whole table, or of its own column", () => {
    const getOpacities = (rawSeries: RawSeries) =>
      setup({ rawSeries }).cells.map((cell) => cell.opacity);

    const [newestStart, oldestStart, oldestReturn] = getOpacities(
      createWeeklySeries(2),
    );
    expect([newestStart, oldestStart]).toEqual([1, 1]);
    expect(oldestReturn).toBeGreaterThan(0.7);
    expect(oldestReturn).toBeLessThan(0.75);

    // The one cell of the second period is its column's largest.
    expect(
      getOpacities(createWeeklySeries(2, { "cohort.color_scale": "column" })),
    ).toEqual([1, 1, 1]);
  });

  it("gives every color as hex, since the rasterizer can't parse hsla()", () => {
    const { fills } = setup({ rawSeries: createWeeklySeries(6) });

    expect(fills.length).toBeGreaterThan(0);
    expect(fills.filter((fill) => !/^#[0-9A-F]{6}$/i.test(fill ?? ""))).toEqual(
      [],
    );
  });

  it("follows the card's value format, color and initial count settings", () => {
    const { texts, cells } = setup({
      rawSeries: createWeeklySeries(2, {
        "cohort.value_format": "counts",
        "cohort.color": "#88BF4D",
        "cohort.show_initial_count": false,
      }),
    });

    expect(texts).toEqual([
      "Cohort",
      "Week 0",
      "Week 1",
      "January 11, 2026",
      "437",
      "January 4, 2026",
      "400",
      "286",
    ]);
    expect(cells.map((cell) => cell.fill)).toEqual([
      "#88BF4D",
      "#88BF4D",
      "#88BF4D",
    ]);
  });

  it("draws a breakout's groups as cohorts, with the periods named by the period unit", () => {
    const { texts } = setup({ rawSeries: createGroupSeries() });

    expect(texts).toEqual(
      expect.arrayContaining(["Free", "Starter", "Pro", "(empty)", "Week 1"]),
    );
  });

  it("draws the first periods that fit the width, and says so", () => {
    const { texts } = setup({ rawSeries: createWeeklySeries(16) });
    const periodCount = texts.filter((text) => text.startsWith("Week ")).length;

    expect(periodCount).toBeGreaterThan(3);
    expect(periodCount).toBeLessThan(16);
    expect(texts).toContain("Week 0");
    expect(texts).not.toContain("Week 15");
    expect(texts).toContain("April 19, 2026");
    expect(texts.at(-1)).toBe(`Showing the first ${periodCount} of 16 weeks`);
  });

  it("grows with its cohorts, up to the most an image can have", () => {
    const getHeight = (cohortCount: number) =>
      setup({ rawSeries: createDailySeries(cohortCount) }).size.height;

    expect(getHeight(90)).toBeGreaterThan(getHeight(40) * 2);
    expect(getHeight(MAX_COHORTS + 20)).toBeLessThan(
      getHeight(MAX_COHORTS) + 40,
    );
  });

  it("keeps the latest cohorts past the most an image can have", () => {
    const { texts } = setup({
      rawSeries: createDailySeries(MAX_COHORTS + 20),
    });

    // The cohorts are the days from January 4, 2026 on.
    expect(texts).not.toContain("January 4, 2026");
    expect(texts).toContain("January 24, 2026");
    expect(texts.at(-1)).toMatch(
      new RegExp(
        `^Showing the latest ${MAX_COHORTS} of ${MAX_COHORTS + 20} cohorts`,
      ),
    );
  });

  it("draws the latest cohorts that fit a box, with only the periods they have reached", () => {
    const { size, texts } = setup({
      rawSeries: createWeeklySeries(16),
      width: 900,
      height: 170,
      fitWithinBounds: true,
    });

    expect(size).toEqual({ width: 900, height: 170 });
    expect(texts).toEqual(
      expect.arrayContaining([
        "April 5, 2026",
        "April 12, 2026",
        "April 19, 2026",
      ]),
    );
    expect(texts).not.toContain("March 29, 2026");
    expect(texts).toContain("Week 2");
    expect(texts).not.toContain("Week 3");
    expect(texts.at(-1)).toBe("Showing the latest 3 of 16 cohorts");
  });

  it("shortens a note that is wider than its box", () => {
    const { texts } = setup({
      rawSeries: createWeeklySeries(16),
      width: 180,
      height: 130,
      fitWithinBounds: true,
    });

    expect(texts.at(-1)).toMatch(/^Showing the latest 2 of 16 .*…$/);
  });

  it("gives the initial count's room to the periods in a narrow box", () => {
    const getTexts = (width: number) =>
      setup({
        rawSeries: createWeeklySeries(16),
        width,
        height: 400,
        fitWithinBounds: true,
      }).texts;

    expect(getTexts(540)).toContain("Initial count");
    expect(getTexts(300)).not.toContain("Initial count");
    expect(getTexts(300)).toEqual(
      expect.arrayContaining(["Week 0", "Week 1", "Week 2"]),
    );
  });

  it("keeps every column inside a box as narrow as the smallest card", () => {
    const width = 163;
    const { cells, texts } = setup({
      rawSeries: createWeeklySeries(16),
      width,
      height: 85,
      fitWithinBounds: true,
    });

    expect(texts).toContain("Week 0");
    expect(texts).not.toContain("Initial count");
    expect(cells.length).toBeGreaterThan(0);
    expect(cells.filter((cell) => cell.x + cell.width > width)).toEqual([]);
  });

  it("leaves the note out of a box too short for a cohort and the note", () => {
    const { texts } = setup({
      rawSeries: createWeeklySeries(16),
      width: 540,
      height: 80,
      fitWithinBounds: true,
    });

    expect(texts).toContain("April 19, 2026");
    expect(texts.filter((text) => text.startsWith("Showing"))).toEqual([]);
  });

  it("says that a result without a whole cohort cell has no results", () => {
    const [{ card, data }] = createWeeklySeries(2);
    const rawSeries: RawSeries = [
      {
        card,
        data: {
          ...data,
          rows: data.rows.map(([cohort, _offset, ...values]) => [
            cohort,
            null,
            ...values,
          ]),
        },
      },
    ];

    expect(setup({ rawSeries }).texts).toEqual(["No results"]);
  });

  it("keeps the first groups of a breakout that doesn't fit a box", () => {
    const { texts } = setup({
      rawSeries: createGroupSeries(),
      width: 900,
      height: 130,
      fitWithinBounds: true,
    });

    expect(texts).toEqual(expect.arrayContaining(["Free", "Starter"]));
    expect(texts).not.toContain("(empty)");
    expect(texts.at(-1)).toBe("Showing the first 2 of 4 cohorts");
  });

  it("can't draw a result without the cohort columns", () => {
    const rawSeries: RawSeries = [
      {
        card: createMockCard({ display: "cohort" }),
        data: createMockDatasetData({
          cols: [createMockColumn({ name: "cohort" })],
          rows: [["2026-01-04T00:00:00Z"]],
        }),
      },
    ];
    jest.spyOn(console, "error").mockImplementation(() => undefined);

    expect(() => setup({ rawSeries })).toThrow(
      "The cohort table needs these columns: offset, cohort_size, retained",
    );
  });
});
