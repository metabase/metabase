import { parse } from "csv-parse/browser/esm/sync";
import { stringify } from "csv-stringify/browser/esm/sync";
import { t } from "ttag";

import type {
  DataTestColumn,
  DataTestRow,
  DataTestRowValue,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

export type TestFixtureDraft = {
  columns: DataTestColumn[];
  rows: DataTestRow[];
};

export type TestFixtureParseResult =
  | { draft: TestFixtureDraft; error?: undefined }
  | { draft?: undefined; error: string };

export const CAST_TYPE_SUGGESTIONS = [
  "integer",
  "bigint",
  "numeric",
  "decimal(10,2)",
  "double precision",
  "boolean",
  "text",
  "varchar(255)",
  "date",
  "timestamp",
];

const NUMERIC_CAST_TYPE =
  /^(int|integer|bigint|smallint|tinyint|signed|unsigned|numeric|decimal|float|double|real|number)\b/i;
const BOOLEAN_CAST_TYPE = /^(bool|boolean)\b/i;
const INTEGER_TEXT = /^-?\d+$/;
const NUMBER_TEXT = /^-?(\d+\.?\d*|\.\d+)([eE][-+]?\d+)?$/;
const BOOLEAN_TEXT = /^(true|false)$/i;

export function parseCellText(
  text: string,
  castType: string,
): DataTestRowValue {
  if (text === "") {
    return null;
  }
  if (NUMERIC_CAST_TYPE.test(castType) && String(Number(text)) === text) {
    return Number(text);
  }
  if (BOOLEAN_CAST_TYPE.test(castType) && BOOLEAN_TEXT.test(text)) {
    return text.toLowerCase() === "true";
  }
  return text;
}

export function formatCellText(value: DataTestRowValue | undefined): string {
  return value == null ? "" : String(value);
}

export function inferCastType(texts: string[]): string {
  const values = texts.filter((text) => text !== "");
  if (values.length === 0) {
    return "text";
  }
  if (values.every((text) => INTEGER_TEXT.test(text))) {
    return "integer";
  }
  if (values.every((text) => NUMBER_TEXT.test(text))) {
    return "numeric";
  }
  if (values.every((text) => BOOLEAN_TEXT.test(text))) {
    return "boolean";
  }
  return "text";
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

export function formatDraftAsCsv({ columns, rows }: TestFixtureDraft) {
  return stringify([
    columns.map(({ name }) => name),
    ...rows.map((row) => columns.map(({ name }) => formatCellText(row[name]))),
  ]);
}

export function parseCsvDraft(
  text: string,
  currentColumns: DataTestColumn[],
): TestFixtureParseResult {
  let records: string[][];
  try {
    records = parse(text, {
      skip_empty_lines: true,
      trim: true,
    });
  } catch (error) {
    return {
      error: error instanceof Error ? error.message : t`This is not valid CSV.`,
    };
  }
  const [header = [], ...body] = records;
  const columns = header.map((name, index) => ({
    name,
    cast_type:
      currentColumns.find((column) => column.name === name)?.cast_type ??
      inferCastType(body.map((record) => record[index] ?? "")),
  }));
  const rows = body.map((record) =>
    Object.fromEntries(
      columns.map(({ name, cast_type }, index) => [
        name,
        parseCellText(record[index] ?? "", cast_type),
      ]),
    ),
  );
  return { draft: { columns, rows } };
}

export function formatDraftAsJson({ columns, rows }: TestFixtureDraft) {
  const formatList = (items: unknown[]) =>
    items.length === 0
      ? "[]"
      : `[\n${items.map((item) => `    ${JSON.stringify(item)}`).join(",\n")}\n  ]`;
  return `{\n  "columns": ${formatList(columns)},\n  "rows": ${formatList(rows)}\n}\n`;
}

export function parseJsonDraft(text: string): TestFixtureParseResult {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch (error) {
    return {
      error:
        error instanceof Error ? error.message : t`This is not valid JSON.`,
    };
  }
  if (!isObject(value) || !Array.isArray(value.columns)) {
    return { error: t`Give the columns as a "columns" list.` };
  }
  if (!Array.isArray(value.rows)) {
    return { error: t`Give the rows as a "rows" list.` };
  }
  const columns = value.columns.filter(isColumn);
  if (columns.length !== value.columns.length) {
    return { error: t`Give each column a "name" and a "cast_type".` };
  }
  const rows = value.rows.filter(isRow);
  if (rows.length !== value.rows.length) {
    return {
      error: t`Give each row as an object of column names to values.`,
    };
  }
  return { draft: { columns, rows } };
}

function isColumn(value: unknown): value is DataTestColumn {
  return (
    isObject(value) &&
    typeof value.name === "string" &&
    typeof value.cast_type === "string"
  );
}

function isRowValue(value: unknown): value is DataTestRowValue {
  return (
    value === null ||
    typeof value === "string" ||
    typeof value === "number" ||
    typeof value === "boolean"
  );
}

function isRow(value: unknown): value is DataTestRow {
  return (
    isObject(value) &&
    !Array.isArray(value) &&
    Object.values(value).every(isRowValue)
  );
}

export function renameColumn(
  draft: TestFixtureDraft,
  index: number,
  name: string,
): TestFixtureDraft {
  const oldName = draft.columns[index]?.name;
  if (oldName === undefined) {
    return draft;
  }
  return {
    columns: draft.columns.map((column, columnIndex) =>
      columnIndex === index ? { ...column, name } : column,
    ),
    rows: draft.rows.map((row) => {
      const { [oldName]: value = null, ...rest } = row;
      return { ...rest, [name]: value };
    }),
  };
}

export function setColumnCastType(
  draft: TestFixtureDraft,
  index: number,
  castType: string,
): TestFixtureDraft {
  return {
    ...draft,
    columns: draft.columns.map((column, columnIndex) =>
      columnIndex === index ? { ...column, cast_type: castType } : column,
    ),
  };
}

export function addColumn(draft: TestFixtureDraft): TestFixtureDraft {
  const name = getUnusedColumnName(draft.columns);
  return {
    columns: [...draft.columns, { name, cast_type: "text" }],
    rows: draft.rows.map((row) => ({ ...row, [name]: null })),
  };
}

export function removeColumn(
  draft: TestFixtureDraft,
  index: number,
): TestFixtureDraft {
  const name = draft.columns[index]?.name;
  return {
    columns: draft.columns.filter((_, columnIndex) => columnIndex !== index),
    rows: draft.rows.map((row) =>
      Object.fromEntries(Object.entries(row).filter(([key]) => key !== name)),
    ),
  };
}

export function addRow(draft: TestFixtureDraft): TestFixtureDraft {
  const row = Object.fromEntries(draft.columns.map(({ name }) => [name, null]));
  return { ...draft, rows: [...draft.rows, row] };
}

export function removeRow(
  draft: TestFixtureDraft,
  index: number,
): TestFixtureDraft {
  return {
    ...draft,
    rows: draft.rows.filter((_, rowIndex) => rowIndex !== index),
  };
}

export function setCell(
  draft: TestFixtureDraft,
  rowIndex: number,
  column: DataTestColumn,
  text: string,
): TestFixtureDraft {
  return {
    ...draft,
    rows: draft.rows.map((row, index) =>
      index === rowIndex
        ? { ...row, [column.name]: parseCellText(text, column.cast_type) }
        : row,
    ),
  };
}

function getUnusedColumnName(columns: DataTestColumn[]) {
  const names = new Set(columns.map(({ name }) => name));
  let index = columns.length + 1;
  while (names.has(`column_${index}`)) {
    index += 1;
  }
  return `column_${index}`;
}
