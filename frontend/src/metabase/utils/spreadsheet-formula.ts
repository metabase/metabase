// Spreadsheets evaluate pasted cells that start like formulas; the leading
// quote is their own text-literal marker. Formatted numbers ("-5", "-$1,234.5",
// "-1.5e-11") paste as numbers, never as formulas, so they keep pasting
// unquoted. The trigger set follows OWASP's CSV-injection list, including the
// full-width forms some locales produce.
const FORMULA_TRIGGER_PATTERN = /^[=+\-@\t\r\n\0＝＋－＠]/;
const NUMERIC_LITERAL_PATTERN =
  /^[+-]?[\p{Sc}\d.,\s]*\d(?:\s*[eE][+-]?\d+)?\s*%?$/u;

export function escapeSpreadsheetFormula(text: string): string {
  const isFormulaLike =
    FORMULA_TRIGGER_PATTERN.test(text) && !NUMERIC_LITERAL_PATTERN.test(text);
  return isFormulaLike ? `'${text}` : text;
}

export function unescapeSpreadsheetFormula(text: string): string {
  const unquotedText = text.slice(1);
  const isEscapedFormula =
    text.startsWith("'") &&
    escapeSpreadsheetFormula(unquotedText) !== unquotedText;
  return isEscapedFormula ? unquotedText : text;
}
