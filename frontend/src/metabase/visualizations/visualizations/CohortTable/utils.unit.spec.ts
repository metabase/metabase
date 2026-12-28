import Color from "color";

import type {
  ColumnSettings,
  DatasetColumn,
  DatasetData,
  RowValues,
} from "metabase-types/api";
import {
  createMockColumn,
  createMockDatasetData,
  createMockNumericColumn,
} from "metabase-types/api/mocks";

import type { CohortCell, CohortColumns, CohortGrid, CohortRow } from "./types";
import {
  formatCellValue,
  formatCohortLabel,
  formatInitialCount,
  formatPeriodHeader,
  getCellClickObject,
  getCellColors,
  getCellTooltipData,
  getCellValue,
  getCohortColumns,
  getScaleMaxes,
  pivotCohorts,
} from "./utils";

const COLUMN_NAMES = [
  "__mb_cohort",
  "__mb_offset",
  "__mb_cohort_size",
  "__mb_retained",
  "__mb_avg_events",
];

const createData = (
  rows: RowValues[],
  columnNames: string[] = COLUMN_NAMES,
): DatasetData =>
  createMockDatasetData({
    cols: columnNames.map((name) => createMockColumn({ name })),
    rows,
  });

const JANUARY = "2026-01-05T00:00:00Z";
const FEBRUARY = "2026-02-02T00:00:00Z";

const TRIANGLE = createData([
  [JANUARY, 0, 10, 10, 4],
  [JANUARY, 1, 10, 5, 2.5],
  [JANUARY, 2, 10, 2, null],
  [FEBRUARY, 0, 20, 20, 3],
  [FEBRUARY, 1, 20, 4, 1],
]);

const EVENTS_TOOLTIP = "__mb_avg_events";

const createCell = (opts: Partial<CohortCell> = {}): CohortCell => ({
  offset: 0,
  retained: 5,
  size: 10,
  details: [],
  ...opts,
});

const createGrid = (retainedByRow: (number | null)[][]): CohortGrid => ({
  offsets: retainedByRow[0].map((_retained, offset) => offset),
  rows: retainedByRow.map((retainedByOffset, rowIndex) => ({
    cohort: rowIndex,
    initialCount: 10,
    cells: new Map(
      retainedByOffset.flatMap((retained, offset) =>
        retained === null
          ? []
          : [[offset, createCell({ offset, retained, size: 10 })]],
      ),
    ),
  })),
});

describe("pivotCohorts", () => {
  it("makes a row per cohort, in the order the cohorts first appear", () => {
    const grid = pivotCohorts(TRIANGLE, []);

    expect(grid.rows.map((row) => row.cohort)).toEqual([JANUARY, FEBRUARY]);
    expect(grid.offsets).toEqual([0, 1, 2]);
  });

  it("gives each cell its count and the size it's a share of", () => {
    const [january] = pivotCohorts(TRIANGLE, []).rows;

    expect(january.cells.get(1)).toEqual({
      offset: 1,
      retained: 5,
      size: 10,
      details: [],
    });
  });

  it("has no cell for a period the result has no row for", () => {
    const [january, february] = pivotCohorts(TRIANGLE, []).rows;

    expect([...january.cells.keys()]).toEqual([0, 1, 2]);
    expect([...february.cells.keys()]).toEqual([0, 1]);
    expect(february.cells.has(2)).toBe(false);
  });

  it("takes the initial count from the first period, whatever the row order", () => {
    const shuffled = createData([
      [JANUARY, 2, 8, 2, null],
      [JANUARY, 0, 10, 10, null],
      [JANUARY, 1, 9, 5, null],
    ]);

    const { rows, offsets } = pivotCohorts(shuffled, []);

    expect(rows[0].initialCount).toBe(10);
    expect(offsets).toEqual([0, 1, 2]);
  });

  it("has no initial count for a cohort without its first period", () => {
    const data = createData([[JANUARY, 1, 9, 5, null]]);

    expect(pivotCohorts(data, []).rows[0].initialCount).toBeNull();
  });

  it("reads numbers the database sends as strings", () => {
    const data = createData([[JANUARY, "1", "10", "5", "2.5"]]);

    const [row] = pivotCohorts(data, [EVENTS_TOOLTIP]).rows;

    expect(row.cells.get(1)).toMatchObject({
      offset: 1,
      retained: 5,
      size: 10,
      details: [{ value: 2.5 }],
    });
  });

  it.each([
    ["no offset", [JANUARY, null, 10, 5, null]],
    ["no count", [JANUARY, 1, 10, null, null]],
    ["no size", [JANUARY, 1, null, 5, null]],
    ["an offset that isn't a number", [JANUARY, "later", 10, 5, null]],
  ])("leaves out a row with %s", (_description, row) => {
    const data = createData([[JANUARY, 0, 10, 10, null], row]);

    const { rows, offsets } = pivotCohorts(data, []);

    expect(offsets).toEqual([0]);
    expect([...rows[0].cells.keys()]).toEqual([0]);
  });

  it("gives nothing when a column is missing", () => {
    const data = createData(
      [[JANUARY, 0, 10]],
      ["__mb_cohort", "__mb_offset", "__mb_cohort_size"],
    );

    expect(pivotCohorts(data, [])).toEqual({ rows: [], offsets: [] });
  });

  describe("tooltip details", () => {
    it("gives a cell a line for each tooltip column, with its column", () => {
      const [january] = pivotCohorts(TRIANGLE, [EVENTS_TOOLTIP]).rows;

      expect(january.cells.get(1)?.details).toEqual([
        {
          value: 2.5,
          column: TRIANGLE.cols[4],
        },
      ]);
    });

    it("leaves out a line with no value, like an average over nobody", () => {
      const [january] = pivotCohorts(TRIANGLE, [EVENTS_TOOLTIP]).rows;

      expect(january.cells.get(2)?.details).toEqual([]);
    });

    it("ignores a tooltip column the result doesn't have", () => {
      const [january] = pivotCohorts(TRIANGLE, ["avg_sessions"]).rows;

      expect(january.cells.get(0)?.details).toEqual([]);
    });
  });
});

describe("getCellValue", () => {
  it("gives the count", () => {
    expect(getCellValue(createCell({ retained: 5, size: 20 }), "counts")).toBe(
      5,
    );
  });

  it("gives the share of the cell's own size", () => {
    expect(getCellValue(createCell({ retained: 5, size: 20 }), "percent")).toBe(
      0.25,
    );
  });

  it("gives no share of an empty cohort", () => {
    expect(getCellValue(createCell({ retained: 0, size: 0 }), "percent")).toBe(
      0,
    );
  });
});

describe("getScaleMaxes", () => {
  const GRID = createGrid([
    [10, 6, 2],
    [10, 3, null],
  ]);

  it("shades percents against 100% across the table", () => {
    expect([...getScaleMaxes(GRID, "percent", "table")]).toEqual([
      [0, 1],
      [1, 1],
      [2, 1],
    ]);
  });

  it("shades counts against the largest count of the table", () => {
    expect([...getScaleMaxes(GRID, "counts", "table")]).toEqual([
      [0, 10],
      [1, 10],
      [2, 10],
    ]);
  });

  it("shades each column against its own largest percent", () => {
    expect([...getScaleMaxes(GRID, "percent", "column")]).toEqual([
      [0, 1],
      [1, 0.6],
      [2, 0.2],
    ]);
  });

  it("shades each column against its own largest count", () => {
    expect([...getScaleMaxes(GRID, "counts", "column")]).toEqual([
      [0, 10],
      [1, 6],
      [2, 2],
    ]);
  });

  it("has no maximum for a column where nobody came back", () => {
    const grid = createGrid([[10, 0]]);

    expect(getScaleMaxes(grid, "counts", "column").get(1)).toBe(0);
  });
});

describe("getCellColors", () => {
  const DARK_BLUE = "#2D4E8A";
  const YELLOW = "#F9D45C";
  const WHITE = "#FFFFFF";
  const NAVY = "#0B1A27";

  const getOpacity = (background: string) => Color(background).alpha();
  const isLightColor = (text: string) => Color(text).isLight();

  it("tints the base color more for a larger share of the maximum", () => {
    const low = getCellColors(1, 10, DARK_BLUE, WHITE);
    const high = getCellColors(9, 10, DARK_BLUE, WHITE);

    expect(getOpacity(low.background)).toBeLessThan(
      getOpacity(high.background),
    );
  });

  it("keeps a faint tint at zero, and the full color at the maximum", () => {
    expect(
      getOpacity(getCellColors(0, 10, DARK_BLUE, WHITE).background),
    ).toBeCloseTo(0.06);
    expect(
      getOpacity(getCellColors(10, 10, DARK_BLUE, WHITE).background),
    ).toBeCloseTo(1);
  });

  it("doesn't go past the full color above the maximum", () => {
    expect(getCellColors(15, 10, DARK_BLUE, WHITE)).toEqual(
      getCellColors(10, 10, DARK_BLUE, WHITE),
    );
  });

  it("uses the faint tint when the maximum is zero", () => {
    expect(getCellColors(0, 0, DARK_BLUE, WHITE)).toEqual(
      getCellColors(0, 10, DARK_BLUE, WHITE),
    );
  });

  it.each([
    {
      case: "a strong tint of a dark color on a light surface",
      value: 9,
      baseColor: DARK_BLUE,
      surfaceColor: WHITE,
      isLightText: true,
    },
    {
      case: "a faint tint of a dark color on a light surface",
      value: 1,
      baseColor: DARK_BLUE,
      surfaceColor: WHITE,
      isLightText: false,
    },
    {
      case: "a strong tint of a light color on a light surface",
      value: 9,
      baseColor: YELLOW,
      surfaceColor: WHITE,
      isLightText: false,
    },
    {
      case: "a strong tint of a light color on a dark surface",
      value: 9,
      baseColor: YELLOW,
      surfaceColor: NAVY,
      isLightText: false,
    },
    {
      case: "a faint tint of a light color on a dark surface",
      value: 1,
      baseColor: YELLOW,
      surfaceColor: NAVY,
      isLightText: true,
    },
  ])(
    "picks text that reads on $case",
    ({ value, baseColor, surfaceColor, isLightText }) => {
      const { text } = getCellColors(value, 10, baseColor, surfaceColor);

      expect(isLightColor(text)).toBe(isLightText);
    },
  );
});

describe("formatting and cell data", () => {
  const COLUMNS: CohortColumns = {
    cohort: createMockColumn({
      name: "__mb_cohort",
      base_type: "type/DateTime",
      effective_type: "type/DateTime",
      unit: "month",
    }),
    offset: createMockNumericColumn({ name: "__mb_offset" }),
    cohort_size: createMockNumericColumn({ name: "__mb_cohort_size" }),
    retained: createMockNumericColumn({ name: "__mb_retained" }),
  };
  const EVENTS_COLUMN = createMockColumn({
    name: "__mb_avg_events",
    display_name: "Avg events",
  });

  const getColumnSettings = (column: DatasetColumn): ColumnSettings => ({
    column,
  });
  const getEuropeanSettings = (column: DatasetColumn): ColumnSettings => ({
    column,
    number_separators: ", ",
  });

  const CELL = createCell({
    offset: 2,
    retained: 1234,
    size: 3000,
    details: [{ value: 2.5, column: EVENTS_COLUMN }],
  });
  const ROW: CohortRow = {
    cohort: JANUARY,
    initialCount: 3000,
    cells: new Map([[2, CELL]]),
  };

  describe("getCohortColumns", () => {
    it("gives the columns by name, wherever they are", () => {
      const { cols } = createData(
        [],
        [
          "__mb_retained",
          "extra",
          "__mb_cohort",
          "__mb_cohort_size",
          "__mb_offset",
        ],
      );

      expect(getCohortColumns(cols)).toEqual({
        cohort: cols[2],
        offset: cols[4],
        cohort_size: cols[3],
        retained: cols[0],
      });
    });

    it("gives nothing when a column is missing", () => {
      const { cols } = createData([], ["__mb_cohort", "__mb_offset"]);

      expect(getCohortColumns(cols)).toBeNull();
    });
  });

  describe("formatCohortLabel", () => {
    it("formats a date by the cohort column's unit", () => {
      expect(formatCohortLabel(ROW, COLUMNS, getColumnSettings)).toBe(
        "January 2026",
      );
    });

    it("uses the column's formatting settings", () => {
      const getAbbreviatedSettings = (column: DatasetColumn) => ({
        column,
        date_abbreviate: true,
      });

      expect(formatCohortLabel(ROW, COLUMNS, getAbbreviatedSettings)).toBe(
        "Jan 2026",
      );
    });

    it("shows a cohort that isn't a date as it is", () => {
      const columns = {
        ...COLUMNS,
        cohort: createMockColumn({ name: "__mb_cohort" }),
      };

      expect(
        formatCohortLabel(
          { ...ROW, cohort: "Pro" },
          columns,
          getColumnSettings,
        ),
      ).toBe("Pro");
    });

    it("names a cohort without a value, like a group of people who lack the property", () => {
      const columns = {
        ...COLUMNS,
        cohort: createMockColumn({ name: "__mb_cohort" }),
      };

      expect(
        formatCohortLabel({ ...ROW, cohort: null }, columns, getColumnSettings),
      ).toBe("(empty)");
    });
  });

  describe("formatInitialCount", () => {
    it("formats the count with the cohort size column's settings", () => {
      expect(formatInitialCount(ROW, COLUMNS, getColumnSettings)).toBe("3,000");
      expect(formatInitialCount(ROW, COLUMNS, getEuropeanSettings)).toBe(
        "3 000",
      );
    });

    it("is blank without a count", () => {
      expect(
        formatInitialCount(
          { ...ROW, initialCount: null },
          COLUMNS,
          getColumnSettings,
        ),
      ).toBe("");
    });
  });

  describe("formatPeriodHeader", () => {
    it("names the period by the cohort column's unit", () => {
      expect(formatPeriodHeader(COLUMNS, 3, null)).toBe("Month 3");
    });

    it("names the period by the unit it's given, whatever the cohort column's is", () => {
      const columns = {
        ...COLUMNS,
        cohort: createMockColumn({
          name: "__mb_cohort",
          base_type: "type/Text",
        }),
      };

      expect(formatPeriodHeader(COLUMNS, 3, "week")).toBe("Week 3");
      expect(formatPeriodHeader(columns, 3, "week")).toBe("Week 3");
    });

    it("names a period of a unit it has no phrase for by the unit's own name", () => {
      const columns = {
        ...COLUMNS,
        cohort: createMockColumn({
          name: "__mb_cohort",
          unit: "quarter-of-year",
        }),
      };

      expect(formatPeriodHeader(columns, 3, null)).toBe("Quarter of year 3");
    });

    it("gives the number alone when the cohort has no unit", () => {
      const columns = {
        ...COLUMNS,
        cohort: createMockColumn({ name: "__mb_cohort" }),
      };

      expect(formatPeriodHeader(columns, 3, null)).toBe("3");
    });
  });

  describe("formatCellValue", () => {
    it("formats a count with the retained column's settings", () => {
      expect(formatCellValue(CELL, "counts", COLUMNS, getColumnSettings)).toBe(
        "1,234",
      );
      expect(
        formatCellValue(CELL, "counts", COLUMNS, getEuropeanSettings),
      ).toBe("1 234");
    });

    it("formats a percent with at most one decimal place", () => {
      expect(formatCellValue(CELL, "percent", COLUMNS, getColumnSettings)).toBe(
        "41.1%",
      );
      expect(
        formatCellValue(
          createCell({ retained: 5, size: 10 }),
          "percent",
          COLUMNS,
          getColumnSettings,
        ),
      ).toBe("50%");
    });

    it("formats a percent with the retained column's separators", () => {
      expect(
        formatCellValue(CELL, "percent", COLUMNS, getEuropeanSettings),
      ).toBe("41,1%");
    });
  });

  describe("getCellClickObject", () => {
    it("carries the cohort and the period as dimensions, and the count as the value", () => {
      expect(getCellClickObject(ROW, CELL, COLUMNS)).toEqual({
        value: 1234,
        column: COLUMNS.retained,
        dimensions: [
          { column: COLUMNS.cohort, value: JANUARY },
          { column: COLUMNS.offset, value: 2 },
        ],
        data: [
          { col: COLUMNS.cohort, value: JANUARY },
          { col: COLUMNS.offset, value: 2 },
          { col: COLUMNS.retained, value: 1234 },
        ],
      });
    });
  });

  describe("getCellTooltipData", () => {
    it("lists the cohort, the period with the cell's text, and the details", () => {
      expect(
        getCellTooltipData({
          row: ROW,
          cell: CELL,
          columns: COLUMNS,
          periodHeader: "Month 2",
          cellText: "41.1%",
          getColumnSettings,
        }),
      ).toEqual([
        { key: "Cohort", value: JANUARY, col: COLUMNS.cohort },
        { key: "Month 2", value: "41.1%", col: null },
        { key: "Avg events", value: 2.5, col: EVENTS_COLUMN },
      ]);
    });

    it("titles a detail by its column's title setting", () => {
      const getTitledSettings = (column: DatasetColumn): ColumnSettings => ({
        column,
        column_title: "Events per returning person",
      });

      expect(
        getCellTooltipData({
          row: ROW,
          cell: CELL,
          columns: COLUMNS,
          periodHeader: "Month 2",
          cellText: "41.1%",
          getColumnSettings: getTitledSettings,
        }).at(-1),
      ).toMatchObject({ key: "Events per returning person" });
    });
  });
});
