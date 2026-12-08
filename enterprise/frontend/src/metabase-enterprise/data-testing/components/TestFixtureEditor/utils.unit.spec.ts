import {
  formatDraftAsCsv,
  formatDraftAsJson,
  getDraftError,
  parseCsvDraft,
  parseJsonDraft,
  removeColumn,
  renameColumn,
  setCell,
} from "./utils";

describe("parseCsvDraft", () => {
  it("reads the columns from the first line and guesses their types", () => {
    const result = parseCsvDraft(
      "id,total,is_paid,status\n1,9.99,true,paid\n2,,false,refunded",
      [],
    );

    expect(result.draft).toEqual({
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "total", cast_type: "numeric" },
        { name: "is_paid", cast_type: "boolean" },
        { name: "status", cast_type: "text" },
      ],
      rows: [
        { id: 1, total: 9.99, is_paid: true, status: "paid" },
        { id: 2, total: null, is_paid: false, status: "refunded" },
      ],
    });
  });

  it("keeps the type of a column it already has", () => {
    const result = parseCsvDraft("id\n1", [
      { name: "id", cast_type: "varchar(10)" },
    ]);

    expect(result.draft).toEqual({
      columns: [{ name: "id", cast_type: "varchar(10)" }],
      rows: [{ id: "1" }],
    });
  });

  it("reports text that is not valid CSV", () => {
    expect(parseCsvDraft('id\n"1', []).error).toEqual(expect.any(String));
  });

  it("reads back the CSV it writes", () => {
    const draft = {
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "note", cast_type: "text" },
      ],
      rows: [
        { id: 1, note: "a, b" },
        { id: 2, note: null },
      ],
    };

    expect(parseCsvDraft(formatDraftAsCsv(draft), draft.columns).draft).toEqual(
      draft,
    );
  });
});

describe("parseJsonDraft", () => {
  it("reads back the JSON it writes", () => {
    const draft = {
      columns: [{ name: "id", cast_type: "integer" }],
      rows: [{ id: 1 }, { id: null }],
    };

    expect(parseJsonDraft(formatDraftAsJson(draft)).draft).toEqual(draft);
  });

  it.each([
    ["{", expect.any(String)],
    ['{"rows": []}', 'Give the columns as a "columns" list.'],
    ['{"columns": []}', 'Give the rows as a "rows" list.'],
    [
      '{"columns": [{"name": "id"}], "rows": []}',
      'Give each column a "name" and a "cast_type".',
    ],
    [
      '{"columns": [], "rows": [[1]]}',
      "Give each row as an object of column names to values.",
    ],
  ])("refuses %s", (text, error) => {
    expect(parseJsonDraft(text).error).toEqual(error);
  });
});

describe("draft changes", () => {
  const draft = {
    columns: [
      { name: "id", cast_type: "integer" },
      { name: "status", cast_type: "text" },
    ],
    rows: [{ id: 1, status: "paid" }],
  };

  it("moves the values of a renamed column", () => {
    expect(renameColumn(draft, 1, "state")).toEqual({
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "state", cast_type: "text" },
      ],
      rows: [{ id: 1, state: "paid" }],
    });
  });

  it("drops the values of a removed column", () => {
    expect(removeColumn(draft, 1)).toEqual({
      columns: [{ name: "id", cast_type: "integer" }],
      rows: [{ id: 1 }],
    });
  });

  it("stores a cell by its column's type, and an empty cell as null", () => {
    const [idColumn, statusColumn] = draft.columns;

    expect(setCell(draft, 0, idColumn, "42").rows).toEqual([
      { id: 42, status: "paid" },
    ]);
    expect(setCell(draft, 0, statusColumn, "42").rows).toEqual([
      { id: 1, status: "42" },
    ]);
    expect(setCell(draft, 0, statusColumn, "").rows).toEqual([
      { id: 1, status: null },
    ]);
  });

  it("keeps a number that is still being typed as text", () => {
    const [idColumn] = draft.columns;

    expect(setCell(draft, 0, idColumn, "12.").rows).toEqual([
      { id: "12.", status: "paid" },
    ]);
    expect(setCell(draft, 0, idColumn, "12.5").rows).toEqual([
      { id: 12.5, status: "paid" },
    ]);
  });
});

describe("getDraftError", () => {
  it.each([
    [{ columns: [], rows: [] }, "Add at least one column."],
    [
      { columns: [{ name: "", cast_type: "text" }], rows: [] },
      "Every column needs a name.",
    ],
    [
      { columns: [{ name: "id", cast_type: "" }], rows: [] },
      "Every column needs a type.",
    ],
    [
      {
        columns: [
          { name: "id", cast_type: "text" },
          { name: "id", cast_type: "integer" },
        ],
        rows: [],
      },
      "Column names must be unique.",
    ],
  ])("refuses %j", (draft, error) => {
    expect(getDraftError(draft)).toBe(error);
  });

  it("accepts named, typed, unique columns", () => {
    expect(
      getDraftError({
        columns: [{ name: "id", cast_type: "integer" }],
        rows: [],
      }),
    ).toBeUndefined();
  });
});
