import * as Lib from "metabase-lib";
import { columnFinder } from "metabase-lib/test-helpers";

import {
  createQuery,
  createQueryWithNumberFilter,
  createQueryWithStringFilter,
  createSummarizedQuery,
  findNumericColumn,
} from "../FilterPicker/test-utils";

import { createQueryAdapter } from "./adapter";
import { queryToStages, toFilterClause } from "./query-to-stages";
import { stagesToQuery } from "./stages-to-query";

const createQueryWithOrFilter = () => {
  const { query } = createQueryWithNumberFilter({
    operator: ">",
    values: [10],
  });
  const column = findNumericColumn(query);
  return Lib.filter(
    query,
    0,
    Lib.expressionClause("or", [
      Lib.numberFilterClause({ operator: "=", column, values: [1] }),
      Lib.numberFilterClause({ operator: "=", column, values: [2] }),
    ]),
  );
};

describe("QueryFilterBar adapter", () => {
  it("reads stage filters as an implicit AND and opens an OR clause into a group", () => {
    const [stage] = queryToStages(createQueryWithOrFilter());

    expect(stage).toMatchObject({
      type: "and",
      children: [{ type: "leaf" }, { type: "or" }],
    });
  });

  it("writes an unedited query back unchanged", () => {
    const query = createQueryWithOrFilter();

    const nextQuery = stagesToQuery(query, queryToStages(query));

    expect(
      Lib.areQueriesEqual(Lib.toJsQuery(nextQuery), Lib.toJsQuery(query)),
    ).toBe(true);
  });

  it.each([
    [true, "opaque"],
    [false, "parts"],
  ])(
    "shows a contains filter with caseSensitive %s as %s",
    (caseSensitive, type) => {
      const { query, filter } = createQueryWithStringFilter({
        operator: "contains",
        values: ["Gi"],
        options: { caseSensitive },
      });

      expect(createQueryAdapter(query).stage(0).toPill(filter).type).toBe(type);
    },
  );

  it("shows a custom expression filter as opaque with the function icon", () => {
    const query = createQuery();
    const findColumn = columnFinder(query, Lib.filterableColumns(query, 0));
    const filter = toFilterClause(
      query,
      0,
      Lib.expressionClause(">", [
        findColumn("ORDERS", "TOTAL"),
        findColumn("ORDERS", "DISCOUNT"),
      ]),
    );

    expect(createQueryAdapter(query).stage(0).toPill(filter)).toEqual({
      type: "opaque",
      displayName: "Total is greater than Discount",
      icon: "function",
      editor: "custom-expression",
    });
  });

  it("puts summary filters into a new stage and drops it when empty", () => {
    const query = createSummarizedQuery();
    const filterQuery = Lib.ensureFilterStage(query);
    const column = columnFinder(
      filterQuery,
      Lib.filterableColumns(filterQuery, 1),
    )(null, "count");
    const filter = toFilterClause(
      filterQuery,
      1,
      Lib.numberFilterClause({ operator: ">", column, values: [5] }),
    );

    const filteredQuery = stagesToQuery(query, [
      { type: "and", children: [] },
      { type: "and", children: [{ type: "leaf", filter }] },
    ]);

    expect(Lib.stageCount(filteredQuery)).toBe(2);
    expect(Lib.filters(filteredQuery, 1)).toHaveLength(1);
    expect(Lib.stageCount(stagesToQuery(filteredQuery, []))).toBe(1);
  });
});
