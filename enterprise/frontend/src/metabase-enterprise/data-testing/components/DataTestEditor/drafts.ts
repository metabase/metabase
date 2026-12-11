import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import type {
  ActionTestParameters,
  DataTestColumn,
  DataTestExpectation,
  DataTestInput,
  DataTestInputData,
  DataTestRow,
  DataTestRowValue,
} from "metabase-types/api";

import type {
  DataTestCheckKind,
  DataTestEditorOptions,
  DataTestValues,
} from "../../types";
import { getTableName } from "../../utils";

import { isNowInRange } from "./now";

export type DataTestRowsDraft = {
  columns: DataTestColumn[];
  rows: DataTestRowValue[][];
};

export type DataTestInputFormat = DataTestInputData["format"];

export type DataTestInputDraft = {
  key: string;
  schema: string;
  tableName: string;
  format: DataTestInputFormat;
  rows: DataTestRowsDraft;
  sql: string;
  fixtureId: string | null;
};

export type DataTestCheckDraft = {
  key: string;
  name: string;
  kind: DataTestCheckKind;
  rows: DataTestRowsDraft;
  sql: string;
};

export type DataTestDraft = {
  name: string;
  description: string;
  now: string | null;
  parameters: ActionTestParameters;
  inputs: DataTestInputDraft[];
  checks: DataTestCheckDraft[];
};

export type DataTestDraftSource = {
  name: string;
  description: string | null;
  now?: string | null;
  parameters?: ActionTestParameters | null;
  inputs: readonly DataTestInput[];
  expectations: readonly DataTestExpectation[];
};

const DEFAULT_INPUT_COLUMNS: DataTestColumn[] = [
  { name: "id", cast_type: "integer" },
];

export const CAST_TYPE_SUGGESTIONS: readonly string[] = [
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

const NUMERIC_CAST_TYPE_PATTERN =
  /^(int|integer|bigint|smallint|tinyint|signed|unsigned|numeric|decimal|float|double|real|number)\b/i;
const BOOLEAN_CAST_TYPE_PATTERN = /^(bool|boolean)\b/i;
const BOOLEAN_TEXT = /^(true|false)$/i;

function getKey(prefix: string) {
  return _.uniqueId(prefix);
}

export function getRowsDraft(
  columns: readonly DataTestColumn[],
  rows: readonly DataTestRow[],
): DataTestRowsDraft {
  return {
    columns: [...columns],
    rows: rows.map((row) =>
      columns.map(({ name }) =>
        Object.hasOwn(row, name) ? (row[name] ?? null) : null,
      ),
    ),
  };
}

function getRowsData({ columns, rows }: DataTestRowsDraft) {
  return {
    columns,
    rows: rows.map((cells) =>
      Object.fromEntries(
        columns.map(({ name }, index) => [name, cells[index] ?? null]),
      ),
    ),
  };
}

export function getEmptyRowsDraft(
  columns: readonly DataTestColumn[],
): DataTestRowsDraft {
  return { columns: [...columns], rows: [] };
}

export function getNewInputDraft(): DataTestInputDraft {
  return {
    key: getKey("input-"),
    schema: "",
    tableName: "",
    format: "rows",
    rows: getEmptyRowsDraft(DEFAULT_INPUT_COLUMNS),
    sql: "",
    fixtureId: null,
  };
}

export function getNewCheckDraft(
  options: DataTestEditorOptions,
  index: number,
): DataTestCheckDraft {
  return {
    key: getKey("check-"),
    name: index === 0 ? t`Output` : t`Check ${index + 1}`,
    kind: options.checkKinds[0] ?? "empty",
    rows: getEmptyRowsDraft(options.getDefaultCheckColumns()),
    sql: "",
  };
}

function getInputDraft(input: DataTestInput): DataTestInputDraft {
  const draft: DataTestInputDraft = {
    ...getNewInputDraft(),
    schema: input.table.schema ?? "",
    tableName: input.table.name,
    format: input.format,
  };
  return match(input)
    .with({ format: "rows" }, ({ columns, rows }) => ({
      ...draft,
      rows: getRowsDraft(columns, rows),
    }))
    .with({ format: "sql" }, ({ sql }) => ({ ...draft, sql }))
    .with({ format: "fixture" }, ({ fixture_id }) => ({
      ...draft,
      fixtureId: fixture_id,
    }))
    .exhaustive();
}

function getCheckDraft(
  expectation: DataTestExpectation,
  defaultColumns: DataTestColumn[],
): DataTestCheckDraft {
  const draft: DataTestCheckDraft = {
    key: getKey("check-"),
    name: expectation.name,
    kind: "empty",
    rows: getEmptyRowsDraft(defaultColumns),
    sql: "",
  };
  return match(expectation)
    .returnType<DataTestCheckDraft>()
    .with({ type: "empty" }, ({ sql }) => ({ ...draft, kind: "empty", sql }))
    .with({ type: "equals", format: "sql" }, ({ sql }) => ({
      ...draft,
      kind: "sql",
      sql,
    }))
    .with({ type: "equals", format: "rows" }, ({ columns, rows }) => ({
      ...draft,
      kind: "rows",
      rows: getRowsDraft(columns, rows),
    }))
    .exhaustive();
}

export function getDataTestDraft(
  source: DataTestDraftSource | undefined,
  options: DataTestEditorOptions,
): DataTestDraft {
  if (source === undefined) {
    return {
      name: "",
      description: "",
      now: null,
      parameters: {},
      inputs: [getNewInputDraft()],
      checks: [getNewCheckDraft(options, 0)],
    };
  }
  return {
    name: source.name,
    description: source.description ?? "",
    now: source.now ?? null,
    parameters: source.parameters ?? {},
    inputs: source.inputs.map(getInputDraft),
    checks: source.expectations.map((expectation) =>
      getCheckDraft(expectation, options.getDefaultCheckColumns()),
    ),
  };
}

function getInputValue(input: DataTestInputDraft): DataTestInput {
  const schema = input.schema.trim();
  const table = {
    ...(schema !== "" ? { schema } : {}),
    name: input.tableName.trim(),
  };
  return match(input.format)
    .returnType<DataTestInput>()
    .with("rows", () => ({
      table,
      format: "rows",
      ...getRowsData(input.rows),
    }))
    .with("sql", () => ({ table, format: "sql", sql: input.sql }))
    .with("fixture", () => ({
      table,
      format: "fixture",
      fixture_id: input.fixtureId ?? "",
    }))
    .exhaustive();
}

function getCheckValue(check: DataTestCheckDraft): DataTestExpectation {
  const name = check.name.trim();
  return match(check.kind)
    .returnType<DataTestExpectation>()
    .with("rows", () => ({
      type: "equals",
      name,
      format: "rows",
      ...getRowsData(check.rows),
    }))
    .with("sql", () => ({
      type: "equals",
      name,
      format: "sql",
      sql: check.sql,
    }))
    .with("empty", () => ({ type: "empty", name, sql: check.sql }))
    .exhaustive();
}

export function getDataTestValues(
  draft: DataTestDraft,
  options: DataTestEditorOptions,
): DataTestValues {
  const description = draft.description.trim();
  return {
    name: draft.name.trim(),
    description: description !== "" ? description : null,
    inputs: draft.inputs.map(getInputValue),
    expectations: draft.checks.map(getCheckValue),
    ...(options.getNowDescription !== null ? { now: draft.now } : {}),
    ...(options.hasParameters ? { parameters: draft.parameters } : {}),
  };
}

export function getInputTableName({ schema, tableName }: DataTestInputDraft) {
  return getTableName({ schema: schema.trim(), name: tableName.trim() });
}

function getRowsError({ columns }: DataTestRowsDraft, label: string) {
  if (columns.length === 0) {
    return t`${label} needs at least one column.`;
  }
  if (columns.some(({ name }) => name.trim() === "")) {
    return t`Every column of ${label} needs a name.`;
  }
  if (columns.some(({ cast_type }) => cast_type.trim() === "")) {
    return t`Every column of ${label} needs a type.`;
  }
  if (hasDuplicates(columns.map(({ name }) => name.trim()))) {
    return t`The column names of ${label} must be unique.`;
  }
  return undefined;
}

function getInputError(input: DataTestInputDraft) {
  if (input.tableName.trim() === "") {
    return t`Every input needs a table name.`;
  }
  const label = getInputTableName(input);
  return match(input.format)
    .with("rows", () => getRowsError(input.rows, label))
    .with("sql", () =>
      input.sql.trim() === "" ? t`${label} needs a query.` : undefined,
    )
    .with("fixture", () =>
      input.fixtureId === null
        ? t`Pick a test fixture for ${label}.`
        : undefined,
    )
    .exhaustive();
}

function getCheckError(check: DataTestCheckDraft) {
  const label = check.name.trim();
  if (label === "") {
    return t`Every check needs a name.`;
  }
  return match(check.kind)
    .with("rows", () => getRowsError(check.rows, label))
    .with("sql", "empty", () =>
      check.sql.trim() === "" ? t`${label} needs a query.` : undefined,
    )
    .exhaustive();
}

function hasDuplicates(values: string[]) {
  return new Set(values).size !== values.length;
}

export function getDataTestDraftError(draft: DataTestDraft) {
  if (draft.name.trim() === "") {
    return t`Give the test a name.`;
  }
  const inputError = draft.inputs.map(getInputError).find(Boolean);
  if (inputError !== undefined) {
    return inputError;
  }
  if (hasDuplicates(draft.inputs.map(getInputTableName))) {
    return t`Each table can have only one input.`;
  }
  if (draft.checks.length === 0) {
    return t`Add at least one check.`;
  }
  const checkError = draft.checks.map(getCheckError).find(Boolean);
  if (checkError !== undefined) {
    return checkError;
  }
  if (hasDuplicates(draft.checks.map(({ name }) => name.trim()))) {
    return t`Check names must be unique.`;
  }
  if (draft.now !== null && !isNowInRange(draft.now)) {
    return t`The current time must be between January 1, 1970 and January 19, 2038, 03:14:07 UTC.`;
  }
  return undefined;
}

export function parseCellText(
  text: string,
  castType: string,
): DataTestRowValue {
  if (text === "") {
    return null;
  }
  const isNumericColumn = NUMERIC_CAST_TYPE_PATTERN.test(castType);
  const number = parseNumberText(text);
  if (isNumericColumn && number !== undefined) {
    return number;
  }
  const isBooleanText =
    BOOLEAN_CAST_TYPE_PATTERN.test(castType) && BOOLEAN_TEXT.test(text);
  if (isBooleanText) {
    return text.toLowerCase() === "true";
  }
  return text;
}

export function parseNumberText(text: string) {
  const number = Number(text);
  return Number.isFinite(number) && String(number) === text
    ? number
    : undefined;
}

export function getCellText(value: DataTestRowValue) {
  return value === null ? "" : String(value);
}

export function setRowsCell(
  rows: DataTestRowsDraft,
  rowIndex: number,
  columnIndex: number,
  text: string,
): DataTestRowsDraft {
  const castType = rows.columns[columnIndex]?.cast_type ?? "";
  return {
    ...rows,
    rows: rows.rows.map((cells, index) =>
      index === rowIndex
        ? cells.map((cell, cellIndex) =>
            cellIndex === columnIndex ? parseCellText(text, castType) : cell,
          )
        : cells,
    ),
  };
}

export function setRowsColumn(
  rows: DataTestRowsDraft,
  columnIndex: number,
  column: DataTestColumn,
): DataTestRowsDraft {
  return {
    ...rows,
    columns: rows.columns.map((current, index) =>
      index === columnIndex ? column : current,
    ),
  };
}

export function addRowsColumn(rows: DataTestRowsDraft): DataTestRowsDraft {
  return {
    columns: [...rows.columns, { name: "", cast_type: "text" }],
    rows: rows.rows.map((cells) => [...cells, null]),
  };
}

export function removeRowsColumn(
  rows: DataTestRowsDraft,
  columnIndex: number,
): DataTestRowsDraft {
  return {
    columns: rows.columns.filter((_column, index) => index !== columnIndex),
    rows: rows.rows.map((cells) =>
      cells.filter((_cell, index) => index !== columnIndex),
    ),
  };
}

export function addRowsRow(rows: DataTestRowsDraft): DataTestRowsDraft {
  return {
    ...rows,
    rows: [...rows.rows, rows.columns.map(() => null)],
  };
}

export function removeRowsRow(
  rows: DataTestRowsDraft,
  rowIndex: number,
): DataTestRowsDraft {
  return {
    ...rows,
    rows: rows.rows.filter((_cells, index) => index !== rowIndex),
  };
}
