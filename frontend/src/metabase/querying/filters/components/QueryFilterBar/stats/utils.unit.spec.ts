import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import {
  createQuery,
  createSummarizedQuery,
  findStringColumn,
} from "../../FilterPicker/test-utils";

import { getValueCountsQuery, parseValueCounts } from "./utils";

const findCategoryColumn = (query: Lib.Query) =>
  findStringColumn(query, "PRODUCTS", "CATEGORY");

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
