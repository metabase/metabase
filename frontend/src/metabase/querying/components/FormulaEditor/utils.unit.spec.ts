import { format } from "metabase/querying/expressions";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import * as ExpressionUtils from "metabase-lib/v1/queries/utils/expression";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  editExpression,
  getDefaultFormulaName,
  isDefaultFormulaName,
  renameAggregationDependents,
  renameFormula,
} from "./utils";

describe("getDefaultFormulaName", () => {
  it("removes brackets and normalizes whitespace", () => {
    expect(getDefaultFormulaName("  [Total]  *  2  ")).toBe("Total * 2");
  });

  it("limits generated names to forty characters", () => {
    expect(
      getDefaultFormulaName(
        "[A long column name that exceeds forty characters] + 2",
      ),
    ).toBe("A long column name that exceeds forty c…");
  });
});

describe("isDefaultFormulaName", () => {
  it.each([
    ["Total * 2", "[Total] * 2", true],
    [
      'datetimeAdd(Created At, 1, "day")',
      'datetimeAdd([Created At], 1, "day")',
      true,
    ],
    ["Total + 10 (1)", "[Total] + 10", true],
    [
      "A long column name that exceeds forty c…",
      "[A long column name that exceeds forty characters] + 2",
      true,
    ],
    [
      "A long column name that exceeds forty c… (2)",
      "[A long column name that exceeds forty characters] + 2",
      true,
    ],
    ["Revenue", "Sum([Total])", false],
    ["total*2", "[Total] * 2", false],
    ["Total * 2 (copy)", "[Total] * 2", false],
    ["Total", "[Total] * 2", false],
  ])(
    "tells whether %s is the default name of %s",
    (name, formula, expected) => {
      expect(isDefaultFormulaName(name, formula)).toBe(expected);
    },
  );
});

function addExpression(
  query: Lib.Query,
  name: string,
  operator: "+" | "*" | "-",
  columnName: string,
  value: number,
  stageIndex = -1,
): Lib.Query {
  const column = Lib.expressionableColumns(query, stageIndex).find(
    (column) =>
      Lib.displayInfo(query, stageIndex, column).displayName === columnName,
  );
  if (!column) {
    throw new Error(`No column ${columnName}`);
  }
  return Lib.expression(
    query,
    stageIndex,
    name,
    Lib.expressionClause(operator, [column, value]),
  );
}

function addNamedSum(
  query: Lib.Query,
  name: string,
  columnName: string,
): Lib.Query {
  const column = Lib.aggregableColumns(query, -1).find(
    (column) => Lib.displayInfo(query, -1, column).displayName === columnName,
  );
  if (!column) {
    throw new Error(`No column ${columnName}`);
  }
  return Lib.aggregate(
    query,
    -1,
    Lib.withExpressionName(Lib.expressionClause("sum", [column]), name),
  );
}

function createBaseQuery(): Lib.Query {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
}

function getAggregableColumn(
  query: Lib.Query,
  columnName: string,
  aggregationIndex?: number,
) {
  const column = Lib.aggregableColumns(query, -1, aggregationIndex).find(
    (column) => Lib.displayInfo(query, -1, column).displayName === columnName,
  );
  if (!column) {
    throw new Error(`No aggregable column ${columnName}`);
  }
  return column;
}

function createQuery(): Lib.Query {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
  return [
    (query: Lib.Query) => addExpression(query, "Total + 1", "+", "Total", 1),
    (query: Lib.Query) =>
      addExpression(query, "Total + 1 * 2", "*", "Total + 1", 2),
    (query: Lib.Query) =>
      addExpression(query, "Total + 1 * 2 - 1", "-", "Total + 1 * 2", 1),
    (query: Lib.Query) => addExpression(query, "Doubled", "*", "Total + 1", 2),
    (query: Lib.Query) => addExpression(query, "Tax + 1", "+", "Tax", 1),
    (query: Lib.Query) => addNamedSum(query, "Sum(Total + 1)", "Total + 1"),
    (query: Lib.Query) => addNamedSum(query, "Total sum", "Total + 1"),
  ].reduce((currentQuery, addClause) => addClause(currentQuery), query);
}

function getNames(query: Lib.Query, stageIndex = -1) {
  return [
    ...Lib.expressions(query, stageIndex),
    ...Lib.aggregations(query, stageIndex),
  ].map((clause) => Lib.displayInfo(query, stageIndex, clause).displayName);
}

async function editFirstExpression(
  query: Lib.Query,
  value: number,
  hasCustomName: boolean,
  stageIndex = -1,
) {
  const [expression] = Lib.expressions(query, stageIndex);
  const edited = addExpression(
    query,
    "Edited",
    "+",
    "Total",
    value,
    stageIndex,
  );
  const clause = Lib.expressions(edited, stageIndex).at(-1);
  if (!clause) {
    throw new Error("No edited expression");
  }
  const source = `[Total] + ${value}`;
  return editExpression(
    query,
    stageIndex,
    expression,
    { name: getDefaultFormulaName(source), clause, source },
    hasCustomName,
  );
}

describe("editExpression", () => {
  it("renames the formulas with generated names that refer to a renamed custom column", async () => {
    const result = await editFirstExpression(createQuery(), 3, false);

    expect(result.name).toBe("Total + 3");
    expect(getNames(result.query)).toEqual([
      "Total + 3",
      "Total + 3 * 2",
      "Total + 3 * 2 - 1",
      "Doubled",
      "Tax + 1",
      "Sum(Total + 3)",
      "Total sum",
    ]);
    expect(result.renamedExpressions).toEqual([
      { stageIndex: 0, name: "Total + 1", nextName: "Total + 3" },
      { stageIndex: 0, name: "Total + 1 * 2", nextName: "Total + 3 * 2" },
      {
        stageIndex: 0,
        name: "Total + 1 * 2 - 1",
        nextName: "Total + 3 * 2 - 1",
      },
    ]);
    const [, , , doubled] = Lib.expressions(result.query, -1);
    expect(await format(doubled, { query: result.query, stageIndex: -1 })).toBe(
      "[Total + 3] * 2",
    );
  });

  it("does not rename other formulas when the edited custom column keeps its name", async () => {
    const query = createQuery();

    const result = await editFirstExpression(query, 3, true);

    expect(result.name).toBe("Total + 1");
    expect(getNames(result.query)).toEqual(getNames(query));
    expect(result.renamedExpressions).toEqual([]);
  });

  it("renames the formulas of later stages that refer to a renamed custom column", async () => {
    const query = [
      (query: Lib.Query) => addExpression(query, "Total + 1", "+", "Total", 1),
      (query: Lib.Query) => Lib.appendStage(query),
      (query: Lib.Query) =>
        addExpression(query, "Total + 1 * 2", "*", "Total + 1", 2),
      (query: Lib.Query) =>
        addExpression(query, "Doubled", "*", "Total + 1", 2),
      (query: Lib.Query) => Lib.appendStage(query),
      (query: Lib.Query) =>
        addExpression(query, "Total + 1 * 2 - 1", "-", "Total + 1 * 2", 1),
    ].reduce(
      (currentQuery, addClause) => addClause(currentQuery),
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      }),
    );

    const result = await editFirstExpression(query, 3, false, 0);

    expect(getNames(result.query, 0)).toEqual(["Total + 3"]);
    expect(getNames(result.query, 1)).toEqual(["Total + 3 * 2", "Doubled"]);
    expect(getNames(result.query, 2)).toEqual(["Total + 3 * 2 - 1"]);
    expect(result.renamedExpressions).toEqual([
      { stageIndex: 0, name: "Total + 1", nextName: "Total + 3" },
      { stageIndex: 1, name: "Total + 1 * 2", nextName: "Total + 3 * 2" },
      {
        stageIndex: 2,
        name: "Total + 1 * 2 - 1",
        nextName: "Total + 3 * 2 - 1",
      },
    ]);
    const [, doubled] = Lib.expressions(result.query, 1);
    expect(await format(doubled, { query: result.query, stageIndex: 1 })).toBe(
      "[Total + 3] * 2",
    );
  });
});

describe("renameFormula", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("keeps the chosen name and renames the formulas that refer to the custom column", async () => {
    const query = createQuery();
    const [expression] = Lib.expressions(query, -1);

    const result = await renameFormula(query, -1, expression, "Base");

    expect(getNames(result.query)).toEqual([
      "Base",
      "Base * 2",
      "Base * 2 - 1",
      "Doubled",
      "Tax + 1",
      "Sum(Base)",
      "Total sum",
    ]);
    expect(result.renamedExpressions).toEqual([
      { stageIndex: 0, name: "Total + 1", nextName: "Base" },
      { stageIndex: 0, name: "Total + 1 * 2", nextName: "Base * 2" },
      { stageIndex: 0, name: "Total + 1 * 2 - 1", nextName: "Base * 2 - 1" },
    ]);
  });

  it("keeps the chosen name when renaming the other formulas fails", async () => {
    const query = createQuery();
    const [expression] = Lib.expressions(query, -1);
    jest
      .spyOn(ExpressionUtils, "getUniqueExpressionName")
      .mockImplementation(() => {
        throw new Error("rename failure");
      });
    const consoleError = jest
      .spyOn(console, "error")
      .mockImplementation(() => undefined);

    const result = await renameFormula(query, -1, expression, "Base");

    expect(getNames(result.query)).toEqual([
      "Base",
      "Total + 1 * 2",
      "Total + 1 * 2 - 1",
      "Doubled",
      "Tax + 1",
      "Sum(Total + 1)",
      "Total sum",
    ]);
    expect(result.renamedExpressions).toEqual([
      { stageIndex: 0, name: "Total + 1", nextName: "Base" },
    ]);
    expect(consoleError).toHaveBeenCalledWith(new Error("rename failure"));
  });

  it("keeps the chosen name of an aggregation and renames the formulas of later stages", async () => {
    const query = [
      (query: Lib.Query) => addNamedSum(query, "Sum(Total)", "Total"),
      (query: Lib.Query) => Lib.appendStage(query),
      (query: Lib.Query) =>
        addExpression(query, "Sum(Total) * 2", "*", "Sum(Total)", 2),
    ].reduce(
      (currentQuery, addClause) => addClause(currentQuery),
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      }),
    );
    const [aggregation] = Lib.aggregations(query, 0);

    const result = await renameFormula(query, 0, aggregation, "Revenue");

    expect(getNames(result.query, 0)).toEqual(["Revenue"]);
    expect(getNames(result.query, 1)).toEqual(["Revenue * 2"]);
    expect(result.renamedExpressions).toEqual([
      { stageIndex: 1, name: "Sum(Total) * 2", nextName: "Revenue * 2" },
    ]);
  });

  it("renames an aggregation that refers to an earlier aggregation of the same stage", async () => {
    const withSum = addNamedSum(
      addExpression(createBaseQuery(), "Total + 1", "+", "Total", 1),
      "Sum(Total + 1)",
      "Total + 1",
    );
    const query = Lib.aggregate(
      withSum,
      -1,
      Lib.withExpressionName(
        Lib.expressionClause("*", [
          getAggregableColumn(withSum, "Sum(Total + 1)"),
          2,
        ]),
        "Sum(Total + 1) * 2",
      ),
    );
    const [expression] = Lib.expressions(query, -1);

    const result = await renameFormula(query, -1, expression, "Base");

    expect(getNames(result.query)).toEqual([
      "Base",
      "Sum(Base)",
      "Sum(Base) * 2",
    ]);
  });

  it("renames an aggregation that refers to a later aggregation of the same stage", async () => {
    const baseQuery = createBaseQuery();
    const countOperator = checkNotNull(
      Lib.availableAggregationOperators(baseQuery, -1).find(
        (operator) =>
          Lib.displayInfo(baseQuery, -1, operator).shortName === "count",
      ),
    );
    const withAggregations = addNamedSum(
      Lib.aggregate(
        addExpression(baseQuery, "Total + 1", "+", "Total", 1),
        -1,
        Lib.aggregationClause(countOperator),
      ),
      "Sum(Total + 1)",
      "Total + 1",
    );
    const [count] = Lib.aggregations(withAggregations, -1);
    const query = Lib.replaceClause(
      withAggregations,
      -1,
      count,
      Lib.withExpressionName(
        Lib.expressionClause("*", [
          getAggregableColumn(withAggregations, "Sum(Total + 1)", 0),
          2,
        ]),
        "Sum(Total + 1) * 2",
      ),
    );
    const [expression] = Lib.expressions(query, -1);

    const result = await renameFormula(query, -1, expression, "Base");

    expect(getNames(result.query)).toEqual([
      "Base",
      "Sum(Base) * 2",
      "Sum(Base)",
    ]);
  });
});

describe("renameAggregationDependents", () => {
  function createSummarizedQuery() {
    return [
      (query: Lib.Query) => addNamedSum(query, "Sum(Total)", "Total"),
      (query: Lib.Query) => Lib.appendStage(query),
      (query: Lib.Query) =>
        addExpression(query, "Sum(Total) * 2", "*", "Sum(Total)", 2),
    ].reduce(
      (currentQuery, addClause) => addClause(currentQuery),
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      }),
    );
  }

  function replaceAggregation(
    query: Lib.Query,
    name: string,
    columnName: string,
  ) {
    const [aggregation] = Lib.aggregations(query, 0);
    const column = Lib.aggregableColumns(query, 0).find(
      (column) => Lib.displayInfo(query, 0, column).displayName === columnName,
    );
    if (!column) {
      throw new Error(`No column ${columnName}`);
    }
    return Lib.replaceClause(
      query,
      0,
      aggregation,
      Lib.withExpressionName(Lib.expressionClause("sum", [column]), name),
    );
  }

  it("renames the formulas of later stages when the aggregation gets a new name", async () => {
    const query = createSummarizedQuery();
    const [aggregation] = Lib.aggregations(query, 0);
    const nextQuery = replaceAggregation(query, "Sum(Tax)", "Tax");

    const result = await renameAggregationDependents(
      query,
      nextQuery,
      0,
      aggregation,
    );

    expect(getNames(result.query, 0)).toEqual(["Sum(Tax)"]);
    expect(getNames(result.query, 1)).toEqual(["Sum(Tax) * 2"]);
    expect(result.renamedExpressions).toEqual([
      { stageIndex: 1, name: "Sum(Total) * 2", nextName: "Sum(Tax) * 2" },
    ]);
  });

  it("returns the changed query when the aggregation keeps its name", async () => {
    const query = createSummarizedQuery();
    const [aggregation] = Lib.aggregations(query, 0);
    const nextQuery = replaceAggregation(query, "Sum(Total)", "Tax");

    const result = await renameAggregationDependents(
      query,
      nextQuery,
      0,
      aggregation,
    );

    expect(result).toEqual({ query: nextQuery, renamedExpressions: [] });
  });
});
