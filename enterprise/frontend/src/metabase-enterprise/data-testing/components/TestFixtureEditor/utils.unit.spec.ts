import {
  type TestFixtureDraft,
  formatFixtureAsCsv,
  formatFixtureAsJson,
  getFixtureValues,
} from "../../test-fixtures";

import {
  addColumn,
  getDraftError,
  parseCsvDraft,
  parseFixtureFile,
  parseJsonDraft,
  removeColumn,
  removeRows,
  setCell,
  setColumn,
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
        [1, 9.99, true, "paid"],
        [2, null, false, "refunded"],
      ],
    });
  });

  it("guesses bigint or numeric for whole numbers too large for an integer", () => {
    const result = parseCsvDraft(
      "small,big,huge\n2147483647,2147483648,9223372036854775808\n-2147483648,-9223372036854775808,1",
      [],
    );

    expect(result.draft?.columns).toEqual([
      { name: "small", cast_type: "integer" },
      { name: "big", cast_type: "bigint" },
      { name: "huge", cast_type: "numeric" },
    ]);
  });

  it("keeps whole numbers with leading zeros as text", () => {
    expect(parseCsvDraft("zip\n007\n12345", []).draft).toEqual({
      columns: [{ name: "zip", cast_type: "text" }],
      rows: [["007"], ["12345"]],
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

  it("trims the column names, so a, a gives two columns named a", () => {
    const result = parseCsvDraft("a, a\n1,2", []);

    expect(result.draft?.columns.map(({ name }) => name)).toEqual(["a", "a"]);
    expect(result.draft && getDraftError(result.draft)).toBe(
      "Column names must be unique.",
    );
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

  it("skips blank lines between rows when a header name holds a line break", () => {
    expect(parseCsvDraft('"a\nb",c\n1,2\n\n3,4', []).draft?.rows).toEqual([
      [1, 2],
      [3, 4],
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
      "one column that ends with a null, written as a blank last line",
      {
        columns: [{ name: "note", cast_type: "text" }],
        rows: [["a"], [null]],
      },
    ],
    [
      "booleans",
      {
        columns: [{ name: "is_paid", cast_type: "boolean" }],
        rows: [[true], [false]],
      },
    ],
    [
      "text that reads like a spreadsheet formula",
      {
        columns: [{ name: "=name", cast_type: "text" }],
        rows: [
          ["=1+1"],
          ["+1"],
          ["-x"],
          ["@sum"],
          ["\tindented"],
          ["\rreturn"],
          ["-5"],
          ["'quoted"],
        ],
      },
    ],
  ])("reads back the CSV it writes for %s", (_, draft) => {
    expect(
      parseCsvDraft(formatFixtureAsCsv(draft), draft.columns).draft,
    ).toEqual(draft);
  });
});

describe("parseCsvDraft with a written leading quote", () => {
  it("reads '=1+1 typed in a cell back as typed, because the export quotes it once more", () => {
    const draft: TestFixtureDraft = {
      columns: [{ name: "note", cast_type: "text" }],
      rows: [["'=1+1"]],
    };

    expect(
      parseCsvDraft(formatFixtureAsCsv(draft), draft.columns).draft?.rows,
    ).toEqual([["'=1+1"]]);
  });

  it("keeps the quote of a value that would not be escaped without it", () => {
    expect(parseCsvDraft("note\n'-5\n'plain", []).draft?.rows).toEqual([
      ["'-5"],
      ["'plain"],
    ]);
  });
});

describe("parseFixtureFile", () => {
  it.each<["csv" | "json", string]>([
    ["csv", ""],
    ["csv", "\uFEFF"],
    ["json", "  \n"],
  ])("refuses an empty %s file", (format, text) => {
    expect(parseFixtureFile(text, format, [])).toEqual({
      error: "The file is empty.",
    });
  });

  it("reads a CSV file that starts with a byte order mark", () => {
    expect(parseFixtureFile('\uFEFF"id",note\n1,a', "csv", []).draft).toEqual({
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "note", cast_type: "text" },
      ],
      rows: [[1, "a"]],
    });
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

    expect(
      parseJsonDraft(formatFixtureAsJson(getFixtureValues(draft))).draft,
    ).toEqual(draft);
  });

  it.each([
    ["{", "This is not valid JSON."],
    ['{"rows": []}', 'Give the columns as a "columns" list.'],
    ['{"columns": []}', 'Give the rows as a "rows" list.'],
    [
      '{"columns": [{"name": 1, "cast_type": "text"}], "rows": []}',
      'Each column needs a "name" and a "cast_type", both strings.',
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
      "Write integers smaller than -9007199254740991 or larger than 9007199254740991 as text, in quotes.",
    ],
    [
      '{"columns": [{"name": "id", "cast_type": "bigint"}], "rows": [{"id": -12345678901234567890}]}',
      "Write integers smaller than -9007199254740991 or larger than 9007199254740991 as text, in quotes.",
    ],
    [
      '{"columns": [{"name": "total", "cast_type": "double precision"}], "rows": [{"total": 1e400}]}',
      "Write numbers smaller than -1.7976931348623157e+308 or larger than 1.7976931348623157e+308 as text, in quotes.",
    ],
  ])("refuses %s", (text, error) => {
    expect(parseJsonDraft(text).error).toEqual(error);
  });

  it("reads back a large double that it writes", () => {
    const draft: TestFixtureDraft = {
      columns: [{ name: "total", cast_type: "double precision" }],
      rows: [[1e21], [-1.5e300]],
    };

    expect(
      parseJsonDraft(formatFixtureAsJson(getFixtureValues(draft))).draft,
    ).toEqual(draft);
  });

  it("does not take a large integer inside text for a number", () => {
    expect(
      parseJsonDraft(
        '{"columns": [{"name": "id", "cast_type": "text"}], "rows": [{"id": "12345678901234567890"}]}',
      ).draft?.rows,
    ).toEqual([["12345678901234567890"]]);
  });

  it("trims the column names", () => {
    expect(
      parseJsonDraft(
        '{"columns": [{"name": " id ", "cast_type": "integer"}], "rows": [{" id ": 1}]}',
      ).draft,
    ).toEqual({
      columns: [{ name: "id", cast_type: "integer" }],
      rows: [[1]],
    });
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
    const renamed = setColumn(
      setColumn(draft, 1, { name: "id", cast_type: "integer" }),
      1,
      { name: "id3", cast_type: "integer" },
    );

    expect(renamed).toEqual({
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "id3", cast_type: "integer" },
      ],
      rows: [[1, 2]],
    });
  });

  it("drops the selected rows", () => {
    const rows: TestFixtureDraft = {
      columns: [{ name: "id", cast_type: "integer" }],
      rows: [[1], [2], [3], [4]],
    };

    expect(removeRows(rows, [1, 3]).rows).toEqual([[1], [3]]);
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

  it.each(["NaN", "Infinity", "-Infinity"])(
    "keeps %s in a numeric column as text",
    (text) => {
      expect(setCell(draft, 0, 0, text).rows).toEqual([[text, 2]]);
    },
  );

  it.each(["9007199254740992", "-1152921504606846976"])(
    "keeps %s, an integer too large to keep exactly, in a numeric column as text",
    (text) => {
      const withText = setCell(draft, 0, 0, text);

      expect(withText.rows).toEqual([[text, 2]]);
      expect(getDraftError(withText)).toBeUndefined();
    },
  );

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
    [
      {
        columns: [
          { name: "a", cast_type: "text" },
          { name: " a", cast_type: "text" },
        ],
        rows: [],
      },
      "Column names must be unique.",
    ],
    [
      { columns: [{ name: "   ", cast_type: "text" }], rows: [] },
      "Every column needs a name.",
    ],
    [
      {
        columns: [{ name: "id", cast_type: "bigint" }],
        rows: [[1], [2 ** 53]],
      },
      "Integers smaller than -9007199254740991 or larger than 9007199254740991 can't be saved exactly. Write them as text.",
    ],
    [
      {
        columns: [{ name: "id", cast_type: "bigint" }],
        rows: [[-(2 ** 60)]],
      },
      "Integers smaller than -9007199254740991 or larger than 9007199254740991 can't be saved exactly. Write them as text.",
    ],
  ])("refuses %j", (draft, error) => {
    expect(getDraftError(draft)).toBe(error);
  });

  it("accepts numbers that are written with an exponent", () => {
    expect(
      getDraftError({
        columns: [{ name: "total", cast_type: "double precision" }],
        rows: [[1e21], [-1e21], [1.5e300]],
      }),
    ).toBeUndefined();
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
