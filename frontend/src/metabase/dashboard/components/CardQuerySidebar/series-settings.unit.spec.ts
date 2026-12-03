/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. */
import { getSummaryBase } from "metabase/query_builder/components/view/SummarySidebar/utils";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  canUseOperator,
  getColumnName,
  getColumnValue,
  getCountValue,
  getOperatorChoices,
  getOperatorColumns,
  getOperatorShortName,
} from "./card-draft";

describe("series settings", () => {
  const base = getSummaryBase(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    }),
  );
  const getColumnNames = (operatorShortName: string | null) =>
    getOperatorColumns(base, operatorShortName).map((column) =>
      getColumnName(base, column),
    );

  it("lists the count and the summarizations that need a column", () => {
    const choices = getOperatorChoices(base);
    expect(choices.find((choice) => choice.shortName === "count")).toEqual(
      expect.objectContaining({ requiresColumn: false }),
    );
    expect(choices.find((choice) => choice.shortName === "sum")).toEqual(
      expect.objectContaining({ requiresColumn: true }),
    );
    expect(choices.every((choice) => choice.label.length > 0)).toBe(true);
  });

  it("starts a table as a count, which needs a column before it can be a sum", () => {
    const count = getCountValue();
    expect(getOperatorShortName(count)).toBe("count");
    expect(canUseOperator(base, count, "sum")).toBe(false);
  });

  it("offers only the columns the summarization can use", () => {
    expect(getColumnNames("sum")).toContain("Total");
    expect(getColumnNames("sum")).not.toContain("Created At");
    expect(getColumnNames("distinct")).toContain("Created At");
  });

  it("summarizes the picked column with the picked summarization", () => {
    const total = getOperatorColumns(base, "avg").find(
      (column) => getColumnName(base, column) === "Total",
    );
    if (total == null) {
      throw new Error("No Total column");
    }
    const average = getColumnValue(base, total, "avg");
    expect(getOperatorShortName(average)).toBe("avg");
    expect(canUseOperator(base, average, "sum")).toBe(true);
    expect(getOperatorShortName(getColumnValue(base, total, null))).toBe("sum");
  });
});
