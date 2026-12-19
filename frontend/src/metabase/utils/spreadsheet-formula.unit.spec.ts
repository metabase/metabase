import {
  escapeSpreadsheetFormula,
  unescapeSpreadsheetFormula,
} from "metabase/utils/spreadsheet-formula";

describe("escapeSpreadsheetFormula", () => {
  it("quotes a formula and leaves a number alone", () => {
    expect(escapeSpreadsheetFormula("=1+1")).toBe("'=1+1");
    expect(escapeSpreadsheetFormula("-5")).toBe("-5");
  });

  it("quotes a formula behind a byte order mark", () => {
    const bom = String.fromCharCode(0xfeff);

    expect(escapeSpreadsheetFormula(`${bom}=1+1`)).toBe(`'${bom}=1+1`);
  });

  it("quotes text that starts with a quote and then a formula, and leaves other quoted text alone", () => {
    expect(escapeSpreadsheetFormula("'=SUM(A1)")).toBe("''=SUM(A1)");
    expect(escapeSpreadsheetFormula("'-5")).toBe("'-5");
    expect(escapeSpreadsheetFormula("'abc")).toBe("'abc");
  });
});

describe("unescapeSpreadsheetFormula", () => {
  it.each(["=1+1", "+1", "@SUM(A1)", "'=SUM(A1)", "-5", "'abc", "abc", ""])(
    "reads back %j after it was escaped",
    (text) => {
      expect(unescapeSpreadsheetFormula(escapeSpreadsheetFormula(text))).toBe(
        text,
      );
    },
  );

  it("removes the quote added in front of a formula", () => {
    expect(unescapeSpreadsheetFormula("'=1+1")).toBe("=1+1");
  });

  it.each(["'abc", "'-5", "'", "abc", "-5", "=1+1"])(
    "leaves %j alone",
    (text) => {
      expect(unescapeSpreadsheetFormula(text)).toBe(text);
    },
  );
});
