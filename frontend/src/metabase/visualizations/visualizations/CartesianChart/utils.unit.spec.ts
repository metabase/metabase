import {
  createMockBreakoutSeriesModel,
  createMockCartesianChartModel,
  createMockSeriesModel,
} from "__support__/echarts";
import { checkNotNull } from "metabase/utils/types";
import {
  type CartesianChartColumns,
  type Datum,
  INDEX_KEY,
  X_AXIS_DATA_KEY,
  getDatasetKey,
} from "metabase/viz-core";
import {
  createMockColumn,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import { normalizeDimensionValue } from "./events";
import {
  getClosestDatumIndex,
  getDataSeriesEChartsIndices,
  getHoveredFromHighlighted,
  redirectClipPathsToCopies,
} from "./utils";

const CARD_ID = 101;
const OTHER_CARD_ID = 202;

describe("getHoveredFromHighlighted", () => {
  const categoryColumn = createMockColumn({
    name: "CATEGORY",
    source: "breakout",
  });
  const sourceColumn = createMockColumn({
    name: "SOURCE",
    source: "breakout",
  });
  const sumColumn = createMockColumn({
    name: "sum",
    source: "aggregation",
  });
  const sum2Column = createMockColumn({
    name: "sum_2",
    source: "aggregation",
  });

  function makeChartModel({
    seriesModels,
    dataset,
    cardsColumns,
  }: {
    seriesModels: ReturnType<typeof createMockSeriesModel>[];
    dataset: Datum[];
    cardsColumns: CartesianChartColumns[];
  }) {
    return createMockCartesianChartModel({
      seriesModels,
      dataset,
      // Unjustified type cast. FIXME
      transformedDataset: dataset.map((datum, index) => ({
        ...datum,
        [INDEX_KEY]: index,
      })) as Datum[],
      dimensionModel: {
        column: categoryColumn,
        columnIndex: 0,
        columnByCardId: {
          [CARD_ID]: categoryColumn,
          [OTHER_CARD_ID]: categoryColumn,
        },
        columns: [categoryColumn, categoryColumn],
      },
      cardsColumns,
    });
  }

  it("resolves a single-series hover target from highlighted dimensions", () => {
    const dataKey = getDatasetKey(sumColumn, CARD_ID);
    const dataset: Datum[] = [
      {
        [X_AXIS_DATA_KEY]: "Gadget",
        [dataKey]: 10,
      },
      {
        [X_AXIS_DATA_KEY]: "Widget",
        [dataKey]: 15,
      },
    ];
    const seriesModel = createMockSeriesModel({
      dataKey,
      column: sumColumn,
      cardId: CARD_ID,
    });
    const chartModel = makeChartModel({
      seriesModels: [seriesModel],
      dataset,
      cardsColumns: [
        {
          dimension: { column: categoryColumn, index: 0 },
          metrics: [{ column: sumColumn, index: 1 }],
        },
      ],
    });
    const rawSeries = [createMockSingleSeries({ id: CARD_ID })];

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Gadget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 0, datumIndex: 0 });

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Widget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 0, datumIndex: 1 });
  });

  it("resolves breakout selections across multiple x-axis values", () => {
    const affiliateKey = getDatasetKey(sumColumn, CARD_ID, "Affiliate");
    const organicKey = getDatasetKey(sumColumn, CARD_ID, "Organic");
    const dataset: Datum[] = [
      {
        [X_AXIS_DATA_KEY]: "Gadget",
        [affiliateKey]: 10,
        [organicKey]: 20,
      },
      {
        [X_AXIS_DATA_KEY]: "Widget",
        [affiliateKey]: 11,
        [organicKey]: 21,
      },
    ];
    const affiliateSeries = createMockBreakoutSeriesModel({
      dataKey: affiliateKey,
      column: sumColumn,
      cardId: CARD_ID,
      breakoutColumn: sourceColumn,
      breakoutValue: "Affiliate",
    });
    const organicSeries = createMockBreakoutSeriesModel({
      dataKey: organicKey,
      column: sumColumn,
      cardId: CARD_ID,
      breakoutColumn: sourceColumn,
      breakoutValue: "Organic",
    });
    const chartModel = makeChartModel({
      seriesModels: [affiliateSeries, organicSeries],
      dataset,
      cardsColumns: [
        {
          dimension: { column: categoryColumn, index: 0 },
          breakout: { column: sourceColumn, index: 1 },
          metric: { column: sumColumn, index: 2 },
        },
      ],
    });
    const rawSeries = [createMockSingleSeries({ id: CARD_ID })];

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [
            { columnName: categoryColumn.name, value: "Gadget" },
            { columnName: sourceColumn.name, value: "Affiliate" },
          ],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 0, datumIndex: 0 });

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [
            { columnName: categoryColumn.name, value: "Widget" },
            { columnName: sourceColumn.name, value: "Organic" },
          ],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 1, datumIndex: 1 });
  });

  it("resolves multi-card selections across multiple x-axis values", () => {
    const card1Key = getDatasetKey(sumColumn, CARD_ID);
    const card2Key = getDatasetKey(sumColumn, OTHER_CARD_ID);
    const dataset: Datum[] = [
      {
        [X_AXIS_DATA_KEY]: "Gadget",
        [card1Key]: 10,
        [card2Key]: 30,
      },
      {
        [X_AXIS_DATA_KEY]: "Widget",
        [card1Key]: 15,
        [card2Key]: 35,
      },
    ];
    const card1Series = createMockSeriesModel({
      dataKey: card1Key,
      column: sumColumn,
      cardId: CARD_ID,
    });
    const card2Series = createMockSeriesModel({
      dataKey: card2Key,
      column: sumColumn,
      cardId: OTHER_CARD_ID,
    });
    const chartModel = makeChartModel({
      seriesModels: [card1Series, card2Series],
      dataset,
      cardsColumns: [
        {
          dimension: { column: categoryColumn, index: 0 },
          metrics: [{ column: sumColumn, index: 1 }],
        },
        {
          dimension: { column: categoryColumn, index: 0 },
          metrics: [{ column: sumColumn, index: 1 }],
        },
      ],
    });
    const rawSeries = [
      createMockSingleSeries({ id: CARD_ID }),
      createMockSingleSeries({ id: OTHER_CARD_ID }),
    ];

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Gadget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 0, datumIndex: 0 });

    expect(
      getHoveredFromHighlighted(
        {
          cardId: OTHER_CARD_ID,
          columnName: sumColumn.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Widget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 1, datumIndex: 1 });
  });

  it("selects the correct metric in a multi-metric chart", () => {
    const sumKey = getDatasetKey(sumColumn, CARD_ID);
    const sum2Key = getDatasetKey(sum2Column, CARD_ID);
    const dataset: Datum[] = [
      {
        [X_AXIS_DATA_KEY]: "Gadget",
        [sumKey]: 10,
        [sum2Key]: 20,
      },
    ];
    const sumSeries = createMockSeriesModel({
      dataKey: sumKey,
      column: sumColumn,
      cardId: CARD_ID,
    });
    const sum2Series = createMockSeriesModel({
      dataKey: sum2Key,
      column: sum2Column,
      cardId: CARD_ID,
    });
    const chartModel = makeChartModel({
      seriesModels: [sumSeries, sum2Series],
      dataset,
      cardsColumns: [
        {
          dimension: { column: categoryColumn, index: 0 },
          metrics: [
            { column: sumColumn, index: 1 },
            { column: sum2Column, index: 2 },
          ],
        },
      ],
    });
    const rawSeries = [createMockSingleSeries({ id: CARD_ID })];

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sum2Column.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Gadget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 1, datumIndex: 0 });
  });

  it("normalizes date dimensions when matching the x-axis value", () => {
    const createdAtColumn = createMockColumn({
      name: "CREATED_AT",
      source: "breakout",
      base_type: "type/DateTime",
      effective_type: "type/DateTime",
    });
    const dataKey = getDatasetKey(sumColumn, CARD_ID);
    const normalizedDate = normalizeDimensionValue(
      createdAtColumn,
      "2027-10-01T00:00:00Z",
    );
    const datum: Datum = {
      [X_AXIS_DATA_KEY]: "2027-10-01T00:00:00Z",
      [dataKey]: 10,
    };
    const seriesModel = createMockSeriesModel({
      dataKey,
      column: sumColumn,
      cardId: CARD_ID,
    });
    const chartModel = createMockCartesianChartModel({
      seriesModels: [seriesModel],
      dataset: [datum],
      // Unjustified type cast. FIXME
      transformedDataset: [
        { [X_AXIS_DATA_KEY]: "", [INDEX_KEY]: 0 },
      ] as Datum[],
      dimensionModel: {
        column: createdAtColumn,
        columnIndex: 0,
        columnByCardId: { [CARD_ID]: createdAtColumn },
        columns: [createdAtColumn],
      },
      cardsColumns: [
        {
          dimension: { column: createdAtColumn, index: 0 },
          metrics: [{ column: sumColumn, index: 1 }],
        },
      ],
    });
    const rawSeries = [createMockSingleSeries({ id: CARD_ID })];

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [
            { columnName: createdAtColumn.name, value: normalizedDate },
          ],
        },
        rawSeries,
        chartModel,
      ),
    ).toEqual({ index: 0, datumIndex: 0 });
  });

  it("returns null when card, metric, breakout, or x-axis dimensions do not match", () => {
    const dataKey = getDatasetKey(sumColumn, CARD_ID);
    const datum: Datum = {
      [X_AXIS_DATA_KEY]: "Gadget",
      [dataKey]: 10,
    };
    const seriesModel = createMockSeriesModel({
      dataKey,
      column: sumColumn,
      cardId: CARD_ID,
    });
    const chartModel = makeChartModel({
      seriesModels: [seriesModel],
      dataset: [datum],
      cardsColumns: [
        {
          dimension: { column: categoryColumn, index: 0 },
          breakout: { column: sourceColumn, index: 1 },
          metric: { column: sumColumn, index: 2 },
        },
      ],
    });
    const rawSeries = [
      createMockSingleSeries({ id: CARD_ID }),
      createMockSingleSeries({ id: OTHER_CARD_ID }),
    ];

    expect(
      getHoveredFromHighlighted(
        {
          cardId: OTHER_CARD_ID,
          columnName: sumColumn.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Gadget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toBeNull();

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: "missing-metric",
          dimensions: [{ columnName: categoryColumn.name, value: "Gadget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toBeNull();

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Widget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toBeNull();

    expect(
      getHoveredFromHighlighted(
        {
          cardId: CARD_ID,
          columnName: sumColumn.name,
          dimensions: [{ columnName: categoryColumn.name, value: "Gadget" }],
        },
        rawSeries,
        chartModel,
      ),
    ).toBeNull();
  });
});

describe("getDataSeriesEChartsIndices", () => {
  const seriesModels = [
    createMockSeriesModel({ dataKey: "1:count" }),
    createMockSeriesModel({ dataKey: "1:sum", visible: false }),
  ];

  it("returns ECharts indices of visible data series only", () => {
    const option = {
      series: [
        { id: "goal-line" },
        { id: "1:count" },
        { id: "1:sum" },
        { id: "timeline-event-selection" },
      ],
    };

    expect(getDataSeriesEChartsIndices(seriesModels, option)).toEqual([1]);
  });

  it("returns an empty array when no data series are present", () => {
    expect(
      getDataSeriesEChartsIndices(seriesModels, { series: [{ id: "other" }] }),
    ).toEqual([]);
  });
});

describe("getClosestDatumIndex", () => {
  const dataset = [
    { [X_AXIS_DATA_KEY]: "2027-05-01T00:00:00Z" },
    { [X_AXIS_DATA_KEY]: "2027-06-01T00:00:00Z" },
    { [X_AXIS_DATA_KEY]: "2027-07-01T00:00:00Z" },
  ];

  it("finds the datum matching the group date exactly", () => {
    expect(getClosestDatumIndex(dataset, "2027-06-01T00:00:00.000Z")).toBe(1);
  });

  it("finds the closest datum when x values carry a timezone offset", () => {
    const offsetDataset = [
      { [X_AXIS_DATA_KEY]: "2027-05-01T00:00:00+02:00" },
      { [X_AXIS_DATA_KEY]: "2027-06-01T00:00:00+02:00" },
    ];
    expect(getClosestDatumIndex(offsetDataset, "2027-06-01T00:00:00Z")).toBe(1);
  });

  it("matches day buckets exactly under the wall-clock-as-UTC encoding of extreme report timezones", () => {
    const dayDataset = [
      { [X_AXIS_DATA_KEY]: "2027-06-14T00:00:00Z" },
      { [X_AXIS_DATA_KEY]: "2027-06-15T00:00:00Z" },
      { [X_AXIS_DATA_KEY]: "2027-06-16T00:00:00Z" },
    ];
    expect(getClosestDatumIndex(dayDataset, "2027-06-15T00:00:00.000Z")).toBe(
      1,
    );
  });

  it("parses offset-less x values as UTC, independent of the browser timezone", () => {
    const offsetlessDataset = [
      { [X_AXIS_DATA_KEY]: "2027-06-14T00:00:00" },
      { [X_AXIS_DATA_KEY]: "2027-06-15T00:00:00" },
    ];
    expect(
      getClosestDatumIndex(offsetlessDataset, "2027-06-15T00:00:00Z"),
    ).toBe(1);
  });

  it("returns -1 for an unparsable date", () => {
    expect(getClosestDatumIndex(dataset, "not-a-date")).toBe(-1);
  });

  it("returns -1 for an empty dataset", () => {
    expect(getClosestDatumIndex([], "2027-06-01T00:00:00Z")).toBe(-1);
  });
});

describe("redirectClipPathsToCopies", () => {
  const PLOT = "M0 0l10 0l0 10l-10 0Z";
  const NARROW_PLOT = "M0 0l5 0l0 10l-5 0Z";

  function createSvg(markup: string) {
    const container = document.createElement("div");
    container.innerHTML = `<svg xmlns="http://www.w3.org/2000/svg">${markup}</svg>`;
    return checkNotNull(container.querySelector("svg"));
  }

  function zrenderClipPath(id: string, d = PLOT) {
    return `<defs><clipPath id="${id}"><path d="${d}" fill="#000" /></clipPath></defs>`;
  }

  function getById(svg: SVGSVGElement, id: string) {
    return Array.from(svg.querySelectorAll("*")).find(
      (element) => element.id === id,
    );
  }

  it("points a reference to a zrender clip path at a copy with the same shape", () => {
    const svg = createSvg(
      `${zrenderClipPath("zr0-c0")}<g id="group" clip-path="url(#zr0-c0)"><path /></g>`,
    );
    redirectClipPathsToCopies(svg);

    expect(getById(svg, "group")?.getAttribute("clip-path")).toBe(
      "url(#mb-zr0-c0)",
    );
    expect(getById(svg, "mb-zr0-c0")?.innerHTML).toBe(
      getById(svg, "zr0-c0")?.innerHTML,
    );
  });

  it("updates a copy in place when zrender replaces the shape of its clip path", () => {
    const svg = createSvg(
      `${zrenderClipPath("zr0-c0")}<g clip-path="url(#zr0-c0)"><path /></g>`,
    );
    redirectClipPathsToCopies(svg);
    const copyShape = getById(svg, "mb-zr0-c0")?.firstElementChild;
    const source = checkNotNull(getById(svg, "zr0-c0"));
    source.innerHTML = `<path d="${NARROW_PLOT}" fill="#000" />`;

    redirectClipPathsToCopies(svg);

    const copy = getById(svg, "mb-zr0-c0");
    expect(copy?.firstElementChild).toBe(copyShape);
    expect(copyShape?.getAttribute("d")).toBe(NARROW_PLOT);
  });

  it("points a reference that zrender sets again at the copy", () => {
    const svg = createSvg(
      `${zrenderClipPath("zr0-c0")}${zrenderClipPath("zr0-c1")}<g id="group" clip-path="url(#zr0-c0)"><path /></g>`,
    );
    redirectClipPathsToCopies(svg);
    getById(svg, "group")?.setAttribute("clip-path", "url(#zr0-c1)");

    redirectClipPathsToCopies(svg);

    expect(getById(svg, "group")?.getAttribute("clip-path")).toBe(
      "url(#mb-zr0-c1)",
    );
  });

  it("deletes the copy of a clip path that zrender removed", () => {
    const svg = createSvg(
      `${zrenderClipPath("zr0-c0")}<g clip-path="url(#zr0-c0)"><path /></g>`,
    );
    redirectClipPathsToCopies(svg);
    getById(svg, "zr0-c0")?.remove();

    redirectClipPathsToCopies(svg);

    expect(getById(svg, "mb-zr0-c0")).toBeUndefined();
  });

  it("leaves a clip path that zrender did not make", () => {
    const svg = createSvg(
      `<defs><clipPath id="icon-clip"><path d="${PLOT}" /></clipPath></defs><g id="group" clip-path="url(#icon-clip)"><path /></g>`,
    );
    redirectClipPathsToCopies(svg);

    expect(getById(svg, "group")?.getAttribute("clip-path")).toBe(
      "url(#icon-clip)",
    );
    expect(getById(svg, "mb-icon-clip")).toBeUndefined();
  });
});
