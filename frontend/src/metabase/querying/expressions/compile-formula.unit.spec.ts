import type * as Lib from "metabase-lib";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { compileFormula } from "./compile-formula";
import { query, stageIndex } from "./test/shared";

type SetupOpts = {
  source: string;
  expressionMode: Lib.ExpressionMode;
};

function setup({ source, expressionMode }: SetupOpts) {
  return compileFormula({
    source,
    expressionMode,
    query,
    stageIndex,
    database: createSampleDatabase(),
  });
}

describe("compileFormula", () => {
  it.each<SetupOpts>([
    { expressionMode: "aggregation", source: "Average([Total])" },
    { expressionMode: "expression", source: "[Total] * 2" },
    { expressionMode: "filter", source: "[Total] > 100" },
  ])("compiles $source in $expressionMode mode", (opts) => {
    const result = setup(opts);

    expect(result.error).toBeNull();
    expect(result.expressionClause).not.toBeNull();
  });

  it("reports a formula that references an unknown column", () => {
    const result = setup({
      source: "Average([Unknown])",
      expressionMode: "aggregation",
    });

    expect(result.error?.message).toBe(
      "Unknown column, Aggregation, Measure or Metric: Unknown",
    );
    expect(result.expressionClause).toBeNull();
  });

  it.each<Lib.ExpressionMode>(["expression", "filter"])(
    "rejects an aggregation in %s mode",
    (expressionMode) => {
      const result = setup({ source: "Sum([Total]) > 1", expressionMode });

      expect(result.error).not.toBeNull();
      expect(result.expressionClause).toBeNull();
    },
  );
});
