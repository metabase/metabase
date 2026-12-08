import type { DataTestColumn, DataTestRowValue } from "metabase-types/api";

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
