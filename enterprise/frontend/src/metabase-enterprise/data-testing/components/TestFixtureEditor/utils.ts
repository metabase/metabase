import { parse } from "csv-parse/browser/esm/sync";
import { t } from "ttag";

import { unescapeSpreadsheetFormula } from "metabase/utils/spreadsheet-formula";
import type { DataTestColumn, DataTestRowValue } from "metabase-types/api";
import {
  isCsvRecordList,
  isDataTestColumn,
  isDataTestRow,
  isDataTestRowValue,
  isObject,
  isPlainObject,
} from "metabase-types/guards";

import type { TestFixtureImportFormat } from "../../analytics";
import { type TestFixtureDraft, getFixtureDraft } from "../../test-fixtures";

export type TestFixtureParseResult =
  | { draft: TestFixtureDraft; error?: undefined }
  | { draft?: undefined; error: string };

type CsvField = string | null;

const TEXT_CAST_TYPE = "text";
export const INTEGER_CAST_TYPE = "integer";
const BIGINT_CAST_TYPE = "bigint";
const NUMERIC_CAST_TYPE = "numeric";
const BOOLEAN_CAST_TYPE = "boolean";

export const CAST_TYPE_SUGGESTIONS: readonly string[] = [
  INTEGER_CAST_TYPE,
  BIGINT_CAST_TYPE,
  NUMERIC_CAST_TYPE,
  "decimal(10,2)",
  "double precision",
  BOOLEAN_CAST_TYPE,
  TEXT_CAST_TYPE,
  "varchar(255)",
  "date",
  "timestamp",
];

const NUMERIC_CAST_TYPE_PATTERN =
  /^(int|integer|bigint|smallint|tinyint|signed|unsigned|numeric|decimal|float|double|real|number)\b/i;
const BOOLEAN_CAST_TYPE_PATTERN = /^(bool|boolean)\b/i;
const INTEGER_TEXT = /^-?\d+$/;
const LEADING_ZERO_TEXT = /^-?0\d/;
const INT32_MAX = 2n ** 31n - 1n;
const INT64_MAX = 2n ** 63n - 1n;
const NUMBER_TEXT = /^-?(\d+\.?\d*|\.\d+)([eE][-+]?\d+)?$/;
const BOOLEAN_TEXT = /^(true|false)$/i;
const CSV_FIELD_COUNT_ERROR = "CSV_RECORD_INCONSISTENT_FIELDS_LENGTH";
const EXPONENT_FORM_MIN_NUMBER = 1e21;
const JSON_STRING_OR_NUMBER =
  /"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][-+]?\d+)?/g;

export function parseCellText(
  text: string,
  castType: string,
): DataTestRowValue {
  if (text === "") {
    return null;
  }
  const number = Number(text);
  const isNumberText =
    NUMERIC_CAST_TYPE_PATTERN.test(castType) &&
    Number.isFinite(number) &&
    String(number) === text &&
    !isUnsafeInteger(number);
  if (isNumberText) {
    return number;
  }
  if (BOOLEAN_CAST_TYPE_PATTERN.test(castType) && BOOLEAN_TEXT.test(text)) {
    return text.toLowerCase() === "true";
  }
  return text;
}

export function inferCastType(texts: string[]): string {
  const values = texts.filter((text) => text !== "");
  if (values.length === 0) {
    return TEXT_CAST_TYPE;
  }
  if (values.some((text) => LEADING_ZERO_TEXT.test(text))) {
    return TEXT_CAST_TYPE;
  }
  if (values.every((text) => INTEGER_TEXT.test(text))) {
    if (values.every((text) => isIntegerTextInRange(text, INT32_MAX))) {
      return INTEGER_CAST_TYPE;
    }
    if (values.every((text) => isIntegerTextInRange(text, INT64_MAX))) {
      return BIGINT_CAST_TYPE;
    }
    return NUMERIC_CAST_TYPE;
  }
  if (values.every((text) => NUMBER_TEXT.test(text))) {
    return NUMERIC_CAST_TYPE;
  }
  if (values.every((text) => BOOLEAN_TEXT.test(text))) {
    return BOOLEAN_CAST_TYPE;
  }
  return TEXT_CAST_TYPE;
}

function isIntegerTextInRange(text: string, max: bigint) {
  const value = BigInt(text);
  return value >= -max - 1n && value <= max;
}

export function isColumnNameTaken(name: string, otherNames: string[]) {
  const trimmedName = name.trim();
  return otherNames.some((otherName) => otherName.trim() === trimmedName);
}

export function getDraftError({ columns, rows }: TestFixtureDraft) {
  if (columns.length === 0) {
    return t`Add at least one column.`;
  }
  if (columns.some(({ name }) => name.trim() === "")) {
    return t`Every column needs a name.`;
  }
  if (columns.some(({ cast_type }) => cast_type.trim() === "")) {
    return t`Every column needs a type.`;
  }
  const names = columns.map(({ name }) => name);
  const hasTakenName = names.some((name, index) =>
    isColumnNameTaken(name, names.slice(0, index)),
  );
  if (hasTakenName) {
    return t`Column names must be unique.`;
  }
  if (rows.some((cells) => cells.some(isUnsafeInteger))) {
    const minInteger = Number.MIN_SAFE_INTEGER;
    const maxInteger = Number.MAX_SAFE_INTEGER;
    return t`Integers smaller than ${minInteger} or larger than ${maxInteger} can't be saved exactly. Write them as text.`;
  }
  return undefined;
}

export function parseFixtureFile(
  text: string,
  format: TestFixtureImportFormat,
  knownColumns: DataTestColumn[],
): TestFixtureParseResult {
  if (text.trim() === "") {
    return { error: t`The file is empty.` };
  }
  return format === "json"
    ? parseJsonDraft(text)
    : parseCsvDraft(text, knownColumns);
}

export function parseCsvDraft(
  text: string,
  knownColumns: DataTestColumn[],
): TestFixtureParseResult {
  const records = parseCsvRecords(text);
  if (!Array.isArray(records)) {
    return records;
  }
  const [header = [], ...body] = records;
  const columns = header.map((field, index) => {
    const name = (field ?? "").trim();
    return {
      name,
      cast_type:
        knownColumns.find((column) => column.name === name)?.cast_type ??
        inferCastType(body.map((record) => record[index] ?? "")),
    };
  });
  const rows = body.map((record) =>
    columns.map(({ cast_type }, index) =>
      parseCsvField(record[index] ?? null, cast_type),
    ),
  );
  return { draft: { columns, rows } };
}

function parseCsvRecords(text: string): CsvField[][] | { error: string } {
  try {
    const firstLine: unknown = parse(text, { bom: true, to: 1 });
    const columnCount = isCsvRecordList(firstLine)
      ? (firstLine[0]?.length ?? 0)
      : 0;
    const records: unknown = parse(text, {
      bom: true,
      cast: (value, context) =>
        value === "" && !context.quoting ? null : value,
      skip_empty_lines: columnCount > 1,
    });
    return isCsvRecordList(records)
      ? records.map((record) => record.map(unescapeCsvField))
      : [];
  } catch (error) {
    return { error: getCsvErrorMessage(error) };
  }
}

function unescapeCsvField(field: CsvField): CsvField {
  return field === null ? null : unescapeSpreadsheetFormula(field);
}

function getCsvErrorMessage(error: unknown) {
  if (!isObject(error) || typeof error.lines !== "number") {
    return t`This is not valid CSV.`;
  }
  const line = error.lines;
  return error.code === CSV_FIELD_COUNT_ERROR
    ? t`Line ${line} has a different number of values than the first line.`
    : t`Line ${line} is not valid CSV.`;
}

function parseCsvField(field: CsvField, castType: string): DataTestRowValue {
  if (field === null) {
    return null;
  }
  return field === "" ? "" : parseCellText(field, castType);
}

export function parseJsonDraft(text: string): TestFixtureParseResult {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    return { error: t`This is not valid JSON.` };
  }
  if (!isObject(value) || !Array.isArray(value.columns)) {
    return { error: t`Give the columns as a "columns" list.` };
  }
  if (!Array.isArray(value.rows)) {
    return { error: t`Give the rows as a "rows" list.` };
  }
  const columns = value.columns.filter(isDataTestColumn);
  if (columns.length !== value.columns.length) {
    return {
      error: t`Each column needs a "name" and a "cast_type", both strings.`,
    };
  }
  const rows = value.rows.filter(isPlainObject);
  if (rows.length !== value.rows.length) {
    return {
      error: t`Give each row as an object of column names to values.`,
    };
  }
  const rowError = getJsonRowsError(columns, rows);
  if (rowError !== undefined) {
    return { error: rowError };
  }
  if (hasUnsafeIntegerLiteral(text)) {
    const minInteger = Number.MIN_SAFE_INTEGER;
    const maxInteger = Number.MAX_SAFE_INTEGER;
    return {
      error: t`Write integers smaller than ${minInteger} or larger than ${maxInteger} as text, in quotes.`,
    };
  }
  const draft = getFixtureDraft({ columns, rows: rows.filter(isDataTestRow) });
  return {
    draft: {
      ...draft,
      columns: draft.columns.map(({ name, cast_type }) => ({
        name: name.trim(),
        cast_type,
      })),
    },
  };
}

function getJsonRowsError(
  columns: DataTestColumn[],
  rows: Record<string, unknown>[],
) {
  const names = new Set(columns.map(({ name }) => name));
  const hasExactlyTheColumns = (row: Record<string, unknown>) =>
    Object.keys(row).length === names.size &&
    [...names].every((name) => Object.hasOwn(row, name));
  if (!rows.every(hasExactlyTheColumns)) {
    return t`Give each row a value for every column, and no other keys.`;
  }
  const values = rows.flatMap((row) => Object.values(row));
  if (!values.every(isDataTestRowValue)) {
    return t`Give each value as text, a number, true, false or null.`;
  }
  const isNonFiniteNumber = (value: DataTestRowValue) =>
    typeof value === "number" && !Number.isFinite(value);
  if (values.some(isNonFiniteNumber)) {
    const minNumber = -Number.MAX_VALUE;
    const maxNumber = Number.MAX_VALUE;
    return t`Write numbers smaller than ${minNumber} or larger than ${maxNumber} as text, in quotes.`;
  }
  return undefined;
}

function hasUnsafeIntegerLiteral(text: string) {
  return Array.from(text.matchAll(JSON_STRING_OR_NUMBER), ([token]) => token)
    .filter((token) => INTEGER_TEXT.test(token))
    .some((token) => !Number.isSafeInteger(Number(token)));
}

function isUnsafeInteger(value: DataTestRowValue) {
  return (
    typeof value === "number" &&
    Number.isInteger(value) &&
    !Number.isSafeInteger(value) &&
    Math.abs(value) < EXPONENT_FORM_MIN_NUMBER
  );
}

export function setColumn(
  draft: TestFixtureDraft,
  index: number,
  column: DataTestColumn,
): TestFixtureDraft {
  return {
    ...draft,
    columns: draft.columns.map((oldColumn, columnIndex) =>
      columnIndex === index ? column : oldColumn,
    ),
  };
}

export function removeRows(
  draft: TestFixtureDraft,
  indexes: number[],
): TestFixtureDraft {
  const removedIndexes = new Set(indexes);
  return {
    ...draft,
    rows: draft.rows.filter((_, rowIndex) => !removedIndexes.has(rowIndex)),
  };
}

export function addColumn(draft: TestFixtureDraft): TestFixtureDraft {
  return {
    columns: [
      ...draft.columns,
      { name: getUnusedColumnName(draft.columns), cast_type: TEXT_CAST_TYPE },
    ],
    rows: draft.rows.map((cells) => [...cells, null]),
  };
}

export function removeColumn(
  draft: TestFixtureDraft,
  index: number,
): TestFixtureDraft {
  const isKept = (_: unknown, columnIndex: number) => columnIndex !== index;
  return {
    columns: draft.columns.filter(isKept),
    rows: draft.rows.map((cells) => cells.filter(isKept)),
  };
}

export function addRow(draft: TestFixtureDraft): TestFixtureDraft {
  return {
    ...draft,
    rows: [...draft.rows, draft.columns.map(() => null)],
  };
}

export function setCell(
  draft: TestFixtureDraft,
  rowIndex: number,
  columnIndex: number,
  text: string,
): TestFixtureDraft {
  const castType = draft.columns[columnIndex]?.cast_type ?? TEXT_CAST_TYPE;
  return {
    ...draft,
    rows: draft.rows.map((cells, index) =>
      index === rowIndex
        ? cells.map((value, cellIndex) =>
            cellIndex === columnIndex ? parseCellText(text, castType) : value,
          )
        : cells,
    ),
  };
}

function getUnusedColumnName(columns: DataTestColumn[]) {
  const names = new Set(columns.map(({ name }) => name));
  const candidates = Array.from(
    { length: columns.length + 1 },
    (_, index) => `column_${columns.length + 1 + index}`,
  );
  return (
    candidates.find((candidate) => !names.has(candidate)) ??
    `column_${2 * columns.length + 2}`
  );
}
