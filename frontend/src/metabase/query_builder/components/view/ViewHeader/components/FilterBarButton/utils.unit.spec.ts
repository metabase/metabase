import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { TestExpressionSpec } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getFilterConditionCount } from "./utils";

const greaterThan = (column: string, value: number): TestExpressionSpec => ({
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: column },
    { type: "literal", value },
  ],
});

describe("getFilterConditionCount", () => {
  it("counts each operand of an OR and the other filters", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: "or",
              args: [
                greaterThan("TOTAL", 10),
                greaterThan("TAX", 1),
                greaterThan("DISCOUNT", 2),
              ],
            },
            greaterThan("QUANTITY", 4),
          ],
        },
      ],
    });

    expect(getFilterConditionCount(query)).toBe(4);
  });
});
