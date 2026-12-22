import type {
  DataTestColumn,
  DataTestRow,
  DataTestRowValue,
} from "metabase-types/api";

import { isObject } from "./common";

export const isDataTestColumn = (value: unknown): value is DataTestColumn =>
  isObject(value) &&
  typeof value.name === "string" &&
  typeof value.cast_type === "string";

export const isDataTestRowValue = (value: unknown): value is DataTestRowValue =>
  value === null ||
  typeof value === "string" ||
  typeof value === "number" ||
  typeof value === "boolean";

export const isDataTestRow = (
  value: Record<string, unknown>,
): value is DataTestRow => Object.values(value).every(isDataTestRowValue);

export const isCsvRecordList = (value: unknown): value is (string | null)[][] =>
  Array.isArray(value) &&
  value.every(
    (record) =>
      Array.isArray(record) &&
      record.every((field) => field === null || typeof field === "string"),
  );
