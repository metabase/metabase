import {
  createMockDataTestEmptyExpectation,
  createMockDataTestEqualsExpectation,
  createMockDataTestFixtureData,
  createMockDataTestRowsData,
  createMockDataTestSqlData,
} from "metabase-types/api/mocks";

import { getDataTestTypeDefinition } from "../../test-types";

import {
  type DataTestDraft,
  type DataTestDraftSource,
  addRowsColumn,
  addRowsRow,
  getDataTestDraft,
  getDataTestDraftError,
  getDataTestValues,
  getNewInputDraft,
  parseCellText,
  removeRowsColumn,
  setRowsCell,
  setRowsColumn,
} from "./drafts";

const TRANSFORM_OPTIONS = getDataTestTypeDefinition("transform").editor;
const ACTION_OPTIONS = getDataTestTypeDefinition("action").editor;

const SOURCE: DataTestDraftSource = {
  name: "Paid orders only",
  description: "Refunds are dropped",
  now: "2026-01-15T10:30:00Z",
  inputs: [
    {
      table: { schema: "public", name: "orders" },
      ...createMockDataTestRowsData({
        columns: [
          { name: "id", cast_type: "integer" },
          { name: "status", cast_type: "text" },
        ],
        rows: [
          { id: 1, status: "paid" },
          { id: 2, status: null },
        ],
      }),
    },
    {
      table: { name: "customers" },
      ...createMockDataTestSqlData({ sql: "SELECT 1 AS id" }),
    },
    {
      table: { name: "products" },
      ...createMockDataTestFixtureData({ fixture_id: "fixture-abc" }),
    },
  ],
  expectations: [
    createMockDataTestEqualsExpectation({
      name: "Output",
      columns: [{ name: "id", cast_type: "integer" }],
      rows: [{ id: 1 }],
    }),
    {
      type: "equals",
      name: "Same as a query",
      format: "sql",
      sql: "SELECT 1 AS id",
    },
    createMockDataTestEmptyExpectation({
      name: "No missing ids",
      sql: "SELECT * FROM orders_summary WHERE id IS NULL",
    }),
  ],
};

function getValidDraft(): DataTestDraft {
  return getDataTestDraft(SOURCE, TRANSFORM_OPTIONS);
}

describe("data test drafts", () => {
  it("gives the values a test was made from back unchanged", () => {
    const values = getDataTestValues(getValidDraft(), TRANSFORM_OPTIONS);

    expect(values).toEqual({
      name: SOURCE.name,
      description: SOURCE.description,
      now: SOURCE.now,
      inputs: SOURCE.inputs,
      expectations: SOURCE.expectations,
    });
  });

  it("starts a new test with one input and one check of the first kind", () => {
    const draft = getDataTestDraft(undefined, TRANSFORM_OPTIONS);

    expect(draft.inputs).toHaveLength(1);
    expect(draft.checks).toEqual([
      expect.objectContaining({ name: "Check 1", kind: "rows" }),
    ]);
    expect(getDataTestDraft(undefined, ACTION_OPTIONS).checks).toEqual([
      expect.objectContaining({ kind: "empty" }),
    ]);
  });

  it("sends parameters and no current time for an action test", () => {
    const draft: DataTestDraft = {
      ...getDataTestDraft(undefined, ACTION_OPTIONS),
      parameters: { id: 1 },
    };

    const values = getDataTestValues(draft, ACTION_OPTIONS);

    expect(values.parameters).toEqual({ id: 1 });
    expect(values).not.toHaveProperty("now");
  });

  it("trims the name and sends an empty description as null", () => {
    const draft = { ...getValidDraft(), name: "  Paid  ", description: "  " };

    const values = getDataTestValues(draft, TRANSFORM_OPTIONS);

    expect(values.name).toBe("Paid");
    expect(values.description).toBeNull();
  });

  it.each<[string, (draft: DataTestDraft) => DataTestDraft, string]>([
    ["no name", (draft) => ({ ...draft, name: " " }), "Give the test a name."],
    [
      "an input without a table name",
      (draft) => ({ ...draft, inputs: [getNewInputDraft()] }),
      "Every input needs a table name.",
    ],
    [
      "an SQL input without a query",
      (draft) => ({
        ...draft,
        inputs: [{ ...draft.inputs[1], sql: " " }],
      }),
      "customers needs a query.",
    ],
    [
      "a fixture input without a fixture",
      (draft) => ({
        ...draft,
        inputs: [{ ...draft.inputs[2], fixtureId: null }],
      }),
      "Pick a test fixture for products.",
    ],
    [
      "two inputs for one table",
      (draft) => ({
        ...draft,
        inputs: [
          draft.inputs[1],
          { ...draft.inputs[2], tableName: "customers" },
        ],
      }),
      "Each table can have only one input.",
    ],
    [
      "a column without a name",
      (draft) => ({
        ...draft,
        inputs: [
          { ...draft.inputs[0], rows: addRowsColumn(draft.inputs[0].rows) },
        ],
      }),
      "Every column of public.orders needs a name.",
    ],
    [
      "an input without columns",
      (draft) => ({
        ...draft,
        inputs: [{ ...draft.inputs[0], rows: { columns: [], rows: [] } }],
      }),
      "public.orders needs at least one column.",
    ],
    [
      "a column without a type",
      (draft) => ({
        ...draft,
        inputs: [
          {
            ...draft.inputs[0],
            rows: setRowsColumn(draft.inputs[0].rows, 1, {
              name: "status",
              cast_type: " ",
            }),
          },
        ],
      }),
      "Every column of public.orders needs a type.",
    ],
    [
      "two columns with one name",
      (draft) => ({
        ...draft,
        inputs: [
          {
            ...draft.inputs[0],
            rows: setRowsColumn(draft.inputs[0].rows, 1, {
              name: " id ",
              cast_type: "text",
            }),
          },
        ],
      }),
      "The column names of public.orders must be unique.",
    ],
    [
      "a check without a name",
      (draft) => ({
        ...draft,
        checks: [{ ...draft.checks[0], name: " " }],
      }),
      "Every check needs a name.",
    ],
    [
      "an 'equals a query' check without a query",
      (draft) => ({
        ...draft,
        checks: [{ ...draft.checks[1], sql: " " }],
      }),
      "Same as a query needs a query.",
    ],
    [
      "a 'no rows' check without a query",
      (draft) => ({
        ...draft,
        checks: [{ ...draft.checks[2], sql: "" }],
      }),
      "No missing ids needs a query.",
    ],
    [
      "no checks",
      (draft) => ({ ...draft, checks: [] }),
      "Add at least one check.",
    ],
    [
      "two checks with one name",
      (draft) => ({
        ...draft,
        checks: [draft.checks[0], { ...draft.checks[2], name: "Output" }],
      }),
      "Check names must be unique.",
    ],
  ])("refuses a draft with %s", (_case, change, error) => {
    expect(getDataTestDraftError(getValidDraft())).toBeUndefined();
    expect(getDataTestDraftError(change(getValidDraft()))).toBe(error);
  });

  it("reads cell text by the column type, and empty text as null", () => {
    expect(parseCellText("42", "integer")).toBe(42);
    expect(parseCellText("4.50", "decimal(10,2)")).toBe("4.50");
    expect(parseCellText("TRUE", "boolean")).toBe(true);
    expect(parseCellText("42", "text")).toBe("42");
    expect(parseCellText("", "integer")).toBeNull();
  });

  it.each(["NaN", "Infinity", "-Infinity"])(
    "keeps %s in a numeric column as a value that JSON can send",
    (text) => {
      expect(parseCellText("12", "double precision")).toBe(12);

      const value = parseCellText(text, "double precision");

      expect(JSON.parse(JSON.stringify({ value }))).toEqual({ value });
    },
  );

  it("refuses a fixed current time that the server can't store", () => {
    expect(
      getDataTestDraftError({
        ...getValidDraft(),
        now: "2026-01-01T00:00:00Z",
      }),
    ).toBeUndefined();
    expect(
      getDataTestDraftError({
        ...getValidDraft(),
        now: "2040-01-01T00:00:00Z",
      }),
    ).toEqual(expect.any(String));
  });

  it("keeps rows and columns aligned while they change", () => {
    const rows = addRowsRow({
      columns: [{ name: "id", cast_type: "integer" }],
      rows: [],
    });

    const withColumn = addRowsColumn(setRowsCell(rows, 0, 0, "7"));
    expect(withColumn.rows).toEqual([[7, null]]);

    expect(removeRowsColumn(withColumn, 0)).toEqual({
      columns: [{ name: "", cast_type: "text" }],
      rows: [[null]],
    });
  });
});
