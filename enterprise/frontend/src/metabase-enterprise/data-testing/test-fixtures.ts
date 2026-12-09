import { stringify } from "csv-stringify/browser/esm/sync";

import type {
  DataTestColumn,
  DataTestRowValue,
  TestFixture,
} from "metabase-types/api";

export type TestFixtureValues = Pick<TestFixture, "columns" | "rows">;

export type TestFixtureDraft = {
  columns: DataTestColumn[];
  rows: DataTestRowValue[][];
};

const EMPTY_TEXT = /^$/;

export function getFixtureDraft({
  columns,
  rows,
}: TestFixtureValues): TestFixtureDraft {
  return {
    columns,
    rows: rows.map((row) =>
      columns.map(({ name }) =>
        Object.hasOwn(row, name) ? (row[name] ?? null) : null,
      ),
    ),
  };
}

export function getFixtureValues({
  columns,
  rows,
}: TestFixtureDraft): TestFixtureValues {
  return {
    columns,
    rows: rows.map((cells) =>
      Object.fromEntries(
        columns.map(({ name }, index) => [name, cells[index] ?? null]),
      ),
    ),
  };
}

export function formatFixtureAsCsv({ columns, rows }: TestFixtureDraft) {
  return stringify(
    [
      columns.map(({ name }) => name),
      ...rows.map((cells) =>
        columns.map((_, index) => formatCsvField(cells[index] ?? null)),
      ),
    ],
    { quoted_match: EMPTY_TEXT },
  );
}

function formatCsvField(value: DataTestRowValue) {
  return value === null ? null : String(value);
}

export function formatFixtureAsJson(values: TestFixtureValues) {
  return `${JSON.stringify(values, null, 2)}\n`;
}
