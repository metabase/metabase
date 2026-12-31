import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  columnFinder,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import { createMockCard } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  createQuery,
  createQueryWithNumberFilter,
  createQueryWithStringFilter,
  createSummarizedQuery,
  findBooleanColumn,
  findNumericColumn,
  findStringColumn,
} from "../FilterPicker/test-utils";

import { createQueryAdapter } from "./adapter";
import { toFilterColumn } from "./columns";
import { queryToTrees, toFilterClause } from "./query-to-trees";
import { treesToQuery } from "./trees-to-query";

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

const getColumnKeys = (query: Lib.Query, stageIndexes: number[]) =>
  createQueryAdapter(query, stageIndexes)
    .tree(0)
    .columnGroups()
    .flatMap((group) => group.sections)
    .flatMap((section) => section.items)
    .flatMap((item) => (item.type === "column" ? [item.column.key] : []));

/** The column key of the pill of the first filter of the first tree */
const getPillColumnKey = (query: Lib.Query, stageIndexes: number[]) => {
  const [filter] = Lib.filters(query, stageIndexes[0]);
  const pill = createQueryAdapter(query, stageIndexes).tree(0).toPill(filter);
  return pill.type === "parts" ? pill.parts.column.key : null;
};

describe("QueryFilterBar adapter", () => {
  it("reads stage filters as an implicit AND and opens an OR clause into a group", () => {
    const [tree] = queryToTrees(createQueryWithOrFilter(), [0]);

    expect(tree).toMatchObject({
      type: "and",
      children: [{ type: "leaf" }, { type: "or" }],
    });
  });

  it("writes an unedited query back unchanged", () => {
    const query = createQueryWithOrFilter();

    const nextQuery = treesToQuery(query, [0], queryToTrees(query, [0]));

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

      expect(createQueryAdapter(query, [0]).tree(0).toPill(filter).type).toBe(
        type,
      );
    },
  );

  it("shows a contains expression without options as opaque", () => {
    const query = createQuery();
    const filter = toFilterClause(
      query,
      0,
      Lib.expressionClause("contains", [findStringColumn(query), "Gi"]),
    );

    expect(createQueryAdapter(query, [0]).tree(0).toPill(filter)).toMatchObject(
      { type: "opaque", editor: "filter-picker" },
    );
  });

  it("shows an expression of a boolean column alone as opaque", () => {
    const query = createQuery();
    const filter = toFilterClause(
      query,
      0,
      Lib.expressionClause(findBooleanColumn(query)),
    );

    expect(queryToTrees(Lib.filter(query, 0, filter), [0])).toMatchObject([
      { type: "and", children: [{ type: "leaf" }] },
    ]);
    expect(createQueryAdapter(query, [0]).tree(0).toPill(filter)).toMatchObject(
      { type: "opaque", icon: "function", editor: "custom-expression" },
    );
  });

  it.each([
    [["Hope, Bob", "Widget"], '"Hope, Bob", Widget'],
    [["Hope", "Bob", "Widget"], "Hope, Bob, Widget"],
    [["Hope, Bob"], '"Hope, Bob"'],
  ])("shows list values %j as %s", (values, text) => {
    const query = createQuery();
    const adapter = createQueryAdapter(query, [0]).tree(0);
    const column = toFilterColumn(query, 0, findStringColumn(query), "Column");
    const operator = checkNotNull(
      adapter
        .operators(column)
        .flat()
        .find((item) => item.operator === "="),
    );

    expect(adapter.formatValues({ column, operator, values })).toBe(text);
  });

  describe("pasted values", () => {
    const query = createQuery();
    const parse = (
      column: Lib.ColumnMetadata,
      texts: string[],
      numberSeparators?: string,
    ) =>
      createQueryAdapter(query, [0], undefined, { numberSeparators })
        .tree(0)
        .parsePastedValues?.(toFilterColumn(query, 0, column, "Column"), texts);
    const findColumn = columnFinder(query, Lib.filterableColumns(query, 0));

    it("reads numbers with the separators from the settings", () => {
      const column = findNumericColumn(query);
      expect(parse(column, ["1.234,5"], ",.")).toEqual(["1234.5"]);
      expect(parse(column, ["1,234", "5,678"])).toEqual(["1234", "5678"]);
    });

    it("keeps text", () => {
      expect(parse(findStringColumn(query), ["1,234"])).toEqual(["1,234"]);
    });

    it.each(["ID", "PRODUCT_ID"])(
      "keeps a single line of IDs in %s, but reads each of several lines",
      (columnName) => {
        const column = findColumn("ORDERS", columnName);
        expect(parse(column, ["100,200,300"])).toEqual(["100,200,300"]);
        expect(parse(column, ["1,234", "5,678"])).toEqual(["1234", "5678"]);
      },
    );
  });

  it("keeps integers outside the JS number range next to regular ones", () => {
    const { query, filter } = createQueryWithNumberFilter();
    const adapter = createQueryAdapter(query, [0]).tree(0);
    const pill = adapter.toPill(filter);
    if (pill.type !== "parts") {
      throw new Error("Expected a pill with parts");
    }
    const values = ["1", "-9223372036854775808"];

    const newFilter = checkNotNull(adapter.toFilter({ ...pill.parts, values }));

    expect(adapter.toPill(newFilter)).toMatchObject({
      type: "parts",
      parts: { values },
    });
    const newQuery = Lib.filter(query, 0, newFilter);
    expect(() => JSON.stringify(Lib.toJsQuery(newQuery))).not.toThrow();
  });

  it.each([
    { values: ["10", ""], operator: ">=", expected: [10] },
    { values: ["", "20"], operator: "<=", expected: [20] },
    { values: ["20", "10"], operator: "between", expected: [10, 20] },
  ])(
    "builds a between with values $values as $operator",
    ({ values, operator, expected }) => {
      const { query, filter } = createQueryWithNumberFilter();
      const adapter = createQueryAdapter(query, [0]).tree(0);
      const pill = adapter.toPill(filter);
      if (pill.type !== "parts") {
        throw new Error("Expected a pill with parts");
      }
      const between = checkNotNull(
        adapter
          .operators(pill.parts.column)
          .flat()
          .find((option) => option.operator === "between"),
      );

      const newFilter = checkNotNull(
        adapter.toFilter({ ...pill.parts, operator: between, values }),
      );

      expect(Lib.expressionParts(query, 0, newFilter)).toMatchObject({
        operator,
        args: [expect.anything(), ...expected],
      });
    },
  );

  it("shows the table of an implicitly joined column in an opaque pill", () => {
    const query = createQuery();
    const findColumn = columnFinder(query, Lib.filterableColumns(query, 0));
    const filter = toFilterClause(
      query,
      0,
      Lib.expressionClause(">", [
        findColumn("PRODUCTS", "ID"),
        findColumn("ORDERS", "TOTAL"),
      ]),
    );

    expect(createQueryAdapter(query, [0]).tree(0).toPill(filter)).toMatchObject(
      {
        type: "opaque",
        displayName: "Product → ID is greater than Total",
      },
    );
  });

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

    expect(createQueryAdapter(query, [0]).tree(0).toPill(filter)).toEqual({
      type: "opaque",
      displayName: "Total is greater than Discount",
      icon: "function",
      editor: "custom-expression",
    });
  });

  it("puts a summary filter into the stage after the summary", () => {
    const filterQuery = Lib.ensureFilterStage(createSummarizedQuery());
    const column = columnFinder(
      filterQuery,
      Lib.filterableColumns(filterQuery, 1),
    )(null, "count");
    const filter = toFilterClause(
      filterQuery,
      1,
      Lib.numberFilterClause({ operator: ">", column, values: [5] }),
    );

    const filteredQuery = treesToQuery(
      filterQuery,
      [1],
      [{ type: "and", children: [{ type: "leaf", filter }] }],
    );

    expect(Lib.filters(filteredQuery, 0)).toHaveLength(0);
    expect(Lib.filters(filteredQuery, 1)).toHaveLength(1);
  });

  describe("one stage of two", () => {
    const createTwoStageQuery = () => {
      const { query } = createQueryWithNumberFilter({
        query: createSummarizedQuery(),
        operator: ">",
        values: [10],
      });
      const filterQuery = Lib.ensureFilterStage(query);
      const column = columnFinder(
        filterQuery,
        Lib.filterableColumns(filterQuery, 1),
      )(null, "count");
      return Lib.filter(
        filterQuery,
        1,
        Lib.numberFilterClause({ operator: ">", column, values: [5] }),
      );
    };

    it.each([0, 1])("reads only the filters of stage %i", (stageIndex) => {
      const query = createTwoStageQuery();

      const [tree] = queryToTrees(query, [stageIndex]);

      expect(tree).toMatchObject({
        type: "and",
        children: [{ type: "leaf" }],
      });
    });

    it("clears only the first stage and keeps the second one", () => {
      const query = createTwoStageQuery();

      const nextQuery = treesToQuery(query, [0], []);

      expect(Lib.filters(nextQuery, 0)).toHaveLength(0);
      expect(Lib.filters(nextQuery, 1)).toHaveLength(1);
    });

    it("clears only the second stage and drops it when empty", () => {
      const query = createTwoStageQuery();

      const nextQuery = treesToQuery(query, [1], []);

      expect(Lib.filters(nextQuery, 0)).toHaveLength(1);
      expect(Lib.stageCount(nextQuery)).toBe(1);
    });

    it("offers only the columns of its stage, all for the first tree", () => {
      const query = createTwoStageQuery();

      const getTargetTrees = (stageIndex: number) =>
        createQueryAdapter(query, [stageIndex])
          .tree(0)
          .columnGroups()
          .flatMap((group) => group.sections)
          .flatMap((section) => section.items)
          .flatMap((item) => (item.type === "column" ? [item.targetTree] : []));

      expect(new Set(getTargetTrees(0))).toEqual(new Set([0]));
      expect(new Set(getTargetTrees(1))).toEqual(new Set([0]));
      expect(getTargetTrees(1).length).toBeLessThan(getTargetTrees(0).length);
    });

    it.each([0, 1])(
      "gives each column of stage %i its own key, the one its pill has",
      (stageIndex) => {
        const query = createTwoStageQuery();
        const keys = getColumnKeys(query, [stageIndex]);

        expect(new Set(keys).size).toBe(keys.length);
        expect(keys).toContain(getPillColumnKey(query, [stageIndex]));
      },
    );
  });

  it("keeps the keys of same-named columns of a model and its summary apart", () => {
    const model = createMockCard({
      type: "model",
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      }),
    });
    const provider = createMetadataProvider({
      metadata: createMockMetadata({
        databases: [createSampleDatabase()],
        questions: [model],
      }),
    });
    const query = Lib.appendStage(
      Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "card", id: model.id },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
            breakouts: [{ type: "column", name: "TOTAL" }],
            filters: [
              {
                type: "operator",
                operator: ">",
                args: [
                  { type: "column", name: "TOTAL" },
                  { type: "literal", value: 5 },
                ],
              },
            ],
          },
        ],
      }),
    );

    const pillKey = getPillColumnKey(query, [0, 1]);

    expect(
      getColumnKeys(query, [0, 1]).filter((key) => key === pillKey),
    ).toHaveLength(1);
  });
});
