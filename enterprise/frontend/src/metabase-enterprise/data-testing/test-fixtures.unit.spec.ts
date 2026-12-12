import {
  formatFixtureAsCsv,
  formatFixtureAsJson,
  getFixtureDraft,
  getFixtureValues,
} from "./test-fixtures";

const VALUES = {
  columns: [
    { name: "id", cast_type: "integer" },
    { name: "note", cast_type: "text" },
  ],
  rows: [
    { id: 1, note: "a, b" },
    { id: 2, note: "" },
    { id: 3, note: null },
  ],
};

describe("test fixture files", () => {
  it("writes a CSV that tells empty text apart from null", () => {
    expect(formatFixtureAsCsv(getFixtureDraft(VALUES))).toBe(
      'id,note\n1,"a, b"\n2,""\n3,\n',
    );
  });

  it("escapes text that a spreadsheet would run as a formula", () => {
    const draft = getFixtureDraft({
      columns: [
        { name: "@x", cast_type: "text" },
        { name: "amount", cast_type: "integer" },
      ],
      rows: [{ "@x": "=1+1", amount: -5 }],
    });

    expect(formatFixtureAsCsv(draft)).toBe("'@x,amount\n'=1+1,-5\n");
  });

  it("writes JSON with the columns and the rows", () => {
    expect(JSON.parse(formatFixtureAsJson(VALUES))).toEqual(VALUES);
  });

  it("reads a missing or inherited key as null", () => {
    const draft = getFixtureDraft({
      columns: [
        { name: "id", cast_type: "integer" },
        { name: "toString", cast_type: "text" },
      ],
      rows: [{ id: 1 }],
    });

    expect(draft.rows).toEqual([[1, null]]);
  });

  it("turns a draft back into rows keyed by column name", () => {
    expect(getFixtureValues(getFixtureDraft(VALUES))).toEqual(VALUES);
  });
});
