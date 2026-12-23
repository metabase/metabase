import _ from "underscore";

import {
  type LocaleDataWithLanguage,
  setLocalization,
} from "metabase/utils/i18n";
import { checkNotNull } from "metabase/utils/types";
import {
  COLLAPSED_ROWS_SETTING,
  COLUMN_SHOW_TOTALS,
  COLUMN_SORT_ORDER,
  type COLUMN_SORT_ORDER_ASC,
  type COLUMN_SORT_ORDER_DESC,
  COLUMN_SPLIT_SETTING,
  type MultiLevelPivotData,
  multiLevelPivot,
  pivot,
} from "metabase/visualizations/lib/data_grid";
import type { HeaderItem } from "metabase/visualizations/visualizations/PivotTable/types";
import type { ComputedVisualizationSettings } from "metabase/viz-core";
import { TYPE } from "metabase-lib/v1/types/constants";
import type { DatasetColumn, DatasetData, RowValues } from "metabase-types/api";
import {
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

const dimension = (i: number) =>
  createMockColumn({
    name: "D" + i,
    display_name: "Dimension " + i,
    base_type: TYPE.Text,
    source: "breakout",
  });

const D1 = dimension(1);
const D2 = dimension(2);
const D3 = dimension(3);
const D4 = dimension(4);

const M = createMockColumn({
  name: "M",
  display_name: "Metric",
  base_type: TYPE.Integer,
});

const PIVOT_GROUPING_COLUMN = createMockColumn({
  name: "pivot-grouping",
  base_type: TYPE.Text,
});

function makeData(rows: RowValues[]) {
  return createMockDatasetData({
    rows: rows,
    cols: [D1, D2, M],
  });
}

function makePivotData(rows: RowValues[], cols: DatasetColumn[] = [D1, D2, M]) {
  const primaryGroup = 0;
  return {
    rows: rows.map((row) => [...row, primaryGroup]),
    cols: [...cols, PIVOT_GROUPING_COLUMN],
  };
}

describe("data_grid", () => {
  describe("pivot", () => {
    it("should pivot values correctly", () => {
      const data = makeData([
        ["a", "x", 1],
        ["a", "y", 2],
        ["a", "z", 3],
        ["b", "x", 4],
        ["b", "y", 5],
        ["b", "z", 6],
      ]);
      const pivotedData = pivot(data, 0, 1, 2);
      expect(pivotedData.cols.map((col) => col.display_name)).toEqual([
        "Dimension 1",
        "x",
        "y",
        "z",
      ]);
      expect(pivotedData.rows.map((row) => [...row])).toEqual([
        ["a", 1, 2, 3],
        ["b", 4, 5, 6],
      ]);
      expect(pivotedData.sourceRows).toEqual([
        [null, 0, 1, 2],
        [null, 3, 4, 5],
      ]);
    });

    it("should pivot non-numeric values correctly", () => {
      const data = makeData([
        ["a", "x", "q"],
        ["a", "y", "w"],
        ["a", "z", "e"],
        ["b", "x", "r"],
        ["b", "y", "t"],
        ["b", "z", "y"],
      ]);
      const pivotedData = pivot(data, 0, 1, 2);
      expect(pivotedData.cols.map((col) => col.display_name)).toEqual([
        "Dimension 1",
        "x",
        "y",
        "z",
      ]);
      expect(pivotedData.rows.map((row) => [...row])).toEqual([
        ["a", "q", "w", "e"],
        ["b", "r", "t", "y"],
      ]);
      expect(pivotedData.sourceRows).toEqual([
        [null, 0, 1, 2],
        [null, 3, 4, 5],
      ]);
    });

    it("should pivot values correctly with columns flipped", () => {
      const data = makeData([
        ["a", "x", 1],
        ["a", "y", 2],
        ["a", "z", 3],
        ["b", "x", 4],
        ["b", "y", 5],
        ["b", "z", 6],
      ]);
      const pivotedData = pivot(data, 1, 0, 2);
      expect(pivotedData.cols.map((col) => col.display_name)).toEqual([
        "Dimension 2",
        "a",
        "b",
      ]);
      expect(pivotedData.rows.map((row) => [...row])).toEqual([
        ["x", 1, 4],
        ["y", 2, 5],
        ["z", 3, 6],
      ]);
      expect(pivotedData.sourceRows).toEqual([
        [null, 0, 3],
        [null, 1, 4],
        [null, 2, 5],
      ]);
    });

    it("should not return null column names from null values", () => {
      const data = makeData([[null, null, 1]]);
      const pivotedData = pivot(data, 0, 1, 2);
      expect(pivotedData.rows.length).toEqual(1);
      expect(pivotedData.cols.length).toEqual(2);
      expect(pivotedData.cols[0].name).toEqual(expect.any(String));
      expect(pivotedData.cols[0].display_name).toEqual(expect.any(String));
      expect(pivotedData.cols[1].name).toEqual(expect.any(String));
      expect(pivotedData.cols[1].display_name).toEqual(expect.any(String));
    });

    it("should format hour-of-day pivot column headers without the date (metabase#74525)", () => {
      const Dhour = createMockColumn({
        name: "Dhour",
        display_name: "Created At: Hour of day",
        base_type: TYPE.DateTime,
        unit: "hour-of-day",
        source: "breakout",
      });
      const data = createMockDatasetData({
        rows: [
          ["a", "2020-01-01T00:00:00", 1],
          ["a", "2020-01-01T06:00:00", 2],
          ["b", "2020-01-01T00:00:00", 3],
          ["b", "2020-01-01T06:00:00", 4],
        ],
        cols: [D1, Dhour, M],
      });
      const settings: ComputedVisualizationSettings = {
        column: (col) =>
          col === Dhour
            ? {
                column: col,
                date_style: "",
                time_style: "h:mm A",
                time_enabled: "minutes",
              }
            : { column: col },
      };
      const pivotedData = pivot(data, 0, 1, 2, settings);
      expect(pivotedData.cols.map((col) => col.display_name)).toEqual([
        "Dimension 1",
        "12:00 AM",
        "6:00 AM",
      ]);
    });

    it("should infer sort order of sparse data correctly", () => {
      const data = makeData([
        ["a", "x", 1],
        ["a", "z", 3],
        ["b", "x", 4],
        ["b", "y", 5],
        ["b", "z", 6],
      ]);
      const pivotedData = pivot(data, 0, 1, 2);
      expect(pivotedData.cols.map((col) => col.display_name)).toEqual([
        "Dimension 1",
        "x",
        "y",
        "z",
      ]);
      expect(pivotedData.rows.map((row) => [...row])).toEqual([
        ["a", 1, null, 3],
        ["b", 4, 5, 6],
      ]);
      expect(pivotedData.sourceRows).toEqual([
        [null, 0, null, 1],
        [null, 2, 3, 4],
      ]);
    });
  });

  describe("pivot with more than 3 columns (metabase#84401)", () => {
    it("should ignore columns other than the row, pivot and cell columns", () => {
      const data = createMockDatasetData({
        cols: [D1, D2, D3, M],
        rows: [
          ["a", "x", "extra-1", 1],
          ["a", "y", "extra-2", 2],
          ["b", "x", "extra-3", 3],
        ],
      });
      const pivotedData = pivot(data, 0, 1, 3);
      expect(pivotedData.cols.map((col) => col.display_name)).toEqual([
        "Dimension 1",
        "x",
        "y",
      ]);
      expect(pivotedData.rows.map((row) => [...row])).toEqual([
        ["a", 1, 2],
        ["b", 3, null],
      ]);
    });

    it("should show the last value when a row and pivot value pair repeats", () => {
      const data = createMockDatasetData({
        cols: [D1, D2, D3, M],
        rows: [
          ["a", "x", "extra-1", 1],
          ["a", "x", "extra-2", 2],
        ],
      });
      const pivotedData = pivot(data, 0, 1, 3);
      expect(pivotedData.rows.map((row) => [...row])).toEqual([["a", 2]]);
    });
  });

  describe("pivot warnings", () => {
    it("should not warn when each row and pivot value pair appears once", () => {
      const showWarning = jest.fn<void, [string]>();
      const data = makeData([
        ["a", "x", 1],
        ["a", "y", 2],
        ["b", "x", 3],
        ["b", "y", 4],
      ]);
      pivot(data, 0, 1, 2, undefined, showWarning);
      expect(showWarning).not.toHaveBeenCalled();
    });

    it("should warn once when row and pivot value pairs appear more than once", () => {
      const showWarning = jest.fn<void, [string]>();
      const data = createMockDatasetData({
        cols: [D1, D2, D3, M],
        rows: [
          ["a", "x", "extra-1", 1],
          ["b", "x", "extra-1", 2],
          ["a", "x", "extra-2", 3],
          ["b", "x", "extra-2", 4],
        ],
      });
      pivot(data, 0, 1, 3, undefined, showWarning);
      expect(showWarning).toHaveBeenCalledTimes(1);
      expect(showWarning).toHaveBeenCalledWith(
        'Some combinations of "Dimension 1" and "Dimension 2" appear in more than one row. Each of those cells shows only the value from the last of these rows.',
      );
    });
  });

  describe("multiLevelPivot", () => {
    const getValues = (items: HeaderItem[]) => _.pluck(items, "value");
    const getPathsAndValues = (items: HeaderItem[]) =>
      items.map((item) => _.pick(item, "path", "value"));

    type MultiLevelPivotOptions = {
      collapsedRows?: string[];
      columnSorts?: (
        | typeof COLUMN_SORT_ORDER_ASC
        | typeof COLUMN_SORT_ORDER_DESC
      )[];
      columnShowTotals?: (boolean | null)[];
      showColumnTotals?: boolean;
      showRowTotals?: boolean;
      condenseDuplicateTotals?: boolean;
    };

    // The settings are associated with columns in the data by column name
    const multiLevelPivotForIndexes = (
      data: Pick<DatasetData, "rows" | "cols">,
      columns: number[],
      rows: number[],
      values: number[],
      {
        collapsedRows = [],
        columnSorts = [],
        columnShowTotals = [],
        showColumnTotals = true,
        showRowTotals = true,
        condenseDuplicateTotals = true,
      }: MultiLevelPivotOptions = {},
    ) => {
      const settings: ComputedVisualizationSettings = {
        column: (column) => {
          const columnIndex = data.cols.findIndex(
            (col) => col.name === column.name,
          );
          return {
            column,
            [COLUMN_SHOW_TOTALS]: columnShowTotals[columnIndex] ?? undefined,
            [COLUMN_SORT_ORDER]: columnSorts[columnIndex],
          };
        },
        [COLUMN_SPLIT_SETTING]: _.mapObject(
          { columns, rows, values },
          (indexes) => indexes.map((index) => data.cols[index].name),
        ),
        [COLLAPSED_ROWS_SETTING]: { rows: [], value: collapsedRows },
        "pivot.show_row_totals": showRowTotals,
        "pivot.show_column_totals": showColumnTotals,
        "pivot.condense_duplicate_totals": condenseDuplicateTotals,
      };
      return checkNotNull(multiLevelPivot(data, settings));
    };

    const data = makePivotData([
      ["a", "x", 1],
      ["a", "y", 2],
      ["a", "z", 3],
      ["b", "x", 4],
      ["b", "y", 5],
      ["b", "z", 6],
    ]);

    it("should produce multi-level top header with row totals", () => {
      const { topHeaderItems, leftHeaderItems, rowCount, columnCount } =
        multiLevelPivotForIndexes(data, [0, 1], [], [2]);
      expect(getPathsAndValues(topHeaderItems)).toEqual([
        { value: "a", path: ["a"] },
        { value: "x", path: ["a", "x"] },
        { value: "y", path: ["a", "y"] },
        { value: "z", path: ["a", "z"] },
        { value: "b", path: ["b"] },
        { value: "x", path: ["b", "x"] },
        { value: "y", path: ["b", "y"] },
        { value: "z", path: ["b", "z"] },
        { value: "Row totals", path: null },
      ]);
      expect(leftHeaderItems).toEqual([]);
      expect(rowCount).toEqual(1);
      expect(columnCount).toEqual(7);
    });

    it("should produce multi-level top header without row totals", () => {
      const { topHeaderItems } = multiLevelPivotForIndexes(
        data,
        [0, 1],
        [],
        [2],
        { showColumnTotals: true, showRowTotals: false },
      );
      const pathsAndValues = getPathsAndValues(topHeaderItems);
      expect(pathsAndValues[pathsAndValues.length - 1].value).not.toEqual(
        "Row totals",
      );
    });

    it("should produce multi-level left header with totals", () => {
      const { topHeaderItems, leftHeaderItems, rowCount, columnCount } =
        multiLevelPivotForIndexes(data, [], [0, 1], [2]);
      expect(getPathsAndValues(leftHeaderItems)).toEqual([
        { value: "a", path: ["a"] },
        { value: "x", path: ["a", "x"] },
        { value: "y", path: ["a", "y"] },
        { value: "z", path: ["a", "z"] },
        { value: "Totals for a", path: ["a"] },
        { value: "b", path: ["b"] },
        { value: "x", path: ["b", "x"] },
        { value: "y", path: ["b", "y"] },
        { value: "z", path: ["b", "z"] },
        { value: "Totals for b", path: ["b"] },
        { value: "Grand totals", path: null },
      ]);
      expect(getValues(topHeaderItems)).toEqual(["Metric"]);
      expect(rowCount).toEqual(9);
      expect(columnCount).toEqual(1);
    });

    it("should produce multi-level left header without totals", () => {
      const { topHeaderItems, leftHeaderItems, rowCount, columnCount } =
        multiLevelPivotForIndexes(data, [], [0, 1], [2], {
          showColumnTotals: false,
        });
      expect(getPathsAndValues(leftHeaderItems)).toEqual([
        { value: "a", path: ["a"] },
        { value: "x", path: ["a", "x"] },
        { value: "y", path: ["a", "y"] },
        { value: "z", path: ["a", "z"] },
        { value: "b", path: ["b"] },
        { value: "x", path: ["b", "x"] },
        { value: "y", path: ["b", "y"] },
        { value: "z", path: ["b", "z"] },
      ]);
      expect(getValues(topHeaderItems)).toEqual(["Metric"]);
      expect(rowCount).toEqual(6);
      expect(columnCount).toEqual(1);
    });

    it("should allow unspecified values", () => {
      const data = makePivotData([
        ["a", "x", 1],
        ["a", "y", 2],
        ["b", "x", 3],
        // ["b", "y", ...], not present
      ]);
      const { topHeaderItems, leftHeaderItems, getRowSection } =
        multiLevelPivotForIndexes(data, [0], [1], [2]);
      expect(getValues(leftHeaderItems)).toEqual(["x", "y", "Grand totals"]);
      expect(getValues(topHeaderItems)).toEqual(["a", "b", "Row totals"]);
      expect(getValues(getRowSection(0, 0))).toEqual(["1"]);
      expect(getValues(getRowSection(1, 1))).toEqual([null]);
    });

    it("should handle multiple value columns", () => {
      const data = makePivotData(
        [["a", "b", 1, 2]],
        [
          D1,
          D2,
          createMockColumn({
            name: "M1",
            display_name: "Metric 1",
            base_type: TYPE.Integer,
          }),
          createMockColumn({
            name: "M2",
            display_name: "Metric 2",
            base_type: TYPE.Integer,
          }),
        ],
      );

      const { topHeaderItems, leftHeaderItems, getRowSection } =
        multiLevelPivotForIndexes(data, [0], [1], [2, 3]);
      expect(getValues(topHeaderItems)).toEqual(["a", "Metric 1", "Metric 2"]);
      expect(getValues(leftHeaderItems)).toEqual(["b"]);
      expect(getValues(getRowSection(0, 0))).toEqual(["1", "2"]);
    });

    it("should work with three levels of row grouping", () => {
      // three was picked because there was a bug during development that showed up with at least three
      const data = makePivotData(
        [
          ["a1", "b1", "c1", 1],
          ["a1", "b1", "c2", 1],
          ["a1", "b2", "c1", 1],
          ["a1", "b2", "c2", 1],
          ["a2", "b1", "c1", 1],
          ["a2", "b1", "c2", 1],
          ["a2", "b2", "c1", 1],
          ["a2", "b2", "c2", 1],
        ],
        [
          D1,
          D2,
          createMockColumn({
            name: "D3",
            display_name: "Dimension 3",
            base_type: TYPE.Text,
            source: "breakout",
          }),
          createMockColumn({
            name: "M1",
            display_name: "Metric",
            base_type: TYPE.Integer,
          }),
        ],
      );

      const { rowCount, columnCount, topHeaderItems, leftHeaderItems } =
        multiLevelPivotForIndexes(data, [], [0, 1, 2], [3]);
      expect(getValues(topHeaderItems)).toEqual(["Metric"]);
      expect(getPathsAndValues(leftHeaderItems)).toEqual([
        { path: ["a1"], value: "a1" },
        { path: ["a1", "b1"], value: "b1" },
        { path: ["a1", "b1", "c1"], value: "c1" },
        { path: ["a1", "b1", "c2"], value: "c2" },
        { path: ["a1", "b1"], value: "Totals for b1" },
        { path: ["a1", "b2"], value: "b2" },
        { path: ["a1", "b2", "c1"], value: "c1" },
        { path: ["a1", "b2", "c2"], value: "c2" },
        { path: ["a1", "b2"], value: "Totals for b2" },
        { path: ["a1"], value: "Totals for a1" },
        { path: ["a2"], value: "a2" },
        { path: ["a2", "b1"], value: "b1" },
        { path: ["a2", "b1", "c1"], value: "c1" },
        { path: ["a2", "b1", "c2"], value: "c2" },
        { path: ["a2", "b1"], value: "Totals for b1" },
        { path: ["a2", "b2"], value: "b2" },
        { path: ["a2", "b2", "c1"], value: "c1" },
        { path: ["a2", "b2", "c2"], value: "c2" },
        { path: ["a2", "b2"], value: "Totals for b2" },
        { path: ["a2"], value: "Totals for a2" },
        { path: null, value: "Grand totals" },
      ]);
      expect(rowCount).toEqual(15);
      expect(columnCount).toEqual(1);
    });

    it("should format values", () => {
      const data = makePivotData(
        [[1, "2020-01-01T00:00:00", 1000]],
        [
          createMockColumn({
            name: "D1",
            display_name: "Dimension 1",
            base_type: TYPE.Float,
            binning_info: { bin_width: 10 },
            source: "breakout",
          }),
          createMockColumn({
            name: "D2",
            display_name: "Dimension 2",
            base_type: TYPE.DateTime,
            source: "breakout",
          }),
          createMockColumn({
            name: "M1",
            display_name: "Metric",
            base_type: TYPE.Integer,
            semantic_type: "type/Currency",
          }),
        ],
      );

      const { getRowSection, topHeaderItems, leftHeaderItems } =
        multiLevelPivotForIndexes(data, [0], [1], [2]);
      expect(getValues(topHeaderItems)).toEqual(["1  –  11"]);
      expect(getValues(leftHeaderItems)).toEqual(["January 1, 2020, 12:00 AM"]);
      expect(getValues(getRowSection(0, 0))).toEqual(["1,000"]);
    });

    it("should format values without a pivoted column or row", () => {
      const data = makePivotData(
        [[1, 1000]],
        [
          D1,
          createMockColumn({
            name: "M1",
            display_name: "Metric",
            base_type: TYPE.Integer,
            semantic_type: "type/Currency",
          }),
        ],
      );
      let getRowSection: MultiLevelPivotData["getRowSection"];
      ({ getRowSection } = multiLevelPivotForIndexes(data, [0], [], [1]));
      expect(getValues(getRowSection(0, 0))).toEqual(["1,000"]);
      ({ getRowSection } = multiLevelPivotForIndexes(data, [], [0], [1]));
      expect(getValues(getRowSection(0, 0))).toEqual(["1,000"]);
    });

    it("should format multiple values", () => {
      const data = makePivotData(
        [
          [1, 1, "2020-01-01T00:00:00", 1000],
          [1, 2, "2020-01-01T00:00:00", 1000],
          [2, 1, "2020-01-01T00:00:00", 1000],
        ],
        [
          D1,
          D2,
          createMockColumn({
            name: "M1",
            display_name: "Metric 1",
            base_type: TYPE.DateTime,
          }),
          createMockColumn({
            name: "M2",
            display_name: "Metric 2",
            base_type: TYPE.Integer,
            semantic_type: "type/Currency",
          }),
        ],
      );

      const { getRowSection } = multiLevelPivotForIndexes(
        data,
        [0],
        [1],
        [2, 3],
      );
      expect(getValues(getRowSection(0, 0))).toEqual([
        "January 1, 2020, 12:00 AM",
        "1,000",
      ]);
      expect(getValues(getRowSection(1, 1))).toEqual([null, null]);
    });

    it("should return subtotals in each section", () => {
      const cols = [D1, D2, M];
      const primaryGroup = 0;
      const subtotalOne = 2;
      const subtotalTwo = 3;
      const rows = [
        ["a", "x", 1, primaryGroup],
        ["a", "y", 2, primaryGroup],
        ["b", "x", 3, primaryGroup],
        ["b", "y", 4, primaryGroup],
        ["a", null, 3, subtotalOne],
        ["b", null, 7, subtotalOne],
        [null, null, 10, subtotalTwo],
      ];
      const data = {
        rows,
        cols: [...cols, PIVOT_GROUPING_COLUMN],
      };
      const { getRowSection, rowCount, columnCount } =
        multiLevelPivotForIndexes(data, [], [0, 1], [2]);
      expect(rowCount).toEqual(7);
      expect(columnCount).toEqual(1);
      expect(
        _.range(rowCount).map((i) => getRowSection(0, i)[0].value),
      ).toEqual(["1", "2", "3", "3", "4", "7", "10"]);
    });

    describe("sorting", () => {
      it("sorts multiple columns ascending", () => {
        const { leftHeaderItems } = multiLevelPivotForIndexes(
          data,
          [],
          [0, 1],
          [2],
          {
            columnSorts: ["ascending", "ascending"],
          },
        );
        expect(getValues(leftHeaderItems).slice(0, 4)).toEqual([
          "a",
          "x",
          "y",
          "z",
        ]);
      });

      it("sorts multiple columns descending", () => {
        const { leftHeaderItems } = multiLevelPivotForIndexes(
          data,
          [],
          [0, 1],
          [2],
          {
            columnSorts: ["descending", "descending"],
          },
        );
        expect(getValues(leftHeaderItems).slice(0, 4)).toEqual([
          "b",
          "z",
          "y",
          "x",
        ]);
      });

      it("should sort letters with accents correctly", () => {
        const data = makePivotData(
          [
            ["a", 0],
            ["à", 0],
            ["b", 0],
          ],
          [D1, M],
        );

        let { leftHeaderItems } = multiLevelPivotForIndexes(
          data,
          [],
          [0],
          [1],
          { columnSorts: ["ascending"] },
        );
        expect(getValues(leftHeaderItems).slice(0, 3)).toEqual(["a", "à", "b"]);
        ({ leftHeaderItems } = multiLevelPivotForIndexes(data, [], [0], [1], {
          columnSorts: ["descending"],
        }));
        expect(getValues(leftHeaderItems).slice(0, 3)).toEqual(["b", "à", "a"]);
      });

      it("should numbers correctly", () => {
        const D = createMockColumn({
          name: "D",
          display_name: "Dimension",
          base_type: TYPE.Float,
          binning_info: { bin_width: 1 },
          source: "breakout",
        });

        const data = makePivotData(
          [
            [0, 0],
            [1, 0],
            [2, 0],
          ],
          [D, M],
        );

        let { leftHeaderItems } = multiLevelPivotForIndexes(
          data,
          [],
          [0],
          [1],
          { columnSorts: ["ascending"] },
        );
        expect(getValues(leftHeaderItems).slice(0, 3)).toEqual([
          "0  –  1",
          "1  –  2",
          "2  –  3",
        ]);

        ({ leftHeaderItems } = multiLevelPivotForIndexes(data, [], [0], [1], {
          columnSorts: ["descending"],
        }));
        expect(getValues(leftHeaderItems).slice(0, 3)).toEqual([
          "2  –  3",
          "1  –  2",
          "0  –  1",
        ]);
      });
    });

    describe("row collapsing", () => {
      describe("single level pivot", () => {
        const cols = [D1, D2, M];
        const primaryGroup = 0;
        const subtotalOne = 2;
        const rows = [
          ["a", "x", 1, primaryGroup],
          ["a", "y", 2, primaryGroup],
          ["b", "x", 3, primaryGroup],
          ["b", "y", 4, primaryGroup],
          ["a", null, 3, subtotalOne],
          ["b", null, 7, subtotalOne],
        ];
        const data = {
          rows,
          cols: [...cols, PIVOT_GROUPING_COLUMN],
        };

        it("hides single collapsed rows", () => {
          const { getRowSection, leftHeaderItems, rowCount } =
            multiLevelPivotForIndexes(data, [], [0, 1], [2], {
              collapsedRows: ['["a"]'],
            });
          expect(rowCount).toEqual(5);
          expect(leftHeaderItems[0].value).toEqual("Totals for a"); // a is collapsed
          expect(getRowSection(0, 0)).toEqual([
            { isSubtotal: true, value: "3" },
          ]);
        });

        it("hides collapsed columns", () => {
          const { getRowSection, leftHeaderItems, rowCount } =
            multiLevelPivotForIndexes(data, [], [0, 1], [2], {
              collapsedRows: ["1"],
            });
          expect(rowCount).toEqual(3);
          expect(leftHeaderItems[0].value).toEqual("Totals for a"); // a is collapsed
          expect(leftHeaderItems[1].value).toEqual("Totals for b"); // b is also collapsed
          expect(getRowSection(0, 0)).toEqual([
            { isSubtotal: true, value: "3" },
          ]);
          expect(getRowSection(0, 1)).toEqual([
            { isSubtotal: true, value: "7" },
          ]);
        });

        it("does not condense duplicate totals", () => {
          const data = makePivotData([
            ["a", "x", 1],
            ["a", "y", 2],
            ["b", "x", 3],
          ]);
          const { topHeaderItems, leftHeaderItems } = multiLevelPivotForIndexes(
            data,
            [0],
            [1],
            [2],
            {
              condenseDuplicateTotals: false,
            },
          );
          expect(getValues(leftHeaderItems)).toEqual([
            "x",
            "Totals for x",
            "y",
            "Totals for y",
            "Grand totals",
          ]);
          expect(getValues(topHeaderItems)).toEqual(["a", "b", "Row totals"]);
        });
      });

      describe("multi level pivot", () => {
        const cols = [D1, D2, D3];
        const rows = [
          ["May", "Affiliate", "Gizmo", 0, 1],
          ["May", "Facebook", "Gizmo", 0, 1],
          ["May", "Google", "Doohickey", 0, 2],
          ["May", "Google", "Gadget", 0, 1],
          ["May", "Google", "Gizmo", 0, 2],
          ["May", "Google", "Widget", 0, 1],
          ["May", "Organic", "Doohickey", 0, 1],
          ["May", "Organic", "Gadget", 0, 1],
          ["May", "Organic", "Gizmo", 0, 1],
          ["May", "Organic", "Widget", 0, 1],
          ["May", "Twitter", "Doohickey", 0, 2],
          ["May", "Twitter", "Gadget", 0, 2],
          ["May", "Twitter", "Widget", 0, 2],
          ["May", "Affiliate", null, 4, 1],
          ["May", "Facebook", null, 4, 1],
          ["May", "Google", null, 4, 6],
          ["May", "Organic", null, 4, 4],
          ["May", "Twitter", null, 4, 6],
          ["May", null, null, 6, 18],
          [null, null, null, 7, 18],
        ];
        const data = {
          rows,
          cols: [...cols, PIVOT_GROUPING_COLUMN, M],
        };

        it("should convert single rows to subtotal rows when collapsed", () => {
          // Collapsing the "source" column
          const { getRowSection, leftHeaderItems, rowCount } =
            multiLevelPivotForIndexes(data, [3], [0, 1, 2], [4], {
              collapsedRows: ["2"],
            });
          expect(rowCount).toEqual(6);
          expect(leftHeaderItems[1]).toMatchObject({
            value: "Totals for Affiliate",
            isSubtotal: true,
          });
          expect(leftHeaderItems[5]).toMatchObject({
            value: "Totals for Twitter",
            isSubtotal: true,
          });
          expect(getRowSection(1, 0)).toMatchObject([
            {
              value: "1",
            },
          ]); //Value for affiliate, but not a subtotal so it has children
          expect(getRowSection(1, 2)).toEqual([
            { isSubtotal: true, value: "6" },
          ]);
          expect(getRowSection(1, 3)).toEqual([
            { isSubtotal: true, value: "4" },
          ]);
        });
      });

      describe("collapsed path ending in empty value (metabase#68247)", () => {
        const breakout = (name: string, base_type: string) =>
          createMockColumn({
            name,
            display_name: name,
            base_type,
            source: "breakout",
          });
        const cols = [
          breakout("A", TYPE.Text),
          breakout("B", TYPE.Text),
          breakout("V", TYPE.Integer),
          PIVOT_GROUPING_COLUMN,
        ];
        const collapsedRows = ['["a1",null]'];

        it("collapses only group with empty value", () => {
          const data = {
            cols,
            rows: [
              ["a1", null, 1, 0],
              ["a1", null, 2, 0],
              ["a1", "b1", 3, 0],
              ["a2", "b2", 4, 0],
              ["a1", null, null, 4],
              ["a1", "b1", null, 4],
              ["a2", "b2", null, 4],
              ["a1", null, null, 6],
              ["a2", null, null, 6],
              [null, null, null, 7],
            ],
          };
          const { leftHeaderItems } = multiLevelPivotForIndexes(
            data,
            [],
            [0, 1, 2],
            [],
            { collapsedRows },
          );
          expect(getPathsAndValues(leftHeaderItems)).toEqual([
            { value: "a1", path: ["a1"] },
            { value: "Totals for (empty)", path: ["a1", null] },
            { value: "b1", path: ["a1", "b1"] },
            { value: "3", path: ["a1", "b1", 3] },
            { value: "Totals for a1", path: ["a1"] },
            { value: "a2", path: ["a2"] },
            { value: "b2", path: ["a2", "b2"] },
            { value: "4", path: ["a2", "b2", 4] },
            { value: "Grand totals", path: null },
          ]);
        });

        it("shows remaining groups when collapsed group is filtered out", () => {
          const data = {
            cols,
            rows: [
              ["a2", "b2", 4, 0],
              ["a2", "b2", null, 4],
              ["a2", null, null, 6],
              [null, null, null, 7],
            ],
          };
          const { leftHeaderItems } = multiLevelPivotForIndexes(
            data,
            [],
            [0, 1, 2],
            [],
            { collapsedRows },
          );
          expect(getPathsAndValues(leftHeaderItems)).toEqual([
            { value: "a2", path: ["a2"] },
            { value: "b2", path: ["a2", "b2"] },
            { value: "4", path: ["a2", "b2", 4] },
          ]);
        });
      });
    });

    it("should hide totals based on a column setting", () => {
      const { leftHeaderItems } = multiLevelPivotForIndexes(
        data,
        [],
        [0, 1],
        [2],
        { columnShowTotals: [false, null] },
      );

      // check that none of the "totals for" values are there
      expect(getValues(leftHeaderItems)).toEqual([
        "a",
        "x",
        "y",
        "z",
        "b",
        "x",
        "y",
        "z",
        "Grand totals",
      ]);
    });

    it("should return multiple levels of subtotals in body cells", () => {
      const cols = [D1, D2, D3, D4, M];
      const primaryGroup = 0;
      const subtotalOne = 4;
      const subtotalTwo = 6;
      const subtotalThree = 7;
      const subtotalFour = 8;
      const subtotalFive = 12;
      const subtotalSix = 14;
      const rows = [
        // primary rows
        ["a", "i", "x", "t1", 1, primaryGroup],
        ["a", "i", "y", "t1", 2, primaryGroup],
        ["a", "j", "x", "t1", 3, primaryGroup],
        ["a", "j", "y", "t1", 4, primaryGroup],
        ["a", "i", "x", "t2", 0, primaryGroup],

        ["a", "i", null, "t1", 3, subtotalOne],
        ["a", "j", null, "t1", 7, subtotalOne],
        ["a", null, null, "t1", 10, subtotalTwo],
        [null, null, null, "t1", 10, subtotalThree],
        ["a", "i", "x", null, 1, subtotalFour],
        ["a", "i", "y", null, 2, subtotalFour],
        ["a", "j", "x", null, 3, subtotalFour],
        ["a", "j", "y", null, 4, subtotalFour],
        ["a", "i", null, null, 3, subtotalFive],
        ["a", "j", null, null, 7, subtotalFive],
        ["a", null, null, null, 10, subtotalSix],
      ];
      const data = {
        rows,
        cols: [...cols, PIVOT_GROUPING_COLUMN],
      };
      const { rowCount, columnCount, getRowSection } =
        multiLevelPivotForIndexes(data, [3], [0, 1, 2], [4]);
      const firstColumn = ["1", "2", "3", "3", "4", "7", "10"];
      const lastColumn = ["1", "2", "3", "3", "4", "7", "10"];
      expect(
        _.range(rowCount).map((i) => getRowSection(0, i)[0].value),
      ).toEqual(firstColumn);
      expect(
        _.range(rowCount).map(
          (i) => getRowSection(columnCount - 1, i)[0].value,
        ),
      ).toEqual(lastColumn);
    });

    describe("localized subtotals", () => {
      const GERMAN: LocaleDataWithLanguage = {
        headers: {
          language: "de",
          "plural-forms": "nplurals=2; plural=(n != 1);",
        },
        translations: {
          "": { "Totals for ${ 0 }": { msgstr: ["Summen für ${ 0 }"] } },
        },
      };

      const ENGLISH: LocaleDataWithLanguage = {
        headers: {
          language: "en",
          "plural-forms": "nplurals=2; plural=(n != 1);",
        },
        translations: { "": {} },
      };

      const CREATED_AT = createMockColumn({
        name: "CREATED_AT",
        display_name: "Created At",
        base_type: TYPE.DateTime,
        effective_type: TYPE.DateTime,
        unit: "month",
        source: "breakout",
      });

      const data = makePivotData(
        [
          ["2026-05-01T00:00:00Z", "a", 1],
          ["2026-05-01T00:00:00Z", "b", 2],
        ],
        [CREATED_AT, D1, M],
      );

      afterEach(() => {
        setLocalization(ENGLISH);
      });

      it("formats a date breakout once, in the active locale (metabase#23076)", () => {
        setLocalization(GERMAN);

        const { leftHeaderItems } = multiLevelPivotForIndexes(
          data,
          [],
          [0, 1],
          [2],
        );

        // Formatting the subtotal value a second time would re-parse the
        // localized "Mai 2026" and mangle the month.
        expect(getValues(leftHeaderItems)).toEqual([
          "Mai 2026",
          "a",
          "b",
          "Summen für Mai 2026",
        ]);
      });
    });

    describe("getRowPathsForDepth", () => {
      it("returns all unique paths at a depth even when ancestor levels are collapsed (#89783)", () => {
        const baseData = makePivotData(
          [
            ["Doohickey", "Affiliate", "2020", "East", 1],
            ["Doohickey", "Affiliate", "2020", "West", 2],
            ["Doohickey", "Affiliate", "2021", "East", 3],
            ["Doohickey", "Facebook", "2020", "East", 4],
            ["Gadget", "Affiliate", "2022", "East", 5],
            ["Gadget", null, "2023", "West", 6],
          ],
          [D1, D2, D3, D4, M],
        );
        const threeLevelData = {
          ...baseData,
          rows: [
            ...baseData.rows,
            ["Doohickey", "Affiliate", null, null, 6, 12],
            [null, null, null, null, 21, 15],
          ],
        };

        const { rowIndex, getRowPathsForDepth } = multiLevelPivotForIndexes(
          threeLevelData,
          [3],
          [0, 1, 2],
          [4],
          { collapsedRows: ["1", "2"] },
        );

        expect(rowIndex).toEqual([["Doohickey"], ["Gadget"], []]);
        expect(getRowPathsForDepth(1)).toEqual([["Doohickey"], ["Gadget"]]);
        expect(getRowPathsForDepth(2)).toEqual([
          ["Doohickey", "Affiliate"],
          ["Doohickey", "Facebook"],
          ["Gadget", "Affiliate"],
          ["Gadget", null],
        ]);
        expect(getRowPathsForDepth(0)).toEqual([]);
        expect(getRowPathsForDepth(4)).toEqual([]);
      });
    });
  });
});
