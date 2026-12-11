import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { editSummaryFormula, findSummaryFormula } from "./utils";

function createQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations: [
          {
            name: "Sum(Total)",
            value: {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
          },
        ],
      },
      {
        expressions: [
          {
            name: "Sum(Total) * 2",
            value: {
              type: "operator",
              operator: "*",
              args: [
                { type: "column", name: "Sum(Total)" },
                { type: "literal", value: 2 },
              ],
            },
          },
        ],
      },
    ],
  });
}

function getExpressionNames(query: Lib.Query, stageIndex: number) {
  return Lib.expressions(query, stageIndex).map(
    (expression) => Lib.displayInfo(query, stageIndex, expression).displayName,
  );
}

describe("editSummaryFormula", () => {
  it("renames the custom columns of later stages whose names are made from an edited value", async () => {
    const query = createQuery();
    const [aggregation] = Lib.aggregations(query, 0);
    const formula = findSummaryFormula(query, 0, "values", aggregation);
    const tax = Lib.aggregableColumns(query, 0).find(
      (column) => Lib.displayInfo(query, 0, column).displayName === "Tax",
    );
    if (!formula || !tax) {
      throw new Error("No formula or column");
    }

    const result = await editSummaryFormula(
      query,
      0,
      formula,
      {
        name: "Sum(Tax)",
        clause: Lib.expressionClause("sum", [tax]),
        source: "Sum([Tax])",
      },
      false,
    );

    expect(getExpressionNames(result.query, 1)).toEqual(["Sum(Tax) * 2"]);
    expect(result.options).toEqual({
      editedFormula: true,
      isInPlaceColumnChange: true,
      renamedFormulas: [
        { stageIndex: 1, name: "Sum(Total) * 2", nextName: "Sum(Tax) * 2" },
      ],
    });
  });
});
