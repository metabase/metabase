// Spreadsheets evaluate cells that start like formulas, whether pasted or read
// from a file; a leading quote is their own text-literal marker. Formatted
// numbers ("-5", "-$1,234.5", "-1.5e-11") read as numbers, never as formulas,
// so they stay unquoted. The trigger set follows OWASP's CSV-injection list,
// including the full-width forms some locales produce.
const FORMULA_TRIGGER_PATTERN = /^[=+\-@\t\r\n\0＝＋－＠]/;
const NUMERIC_LITERAL_PATTERN =
  /^[+-]?[\p{Sc}\d.,\s]*\d(?:\s*[eE][+-]?\d+)?\s*%?$/u;
const LEADING_QUOTES_AND_FORMAT_CHARACTERS_PATTERN = /^[\p{Cf}']+/u;

export function escapeSpreadsheetFormula(text: string): string {
  const formulaCandidate = text.replace(
    LEADING_QUOTES_AND_FORMAT_CHARACTERS_PATTERN,
    "",
  );
  const isFormulaLike =
    FORMULA_TRIGGER_PATTERN.test(formulaCandidate) &&
    !NUMERIC_LITERAL_PATTERN.test(formulaCandidate);
  return isFormulaLike ? `'${text}` : text;
}

export function unescapeSpreadsheetFormula(text: string): string {
  const unquotedText = text.slice(1);
  const isEscapedFormula =
    text.startsWith("'") &&
    escapeSpreadsheetFormula(unquotedText) !== unquotedText;
  return isEscapedFormula ? unquotedText : text;
}
