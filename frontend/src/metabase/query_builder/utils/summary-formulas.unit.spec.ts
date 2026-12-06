import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  makeSummaryFormula,
  reconcileSummaryFormulas,
  renameSummaryFormula,
} from "./summary-formulas";

function createGeneratedGroupingQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          {
            name: "Generated",
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "literal", value: 10 },
              ],
            },
          },
        ],
        aggregations: [{ type: "operator", operator: "count" }],
        breakouts: [{ type: "column", name: "Generated" }],
      },
    ],
  });
}

it("keeps a renamed formula owned under its new name", () => {
  const query = createGeneratedGroupingQuery();
  const formula = makeSummaryFormula(query, 0, "Generated");
  expect(formula).toBeDefined();
  if (!formula) {
    return;
  }
  const renamedQuery = Lib.replaceClause(
    query,
    0,
    formula.clause,
    Lib.withExpressionName(formula.clause, "Renamed"),
  );
  const renamedFormulas = renameSummaryFormula(renamedQuery, [formula], {
    stageIndex: 0,
    name: "Generated",
    nextName: "Renamed",
  });

  expect(reconcileSummaryFormulas(renamedQuery, renamedFormulas)).toEqual([
    { stageIndex: 0, name: "Renamed", clause: expect.anything() },
  ]);
});

it("preserves formula ownership across query serialization but rejects a changed expression with the same name", () => {
  const query = Lib.appendStage(createGeneratedGroupingQuery());
  const formula = makeSummaryFormula(query, -2, "Generated");
  expect(formula).toEqual({
    stageIndex: 0,
    name: "Generated",
    clause: expect.anything(),
  });
  if (!formula) {
    return;
  }
  const reloadedQuery = Lib.fromJsQuery(SAMPLE_PROVIDER, Lib.toJsQuery(query));
  expect(reconcileSummaryFormulas(reloadedQuery, [formula])).toEqual([formula]);
  const [expression] = Lib.expressions(reloadedQuery, 0);
  const changedQuery = Lib.replaceClause(
    reloadedQuery,
    0,
    expression,
    Lib.withExpressionName(Lib.expressionClause("+", [2, 3]), formula.name),
  );
  expect(Lib.breakouts(changedQuery, 0)).toHaveLength(1);
  expect(reconcileSummaryFormulas(changedQuery, [formula])).toEqual([]);
});
