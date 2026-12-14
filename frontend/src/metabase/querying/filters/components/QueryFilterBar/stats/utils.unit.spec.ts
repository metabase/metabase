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

describe("getValueCountsQuery", () => {
  it("counts the rows by the column", () => {
    const query = createQuery();

    const countsQuery = checkNotNull(
      getValueCountsQuery(query, 0, findCategoryColumn(query)),
    );

    expect(
      getDisplayNames(countsQuery, Lib.aggregations(countsQuery, 0)),
    ).toEqual(["Count"]);
    expect(Lib.breakouts(countsQuery, 0)).toHaveLength(1);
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

  it("keeps an OR that the edited filter is a part of", () => {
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

  it("drops the summary, the limit and the later stages", () => {
    const query = Lib.appendStage(Lib.limit(createSummarizedQuery(), 0, 10));

    const countsQuery = checkNotNull(
      getValueCountsQuery(query, 0, findCategoryColumn(query)),
    );

    expect(Lib.stageCount(countsQuery)).toBe(1);
    expect(Lib.currentLimit(countsQuery, 0)).toBeNull();
    expect(Lib.aggregations(countsQuery, 0)).toHaveLength(1);
    expect(Lib.breakouts(countsQuery, 0)).toHaveLength(1);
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
