import { parse } from "csv-parse/browser/esm/sync";
import { t } from "ttag";

import type {
  DataTestColumn,
  DataTestRow,
  DataTestRowValue,
} from "metabase-types/api";
import {
  isDataTestColumn,
  isDataTestRowValue,
  isObject,
} from "metabase-types/guards";

import { type TestFixtureDraft, getFixtureDraft } from "../../test-fixtures";

export type TestFixtureParseResult =
  | { draft: TestFixtureDraft; error?: undefined }
  | { draft?: undefined; error: string };

type CsvField = string | null;

const TEXT_CAST_TYPE = "text";
const INTEGER_CAST_TYPE = "integer";
const NUMERIC_CAST_TYPE = "numeric";
const BOOLEAN_CAST_TYPE = "boolean";

export const CAST_TYPE_SUGGESTIONS: readonly string[] = [
  INTEGER_CAST_TYPE,
  "bigint",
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
const NUMBER_TEXT = /^-?(\d+\.?\d*|\.\d+)([eE][-+]?\d+)?$/;
const BOOLEAN_TEXT = /^(true|false)$/i;
const CSV_FIELD_COUNT_ERROR = "CSV_RECORD_INCONSISTENT_FIELDS_LENGTH";

export function parseCellText(
  text: string,
  castType: string,
): DataTestRowValue {
  if (text === "") {
    return null;
  }
  if (
    NUMERIC_CAST_TYPE_PATTERN.test(castType) &&
    String(Number(text)) === text
  ) {
    return Number(text);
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
  if (values.every((text) => INTEGER_TEXT.test(text))) {
    return INTEGER_CAST_TYPE;
  }
  if (values.every((text) => NUMBER_TEXT.test(text))) {
    return NUMERIC_CAST_TYPE;
  }
  if (values.every((text) => BOOLEAN_TEXT.test(text))) {
    return BOOLEAN_CAST_TYPE;
  }
  return TEXT_CAST_TYPE;
}

export function getDraftError({ columns }: TestFixtureDraft) {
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
  if (new Set(names).size !== names.length) {
    return t`Column names must be unique.`;
  }
  return undefined;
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
    const name = field ?? "";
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
    const firstLine: unknown = parse(text, { to_line: 1 });
    const columnCount = isCsvRecordList(firstLine)
      ? (firstLine[0]?.length ?? 0)
      : 0;
    const records: unknown = parse(text, {
      cast: (value, context) =>
        value === "" && !context.quoting ? null : value,
      skip_empty_lines: columnCount > 1,
    });
    return isCsvRecordList(records) ? records : [];
  } catch (error) {
    return { error: getCsvErrorMessage(error) };
  }
}

function isCsvRecordList(value: unknown): value is CsvField[][] {
  return (
    Array.isArray(value) &&
    value.every(
      (record) =>
        Array.isArray(record) &&
        record.every((field) => field === null || typeof field === "string"),
    )
  );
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
    return { error: t`Give each column a "name" and a "cast_type" as text.` };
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
  return { draft: getFixtureDraft({ columns, rows: rows.filter(isRow) }) };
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
  if (values.some(isUnsafeInteger)) {
    const maxInteger = Number.MAX_SAFE_INTEGER;
    return t`Write integers larger than ${maxInteger} as text, in quotes.`;
  }
  return undefined;
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return isObject(value) && !Array.isArray(value);
}

function isRow(value: Record<string, unknown>): value is DataTestRow {
  return Object.values(value).every(isDataTestRowValue);
}

function isUnsafeInteger(value: DataTestRowValue) {
  return (
    typeof value === "number" &&
    Number.isInteger(value) &&
    !Number.isSafeInteger(value)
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
