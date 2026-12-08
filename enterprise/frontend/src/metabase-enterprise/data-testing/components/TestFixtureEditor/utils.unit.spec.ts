import {
  type TestFixtureDraft,
  addColumn,
  formatDraftAsCsv,
  formatDraftAsJson,
  getDraftError,
  getFixtureDraft,
  getFixtureValues,
  parseCsvDraft,
  parseJsonDraft,
  removeColumn,
  renameColumn,
  setCell,
} from "./utils";

describe("getFixtureDraft", () => {
  it("reads each row's cells in column order", () => {
    expect(
      getFixtureDraft({
        columns: [
          { name: "id", cast_type: "integer" },
          { name: "status", cast_type: "text" },
        ],
        rows: [{ status: "paid", id: 1 }],
      }),
    ).toEqual({
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "status", cast_type: "text" },
      ],
      rows: [[1, "paid"]],
    });
  });

  it("reads a missing cell as null, even when the column is named like an object property", () => {
    expect(
      getFixtureDraft({
        columns: [{ name: "constructor", cast_type: "text" }],
        rows: [{}],
      }).rows,
    ).toEqual([[null]]);
  });

  it("is undone by getFixtureValues", () => {
    const values = {
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "note", cast_type: "text" },
      ],
      rows: [
        { id: 1, note: "" },
        { id: 2, note: null },
      ],
    };

    expect(getFixtureValues(getFixtureDraft(values))).toEqual(values);
  });
});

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
        [1, 9.99, true, "paid"],
        [2, null, false, "refunded"],
      ],
    });
  });

  it("keeps the type of a column it already knows", () => {
    const result = parseCsvDraft("id\n1", [
      { name: "id", cast_type: "varchar(10)" },
    ]);

    expect(result.draft).toEqual({
      columns: [{ name: "id", cast_type: "varchar(10)" }],
      rows: [["1"]],
    });
  });

  it("keeps the spaces around a value", () => {
    expect(parseCsvDraft("note\n  padded  ", []).draft?.rows).toEqual([
      ["  padded  "],
    ]);
  });

  it("reads an empty field as null and a quoted empty field as empty text", () => {
    expect(parseCsvDraft('id,note\n1,\n2,""', []).draft?.rows).toEqual([
      [1, null],
      [2, ""],
    ]);
  });

  it("skips blank lines between rows of several columns", () => {
    expect(parseCsvDraft("id,note\n1,a\n\n2,b\n", []).draft?.rows).toEqual([
      [1, "a"],
      [2, "b"],
    ]);
  });

  it.each([
    ['id\n"1', "Line 2 is not valid CSV."],
    [
      "id,note\n1",
      "Line 2 has a different number of values than the first line.",
    ],
  ])("explains what is wrong with %j", (text, error) => {
    expect(parseCsvDraft(text, []).error).toBe(error);
  });

  it.each<[string, TestFixtureDraft]>([
    [
      "several columns",
      {
        columns: [
          { name: "id", cast_type: "integer" },
          { name: "note", cast_type: "text" },
        ],
        rows: [
          [1, "a, b"],
          [2, null],
          [3, ""],
          [4, "  spaced  "],
        ],
      },
    ],
    [
      "one column with empty cells",
      {
        columns: [{ name: "note", cast_type: "text" }],
        rows: [["a"], [null], [""], ["b"]],
      },
    ],
    [
      "booleans",
      {
        columns: [{ name: "is_paid", cast_type: "boolean" }],
        rows: [[true], [false]],
      },
    ],
  ])("reads back the CSV it writes for %s", (_, draft) => {
    expect(parseCsvDraft(formatDraftAsCsv(draft), draft.columns).draft).toEqual(
      draft,
    );
  });
});

describe("parseJsonDraft", () => {
  it("reads back the JSON it writes", () => {
    const draft = {
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "note", cast_type: "text" },
      ],
      rows: [
        [1, ""],
        [null, "a"],
      ],
    };

    expect(parseJsonDraft(formatDraftAsJson(draft)).draft).toEqual(draft);
  });

  it.each([
    ["{", "This is not valid JSON."],
    ['{"rows": []}', 'Give the columns as a "columns" list.'],
    ['{"columns": []}', 'Give the rows as a "rows" list.'],
    [
      '{"columns": [{"name": 1, "cast_type": "text"}], "rows": []}',
      'Give each column a "name" and a "cast_type" as text.',
    ],
    [
      '{"columns": [], "rows": [[1]]}',
      "Give each row as an object of column names to values.",
    ],
    [
      '{"columns": [{"name": "id", "cast_type": "integer"}], "rows": [{"id": 1, "total": 2}]}',
      "Give each row a value for every column, and no other keys.",
    ],
    [
      '{"columns": [{"name": "id", "cast_type": "integer"}], "rows": [{}]}',
      "Give each row a value for every column, and no other keys.",
    ],
    [
      '{"columns": [{"name": "id", "cast_type": "integer"}], "rows": [{"id": {"a": 1}}]}',
      "Give each value as text, a number, true, false or null.",
    ],
    [
      '{"columns": [{"name": "id", "cast_type": "bigint"}], "rows": [{"id": 12345678901234567890}]}',
      "Write integers larger than 9007199254740991 as text, in quotes.",
    ],
  ])("refuses %s", (text, error) => {
    expect(parseJsonDraft(text).error).toEqual(error);
  });
});

describe("draft changes", () => {
  const draft: TestFixtureDraft = {
    columns: [
      { name: "id", cast_type: "integer" },
      { name: "id2", cast_type: "integer" },
    ],
    rows: [[1, 2]],
  };

  it("keeps every column's values while a renamed column passes through another column's name", () => {
    const renamed = renameColumn(renameColumn(draft, 1, "id"), 1, "id3");

    expect(renamed).toEqual({
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "id3", cast_type: "integer" },
      ],
      rows: [[1, 2]],
    });
  });

  it("drops the values of a removed column", () => {
    expect(removeColumn(draft, 0)).toEqual({
      columns: [{ name: "id2", cast_type: "integer" }],
      rows: [[2]],
    });
  });

  it("adds a column with an unused name and empty cells", () => {
    const withColumn = addColumn({
      columns: [{ name: "column_2", cast_type: "text" }],
      rows: [["a"]],
    });

    expect(withColumn).toEqual({
      columns: [
        { name: "column_2", cast_type: "text" },
        { name: "column_3", cast_type: "text" },
      ],
      rows: [["a", null]],
    });
  });

  it("stores a cell by its column's type, and an empty cell as null", () => {
    const withStatus: TestFixtureDraft = {
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "status", cast_type: "text" },
      ],
      rows: [[1, "paid"]],
    };

    expect(setCell(withStatus, 0, 0, "42").rows).toEqual([[42, "paid"]]);
    expect(setCell(withStatus, 0, 1, "42").rows).toEqual([[1, "42"]]);
    expect(setCell(withStatus, 0, 1, "").rows).toEqual([[1, null]]);
  });

  it("keeps a number that is still being typed as text", () => {
    expect(setCell(draft, 0, 0, "12.").rows).toEqual([["12.", 2]]);
    expect(setCell(draft, 0, 0, "12.5").rows).toEqual([[12.5, 2]]);
  });
});

describe("getDraftError", () => {
  it.each<[TestFixtureDraft, string]>([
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
