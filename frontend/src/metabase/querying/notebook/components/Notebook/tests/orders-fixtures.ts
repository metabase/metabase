import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { TestFilterSpec } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

export const DISCOUNT_IS_POSITIVE: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "DISCOUNT" },
    { type: "literal", value: 0 },
  ],
};

export const TOTAL_ABOVE_100: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "TOTAL" },
    { type: "literal", value: 100 },
  ],
};

/** Orders with the custom columns "Tax plus one" and "Double subtotal". */
export function createOrdersQueryWithExpressions() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          {
            name: "Tax plus one",
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "TAX" },
                { type: "literal", value: 1 },
              ],
            },
          },
          {
            name: "Double subtotal",
            value: {
              type: "operator",
              operator: "*",
              args: [
                { type: "column", name: "SUBTOTAL" },
                { type: "literal", value: 2 },
              ],
            },
          },
        ],
      },
    ],
  });
}

/**
 * The count of orders above 100 by month, then the custom columns "Double count" and
 * "Double count plus one" in the next stage.
 */
export function createSummarizedOrdersQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [TOTAL_ABOVE_100],
        aggregations: [{ type: "operator", operator: "count", args: [] }],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
      {
        expressions: [
          {
            name: "Double count",
            value: {
              type: "operator",
              operator: "*",
              args: [
                { type: "column", name: "count" },
                { type: "literal", value: 2 },
              ],
            },
          },
          {
            name: "Double count plus one",
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "Double count" },
                { type: "literal", value: 1 },
              ],
            },
          },
        ],
      },
    ],
  });
}
