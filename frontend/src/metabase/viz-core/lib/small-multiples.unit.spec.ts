import type {
  DatasetColumn,
  RawSeries,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import {
  MAX_SMALL_MULTIPLES,
  getSmallMultiples,
  getSmallMultiplesColumn,
  getSmallMultiplesNote,
  withoutSplitPanels,
} from "./small-multiples";

const PLAN = createMockColumn({ name: "plan", base_type: "type/Text" });
const WEEK = createMockColumn({ name: "week", base_type: "type/Date" });
const STATE = createMockColumn({ name: "state", base_type: "type/Text" });
const PEOPLE = createMockColumn({ name: "people", base_type: "type/Integer" });

const SETTINGS: VisualizationSettings = {
  "small_multiples.column": "plan",
  "graph.dimensions": ["week", "state"],
  "graph.metrics": ["people"],
};

type SetupOpts = {
  rows: RowValues[];
  cols?: DatasetColumn[];
  settings?: VisualizationSettings;
};

const createSeries = ({
  rows,
  cols = [PLAN, WEEK, STATE, PEOPLE],
}: SetupOpts): RawSeries => [
  {
    card: createMockCard({ display: "bar" }),
    data: createMockDatasetData({ cols, rows }),
  },
];

const setup = (opts: SetupOpts) =>
  getSmallMultiples(createSeries(opts), opts.settings ?? SETTINGS);

const getRows = (opts: SetupOpts) =>
  setup(opts)?.charts.map(({ series }) => series[0].data.rows);

describe("getSmallMultiplesColumn", () => {
  it.each([
    { settings: { "small_multiples.column": "plan" }, expected: "plan" },
    { settings: { "small_multiples.column": "" }, expected: null },
    { settings: {}, expected: null },
  ])("returns $expected for $settings", ({ settings, expected }) => {
    expect(getSmallMultiplesColumn(settings)).toBe(expected);
  });
});

describe("getSmallMultiples", () => {
  it("returns nothing when the settings name no column", () => {
    const multiples = setup({
      rows: [["Pro", "2026-01-05", "new", 3]],
      settings: { "graph.dimensions": ["week", "state"] },
    });

    expect(multiples).toBeNull();
  });

  it("returns nothing when the column isn't in the result", () => {
    const multiples = setup({
      rows: [["2026-01-05", "new", 3]],
      cols: [WEEK, STATE, PEOPLE],
    });

    expect(multiples).toBeNull();
  });

  it("returns nothing when the result has no rows", () => {
    expect(setup({ rows: [] })).toBeNull();
  });

  it("returns nothing for a card with several series", () => {
    const [single] = createSeries({ rows: [["Pro", "2026-01-05", "new", 3]] });

    expect(getSmallMultiples([single, single], SETTINGS)).toBeNull();
  });

  it("makes a chart per value of the column, in the order the values first appear", () => {
    const multiples = setup({
      rows: [
        ["Pro", "2026-01-05", "new", 3],
        ["Free", "2026-01-05", "new", 5],
        ["Pro", "2026-01-05", "dormant", 1],
      ],
    });

    expect(multiples?.column).toBe(PLAN);
    expect(multiples?.groupCount).toBe(2);
    expect(multiples?.charts.map(({ value }) => value)).toEqual([
      "Pro",
      "Free",
    ]);
    expect(multiples?.charts[0].series[0].data.rows).toEqual([
      ["Pro", "2026-01-05", "new", 3],
      ["Pro", "2026-01-05", "dormant", 1],
    ]);
  });

  it("labels each chart as a legend would", () => {
    const multiples = setup({
      rows: [
        ["Pro", "2026-01-05", "new", 3],
        [null, "2026-01-05", "new", 5],
      ],
    });

    expect(multiples?.charts.map(({ label }) => label)).toEqual([
      "Pro",
      "(empty)",
    ]);
  });

  it("gives every chart a row for each date of the x-axis, in date order, without a metric value where it had none", () => {
    const rows = getRows({
      rows: [
        ["Pro", "2026-01-12", "new", 3],
        ["Pro", "2026-01-12", "dormant", 2],
        ["Free", "2026-01-19", "returning", 6],
        ["Free", "2026-01-05", "new", 5],
      ],
    });

    expect(rows).toEqual([
      [
        ["Pro", "2026-01-05", "new", null],
        ["Pro", "2026-01-12", "new", 3],
        ["Pro", "2026-01-12", "dormant", 2],
        ["Pro", "2026-01-19", "new", null],
      ],
      [
        ["Free", "2026-01-05", "new", 5],
        ["Free", "2026-01-12", "returning", null],
        ["Free", "2026-01-19", "returning", 6],
      ],
    ]);
  });

  it("orders a numeric x-axis by number", () => {
    const rows = getRows({
      rows: [
        ["Pro", 10, 3],
        ["Pro", 2, 4],
        ["Free", 7, 5],
      ],
      cols: [
        PLAN,
        createMockColumn({ name: "periods", base_type: "type/Integer" }),
        PEOPLE,
      ],
      settings: {
        "small_multiples.column": "plan",
        "graph.dimensions": ["periods"],
      },
    });

    expect(rows).toEqual([
      [
        ["Pro", 2, 4],
        ["Pro", 7, null],
        ["Pro", 10, 3],
      ],
      [
        ["Free", 2, null],
        ["Free", 7, 5],
        ["Free", 10, null],
      ],
    ]);
  });

  it("keeps the order the values first appear in on any other x-axis", () => {
    const rows = getRows({
      rows: [
        ["Pro", "Widget", 3],
        ["Pro", "Gadget", 4],
        ["Free", "Doohickey", 5],
      ],
      cols: [
        PLAN,
        createMockColumn({ name: "category", base_type: "type/Text" }),
        PEOPLE,
      ],
      settings: {
        "small_multiples.column": "plan",
        "graph.dimensions": ["category"],
      },
    });

    expect(rows).toEqual([
      [
        ["Pro", "Widget", 3],
        ["Pro", "Gadget", 4],
        ["Pro", "Doohickey", null],
      ],
      [
        ["Free", "Widget", null],
        ["Free", "Gadget", null],
        ["Free", "Doohickey", 5],
      ],
    ]);
  });

  it.each([
    { name: "has no x-axis column", dimensions: [] },
    { name: "is split by its x-axis column", dimensions: ["plan"] },
  ])("leaves the rows as they are when the chart $name", ({ dimensions }) => {
    const rows = getRows({
      rows: [
        ["Pro", "2026-01-12", "new", 3],
        ["Free", "2026-01-05", "new", 5],
      ],
      settings: {
        "small_multiples.column": "plan",
        "graph.dimensions": dimensions,
      },
    });

    expect(rows).toEqual([
      [["Pro", "2026-01-12", "new", 3]],
      [["Free", "2026-01-05", "new", 5]],
    ]);
  });

  it("makes no more charts than the limit, and counts every group", () => {
    const groupCount = MAX_SMALL_MULTIPLES + 3;
    const multiples = setup({
      rows: Array.from({ length: groupCount }, (_, index) => [
        `Plan ${index}`,
        "2026-01-05",
        "new",
        index,
      ]),
    });

    expect(multiples?.charts).toHaveLength(MAX_SMALL_MULTIPLES);
    expect(multiples?.charts.at(-1)?.value).toBe(
      `Plan ${MAX_SMALL_MULTIPLES - 1}`,
    );
    expect(multiples?.groupCount).toBe(groupCount);
  });

  it("makes no more charts than a lower limit it is given", () => {
    const [series] = [
      createSeries({
        rows: [
          ["Pro", "2026-01-05", "new", 3],
          ["Free", "2026-01-05", "new", 5],
          ["Team", "2026-01-05", "new", 7],
        ],
      }),
    ];

    const multiples = getSmallMultiples(series, SETTINGS, 2);

    expect(multiples?.charts.map(({ label }) => label)).toEqual([
      "Pro",
      "Free",
    ]);
    expect(multiples?.groupCount).toBe(3);
  });
});

describe("withoutSplitPanels", () => {
  const createSingleSeries = (settings: VisualizationSettings) => ({
    card: createMockCard({ display: "bar", visualization_settings: settings }),
    data: createMockDatasetData({ cols: [PLAN], rows: [["Pro"]] }),
  });

  it("turns Stack series off and keeps the other settings", () => {
    const series = createSingleSeries({
      ...SETTINGS,
      "graph.split_panels": true,
    });

    expect(withoutSplitPanels(series).card.visualization_settings).toEqual({
      ...SETTINGS,
      "graph.split_panels": false,
    });
  });

  it("returns a card without Stack series as it is", () => {
    const series = createSingleSeries(SETTINGS);

    expect(withoutSplitPanels(series)).toBe(series);
  });
});

describe("getSmallMultiplesNote", () => {
  it("says how many of the groups are drawn", () => {
    expect(getSmallMultiplesNote(12, 30)).toBe(
      "Showing the first 12 of 30 groups",
    );
  });
});
