import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { createMockColumn } from "metabase-types/api/mocks";

import {
  createQuery,
  createQueryWithNumberFilter,
  createSummarizedQuery,
  findStringColumn,
} from "../../FilterPicker/test-utils";

import { getValueCountsQuery, parseValueCounts } from "./utils";

const findCategoryColumn = (query: Lib.Query) =>
  findStringColumn(query, "PRODUCTS", "CATEGORY");

const getDisplayNames = (query: Lib.Query, clauses: Lib.Clause[]) =>
  clauses.map((clause) => Lib.displayInfo(query, 0, clause).displayName);

const getBreakoutColumnNames = (query: Lib.Query) =>
  Lib.breakouts(query, 0).map((breakout) => {
    const column = checkNotNull(Lib.breakoutColumn(query, 0, breakout));
    return Lib.displayInfo(query, 0, column).name;
  });

describe("getValueCountsQuery", () => {
  it("counts the rows by the column", () => {
    const query = createQuery();

    const countsQuery = checkNotNull(
      getValueCountsQuery(query, 0, findCategoryColumn(query)),
    );

    expect(
      getDisplayNames(countsQuery, Lib.aggregations(countsQuery, 0)),
    ).toEqual(["Count"]);
    expect(getBreakoutColumnNames(countsQuery)).toEqual(["CATEGORY"]);
  });

  it("keeps the filters", () => {
    const { query } = createQueryWithNumberFilter();

    const countsQuery = checkNotNull(
      getValueCountsQuery(query, 0, findCategoryColumn(query)),
    );

    expect(getDisplayNames(countsQuery, Lib.filters(countsQuery, 0))).toEqual(
      getDisplayNames(query, Lib.filters(query, 0)),
    );
  });

  it("drops the summary, the sort, the limit and the later stages", () => {
    const summarizedQuery = createSummarizedQuery();
    const [sortColumn] = Lib.orderableColumns(summarizedQuery, 0);
    const query = Lib.appendStage(
      Lib.limit(Lib.orderBy(summarizedQuery, 0, sortColumn), 0, 10),
    );

    const countsQuery = checkNotNull(
      getValueCountsQuery(
        query,
        0,
        findStringColumn(query, "PEOPLE", "SOURCE"),
      ),
    );

    expect(Lib.stageCount(countsQuery)).toBe(1);
    expect(Lib.currentLimit(countsQuery, 0)).toBeNull();
    expect(Lib.orderBys(countsQuery, 0)).toHaveLength(0);
    expect(
      getDisplayNames(countsQuery, Lib.aggregations(countsQuery, 0)),
    ).toEqual(["Count"]);
    expect(getBreakoutColumnNames(countsQuery)).toEqual(["SOURCE"]);
  });
});

describe("parseValueCounts", () => {
  const VALUE_COLUMN = createMockColumn({
    name: "CATEGORY",
    source: "breakout",
  });
  const COUNT_COLUMN = createMockColumn({
    name: "count",
    source: "aggregation",
  });

  it("reads the count of each value and skips empty values", () => {
    expect(
      parseValueCounts({
        cols: [VALUE_COLUMN, COUNT_COLUMN],
        rows: [
          ["Gadget", 53],
          [2, 7],
          [null, 3],
        ],
      }),
    ).toEqual(
      new Map([
        ["Gadget", 53],
        ["2", 7],
      ]),
    );
  });

  it("returns nothing when no value repeats", () => {
    expect(
      parseValueCounts({
        cols: [VALUE_COLUMN, COUNT_COLUMN],
        rows: [
          ["Gadget", 1],
          ["Widget", 1],
        ],
      }),
    ).toBeNull();
  });

  it("reads the raw values of a column remapped to another column", () => {
    expect(
      parseValueCounts({
        cols: [
          createMockColumn({
            name: "TITLE",
            source: "breakout",
            remapped_from: "PRODUCT_ID",
          }),
          createMockColumn({
            name: "PRODUCT_ID",
            source: "breakout",
            remapped_to: "TITLE",
          }),
          COUNT_COLUMN,
        ],
        rows: [
          ["Rustic Paper Wallet", 1, 93],
          ["Small Marble Shoes", 2, 98],
        ],
      }),
    ).toEqual(
      new Map([
        ["1", 93],
        ["2", 98],
      ]),
    );
  });

  it("reads the raw values of a column with custom display values", () => {
    expect(
      parseValueCounts({
        cols: [
          createMockColumn({
            name: "RATING",
            source: "breakout",
            remapped_to: "RATING [internal remap]",
          }),
          COUNT_COLUMN,
          createMockColumn({
            name: "RATING [internal remap]",
            source: "breakout",
            remapped_from: "RATING",
          }),
        ],
        rows: [
          [1, 22, "Awful"],
          [2, 59, "Bad"],
        ],
      }),
    ).toEqual(
      new Map([
        ["1", 22],
        ["2", 59],
      ]),
    );
  });
});
