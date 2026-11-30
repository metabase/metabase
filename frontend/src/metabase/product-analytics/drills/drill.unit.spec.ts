import type * as Lib from "metabase-lib";
import type { FieldReference } from "metabase-types/api";
import { createMockColumn } from "metabase-types/api/mocks";

import { getClickedDrill, isAnalysisDrill } from "./drill";

const PERIODS_REF: FieldReference = [
  "field",
  "periods",
  { "base-type": "type/Integer" },
];
const COHORT_REF: FieldReference = [
  "field",
  "cohort",
  { "base-type": "type/Date" },
];
const BROWSER_REF: FieldReference = [
  "field",
  "browser",
  { "base-type": "type/Text" },
];
const CONVERTED_REF: FieldReference = [
  "field",
  "converted",
  { "base-type": "type/Boolean" },
];

const DRILL: Lib.AnalysisDrill = {
  type: "actors",
  dimensions: [{ column_ref: PERIODS_REF, value: 6 }],
};

describe("isAnalysisDrill", () => {
  it.each([
    DRILL,
    {
      type: "actors",
      dimensions: [
        { column_ref: COHORT_REF, value: "2026-10-05" },
        { column_ref: BROWSER_REF, value: null },
        { column_ref: CONVERTED_REF, value: true },
      ],
    },
  ])("accepts a drill the planner can read", (value) => {
    expect(isAnalysisDrill(value)).toBe(true);
  });

  it.each([
    null,
    "actors",
    { ...DRILL, type: "unknown" },
    { ...DRILL, dimensions: [] },
    { ...DRILL, dimensions: [{ column_ref: null, value: 6 }] },
    { ...DRILL, dimensions: [{ column_ref: PERIODS_REF }] },
  ])("rejects %j", (value) => {
    expect(isAnalysisDrill(value)).toBe(false);
  });
});

describe("getClickedDrill", () => {
  it("drills to the clicked cell's values, by column ref", () => {
    expect(
      getClickedDrill({
        column: createMockColumn({ name: "people" }),
        value: 120,
        dimensions: [
          {
            column: createMockColumn({
              name: "periods",
              field_ref: PERIODS_REF,
            }),
            value: 6,
          },
        ],
      }),
    ).toEqual(DRILL);
  });

  it("doesn't drill from a click without a cell's values", () => {
    expect(
      getClickedDrill({
        column: createMockColumn({ name: "people" }),
        value: 120,
      }),
    ).toBeNull();
    expect(getClickedDrill({ dimensions: [] })).toBeNull();
  });

  it("doesn't drill from a click whose column has no field_ref", () => {
    expect(
      getClickedDrill({
        dimensions: [
          { column: createMockColumn({ name: "periods" }), value: 6 },
        ],
      }),
    ).toBeNull();
  });
});
