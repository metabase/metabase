import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import {
  createQuery,
  createQueryWithNumberFilter,
  createSummarizedQuery,
  findStringColumn,
} from "../../FilterPicker/test-utils";
import { toFilterClause } from "../query-to-trees";

import { getValueCountsQuery, parseValueCounts } from "./utils";

const findCategoryColumn = (query: Lib.Query) =>
  findStringColumn(query, "PRODUCTS", "CATEGORY");

const createCategoryClause = (query: Lib.Query, value: string) =>
  Lib.stringFilterClause({
    operator: "=",
    column: findCategoryColumn(query),
    values: [value],
    options: {},
  });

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

  it("drops the edited filter and keeps the other filters", () => {
    const { query: numberQuery } = createQueryWithNumberFilter();
    const query = Lib.filter(
      numberQuery,
      0,
      createCategoryClause(numberQuery, "Gadget"),
    );
    const [numberFilter, categoryFilter] = Lib.filters(query, 0);

    const countsQuery = checkNotNull(
      getValueCountsQuery(query, 0, findCategoryColumn(query), categoryFilter),
    );

    expect(getDisplayNames(countsQuery, Lib.filters(countsQuery, 0))).toEqual(
      getDisplayNames(query, [numberFilter]),
    );
  });

  it("drops nothing when the edited filter is a part of an OR", () => {
    const emptyQuery = createQuery();
    const query = Lib.filter(
      emptyQuery,
      0,
      Lib.expressionClause("or", [
        createCategoryClause(emptyQuery, "Gadget"),
        createCategoryClause(emptyQuery, "Widget"),
      ]),
    );

    const countsQuery = checkNotNull(
      getValueCountsQuery(
        query,
        0,
        findCategoryColumn(query),
        toFilterClause(query, 0, createCategoryClause(query, "Gadget")),
      ),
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
  it("reads the count of each value and skips empty values", () => {
    expect(
      parseValueCounts([
        ["Gadget", 53],
        [2, 7],
        [null, 3],
      ]),
    ).toEqual(
      new Map([
        ["Gadget", 53],
        ["2", 7],
      ]),
    );
  });

  it("returns nothing when no value repeats", () => {
    expect(
      parseValueCounts([
        ["Gadget", 1],
        ["Widget", 1],
      ]),
    ).toBeNull();
  });
});
