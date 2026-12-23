import { t } from "ttag";

import type { HttpActionResultFieldType } from "metabase-types/api";

import type { HttpParameterType } from "../../utils";

/** The server's cap on a string parameter that sets no maximum length. */
export const DEFAULT_MAX_STRING_LENGTH = 65536;

export type HttpParameterLimitField = "min" | "max" | "max_length";

/** The limits a parameter of each type can have. */
export const LIMIT_FIELDS: Record<
  HttpParameterType,
  readonly HttpParameterLimitField[]
> = {
  string: ["max_length"],
  integer: ["min", "max"],
  number: ["min", "max"],
  boolean: [],
  date: [],
  datetime: [],
  enum: [],
};

const TYPE_LABELS: Record<
  HttpParameterType | HttpActionResultFieldType,
  () => string
> = {
  string: () => t`String`,
  integer: () => t`Integer`,
  number: () => t`Number`,
  boolean: () => t`Boolean`,
  date: () => t`Date`,
  datetime: () => t`Date and time`,
  enum: () => t`Enum`,
  json: () => t`JSON`,
};

/** The label of the type of a parameter or a result field. */
export function getTypeLabel(
  type: HttpParameterType | HttpActionResultFieldType,
): string {
  return TYPE_LABELS[type]();
}
